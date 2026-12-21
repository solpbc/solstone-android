// SPDX-License-Identifier: MIT
// Copyright (c) 2026 sol pbc
use smile::{LoadMode, Options, Scene};

fn main() -> Result<(), String> {
    let mut files = std::env::args().skip(1).peekable();
    let mut settings = Options::default();
    if let Some(mode) = files.peek() {
        match mode.as_str() {
            "--loose" => {
                settings.mode = LoadMode::Loose;
                files.next();
            }
            "--strict" => {
                files.next();
            }
            _ => (),
        }
    }
    if files.len() == 0 {
        return Err("usage: check [--strict|--loose] FILE.svg ...".into());
    }
    for file in files {
        let xml = std::fs::read_to_string(&file).map_err(|e| e.to_string())?;
        let scene = Scene::parse_with(&xml, settings).map_err(|e| format!("{file}: {e}"))?;
        for issue in scene.warnings() {
            eprintln!("{file}: {issue}")
        }
        let (nodes, tracks, words) = scene.cost();
        println!("{file}: {nodes} nodes, {tracks} tracks, {words} path words")
    }
    Ok(())
}
