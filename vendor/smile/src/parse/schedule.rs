// SPDX-License-Identifier: MIT
// Copyright (c) 2026 sol pbc
//! Resolve single-predecessor timing chains at load. Only a clock seed can
//! close a cycle. Sampling a periodic chain never walks the graph.
use super::*;
type Link = (String, bool, i64);
fn offset(n: Xml, s: &str) -> Res<i64> {
    let s = s.trim();
    match s.strip_prefix('-') {
        Some(s) => Ok(-clock(n, s.trim())?),
        None => clock(n, s.strip_prefix('+').unwrap_or(s).trim()),
    }
}
pub(super) fn parse(n: Xml) -> Res<(Option<i64>, Option<Link>)> {
    let s = n.attribute("begin").unwrap_or("0s").trim();
    if s == "indefinite" && n.has_attribute("id") {
        return Ok((None, None));
    }
    let (base, expr) = if let Some((a, b)) = s.split_once(';') {
        (Some(offset(n, a)?), b.trim())
    } else if let Ok(ms) = offset(n, s) {
        return Ok((Some(ms), None));
    } else {
        (None, s)
    };
    let bad = || err(n, "expected a clock or one linked begin/end");
    let (id, event) = expr.split_once('.').ok_or_else(bad)?;
    let (end, tail) = if let Some(t) = event.strip_prefix("begin") {
        (false, t)
    } else {
        (true, event.strip_prefix("end").ok_or_else(bad)?)
    };
    let tail = tail.trim();
    let delay = if tail.is_empty() {
        0
    } else if tail.starts_with(['+', '-']) {
        offset(n, tail)?
    } else {
        return Err(bad());
    };
    if id.is_empty() {
        return Err(bad());
    }
    Ok((base, Some((id.to_owned(), end, delay))))
}
pub(super) fn resolve(scene: &mut Scene) -> Res<()> {
    loop {
        match plan(&mut scene.tracks) {
            Ok(()) => return Ok(()),
            Err((i, reason)) => {
                let t = &scene.tracks[i];
                let message = format!("{}omitted linked animation ({reason})", t.location);
                if !scene.import.loose {
                    return Err(message);
                }
                scene.import.record(message)?;
                scene.tracks.remove(i);
            }
        }
    }
}
fn plan(tracks: &mut [Track]) -> Result<(), (usize, String)> {
    let mut starts: Vec<_> = tracks.iter().map(|t| t.begin).collect();
    let mut periods = vec![None; tracks.len()];
    let mut manual = vec![None; tracks.len()];
    let mut edges = vec![None; tracks.len()];
    let mut seed = vec![false; tracks.len()];
    for (i, t) in tracks.iter().enumerate() {
        let Some((id, end, delay)) = &t.link else {
            continue;
        };
        let j = tracks
            .iter()
            .position(|x| x.id == *id)
            .ok_or_else(|| (i, format!("missing clock {id}")))?;
        let parent = &tracks[j];
        if parent.begin.is_none()
            && parent.link.is_none()
            && !end
            && *delay >= 0
            && t.begin.is_none()
        {
            manual[i] = Some((j, *delay));
            continue;
        }
        if (parent.begin.is_none() && parent.link.is_none())
            || (*end && parent.active_span >= FOREVER)
        {
            return Err((i, format!("unresolved clock {id}")));
        }
        let step = if *end { parent.active_span } else { 0 } + delay;
        if step < 0 {
            return Err((i, format!("negative dependency on {id}")));
        }
        seed[i] = t.begin.is_some();
        edges[i] = Some((j, step));
    }
    for _ in 0..tracks.len() {
        let mut changed = false;
        for (i, edge) in edges.iter().enumerate() {
            if let Some((j, delta)) = *edge
                && starts[i].is_none()
                && let Some(start) = starts[j]
            {
                starts[i] = Some(start + delta);
                changed = true;
            }
        }
        if !changed {
            break;
        }
    }
    for (i, edge) in edges.iter().enumerate() {
        if let Some((j, delta)) = *edge {
            let start = starts[i].ok_or_else(|| (i, "unseeded timing cycle".to_owned()))?;
            if start > MAX_TIME {
                return Err((i, "clock exceeds document time".into()));
            }
            if seed[i] {
                let period =
                    starts[j].ok_or_else(|| (i, "unresolved clock".to_owned()))? + delta - start;
                if !(1..=86400000).contains(&period) {
                    return Err((i, "invalid clock period".into()));
                }
                periods[i] = Some(period);
            }
        }
    }
    for _ in 0..tracks.len() {
        let mut changed = false;
        for (i, edge) in edges.iter().enumerate() {
            if let Some((j, _)) = *edge
                && periods[i].is_none()
                && let Some(p) = periods[j]
            {
                periods[i] = Some(p);
                changed = true;
            }
        }
        if !changed {
            break;
        }
    }
    for (i, edge) in edges.iter().enumerate() {
        if let Some((j, _)) = *edge
            && (periods[i] != periods[j] || periods[i].is_some_and(|p| p < tracks[i].active_span))
        {
            return Err((i, "ambiguous or overlapping clock cycle".into()));
        }
    }
    for (i, t) in tracks.iter_mut().enumerate() {
        t.begin = starts[i];
        t.period = periods[i];
        t.manual = manual[i];
    }
    Ok(())
}
