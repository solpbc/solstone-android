// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::slice;

mod keyed;

use spl_client::abi;
use zeroize::{Zeroize, Zeroizing};

const MAX_FFI_INPUT_BYTES: usize = 16 * 1024 * 1024;
const INVALID_INPUT_JSON: &[u8] =
    br#"{"ok":false,"error":{"code":"invalid_input","message":"invalid FFI byte slice"}}"#;
const INTERNAL_PANIC_JSON: &[u8] =
    br#"{"ok":false,"error":{"code":"internal_panic","message":"internal error"}}"#;

#[repr(C)]
pub struct SplBytes {
    pub ptr: *mut u8,
    pub len: usize,
}

fn into_spl_bytes(buf: Zeroizing<Vec<u8>>) -> SplBytes {
    if buf.is_empty() {
        return SplBytes {
            ptr: ptr::null_mut(),
            len: 0,
        };
    }
    let mut boxed: Box<[u8]> = vec![0u8; buf.len()].into_boxed_slice();
    boxed.copy_from_slice(&buf);
    drop(buf);
    let len = boxed.len();
    let ptr = Box::into_raw(boxed) as *mut u8;
    SplBytes { ptr, len }
}

fn static_err_bytes(bytes: &'static [u8]) -> SplBytes {
    into_spl_bytes(Zeroizing::new(bytes.to_vec()))
}

fn catch_spl(f: impl FnOnce() -> Zeroizing<Vec<u8>>) -> SplBytes {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(buf) => into_spl_bytes(buf),
        Err(_) => static_err_bytes(INTERNAL_PANIC_JSON),
    }
}

/// # Safety
/// If `len > 0`, `ptr` must be non-null and valid for reading `len` bytes for the
/// duration of the call.
unsafe fn with_input_slice(
    ptr: *const u8,
    len: usize,
    f: impl FnOnce(&[u8]) -> Zeroizing<Vec<u8>>,
) -> SplBytes {
    if len == 0 {
        return catch_spl(|| f(&[]));
    }
    if ptr.is_null() || len > MAX_FFI_INPUT_BYTES {
        return static_err_bytes(INVALID_INPUT_JSON);
    }
    // SAFETY: Caller guarantees `ptr` is valid for `len` bytes during this call.
    let bytes = unsafe { slice::from_raw_parts(ptr, len) };
    catch_spl(|| f(bytes))
}

