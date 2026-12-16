// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

use super::*;
use spl_client::keyed::{self, Commit, NativeProof, NativeRoute, NativeSlot, Platform, Stage};
use spl_core::pairlink::v2::Route;
use std::sync::Arc;

#[unsafe(no_mangle)]
unsafe extern "C" fn spl2_invite(p: *const u8, len: usize) -> SplBytes {
    unsafe { with_input_slice(p, len, spl_client::keyed::invitation) }
}

fn staged(input: &[u8]) -> Option<Zeroizing<Vec<u8>>> {
    let (jid, rest) = input.split_at_checked(36)?;
    let (digest, rest) = rest.split_at_checked(32)?;
    fn field(buf: &[u8]) -> Option<(&[u8], &[u8])> {
        let (count, rest) = buf.split_at_checked(2)?;
        rest.split_at_checked(usize::from(u16::from_be_bytes(count.try_into().ok()?)))
    }
    let (ca, rest) = field(rest)?;
    let (leaf, rest) = field(rest)?;
    let (spki, trailing) = field(rest)?;
    if !trailing.is_empty() {
        return None;
    }
    Some(spl_client::keyed::comparison(
        ca,
        leaf,
        spki,
        std::str::from_utf8(jid).ok()?,
        digest.try_into().ok()?,
    ))
}

#[unsafe(no_mangle)]
unsafe extern "C" fn spl2_compare(p: *const u8, len: usize) -> SplBytes {
    unsafe {
        with_input_slice(p, len, |input| {
            staged(input).unwrap_or_else(|| Zeroizing::new(INVALID_INPUT_JSON.to_vec()))
        })
    }
}

fn stage(s: Stage<'_>) -> Option<Zeroizing<Vec<u8>>> {
    if s.move_key.is_some() {
        return None;
    }
    let (addresses, port, origin, bundle) = match s.route {
        Route::Direct { addresses, port } if s.bundle.is_none() => (
            addresses
                .iter()
                .map(ToString::to_string)
                .collect::<Vec<_>>()
                .join(","),
            *port,
            "",
            &[][..],
        ),
        Route::Relay(origin) => (String::new(), 0, origin.as_str(), s.bundle?),
        _ => return None,
    };
    let fields = [
        s.jid.as_bytes(),
        s.ca,
        s.leaf,
        s.spki,
        &s.cid,
        s.handle,
        s.private_key,
        s.device_key,
        addresses.as_bytes(),
        origin.as_bytes(),
        bundle,
    ];
    // KeyedRecord V1, Unconfirmed. Reserve once so no secret is left in a freed allocation.
    let mut data = Zeroizing::new(Vec::with_capacity(
        7 + fields.iter().map(|f| 2 + f.len()).sum::<usize>(),
    ));
    data.extend([0x53, 0x50, 0x32, 1, 1]);
    data.extend(port.to_be_bytes());
    for f in fields {
        data.extend(u16::try_from(f.len()).ok()?.to_be_bytes());
        data.extend_from_slice(f);
    }
    Some(data)
}

type Save = extern "C" fn(usize, *const u8, usize) -> i32;

#[unsafe(no_mangle)]
unsafe extern "C" fn spl2_enroll(ptr: *const u8, len: usize, context: usize, save: Save) -> i32 {
    if ptr.is_null() || context == 0 || !(4..=1282).contains(&len) {
        return 0;
    }
    catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: the JNI caller owns the immutable copy and context until this returns.
        let bytes = unsafe { slice::from_raw_parts(ptr, len) };
        let size = usize::from(u16::from_be_bytes([bytes[0], bytes[1]]));
        let Some((label, link)) = bytes[2..].split_at_checked(size) else {
            return 0;
        };
        let Ok(label) = std::str::from_utf8(label) else {
            return 0;
        };
        match keyed::enroll(link, label, Platform::Android, |s| {
            stage(s).is_some_and(|data| save(context, data.as_ptr(), data.len()) == 1)
        }) {
            Commit::NotAttempted => 0,
            Commit::Uncertain => 1,
            Commit::Acknowledged => 2,
        }
    }))
    .unwrap_or(1)
}

// The native context owns a global reference, never a borrowed Java object.
// Op 0 checks, 1 confirms, 2 retires, 3 releases and 4 copies a fresh proof.
type Invoke = extern "C" fn(usize, i32, *mut u8, usize) -> i32;
struct AndroidSlot {
    context: usize,
    invoke: Invoke,
}
impl AndroidSlot {
    fn call(&self, op: i32) -> bool {
        (self.invoke)(self.context, op, ptr::null_mut(), 0) == 1
    }
}
impl Drop for AndroidSlot {
    fn drop(&mut self) {
        self.call(3);
    }
}
impl NativeSlot for AndroidSlot {
    fn current(&self) -> bool {
        self.call(0)
    }
    fn admitted(&self) -> bool {
        self.call(1)
    }
    fn revoked(&self) {
        self.call(2);
    }
    fn proof(&self) -> Option<NativeProof> {
        let mut bytes = Zeroizing::new(vec![0; 16 + 32 + 2 + 36 + 1 + 255 + 65535]);
        let n = (self.invoke)(self.context, 4, bytes.as_mut_ptr(), bytes.len());
        proof(bytes.get(..usize::try_from(n).ok()?)?)
    }
}

