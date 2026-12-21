// SPDX-License-Identifier: MIT
// Copyright (c) 2026 sol pbc
use super::*;
use std::ffi::{CStr, CString, c_char};

struct Queued {
    id: [u8; 64],
    at: i64,
    change: Change,
}
pub struct Smile {
    player: Option<Player>,
    error: CString,
    queue: Vec<Queued>,
    info: [String; 3],
}
impl Smile {
    fn fail(&mut self, s: &str) -> i32 {
        self.error = CString::new(s).unwrap_or_default();
        self.queue.clear();
        -2
    }
}
// The C caller owns a unique live handle and valid spans (see smile.h).
#[unsafe(no_mangle)]
unsafe extern "C" fn smile_open(data: *const u8, size: u32) -> *mut Smile {
    unsafe { smile_open_with(data, size, 0, 0) }
}
#[unsafe(no_mangle)]
unsafe extern "C" fn smile_open_with(
    data: *const u8,
    size: u32,
    mode: i32,
    color: u32,
) -> *mut Smile {
    let parsed = if !matches!(mode, 0 | 1) {
        Err("unknown load mode".into())
    } else if data.is_null() || size > 65536 {
        Err("expected up to 65536 bytes".into())
    } else {
        std::str::from_utf8(unsafe { std::slice::from_raw_parts(data, size as usize) })
            .map_err(|e| e.to_string())
            .and_then(|xml| {
                Scene::parse_with(
                    xml,
                    Options {
                        mode: if mode == 1 {
                            LoadMode::Loose
                        } else {
                            LoadMode::Strict
                        },
                        color,
                    },
                )
            })
    };
    let mut api = Smile {
        player: None,
        error: CString::default(),
        queue: Vec::with_capacity(64),
        info: Default::default(),
    };
    match parsed {
        Ok(s) => {
            api.info = [
                s.title().into(),
                s.description().into(),
                s.warnings().join("\n"),
            ];
            api.player = Some(s.player());
        }
        Err(e) => {
            api.fail(&e);
        }
    }
    Box::into_raw(Box::new(api))
}
#[unsafe(no_mangle)]
unsafe extern "C" fn smile_info(h: &Smile, field: u32, size: &mut u32) -> *const u8 {
    *size = 0;
    if let Some(v) = h.info.get(field as usize).filter(|v| !v.is_empty()) {
        *size = v.len() as u32;
        v.as_ptr()
    } else {
        std::ptr::null()
    }
}
#[unsafe(no_mangle)]
unsafe extern "C" fn smile_close(h: *mut Smile) {
    if !h.is_null() {
        drop(unsafe { Box::from_raw(h) })
    }
}
#[unsafe(no_mangle)]
unsafe extern "C" fn smile_error(h: &Smile) -> *const c_char {
    h.error.as_ptr()
}
#[unsafe(no_mangle)]
unsafe extern "C" fn smile_reset(h: &mut Smile) {
    h.queue.clear();
    if let Some(p) = &mut h.player {
        p.reset()
    }
}
#[unsafe(no_mangle)]
unsafe extern "C" fn smile_span(h: &Smile, index: i32, size: &mut u32) -> *const f32 {
    *size = 0;
    let Some(p) = &h.player else {
        return std::ptr::null();
    };
    let data = if index == -1 {
        p.frame.as_flattened()
    } else if let Some(path) = p.path(index as usize) {
        path
    } else {
        return std::ptr::null();
    };
    *size = data.len() as u32;
    data.as_ptr()
}
#[unsafe(no_mangle)]
unsafe extern "C" fn smile_text(h: &Smile, index: u32, size: &mut u32) -> *const u8 {
    *size = 0;
    if let Some(s) = h.player.as_ref().and_then(|p| p.text(index as usize)) {
        *size = s.len() as u32;
        s.as_ptr()
    } else {
        std::ptr::null()
    }
}
#[unsafe(no_mangle)]
unsafe extern "C" fn smile_set_text(
    h: &mut Smile,
    name: *const c_char,
    data: *const u8,
    size: u32,
) -> i32 {
    let mut apply = || -> Result<usize, &'static str> {
        if name.is_null() || size > 512 || (size > 0 && data.is_null()) {
            return Err("invalid label");
        }
        let name = unsafe { CStr::from_ptr(name) }
            .to_str()
            .map_err(|_| "invalid id")?;
        let bytes = if size == 0 {
            &[][..]
        } else {
            unsafe { std::slice::from_raw_parts(data, size as usize) }
        };
        let text = std::str::from_utf8(bytes).map_err(|_| "expected UTF-8 text")?;
        h.player
            .as_mut()
            .ok_or("missing player")?
            .set_text(name, text)
    };
    match apply() {
        Ok(i) => i as i32,
        Err(msg) => {
            h.error = CString::new(msg).unwrap();
            -2
        }
    }
}
#[unsafe(no_mangle)]
unsafe extern "C" fn smile_pixels(h: &Smile, index: u32, size: &mut u32) -> *const u8 {
    *size = 0;
    if let Some(data) = h
        .player
        .as_ref()
        .and_then(|p| p.scene.pixels(index as usize))
    {
        *size = data.len() as u32;
        data.as_ptr()
    } else {
        std::ptr::null()
    }
}
#[unsafe(no_mangle)]
unsafe extern "C" fn smile_queue(
    h: &mut Smile,
    at: i64,
    name: *const c_char,
    kind: i32,
    v: f32,
) -> i32 {
    if name.is_null() || h.queue.len() >= 64 {
        return h.fail("missing id or queue full");
    }
    let bytes = unsafe { CStr::from_ptr(name) }.to_bytes();
    if bytes.len() > 63 || !bytes.is_ascii() {
        return h.fail("expected ASCII id up to 63 bytes");
    }
    let mut id = [0; 64];
    id[..bytes.len()].copy_from_slice(bytes);
    let change = match kind {
        0 => Change::Begin,
        1 => Change::Rotate(v),
        2 => Change::FillOpacity(v),
        3 => Change::StrokeOpacity(v),
        4 => Change::Scale(v),
        5 => Change::TranslateX(v),
        6 => Change::TranslateY(v),
        7 => Change::Opacity(v),
        8 | 9 if v.fract() == 0. && (0.0..=16777215.).contains(&v) => {
            if kind == 8 {
                Change::Fill(v as u32)
            } else {
                Change::Stroke(v as u32)
            }
        }
        10 => Change::X(v),
        11 => Change::Y(v),
        12 => Change::Radius(v),
        13 => Change::Width(v),
        14 => Change::Height(v),
        15 => Change::StrokeWidth(v),
        16 => Change::End,
        17 => Change::ScaleLocal(v),
        _ => return h.fail("unknown event"),
    };
    h.queue.push(Queued { id, at, change });
    0
}
#[unsafe(no_mangle)]
unsafe extern "C" fn smile_draw(h: &mut Smile, ms: i64, w: f32, height: f32) -> i64 {
    let Some(p) = &mut h.player else { return -2 };
    let mut events = [Input {
        id: "",
        at: 0,
        change: Change::Begin,
    }; 64];
    for (src, dst) in h.queue.iter().zip(&mut events) {
        *dst = Input {
            id: std::str::from_utf8(&src.id).unwrap().trim_end_matches('\0'),
            at: src.at,
            change: src.change,
        }
    }
    let result = p.advance(ms, w, height, &events[..h.queue.len()]);
    h.queue.clear();
    match result {
        Ok(Wake::Continuous) => -1,
        Ok(Wake::At(t)) => t,
        Ok(Wake::Idle) => 0,
        Err(e) => h.fail(e) as i64,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn failed_sample_preserves_borrowed_frame_and_accepts_retry() {
        let xml = include_bytes!("../art/gauge.svg");
        unsafe {
            let handle = smile_open(xml.as_ptr(), xml.len() as u32);
            let h = &mut *handle;
            assert_eq!(smile_draw(h, 0, 200., 200.), 0);
            let mut count = 0;
            let ptr = smile_span(h, -1, &mut count);
            assert_eq!(count as usize, h.player.as_ref().unwrap().rows().len() * 24);
            let old = std::slice::from_raw_parts(ptr, count as usize).to_vec();
            assert_eq!(smile_queue(h, 1, c"ping".as_ptr(), 0, 0.), 0);
            assert_eq!(smile_queue(h, 2, c"hand".as_ptr(), 1, f32::NAN), 0);
            assert_eq!(smile_draw(h, 50, 200., 200.), -2);
            assert_eq!(
                std::slice::from_raw_parts(smile_span(h, -1, &mut count), old.len()),
                old
            );
            assert_eq!(smile_queue(h, 1, c"ping".as_ptr(), 0, 0.), 0);
            assert_eq!(smile_draw(h, 50, 200., 200.), -1);
            assert_ne!(
                std::slice::from_raw_parts(smile_span(h, -1, &mut count), old.len()),
                old
            );
            assert!(smile_span(h, 999, &mut count).is_null());
            assert_eq!(count, 0);
            smile_close(handle);
        }
    }

    #[test]
    fn metadata_and_path_survive_failure() {
        let xml = include_str!("../art/morph.svg").replace(
            "<path",
            "<title>Path</title><desc>Two poses</desc><other/><path",
        );
        unsafe {
            let handle = smile_open_with(xml.as_ptr(), xml.len() as u32, 1, 0);
            let h = &mut *handle;
            assert_eq!(smile_draw(h, 1000, 200., 200.), -1);
            let mut count = 0;
            let ptr = smile_span(h, 0, &mut count);
            assert_eq!(count, 9);
            assert_eq!(*ptr.add(5), -120.);
            assert_eq!(smile_draw(h, 0, 200., 200.), -2);
            assert_eq!(*ptr.add(5), -120.);
            for (i, fragment) in ["Path", "Two poses", "other"].into_iter().enumerate() {
                let text = smile_info(h, i as u32, &mut count);
                assert!(!text.is_null());
                assert!(
                    std::str::from_utf8(std::slice::from_raw_parts(text, count as usize))
                        .unwrap()
                        .contains(fragment)
                )
            }
            smile_reset(h);
            assert_eq!(smile_draw(h, 0, 200., 200.), -1);
            assert_eq!(*smile_span(h, 0, &mut count).add(5), 80.);
            smile_close(handle);
        }
    }
}