/// Zeroize and free an [`SplBytes`] buffer returned by any `spl_*` function.
///
/// # Safety
/// `bytes` must have been returned by an `spl_*` function in this library and
/// must not be freed more than once. `(NULL, 0)` is a safe no-op.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_bytes_free(bytes: SplBytes) {
    if bytes.ptr.is_null() || bytes.len == 0 {
        return;
    }
    let _ = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: `into_spl_bytes` allocated an exact-length `Box<[u8]>`.
        let raw = ptr::slice_from_raw_parts_mut(bytes.ptr, bytes.len);
        let mut boxed = unsafe { Box::from_raw(raw) };
        boxed.zeroize();
    }));
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_derive_mark(req_json: *const u8, req_len: usize) -> SplBytes {
    unsafe { with_input_slice(req_json, req_len, abi::derive_mark) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_parse_pair_link(req_json: *const u8, req_len: usize) -> SplBytes {
    unsafe { with_input_slice(req_json, req_len, abi::parse_pair_link) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_generate_csr(req_json: *const u8, req_len: usize) -> SplBytes {
    unsafe { with_input_slice(req_json, req_len, abi::generate_csr) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_extract_ca_jid(req_json: *const u8, req_len: usize) -> SplBytes {
    unsafe { with_input_slice(req_json, req_len, abi::extract_ca_jid) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_cert_chain_fingerprints(
    req_json: *const u8,
    req_len: usize,
) -> SplBytes {
    unsafe { with_input_slice(req_json, req_len, abi::cert_chain_fingerprints) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_verify_key_binding(req_json: *const u8, req_len: usize) -> SplBytes {
    unsafe { with_input_slice(req_json, req_len, abi::verify_key_binding) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_parse_relay_token_claims(
    req_json: *const u8,
    req_len: usize,
) -> SplBytes {
    unsafe { with_input_slice(req_json, req_len, abi::parse_relay_token_claims) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_validate_relay_access(
    req_json: *const u8,
    req_len: usize,
) -> SplBytes {
    unsafe { with_input_slice(req_json, req_len, abi::validate_relay_access) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_pair_start(req_json: *const u8, req_len: usize) -> SplBytes {
    unsafe { with_input_slice(req_json, req_len, abi::pair_start) }
}

#[unsafe(no_mangle)]
pub extern "C" fn spl_pair_cancel(op_id: u64) -> SplBytes {
    catch_spl(|| abi::pair_cancel(op_id))
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_enroll_device(req_json: *const u8, req_len: usize) -> SplBytes {
    unsafe { with_input_slice(req_json, req_len, abi::enroll_device) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_refresh_device_token(req_json: *const u8, req_len: usize) -> SplBytes {
    unsafe { with_input_slice(req_json, req_len, abi::refresh_device_token) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_session_create(req_json: *const u8, req_len: usize) -> SplBytes {
    unsafe { with_input_slice(req_json, req_len, abi::session_create) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_session_connect(
    session_id: u64,
    req_json: *const u8,
    req_len: usize,
) -> SplBytes {
    unsafe { with_input_slice(req_json, req_len, |s| abi::session_connect(session_id, s)) }
}

#[unsafe(no_mangle)]
pub extern "C" fn spl_session_destroy(session_id: u64) -> SplBytes {
    catch_spl(|| abi::session_destroy(session_id))
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_session_update_endpoints(
    session_id: u64,
    req_json: *const u8,
    req_len: usize,
) -> SplBytes {
    unsafe {
        with_input_slice(req_json, req_len, |s| {
            abi::session_update_endpoints(session_id, s)
        })
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_session_update_relay(
    session_id: u64,
    req_json: *const u8,
    req_len: usize,
) -> SplBytes {
    unsafe {
        with_input_slice(req_json, req_len, |s| {
            abi::session_update_relay(session_id, s)
        })
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_session_set_keepalive(
    session_id: u64,
    req_json: *const u8,
    req_len: usize,
) -> SplBytes {
    unsafe {
        with_input_slice(req_json, req_len, |s| {
            abi::session_set_keepalive(session_id, s)
        })
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_session_request_reconnect(
    session_id: u64,
    req_json: *const u8,
    req_len: usize,
) -> SplBytes {
    unsafe {
        with_input_slice(req_json, req_len, |s| {
            abi::session_request_reconnect(session_id, s)
        })
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_session_request_upgrade(
    session_id: u64,
    req_json: *const u8,
    req_len: usize,
) -> SplBytes {
    unsafe {
        with_input_slice(req_json, req_len, |s| {
            abi::session_request_upgrade(session_id, s)
        })
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_session_start_bridge(
    session_id: u64,
    req_json: *const u8,
    req_len: usize,
) -> SplBytes {
    unsafe {
        with_input_slice(req_json, req_len, |s| {
            abi::session_start_bridge(session_id, s)
        })
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn spl_session_stop_bridge(session_id: u64) -> SplBytes {
    catch_spl(|| abi::session_stop_bridge(session_id))
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_session_request(
    session_id: u64,
    req_json: *const u8,
    req_len: usize,
) -> SplBytes {
    unsafe { with_input_slice(req_json, req_len, |s| abi::session_request(session_id, s)) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_stream_open(
    session_id: u64,
    req_json: *const u8,
    req_len: usize,
) -> SplBytes {
    unsafe { with_input_slice(req_json, req_len, |s| abi::stream_open(session_id, s)) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn spl_stream_write(
    stream_handle: u64,
    bytes: *const u8,
    bytes_len: usize,
) -> SplBytes {
    unsafe { with_input_slice(bytes, bytes_len, |s| abi::stream_write(stream_handle, s)) }
}

#[unsafe(no_mangle)]
pub extern "C" fn spl_stream_finish_write(stream_handle: u64) -> SplBytes {
    catch_spl(|| abi::stream_finish_write(stream_handle))
}

#[unsafe(no_mangle)]
pub extern "C" fn spl_stream_read(stream_handle: u64) -> SplBytes {
    catch_spl(|| abi::stream_read(stream_handle))
}

#[unsafe(no_mangle)]
pub extern "C" fn spl_stream_cancel(stream_handle: u64) -> SplBytes {
    catch_spl(|| abi::stream_cancel(stream_handle))
}

#[unsafe(no_mangle)]
pub extern "C" fn spl_session_status(session_id: u64, now_unix_ms: i64) -> SplBytes {
    catch_spl(|| abi::session_status(session_id, now_unix_ms))
}

#[unsafe(no_mangle)]
pub extern "C" fn spl_session_is_transferring(
    session_id: u64,
    quiet_ms: u64,
    pending_limit_ms: u64,
) -> SplBytes {
    catch_spl(|| abi::session_is_transferring(session_id, quiet_ms, pending_limit_ms))
}

#[unsafe(no_mangle)]
pub extern "C" fn spl_session_poll_events(session_id: u64, max_events: usize) -> SplBytes {
    catch_spl(|| abi::session_poll_events(session_id, max_events))
}

#[unsafe(no_mangle)]
pub extern "C" fn spl_session_shutdown(session_id: u64) -> SplBytes {
    catch_spl(|| abi::session_shutdown(session_id))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn spl_bytes_free_null_and_empty_are_safe_noops() {
        unsafe {
            spl_bytes_free(SplBytes {
                ptr: ptr::null_mut(),
                len: 0,
            });
            spl_bytes_free(SplBytes {
                ptr: ptr::null_mut(),
                len: 64,
            });
            let empty = into_spl_bytes(Zeroizing::new(Vec::new()));
            assert!(empty.ptr.is_null());
            assert_eq!(empty.len, 0);
            spl_bytes_free(empty);
        }
    }

    #[test]
    fn into_spl_bytes_copies_exact_slice_and_wipes_before_free() {
        let mut backing = Vec::with_capacity(128);
        backing.extend_from_slice(b"secret-private-key-material");
        let bytes = into_spl_bytes(Zeroizing::new(backing));
        assert!(!bytes.ptr.is_null());
        assert_eq!(bytes.len, b"secret-private-key-material".len());
        // Verify exact payload round-trip and wipe helper on owned Box<[u8]>.
        let slice = unsafe { slice::from_raw_parts(bytes.ptr, bytes.len) };
        assert_eq!(slice, b"secret-private-key-material");

        // Reconstruct and verify zeroize wipes every byte before deallocation.
        let mut boxed =
            unsafe { Box::from_raw(ptr::slice_from_raw_parts_mut(bytes.ptr, bytes.len)) };
        boxed.zeroize();
        assert!(boxed.iter().all(|&b| b == 0));
        drop(boxed);
    }

    #[test]
    fn null_nonzero_input_fails_closed() {
        let out = unsafe { spl_derive_mark(ptr::null(), 16) };
        assert!(!out.ptr.is_null());
        let text = unsafe { std::str::from_utf8(slice::from_raw_parts(out.ptr, out.len)) }
            .expect("utf-8 json");
        assert!(text.contains("\"invalid_input\""));
        unsafe { spl_bytes_free(out) };
    }

    #[test]
    fn derive_mark_round_trips_over_c_abi() {
        let req = br#"{"jid":"f30ed159-ef46-8e9c-913f-e49f0fe7d201"}"#;
        let out = unsafe { spl_derive_mark(req.as_ptr(), req.len()) };
        assert!(!out.ptr.is_null());
        let text = unsafe { std::str::from_utf8(slice::from_raw_parts(out.ptr, out.len)) }
            .expect("utf-8 json");
        assert!(text.contains("\"ok\":true"));
        assert!(text.contains("\"words\""));
        unsafe { spl_bytes_free(out) };
    }
}