fn proof(bytes: &[u8]) -> Option<NativeProof> {
    let (id, rest) = bytes.split_at_checked(16)?;
    let (key, rest) = rest.split_at_checked(32)?;
    let (port, rest) = rest.split_at_checked(2)?;
    let port = u16::from_be_bytes(port.try_into().ok()?);
    let route = if port != 0 {
        if !(4..=16).contains(&rest.len()) || !rest.len().is_multiple_of(4) {
            return None;
        }
        let addresses = rest
            .as_chunks::<4>()
            .0
            .iter()
            .copied()
            .map(Into::into)
            .collect();
        NativeRoute::Direct(addresses, port)
    } else {
        let (jid, rest) = rest.split_at_checked(36)?;
        let (&n, rest) = rest.split_first()?;
        let (origin, bundle) = rest.split_at_checked(n.into())?;
        if origin.is_empty() || !(1..=65535).contains(&bundle.len()) {
            return None;
        }
        NativeRoute::Relay {
            jid: std::str::from_utf8(jid).ok()?.to_owned(),
            origin: std::str::from_utf8(origin).ok()?.to_owned(),
            bundle: Zeroizing::new(bundle.to_vec()),
        }
    };
    let mut device = Zeroizing::new([0u8; 32]);
    device.copy_from_slice(key);
    Some(NativeProof {
        id: id.try_into().ok()?,
        device,
        route,
    })
}

#[unsafe(no_mangle)]
extern "C" fn spl2_open(context: usize, invoke: Invoke) -> u64 {
    if context == 0 {
        return 0;
    }
    let owner = AndroidSlot { context, invoke };
    catch_unwind(AssertUnwindSafe(move || {
        let id = owner.proof()?.id;
        keyed::connect(id, Arc::new(owner))
    }))
    .ok()
    .flatten()
    .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture<'a>(route: &'a Route, bundle: Option<&'a [u8]>) -> Stage<'a> {
        Stage {
            jid: "ba0305ce-1729-8fe9-8f35-9129d3342be6",
            handle: &[1; 16],
            cid: [2; 32],
            ca: &[3],
            leaf: &[4],
            spki: &[5],
            private_key: &[6],
            device_key: &[7; 32],
            move_key: None,
            route,
            bundle,
        }
    }

    #[test]
    fn stage_encodes_only_the_selected_route_and_no_move_key() {
        let direct = Route::Direct {
            addresses: vec![[10, 0, 0, 2].into(), [10, 0, 0, 1].into()],
            port: 7657,
        };
        let relay = Route::Relay("https://example.org".into());
        let first = stage(fixture(&direct, None)).unwrap();
        assert_eq!(&first[..7], &[0x53, 0x50, 0x32, 1, 1, 29, 233]);
        assert!(first.ends_with(b"\x00\x1110.0.0.2,10.0.0.1\0\0\0\0"));
        let next = stage(fixture(&relay, Some(&[42]))).unwrap();
        assert!(next.ends_with(b"\0\0\0\x13https://example.org\0\x01*"));
        assert!(stage(fixture(&relay, None)).is_none());
        assert!(stage(fixture(&direct, Some(&[42]))).is_none());
        let mut invalid = fixture(&direct, None);
        invalid.move_key = Some(&[8; 32]);
        assert!(stage(invalid).is_none());
    }

    #[test]
    fn proof_retains_address_order_or_exact_origin_and_bundle() {
        let mut bytes = vec![1; 16];
        bytes.extend([2; 32]);
        bytes.extend(7657u16.to_be_bytes());
        bytes.extend([192, 168, 0, 1, 10, 1, 1, 1]);
        let p = proof(&bytes).unwrap();
        assert_eq!(p.id, [1; 16]);
        assert_eq!(*p.device, [2; 32]);
        let NativeRoute::Direct(ips, 7657) = p.route else {
            panic!()
        };
        assert_eq!(ips[0].octets(), [192, 168, 0, 1]);
        assert_eq!(ips[1].octets(), [10, 1, 1, 1]);
        bytes.pop();
        assert!(proof(&bytes).is_none());
        bytes.truncate(48);
        bytes.extend([0, 0]);
        bytes.extend(b"ba0305ce-1729-8fe9-8f35-9129d3342be6\x13https://example.org");
        for end in 0..=bytes.len() {
            assert!(proof(&bytes[..end]).is_none());
        }
        bytes.push(44);
        let NativeRoute::Relay { origin, bundle, .. } = proof(&bytes).unwrap().route else {
            panic!()
        };
        assert_eq!(origin, "https://example.org");
        assert_eq!(&**bundle, &[44]);
    }
}
