// SPDX-License-Identifier: MIT
// Copyright (c) 2026 sol pbc
use super::*;
mod clip;
mod content;
mod gradient;
mod import;
mod layer;
mod schedule;
use roxmltree::Node as Xml;
type Res<T> = Result<T, String>;
fn err(n: Xml, msg: impl std::fmt::Display) -> String {
    format!(
        "{} <{}>: {}",
        n.document().text_pos_at(n.range().start),
        n.tag_name().name(),
        msg
    )
}
fn attr<'a>(n: Xml<'a, '_>, k: &str) -> Res<&'a str> {
    n.attribute(k).ok_or_else(|| err(n, format!("missing {k}")))
}
fn attrs(n: Xml, allowed: &str) -> Res<()> {
    for a in n.attributes() {
        if a.namespace().is_some()
            || !(a.name() == "id" || allowed.split_whitespace().any(|k| k == a.name()))
        {
            return Err(err(
                n,
                format!("unsupported attribute {} (remove it)", a.name()),
            ));
        }
    }
    Ok(())
}
fn number(n: Xml, s: &str, min: f32, max: f32) -> Res<f32> {
    s.trim()
        .parse::<f32>()
        .ok()
        .filter(|x| (min..=max).contains(x))
        .ok_or_else(|| err(n, format!("expected {min}..{max}, got {s}")))
}
fn numbers(n: Xml, s: &str) -> Res<Vec<f32>> {
    if s.split(',').any(|v| v.trim().is_empty()) {
        return Err(err(n, "empty number"));
    }
    s.split(',')
        .flat_map(str::split_whitespace)
        .map(|v| number(n, v, -8192., 8192.))
        .collect()
}
fn paint(n: Xml, s: &str) -> Res<f32> {
    if s == "none" {
        return Ok(-1.);
    }
    if let Some(rgb) = s.strip_prefix('#')
        && rgb.len() == 6
        && rgb.bytes().all(|b| b.is_ascii_hexdigit())
    {
        return Ok(u32::from_str_radix(rgb, 16).unwrap() as f32);
    }
    if let Ok(c) = s.parse::<svgtypes::Color>()
        && c.alpha == 255
    {
        return Ok(f32::from(c.red) * 65536. + f32::from(c.green) * 256. + f32::from(c.blue));
    }
    Err(err(n, "use solid RGB or none"))
}
fn clock(n: Xml, s: &str) -> Res<i64> {
    let fail = || err(n, "use seconds or ms with whole millisecond precision");
    let (v, m) = if let Some(v) = s.strip_suffix("ms") {
        (v, 1)
    } else {
        (s.strip_suffix('s').unwrap_or(s), 1000)
    };
    let (whole, frac) = v.split_once('.').unwrap_or((v, ""));
    if (whole.is_empty() && frac.is_empty())
        || v.ends_with('.')
        || !whole
            .bytes()
            .chain(frac.bytes())
            .all(|b| b.is_ascii_digit())
        || frac.trim_end_matches('0').len() > if m == 1 { 0 } else { 3 }
    {
        return Err(fail());
    }
    let sec = if whole.is_empty() {
        0
    } else {
        whole.parse::<u32>().map_err(|_| fail())?
    };
    let mut ms = i64::from(sec) * m;
    for (d, f) in frac.bytes().zip([100, 10, 1]) {
        ms += i64::from(d - b'0') * f
    }
    if ms > 86400000 {
        return Err(fail());
    }
    Ok(ms)
}
fn interval(n: Xml, dur: i64, begin: Option<i64>) -> Res<(i64, i64)> {
    let mut span = match n.attribute("repeatCount") {
        None if n.has_attribute("repeatDur") => FOREVER,
        None => dur,
        Some("indefinite") => FOREVER,
        Some(s) => {
            let count = s
                .parse::<f64>()
                .map_err(|_| err(n, "invalid repeatCount"))?;
            let ms = count * dur as f64;
            if !(0.0..=1000000.).contains(&count)
                || ms.round() < 1.
                || (ms - ms.round()).abs() > 0.00001
            {
                return Err(err(
                    n,
                    "positive repeatCount up to 1000000 ending on a whole ms",
                ));
            }
            ms.round() as i64
        }
    };
    let limit = |k| match n.attribute(k) {
        None | Some("indefinite") => Ok(FOREVER),
        Some(s) => clock(n, s),
    };
    let max = limit("max")?;
    let min = clock(n, n.attribute("min").unwrap_or("0s"))?;
    if min > max {
        return Err(err(n, "min exceeds max"));
    }
    span = span.min(limit("repeatDur")?);
    if let Some(end) = n.attribute("end") {
        span =
            span.min(clock(n, end)? - begin.ok_or_else(|| err(n, "end requires a clock begin"))?);
    }
    span = span.min(max);
    if span <= 0 {
        return Err(err(n, "empty active duration"));
    }
    Ok((span, span.max(min)))
}

