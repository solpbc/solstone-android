// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

use std::ptr;

/// Dispatches one tagged UTF-8 JSON notification request and returns a newly
/// allocated UTF-8 JSON response buffer via `out_ptr` and `out_len`.
///
/// Returns `1` on success and `0` on null output pointers, invalid input
/// pointer with nonzero length, or panic. Free any non-null `*out_ptr` via
/// [`solstone_notice_free`].
///
/// # Safety
/// `out_ptr` and `out_len` must be valid writable pointers. When `len > 0`,
/// `data` must point to `len` readable bytes for the duration of this call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn solstone_notice_dispatch_json(
    data: *const u8,
    len: usize,
    out_ptr: *mut *mut u8,
    out_len: *mut usize,
) -> i32 {
    // SAFETY: the same contract as this function's own.
    unsafe {
        answer_bytes(
            data,
            len,
            out_ptr,
            out_len,
            solstone_notice_presentation::ffi_json::dispatch_json,
        )
    }
}

/// Lends the caller's bytes to `answer` and hands its answer back in a new
/// buffer. Free it with [`solstone_notice_free`].
///
/// # Safety
/// As [`solstone_notice_dispatch_json`].
pub(crate) unsafe fn answer_bytes(
    data: *const u8,
    len: usize,
    out_ptr: *mut *mut u8,
    out_len: *mut usize,
    answer: fn(&[u8]) -> Vec<u8>,
) -> i32 {
    if out_ptr.is_null() || out_len.is_null() {
        return 0;
    }
    // SAFETY: `out_ptr` and `out_len` were checked non-null above.
    unsafe {
        *out_ptr = ptr::null_mut();
        *out_len = 0;
    }
    if len > 0 && data.is_null() {
        return 0;
    }
    // SAFETY: caller guarantees `data` is readable for `len` bytes when `len > 0`.
    let input = if len == 0 {
        &[][..]
    } else {
        unsafe { std::slice::from_raw_parts(data, len) }
    };
    let Ok(bytes) = std::panic::catch_unwind(|| answer(input)) else {
        return 0;
    };
    let boxed: Box<[u8]> = bytes.into_boxed_slice();
    let n = boxed.len();
    let ptr = if n == 0 {
        ptr::null_mut()
    } else {
        Box::into_raw(boxed).cast::<u8>()
    };
    // SAFETY: `out_ptr` and `out_len` were checked non-null above.
    unsafe {
        *out_ptr = ptr;
        *out_len = n;
    }
    1
}

/// Frees a buffer previously allocated by [`answer_bytes`].
///
/// # Safety
/// `ptr` and `len` must either be null/zero or have come from a single
/// [`answer_bytes`] call and not yet been freed.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn solstone_notice_free(ptr: *mut u8, len: usize) {
    if ptr.is_null() || len == 0 {
        return;
    }
    // SAFETY: `ptr` and `len` came from `Box<[u8]>` in `answer_bytes`.
    unsafe {
        let slice = ptr::slice_from_raw_parts_mut(ptr, len);
        drop(Box::from_raw(slice));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dispatch_handles_valid_empty_and_null_boundaries() {
        let mut out_ptr: *mut u8 = ptr::null_mut();
        let mut out_len: usize = 0;
        unsafe {
            assert_eq!(
                solstone_notice_dispatch_json(ptr::null(), 1, &mut out_ptr, &mut out_len),
                0
            );
            assert!(out_ptr.is_null());
            assert_eq!(out_len, 0);
            assert_eq!(
                solstone_notice_dispatch_json(ptr::null(), 0, ptr::null_mut(), &mut out_len),
                0
            );

            assert_eq!(
                solstone_notice_dispatch_json(ptr::null(), 0, &mut out_ptr, &mut out_len),
                1
            );
            assert!(!out_ptr.is_null() && out_len > 0);
            let empty_resp =
                std::str::from_utf8(std::slice::from_raw_parts(out_ptr, out_len)).unwrap();
            assert!(empty_resp.contains("\"ok\":false"));
            solstone_notice_free(out_ptr, out_len);

            let req = br#"{"op":"parse_open_path","path":"/app/notifications/"}"#;
            assert_eq!(
                solstone_notice_dispatch_json(req.as_ptr(), req.len(), &mut out_ptr, &mut out_len),
                1
            );
            let resp = std::str::from_utf8(std::slice::from_raw_parts(out_ptr, out_len)).unwrap();
            assert!(resp.contains("\"ok\":true") && resp.contains("history_list"));
            solstone_notice_free(out_ptr, out_len);
            solstone_notice_free(ptr::null_mut(), 0);
        }
    }
}
