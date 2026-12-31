// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

use serde_json::{Value, json};
use solstone_core_garmin_glow::{HEADER, Kind, Message, Problem, Took, leave, receive, standing};
use solstone_core_ogg_opus::prepare_rest;
use std::path::Path;

const RECEIVE: u8 = 0;
const STANDING: u8 = 1;
const LEAVE: u8 = 2;

fn told(problems: Vec<Problem>) -> Value {
    problems
        .into_iter()
        .map(|problem| json!({"at": problem.at, "error": problem.error}))
        .collect()
}

/// `None` when the watch's message isn't ours to answer. A request the app got wrong panics.
fn ask(request: &[u8]) -> Option<Value> {
    let (head, rest) = request.split_at(11);
    let now = i64::from_be_bytes(head[1..9].try_into().unwrap());
    let (path, raw) = rest.split_at(usize::from(u16::from_be_bytes([head[9], head[10]])));
    let root = Path::new(std::str::from_utf8(path).unwrap());
    assert!(root.is_absolute());
    match head[0] {
        RECEIVE => {
            let message = Message::parse(raw)?;
            let (took, problems) = receive(root, &message, now);
            Some(json!({
                "kind": match message.kind {
                    Kind::Voice => "voice",
                    Kind::Note => "note",
                    Kind::End => "end",
                    Kind::Hello => "hello",
                    Kind::Words => "words",
                },
                "reply": message.reply_wanted,
                "background": message.background,
                "part": message.part,
                "item": message.item,
                "took": match took {
                    Took::Nothing => "nothing",
                    Took::Item => "item",
                    Took::Glow => "glow",
                },
                "problems": told(problems),
            }))
        }
        STANDING => {
            let message = Message::parse(raw.get(..HEADER)?)?;
            let standing = standing(root, &message);
            Some(json!({"item": standing.item, "next": standing.next, "done": standing.done}))
        }
        LEAVE => Some(json!({"problems": told(leave(root, now))})),
        other => panic!("nothing to do for {other}"),
    }
}

fn answer(request: &[u8]) -> Vec<u8> {
    ask(request).map_or_else(Vec::new, |answer| answer.to_string().into_bytes())
}

/// Keeps a Garmin watch's glow messages until a glow is whole. The request is what to do as one
/// byte, the time in milliseconds as 8, the length of the folder's path as 2, that path, and the
/// watch's message: 0 keeps it, 1 says where its item stands (its first 82 bytes are enough), and 2
/// needs none and finishes what is ready. The answer is JSON, or empty when the message isn't ours.
/// Returns 0 when it gave up. Free the answer with `solstone_notice_free`.
///
/// # Safety
/// As `solstone_notice_dispatch_json`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn solstone_garmin_glow(
    data: *const u8,
    len: usize,
    out_ptr: *mut *mut u8,
    out_len: *mut usize,
) -> i32 {
    // SAFETY: the same contract as this function's own.
    unsafe { crate::notice::answer_bytes(data, len, out_ptr, out_len, answer) }
}

fn rest(clip: &[u8]) -> Vec<u8> {
    let Some(sound) = prepare_rest(clip) else {
        return vec![0];
    };
    [
        &[1 + u8::from(sound.damaged)][..],
        &sound.skipped.to_be_bytes(),
        &sound.samples.to_be_bytes(),
        &sound.bytes,
    ]
    .concat()
}

/// Makes the end of a recorded clip playable when its start went to another phone. The answer is one
/// byte, 0 when no sound is left and 2 when whole pages had to be left out, or else 1. After 1 or 2
/// come how much of the clip was before it and how long it is, both as 8 bytes in samples at 48 kHz,
/// and then the sound. Returns 0 when it gave up. Free the answer with `solstone_notice_free`.
///
/// # Safety
/// As `solstone_notice_dispatch_json`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn solstone_garmin_rest(
    data: *const u8,
    len: usize,
    out_ptr: *mut *mut u8,
    out_len: *mut usize,
) -> i32 {
    // SAFETY: the same contract as this function's own.
    unsafe { crate::notice::answer_bytes(data, len, out_ptr, out_len, rest) }
}

#[cfg(test)]
mod tests {
    use super::*;
    use solstone_core_garmin_glow::tag;

    fn request(what: u8, path: &str, raw: &[u8]) -> Vec<u8> {
        let mut request = vec![what];
        request.extend(1_i64.to_be_bytes());
        request.extend((path.len() as u16).to_be_bytes());
        request.extend(path.as_bytes());
        request.extend(raw);
        request
    }

    fn message(kind: u8, payload: &[u8]) -> Vec<u8> {
        let mut raw = b"SLG1\x01\x04".to_vec();
        raw.extend([kind, 0]);
        for id in 1..=3 {
            let mut id = [id; 16];
            id[6] = 0x40;
            id[8] = 0x80;
            raw.extend(id);
        }
        raw.extend(1_798_000_000_000_i64.to_be_bytes());
        raw.extend(0_i16.to_be_bytes());
        raw.extend([0, 0, 0, 1]);
        raw.extend([0; 8]);
        raw.extend((payload.len() as u16).to_be_bytes());
        raw.extend(tag(payload).to_be_bytes());
        raw.extend(payload);
        raw
    }

    #[test]
    fn a_note_is_kept_and_told_of() {
        let folder = std::env::temp_dir().join(format!("garmin-glow-{}", std::process::id()));
        std::fs::create_dir(&folder).unwrap();
        let path = folder.to_str().unwrap();
        let note = br#"{"text":"i feel calm","category":"feel","parts":["feel","calm"]}"#;
        let raw = message(2, note);
        let heard = ask(&request(RECEIVE, path, &raw)).unwrap();
        assert_eq!(heard["kind"], "note");
        assert_eq!(heard["took"], "item");
        assert_eq!(heard["reply"], true);
        assert_eq!(heard["problems"], json!([]));
        let standing = ask(&request(STANDING, path, &raw[..HEADER])).unwrap();
        assert_eq!(
            standing,
            json!({"item": heard["item"], "next": 1, "done": true})
        );
        let left = ask(&request(LEAVE, path, b"")).unwrap();
        assert_eq!(left, json!({"problems": []}));
        std::fs::remove_dir_all(folder).unwrap();
    }

    #[test]
    fn what_is_not_ours_gets_nothing() {
        let hello = message(4, b"");
        let heard = ask(&request(RECEIVE, "/nowhere", &hello)).unwrap();
        assert_eq!(heard["kind"], "hello");
        for raw in [&hello[..81], b"SLV3", b""] {
            assert!(answer(&request(RECEIVE, "/nowhere", raw)).is_empty());
            assert!(answer(&request(STANDING, "/nowhere", raw)).is_empty());
        }
    }

    #[test]
    fn a_wrong_request_is_no_answer() {
        for wrong in [
            request(3, "/nowhere", b""),
            request(LEAVE, "here", b""),
            vec![LEAVE; 5],
        ] {
            let (mut out, mut len) = (std::ptr::null_mut(), 0);
            // SAFETY: the request outlives the call, and nothing comes back to free.
            let ok =
                unsafe { solstone_garmin_glow(wrong.as_ptr(), wrong.len(), &mut out, &mut len) };
            assert_eq!((ok, out.is_null()), (0, true));
        }
    }
}