fn distances(n: Xml, v: &[Value], motion: bool) -> Res<Vec<f64>> {
    let mut times = vec![0.];
    let mut length = 0.;
    for pair in v.windows(2) {
        let d = (0..if motion { 2 } else { 3 })
            .map(|i| (f64::from(pair[0][i]) - f64::from(pair[1][i])).powi(2))
            .sum::<f64>()
            .sqrt();
        if d <= 1e-7 {
            return Err(err(n, "paced values need distinct neighbours"));
        }
        length += d;
        times.push(length);
    }
    for t in &mut times {
        *t /= length
    }
    Ok(times)
}

fn motion_path(n: Xml) -> Res<Vec<Value>> {
    use kurbo::PathEl;
    let d = if let Some(m) = n.children().find(Xml::is_element) {
        if !m.has_tag_name("mpath")
            || n.children().filter(Xml::is_element).count() != 1
            || m.children().any(|v| v.is_element())
            || n.has_attribute("path")
        {
            return Err(err(m, "expected one local mpath or a path attribute"));
        }
        attrs(m, "href")?;
        let id = attr(m, "href")?
            .strip_prefix('#')
            .ok_or_else(|| err(m, "local motion path required"))?;
        let target = n
            .document()
            .descendants()
            .find(|v| v.has_tag_name("path") && v.attribute("id") == Some(id))
            .ok_or_else(|| err(m, "missing motion path"))?;
        if target.has_attribute("transform")
            || target.children().any(|v| v.is_element())
            || target.ancestors().any(|v| v == n)
            || n.ancestors().any(|v| v == target)
        {
            return Err(err(m, "use a separate static untransformed motion path"));
        }
        attr(target, "d")?
    } else {
        attr(n, "path")?
    };
    path(n, d)?;
    let p = kurbo::BezPath::from_svg(d).map_err(|e| err(n, e))?;
    let mut points = Vec::<Value>::new();
    let mut invalid = false;
    kurbo::flatten(p, 0.05, |el| {
        if points.len() > 1024 {
            invalid = true;
            return;
        }
        let q = match el {
            PathEl::MoveTo(q) if points.is_empty() => q,
            PathEl::LineTo(q) => q,
            PathEl::ClosePath if !points.is_empty() => {
                kurbo::Point::new(points[0][0].into(), points[0][1].into())
            }
            _ => {
                invalid = true;
                return;
            }
        };
        let v = [q.x as f32, q.y as f32, 0.];
        if points.last() != Some(&v) {
            points.push(v)
        }
    });
    if invalid
        || !(2..=1024).contains(&points.len())
        || points
            .iter()
            .flatten()
            .any(|v| !v.is_finite() || v.abs() > 8192.)
    {
        return Err(err(n, "use one motion subpath of 2..1024 samples"));
    }
    let rotation = n.attribute("rotate").unwrap_or("0");
    for i in 0..points.len() - 1 {
        let [x, y, _] = points[i];
        let [u, v, _] = points[i + 1];
        points[i][2] = match rotation {
            "auto" | "auto-reverse" => {
                (v - y).atan2(u - x).to_degrees() + if rotation == "auto" { 0. } else { 180. }
            }
            s => number(n, s, -8192., 8192.)?,
        };
    }
    let end = points.len() - 1;
    points[end][2] = points[end - 1][2];
    Ok(points)
}

