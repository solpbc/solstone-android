// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

use solstone_core_ogg_opus::{Prepared, prepare};

/// 0 sound, 1 no sound, 2 too long, 3 unusable. After 0: what is known of it (1 nothing missing
/// before, 2 nothing missing after, 4 damaged), its length and what was skipped before it as
/// big-endian 48 kHz samples, and the clip to send.
fn answer(bytes: &[u8]) -> Vec<u8> {
    match prepare(bytes) {
        Prepared::Sound(sound) => {
            let known = u8::from(sound.from_start)
                | u8::from(sound.to_end) << 1
                | u8::from(sound.damaged) << 2;
            let mut out = vec![0, known];
            out.extend(sound.samples.to_be_bytes());
            out.extend(sound.skipped.to_be_bytes());
            out.extend(sound.bytes);
            out
        }
        Prepared::NoSound => vec![1],
        Prepared::TooLong => vec![2],
        Prepared::Unusable => vec![3],
    }
}

/// Gets a watch's Ogg Opus clip ready for the journal. Returns 0 when it couldn't run, which says
/// nothing about the clip. Free the answer with `solstone_notice_free`.
///
/// # Safety
/// As `solstone_notice_dispatch_json`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn solstone_clip_prepare(
    data: *const u8,
    len: usize,
    out_ptr: *mut *mut u8,
    out_len: *mut usize,
) -> i32 {
    // SAFETY: the same contract as this function's own.
    unsafe { crate::notice::answer_bytes(data, len, out_ptr, out_len, answer) }
}

#[cfg(test)]
mod tests {
    use super::*;
    use solstone_core_ogg_opus::RawOggPage;

    #[test]
    fn each_answer_is_told_apart() {
        let page = |header_type, page_seq, granule_pos, segments: &[u8], payload: &[u8]| {
            RawOggPage {
                header_type,
                granule_pos,
                serial: 7,
                page_seq,
                segments: segments.to_vec(),
                payload: payload.to_vec(),
            }
            .to_bytes()
        };
        let mut head = b"OpusHead".to_vec();
        head.extend([1, 1, 0x38, 1, 0x80, 0x3e, 0, 0, 0, 0, 0]);
        let headers = [
            page(2, 0, 0, &[19], &head),
            page(0, 1, 0, &[8], b"OpusTags"),
        ]
        .concat();
        let packet = [0x78, 1, 2, 3];
        let first = page(0, 2, 1920, &[4, 4], &packet.repeat(2));
        let last = page(0, 3, 2880, &[4], &packet);
        let good = [&headers[..], &first, &last].concat();
        let got = answer(&good);
        assert_eq!(got[..2], [0, 3]);
        assert_eq!(got[2..10], (2880u64 - 312).to_be_bytes());
        assert_eq!(got[10..18], [0; 8]);
        assert_eq!(got[18..], good);

        let cut = answer(&good[..good.len() - 1]);
        assert_eq!(
            (cut[1], &cut[18..]),
            (1, &[&headers[..], &first].concat()[..])
        );
        let gap = answer(&[&headers[..], &last].concat());
        assert_eq!(gap[..2], [0, 6]);
        assert_eq!(gap[10..18], 1920u64.to_be_bytes());

        assert_eq!(answer(&headers), [1]);
        assert_eq!(answer(b"not a clip"), [3]);
        assert_eq!(answer(&[]), [3]);
    }
}