fn track(
    n: Xml,
    i: usize,
    kind: u8,
    row: &Row,
    base_path: &[f32],
    state: &mut Import,
) -> Res<Option<Track>> {
    let mut skip = |reason: &str| {
        state.warn(n, format!("omitted animation ({reason})"))?;
        Ok(None)
    };
    let tag = n.tag_name().name();
    let set = tag == "set";
    let transform = tag == "animateTransform";
    let motion = tag == "animateMotion";
    let mut keys = "begin dur repeatCount repeatDur min max end fill restart".to_string();
    if motion {
        keys.push_str(" path rotate calcMode")
    } else {
        keys.push_str(" attributeName to")
    }
    if !set && !motion {
        keys.push_str(" from values calcMode keyTimes keySplines")
    }
    if transform {
        keys.push_str(" type")
    }
    attrs(n, &keys)?;
    if !motion && n.children().any(|c| c.is_element()) {
        return Err(err(n, "animation must be empty"));
    }
    let name = if motion {
        "transform"
    } else {
        attr(n, "attributeName")?
    };
    let (slot, min, max) = match (name, kind) {
        ("opacity", 0) => (7, 0., 1.),
        ("transform", _) if transform || motion => (0, -8192., 8192.),
        ("cx", 1 | 3) | ("x", 4) => (7, -8192., 8192.),
        ("cy", 1 | 3) | ("y", 4) => (8, -8192., 8192.),
        ("r", 1) | ("rx", 3) | ("width", 4) => (9, 0., 8192.),
        ("ry", 3) | ("height", 4) => (10, 0., 8192.),
        ("fill", 1..=4) | ("stop-color", 12) => (11, 0., 255.),
        ("stroke", 1..=4) => (13, 0., 255.),
        ("fill-opacity", 1..=4) | ("stop-opacity", 12) => (12, 0., 1.),
        ("stroke-opacity", 1..=4) => (14, 0., 1.),
        ("stroke-width", 1..=4) => (15, 0., 256.),
        ("d", 2) if n.parent().is_some_and(|p| p.has_tag_name("path")) => (23, 0., 0.),
        ("stroke-dasharray", 1..=4) => (19, 0., 8192.),
        ("stroke-dashoffset", 1..=4) => (21, -8192., 8192.),
        _ => return skip("unsupported animation target"),
    };
    if transform && slot != 0 {
        return Err(err(n, "animateTransform requires group transform"));
    }
    let mut target = if slot == 23 {
        Target::Path(vec![])
    } else if slot == 19 {
        Target::Dash
    } else if motion {
        Target::Motion
    } else if transform {
        match attr(n, "type")? {
            "skewX" => Target::SkewX,
            "skewY" => Target::SkewY,
            "rotate" => Target::Rotate,
            "scale" => Target::Scale,
            "translate" => Target::Translate,
            _ => return skip("expected rotate, translate or scale"),
        }
    } else if slot == 11 || slot == 13 {
        Target::Color
    } else {
        Target::Number
    };
    let dur = if set && matches!(n.attribute("dur"), None | Some("indefinite")) {
        if n.has_attribute("repeatCount") {
            return Err(err(n, "indefinite set cannot repeat"));
        }
        FOREVER
    } else {
        clock(n, attr(n, "dur")?)?
    };
    if dur == 0 {
        return Err(err(n, "duration must be positive"));
    }
    let (begin, link) = match schedule::parse(n) {
        Ok(pair) => pair,
        Err(e) => return skip(&e),
    };
    if link.is_some()
        && (n.has_attribute("end") || n.attribute("restart").is_some_and(|s| s != "always"))
    {
        return Err(err(
            n,
            "linked clocks require default restart and no end attribute",
        ));
    }
    let (span, active_span) = interval(n, dur, begin)?;
    let freeze = match n.attribute("fill").unwrap_or("remove") {
        "remove" => false,
        "freeze" => true,
        _ => return skip("use remove or freeze"),
    };
    let restart = match n.attribute("restart").unwrap_or("always") {
        "never" => Restart::Never,
        "whenNotActive" => Restart::Inactive,
        "always" => Restart::Always,
        _ => return skip("invalid restart"),
    };
    let paced = n.attribute("calcMode") == Some("paced") || motion;
    if paced
        && (n.has_attribute("keyTimes")
            || n.has_attribute("keySplines")
            || matches!(
                target,
                Target::Path(_) | Target::Rotate | Target::SkewX | Target::SkewY
            ))
    {
        return skip("paced needs distance values without explicit times");
    }
    if motion
        && (n.attribute("calcMode").unwrap_or("paced") != "paced"
            || n.parent().unwrap().has_attribute("transform"))
    {
        return skip("put paced motion on an untransformed target");
    }
    let mode = if set {
        Mode::Discrete
    } else {
        match n.attribute("calcMode").unwrap_or("linear") {
            "linear" | "paced" => Mode::Linear,
            "discrete" => Mode::Discrete,
            "spline" => Mode::Spline,
            _ => return skip("expected linear, discrete or spline"),
        }
    };
    let mut values = if motion { motion_path(n)? } else { vec![] };
    if !motion {
        let parts = match (
            n.attribute("values"),
            n.attribute("from"),
            n.attribute("to"),
        ) {
            (Some(s), _, _) => s
                .trim()
                .strip_suffix(';')
                .unwrap_or(s)
                .split(';')
                .collect::<Vec<_>>(),
            (None, Some(a), Some(b)) => vec![a, b],
            (None, None, Some(b)) if set => vec![b],
            (None, None, Some(b)) if !transform => {
                let v = row[slot];
                let start = match &mut target {
                    Target::Number => [v, 0., 0.],
                    Target::Color if v >= 0. => {
                        let c = v as i32;
                        [(c >> 16) as f32, ((c >> 8) & 255) as f32, (c & 255) as f32]
                    }
                    Target::Path(frames) => {
                        frames.push(base_path.to_vec());
                        [0.; 3]
                    }
                    Target::Dash if row[19] + row[20] > 0. => [row[19], row[20], 0.],
                    _ => return skip("missing numeric base for to"),
                };
                values.push(start);
                vec![b]
            }
            _ => return skip("use values, from and to, or set with to"),
        };
        if (!set && parts.len() + values.len() < 2) || parts.len() > 64 {
            return Err(err(n, "use 2..64 values"));
        }

        for s in parts {
            let value = match target {
                Target::Path(ref mut frames) => {
                    let next = path(n, s.trim())?;
                    if (frames.len() + 1) * next.len() > 16384 {
                        return Err(err(n, "budget: over 16384 morph words"));
                    }
                    if !compatible(base_path, &next) {
                        return skip("expected matching path commands");
                    }
                    frames.push(next);
                    [(frames.len() - 1) as f32, 0., 0.]
                }
                Target::Dash => {
                    let [a, b] = dash(n, s)?;
                    [a, b, 0.]
                }
                Target::Number => [number(n, s, min, max)?, 0., 0.],
                Target::Color => {
                    let c = paint(n, s.trim())? as i32;
                    if c < 0 {
                        return Err(err(n, "animate solid colours only"));
                    }
                    [(c >> 16) as f32, ((c >> 8) & 255) as f32, (c & 255) as f32]
                }
                _ => match (&target, numbers(n, s)?.as_slice()) {
                    (Target::SkewX | Target::SkewY, [a]) if a.abs() <= 80. => [*a, 0., 0.],
                    (Target::Rotate, [a, x, y]) => [*a, *x, *y],
                    (Target::Rotate, [a]) | (Target::Translate, [a]) => [*a, 0., 0.],
                    (Target::Translate, [x, y]) => [*x, *y, 0.],
                    (Target::Scale, [x]) if x.abs() <= 8. => [*x, *x, 0.],
                    (Target::Scale, [x, y]) if x.abs() <= 8. && y.abs() <= 8. => [*x, *y, 0.],
                    _ => return Err(err(n, "bad transform parameters")),
                },
            };
            values.push(value);
        }
    }
    let len = values.len();
    let times = if paced {
        distances(n, &values, motion)?
    } else if let Some(keys) = n.attribute("keyTimes") {
        let times = keys
            .split(';')
            .map(|s| {
                s.trim()
                    .parse::<f64>()
                    .ok()
                    .filter(|x| (0.0..=1.).contains(x))
                    .ok_or_else(|| err(n, "invalid keyTimes"))
            })
            .collect::<Res<Vec<_>>>()?;
        if times.len() != len
            || times[0] != 0.
            || (mode != Mode::Discrete && times[len - 1] != 1.)
            || times.windows(2).any(|w| w[0] >= w[1])
        {
            return skip("keyTimes must increase from zero and match values");
        }
        times
    } else {
        let count = if mode == Mode::Discrete { len } else { len - 1 };
        (0..len).map(|i| i as f64 / count as f64).collect()
    };
    let mut splines = Vec::new();
    if mode == Mode::Spline {
        for part in attr(n, "keySplines")?.split(';') {
            let pts = numbers(n, part)?;
            if pts.iter().any(|v| !(0.0..=1.).contains(v)) {
                return Err(err(n, "spline points outside 0..1"));
            }
            splines.push(
                pts.try_into()
                    .map_err(|_| err(n, "expected four spline controls"))?,
            )
        }
        if splines.len() != len - 1 {
            return Err(err(n, "one spline per interval"));
        }
    } else if n.has_attribute("keySplines") {
        return Err(err(n, "keySplines needs spline mode"));
    }
    Ok(Some(Track {
        mode,
        restart,
        target,
        times,
        splines,
        id: n.attribute("id").unwrap_or("").into(),
        node: i,
        slot,
        begin,
        link,
        location: err(n, ""),
        period: None,
        manual: None,
        dur,
        span,
        active_span,
        freeze,
        values,
    }))
}
// Validate before the simplifying iterator allocates cubics or skips closes.
fn check_path(n: Xml, d: &str) -> Res<()> {
    use svgtypes::PathSegment::*;
    let mut pos = (0., 0.);
    let mut start = pos;
    let mut closed = false;
    for (i, segment) in svgtypes::PathParser::from(d).enumerate() {
        if i >= 1024 {
            return Err(err(n, "budget: over 1024 path commands"));
        }
        let seg = segment.map_err(|e| err(n, e))?;
        let end = |abs: bool, x: f64, y: f64| if abs { (x, y) } else { (pos.0 + x, pos.1 + y) };
        pos = match seg {
            MoveTo { abs, x, y } => {
                start = end(abs, x, y);
                start
            }
            ClosePath { .. } => {
                if closed {
                    return Err(err(n, "remove repeated closes"));
                }
                start
            }
            HorizontalLineTo { abs, x } => (end(abs, x, 0.).0, pos.1),
            VerticalLineTo { abs, y } => (pos.0, end(abs, 0., y).1),
            EllipticalArc {
                abs,
                rx,
                ry,
                x_axis_rotation: angle,
                x,
                y,
                ..
            } => {
                let to = end(abs, x, y);
                if !(0.01..=8192.).contains(&rx)
                    || !(0.01..=8192.).contains(&ry)
                    || angle.abs() > 8192.
                {
                    return Err(err(
                        n,
                        "arc radii must be 0.01..8192 and rotation within 8192 degrees",
                    ));
                }
                let (sin, cos) = angle.to_radians().sin_cos();
                let (dx, dy) = ((pos.0 - to.0) / 2., (pos.1 - to.1) / 2.);
                let correction = ((cos * dx + sin * dy) / rx).hypot((cos * dy - sin * dx) / ry);
                if !correction.is_finite() || correction * rx.max(ry) > 8192. {
                    return Err(err(n, "budget: corrected arc radius exceeds 8192"));
                }
                to
            }
            LineTo { abs, x, y }
            | CurveTo { abs, x, y, .. }
            | SmoothCurveTo { abs, x, y, .. }
            | Quadratic { abs, x, y, .. }
            | SmoothQuadratic { abs, x, y } => end(abs, x, y),
        };
        closed = matches!(seg, ClosePath { .. });
        if !(pos.0.abs() <= 8192. && pos.1.abs() <= 8192.) {
            return Err(err(n, "path endpoint outside range"));
        }
    }
    Ok(())
}
fn path(n: Xml, d: &str) -> Res<Vec<f32>> {
    check_path(n, d)?;
    use svgtypes::SimplePathSegment::*;
    let mut p = Vec::new();
    for s in svgtypes::SimplifyingPathParser::from(d) {
        match s.map_err(|e| err(n, e))? {
            MoveTo { x, y } => p.extend([0., x as f32, y as f32]),
            LineTo { x, y } => p.extend([1., x as f32, y as f32]),
            CurveTo {
                x1,
                y1,
                x2,
                y2,
                x,
                y,
            } => p.extend([
                2., x1 as f32, y1 as f32, x2 as f32, y2 as f32, x as f32, y as f32,
            ]),
            Quadratic { x1, y1, x, y } => p.extend([3., x1 as f32, y1 as f32, x as f32, y as f32]),
            ClosePath => p.push(4.),
        }
        if p.len() > 4096 {
            return Err(err(n, "budget: simplify path"));
        }
    }
    if p.is_empty() || !p.iter().all(|x| x.abs() <= 8192.) {
        return Err(err(n, "empty or out-of-range path"));
    }
    Ok(p)
}
fn compatible(a: &[f32], b: &[f32]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut i = 0;
    while i < a.len() {
        if a[i] != b[i] {
            return false;
        }
        i += [3, 3, 7, 5, 1][a[i] as usize];
    }
    true
}
fn dash(n: Xml, s: &str) -> Res<[f32; 2]> {
    let x = numbers(n, s)?;
    match x.as_slice() {
        [a] if *a >= 1. => Ok([*a, *a]),
        [a, b] if *a >= 0. && *b >= 0. && a + b >= 1. => Ok([*a, *b]),
        _ => Err(err(n, "expected nonnegative dash pair with sum at least 1")),
    }
}
fn view_box(root: Xml) -> Res<([f32; 4], svgtypes::AspectRatio)> {
    let view: [f32; 4] = numbers(root, attr(root, "viewBox")?)?
        .try_into()
        .map_err(|_| err(root, "expected four viewBox numbers"))?;
    if view[2] < 1. || view[3] < 1. {
        return Err(err(root, "viewBox dimensions must be >=1"));
    }

    let value = root
        .attribute("preserveAspectRatio")
        .unwrap_or("xMidYMid meet");
    if value.split_whitespace().count() > 2 || value.starts_with("defer") {
        return Err(err(root, "unsupported aspect ratio"));
    }
    let ratio = value
        .parse()
        .map_err(|_| err(root, "invalid preserveAspectRatio"))?;
    Ok((view, ratio))
}
fn in_defs(n: Xml) -> bool {
    n.ancestors().any(|a| a.has_tag_name("defs"))
}
fn reference<'a, 'b>(n: Xml<'a, 'b>) -> Res<Xml<'a, 'b>> {
    let id = attr(n, "href")?
        .strip_prefix('#')
        .ok_or_else(|| err(n, "local reference required"))?;
    n.document()
        .root_element()
        .children()
        .filter(|c| c.has_tag_name("defs"))
        .flat_map(|d| d.children())
        .find(|a| a.attribute("id") == Some(id))
        .ok_or_else(|| err(n, "missing definition"))
}
impl Scene {
    fn visit(&mut self, n: Xml, parent: Option<usize>, depth: usize) -> Res<()> {
        if depth > 12 || self.nodes.len() >= MAX_NODES {
            return Err(err(n, "budget: reduce nesting or marks"));
        }
        for key in ["mask", "clip-path"] {
            if let Some(id) = n
                .attribute(key)
                .and_then(|v| v.strip_prefix("url(#"))
                .and_then(|v| v.strip_suffix(')'))
                && self.import.skipped.contains(id)
            {
                return self
                    .import
                    .warn(n, format!("omitted content with unavailable {key} #{id}"));
            }
        }
        if matches!(n.tag_name().name(), "text" | "image") {
            return content::compile(self, n, parent);
        }
        if let Some(def) = clip::lookup(n)? {
            if clip::stencil(def) {
                return self.draw_stencil(n, parent, depth, def);
            }
            return self.clipped(n, parent, depth, def);
        }
        if layer::needed(n) && !gradient::live(n) {
            return layer::compile(self, n, parent);
        }
        self.vector(n, parent, depth, false)
    }
    fn animation(&mut self, c: Xml, i: usize, kind: u8, row: &Row) -> Res<()> {
        let Some(t) = track(c, i, kind, row, &self.nodes[i].path, &mut self.import)? else {
            return Ok(());
        };
        if matches!(t.target, Target::Path(_)) {
            self.nodes[i].base[23] = 1.;
        }
        if self.tracks.len() >= 128 {
            return Err(err(c, "budget: over 128 tracks"));
        }
        if self.tracks.iter().any(|o| o.node == i && o.slot == t.slot) {
            self.import
                .warn(c, "skipped conflicting animation (multiple writers)")?;
            return Ok(());
        }
        self.tracks.push(t);
        Ok(())
    }
    fn vector(&mut self, n: Xml, parent: Option<usize>, depth: usize, clipped: bool) -> Res<()> {
        if depth > 12 || self.nodes.len() >= MAX_NODES {
            return Err(err(n, "budget: reduce marks or nesting"));
        }
        let mut row = [0.; 24];
        row[..6].copy_from_slice(&ID);
        let mut pivot = None;
        let mut p = vec![];
        let coord = |k: &str| number(n, n.attribute(k).unwrap_or("0"), -8192., 8192.);
        let (kind, extra) = match n.tag_name().name() {
            "g" => (
                0,
                "opacity font-family font-size font-style font-weight text-anchor",
            ),
            "use" => (0, "x y href width height opacity"),
            "symbol" if in_defs(n) => (0, "viewBox preserveAspectRatio"),
            "circle" => {
                row[7] = coord("cx")?;
                row[8] = coord("cy")?;
                row[9] = number(n, n.attribute("r").unwrap_or("0"), 0., 8192.)?;
                (1, "cx cy r")
            }
            "ellipse" => {
                row[7] = coord("cx")?;
                row[8] = coord("cy")?;
                row[9] = number(n, attr(n, "rx")?, 0., 8192.)?;
                row[10] = number(n, attr(n, "ry")?, 0., 8192.)?;
                (3, "cx cy rx ry")
            }
            "rect" => {
                row[7] = coord("x")?;
                row[8] = coord("y")?;
                row[9] = number(n, attr(n, "width")?, 0., 8192.)?;
                row[10] = number(n, attr(n, "height")?, 0., 8192.)?;
                row[23] = number(n, n.attribute("rx").unwrap_or("0"), 0., 8192.)?;
                (4, "x y width height rx")
            }
            "polygon" | "polyline" => {
                let v = numbers(n, attr(n, "points")?)?;
                if v.len() < 4 || v.len() % 2 != 0 || v.len() > 2048 {
                    return Err(err(n, "use 2..1024 points"));
                }
                for (j, xy) in v.as_chunks::<2>().0.iter().enumerate() {
                    p.extend([if j == 0 { 0. } else { 1. }, xy[0], xy[1]])
                }
                if n.tag_name().name() == "polygon" {
                    p.push(4.)
                }
                (2, "points")
            }
            "line" => {
                p = vec![
                    0.,
                    coord("x1")?,
                    coord("y1")?,
                    1.,
                    coord("x2")?,
                    coord("y2")?,
                ];
                (2, "x1 y1 x2 y2")
            }
            "path" => {
                p = path(n, attr(n, "d")?)?;
                (2, "d")
            }
            _ => return Err(err(n, "unsupported element, convert to a path")),
        };
        row[6] = kind as f32;
        let effect = if clipped { "clip-path mask" } else { "" };
        attrs(
            n,
            &format!(
                "{extra} {effect} transform fill stroke fill-opacity stroke-opacity stroke-width stroke-linecap stroke-linejoin stroke-miterlimit fill-rule stroke-dasharray stroke-dashoffset"
            ),
        )?;
        if let Some(i) = parent {
            row[11..23].copy_from_slice(&self.nodes[i].base[11..23])
        } else {
            row[22] = 4.;
            row[11..16].copy_from_slice(&[0., 1., -1., 1., 1.])
        }
        for (k, j) in [("fill", 11), ("stroke", 13)] {
            if let Some(s) = n.attribute(k) {
                row[j] = gradient::ink(self, n, s)?
            }
        }
        for (k, j, max) in [
            ("fill-opacity", 12, 1.),
            ("stroke-opacity", 14, 1.),
            ("stroke-width", 15, 256.),
        ] {
            if let Some(s) = n.attribute(k) {
                row[j] = number(n, s, 0., max)?
            }
        }
        for (key, index, allowed) in [
            ("stroke-linecap", 16, "butt round square"),
            ("stroke-linejoin", 17, "miter round bevel"),
            ("fill-rule", 18, "nonzero evenodd"),
        ] {
            if let Some(v) = n.attribute(key) {
                row[index] = allowed
                    .split_whitespace()
                    .position(|k| v == k)
                    .ok_or_else(|| err(n, format!("use {allowed}")))?
                    as f32
            }
        }
        if let Some(v) = n.attribute("stroke-miterlimit") {
            row[22] = number(n, v, 1., 64.)?
        }
        if let Some(v) = n.attribute("stroke-dashoffset") {
            row[21] = number(n, v, -8192., 8192.)?
        }
        if let Some(v) = n.attribute("stroke-dasharray") {
            if v == "none" {
                row[19..21].fill(0.)
            } else {
                row[19..21].copy_from_slice(&dash(n, v)?)
            }
        }
        if let Some(s) = n.attribute("transform") {
            let mut combined = ID;
            for (index, item) in s.trim().split_inclusive(')').enumerate() {
                let args = item
                    .trim()
                    .trim_start_matches(',')
                    .trim()
                    .strip_suffix(')')
                    .and_then(|s| s.split_once('('))
                    .ok_or_else(|| err(n, "use one transform per group"))?;
                let v = numbers(n, args.1)?;
                let m = match (args.0, v.as_slice()) {
                    ("rotate", [a, x, y]) => {
                        pivot = Some([*a, *x, *y]);
                        rotate([*a, *x, *y])
                    }
                    ("rotate", [a]) => {
                        pivot = Some([*a, 0., 0.]);
                        rotate([*a, 0., 0.])
                    }
                    ("translate", [x, y]) => [1., 0., 0., 1., *x, *y],
                    ("translate", [x]) => [1., 0., 0., 1., *x, 0.],
                    ("scale", [x, y]) if x.abs() <= 8. && y.abs() <= 8. => [*x, 0., 0., *y, 0., 0.],
                    ("skewX", [a]) if a.abs() <= 80. => [1., 0., a.to_radians().tan(), 1., 0., 0.],
                    ("skewY", [a]) if a.abs() <= 80. => [1., a.to_radians().tan(), 0., 1., 0., 0.],
                    ("matrix", [a, b, c, d, e, f])
                        if [a, b, c, d].iter().all(|x| x.abs() <= 4.) =>
                    {
                        [*a, *b, *c, *d, *e, *f]
                    }
                    ("scale", [s]) if s.abs() <= 8. => [*s, 0., 0., *s, 0., 0.],
                    _ => return Err(err(n, "unsupported transform or arity")),
                };
                combined = concat(combined, m);
                if index > 0 {
                    pivot = None
                }
                if index >= 8 || combined.iter().any(|v| v.abs() > 65536.) {
                    return Err(err(n, "transform budget"));
                }
            }
            row[..6].copy_from_slice(&combined)
        }
        let mut instance = None;
        let mut offset = None;
        if kind == 0 {
            row[7] = number(n, n.attribute("opacity").unwrap_or("1"), 0., 1.)?;
        }
        if n.has_tag_name("use") {
            let target = reference(n)?;
            if in_defs(n) || n.children().any(|c| c.is_element()) {
                return Err(err(n, "use must be empty and outside defs"));
            }
            if target.has_tag_name("symbol") {
                row[9] = number(n, attr(n, "width")?, 1., 8192.)?;
                row[10] = number(n, attr(n, "height")?, 1., 8192.)?;
            } else if n.has_attribute("width") || n.has_attribute("height") {
                return Err(err(n, "only symbols have instance dimensions"));
            }
            offset = Some([coord("x")?, coord("y")?]);
            instance = Some(target);
        }
        if n.has_tag_name("symbol") {
            if n.has_attribute("transform") {
                return Err(err(n, "transform the use instead"));
            }
            let (view, ratio) = view_box(n)?;
            if let Some(index) = parent {
                let r = self.nodes[index].base;
                row[..6].copy_from_slice(&fit(view, r[9], r[10], ratio));
            }
        }
        if self.nodes.len() >= MAX_NODES {
            return Err(err(n, "budget: reduce marks"));
        }
        let i = self.nodes.len();
        self.nodes.push(Node {
            offset,
            id: if in_defs(n) {
                String::new()
            } else {
                n.attribute("id").unwrap_or("").into()
            },
            parent,
            base: row,
            pivot,
            path: p,
            pixels: vec![],
            text: String::new(),
        });
        if let Some(target) = instance {
            self.visit(target, Some(i), depth + 1)?
        }
        for c in n.children().filter(Xml::is_element) {
            if matches!(
                c.tag_name().name(),
                "animate" | "animateTransform" | "animateMotion" | "set"
            ) {
                self.animation(c, i, kind, &row)?;
            } else if kind == 0 {
                self.visit(c, Some(i), depth + 1)?
            } else {
                return Err(err(c, "only animations inside a mark"));
            }
        }
        if kind == 0 {
            self.nodes[i].base[23] = self.nodes.len() as f32
        }
        Ok(())
    }
}
pub fn compile(xml: &str, options: Options) -> Res<Scene> {
    if xml.len() > 65536 {
        return Err("budget: SVG exceeds 65536 bytes".into());
    }
    if xml.contains("<!DOCTYPE") {
        return Err("remove DTD".into());
    }
    let doc = roxmltree::Document::parse_with_options(
        xml,
        roxmltree::ParsingOptions {
            nodes_limit: 2048,
            ..Default::default()
        },
    )
    .map_err(|e| e.to_string())?;
    let mut import = Import {
        loose: options.mode == LoadMode::Loose,
        ..Default::default()
    };
    import::preflight(&doc)?;
    let expanded = content::inline(&doc, &mut import)?;
    let styled = expanded
        .as_deref()
        .map(roxmltree::Document::parse)
        .transpose()
        .map_err(|e| e.to_string())?;
    let doc = styled.as_ref().unwrap_or(&doc);

    let prepared = import::prepare(doc, options, &mut import)?;
    let doc = roxmltree::Document::parse(&prepared).map_err(|e| e.to_string())?;
    let mut ids = std::collections::HashSet::new();
    for n in doc.descendants() {
        if n.is_pi()
            || (n.is_text()
                && !n
                    .parent()
                    .is_some_and(|p| p.has_tag_name("text") || p.has_tag_name("tspan"))
                && !n.text().unwrap().trim().is_empty())
        {
            return Err(err(n, "remove text and processing instructions"));
        }
        if !n.is_element() {
            continue;
        }
        if n.tag_name().namespace() != Some("http://www.w3.org/2000/svg") {
            return Err(err(n, "expected SVG namespace"));
        }
        if let Some(id) = n.attribute("id")
            && (id.is_empty()
                || id.len() > 63
                || !id
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"_-".contains(&b))
                || !ids.insert(id))
        {
            return Err(err(n, "invalid or duplicate id"));
        }
    }
    let root = doc.root_element();
    if root.tag_name().name() != "svg" {
        return Err(err(root, "expected svg"));
    }
    attrs(root, "viewBox preserveAspectRatio")?;
    let (view, ratio) = view_box(root)?;
    let mut scene = Scene {
        import,
        view,
        ratio,
        nodes: vec![],
        tracks: vec![],
    };
    for n in root.children().filter(Xml::is_element) {
        if n.has_tag_name("defs") {
            attrs(n, "")?;
            for c in n.descendants().skip(1).filter(Xml::is_element) {
                if c.parent() == Some(n) && layer::resource(c) {
                    if clip::dynamic(c) {
                        let mut check = Scene {
                            view,
                            ratio,
                            nodes: vec![],
                            tracks: vec![],
                            import: Import::default(),
                        };
                        check.import.loose = scene.import.loose;
                        if clip::stencil(c) {
                            clip::check_stencil(c)?;
                            check.stencil_nodes(c, None, 1, 0.)?;
                        } else {
                            check.visit(clip::shape(c)?, None, 1)?;
                        }
                        if !check.import.warnings.is_empty() {
                            for w in check.import.warnings {
                                scene.import.record(w)?;
                            }
                            scene.import.skipped.insert(attr(c, "id")?.to_owned());
                        }
                    } else {
                        layer::validate(c, view)?;
                        if gradient::animated(c) {
                            gradient::compile(&mut scene, c)?;
                        }
                    }
                    continue;
                }
                if c.ancestors().skip(1).any(layer::resource) {
                    continue;
                }
                if !matches!(
                    c.tag_name().name(),
                    "symbol"
                        | "g"
                        | "rect"
                        | "line"
                        | "circle"
                        | "path"
                        | "ellipse"
                        | "polygon"
                        | "polyline"
                ) || (c.has_tag_name("symbol") && c.parent() != Some(n))
                    || c.attributes()
                        .any(|a| a.name().starts_with("on") || a.namespace().is_some())
                {
                    return Err(err(c, "unsupported definition"));
                }
            }
            // Validate unused definitions with exactly the live shape rules.
            let mut validation = Scene {
                import: Import::default(),
                view,
                ratio,
                nodes: vec![],
                tracks: vec![],
            };
            for c in n
                .children()
                .filter(Xml::is_element)
                .filter(|c| !layer::resource(*c))
            {
                validation.visit(c, None, 1)?;
            }
        } else {
            scene.visit(n, None, 1)?
        }
    }
    if scene.nodes.iter().all(|n| n.base[6] >= 11.)
        || (scene.import.loose
            && !scene
                .nodes
                .iter()
                .any(|n| matches!(n.base[6] as i32, 1..=6)))
    {
        return Err(err(root, "empty drawing"));
    }
    schedule::resolve(&mut scene)?;
    let words: usize = scene
        .tracks
        .iter()
        .map(|t| match &t.target {
            Target::Path(frames) => frames.iter().map(Vec::len).sum(),
            _ => 0,
        })
        .sum();
    if words > 16384 || scene.cost().2 > 16384 {
        return Err(err(root, "budget: simplify paths"));
    }
    // Bound the product of the infinity norms of all ancestor linear
    // transforms, allowing for animation and any legal future host input.
    let mut bounds = [1f32; MAX_NODES];
    for (i, node) in scene.nodes.iter().enumerate() {
        let m = &node.base;
        let mut norm = (m[0].abs() + m[2].abs()).max(m[1].abs() + m[3].abs());
        if !node.id.is_empty() && m[6] == 0. {
            norm = norm.max(8.)
        } else if !node.id.is_empty() && node.pivot.is_some() {
            norm = norm.max(2.)
        }
        for track in scene.tracks.iter().filter(|t| t.node == i && t.slot == 0) {
            norm = norm.max(match track.target {
                Target::Scale | Target::SkewX | Target::SkewY => 8.,
                Target::Rotate | Target::Motion => 2.,
                _ => 1.,
            });
        }
        bounds[i] = node.parent.map_or(1., |p| bounds[p]) * norm;
        if bounds[i] > 65536. {
            return Err(err(root, "cumulative transform budget exceeded"));
        }
    }
    Ok(scene)
}
