// SPDX-License-Identifier: MIT
// Copyright (c) 2026 sol pbc
use super::*;

// Lower only presentation declarations. Attributes are parsed again by
// the same element-specific validators used for unstyled SVG.
pub(super) fn inline(doc: &roxmltree::Document, state: &mut Import) -> Res<Option<String>> {
    let mut edits = Vec::new();
    for n in doc.descendants().filter(|n| n.has_attribute("style")) {
        let style = n.attribute_node("style").unwrap();
        let mut fields = std::collections::BTreeMap::new();
        let mut special = None;
        for part in style
            .value()
            .split(';')
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            let (key, val) = part
                .split_once(':')
                .ok_or_else(|| err(n, "expected property: value"))?;
            let (key, val) = (key.trim().to_ascii_lowercase(), val.trim());
            // Avoid losing a cutout hidden behind a declaration we cannot parse.
            if key.contains(['\\', '/'])
                || matches!(key.as_str(), "mask-image" | "-webkit-mask" | "clip")
            {
                return Err(err(n, "unsupported clipping or escaped CSS property"));
            }
            if val.is_empty()
                || !val
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b" #_.,()%+-".contains(&b))
            {
                return Err(err(n, "unsupported inline value"));
            }
            match key.as_str() {
                "mix-blend-mode" | "isolation" if special.is_none() => {
                    special = Some(format!("{key}:{val}"))
                }
                "mask" | "clip-path" | "filter" | "stroke-dasharray" | "stroke-dashoffset"
                | "color" | "fill" | "stroke" | "stroke-width" | "fill-opacity"
                | "stroke-opacity" | "opacity" | "fill-rule" | "stroke-linecap"
                | "stroke-linejoin" | "font-size" | "font-weight" | "font-family"
                | "font-style" | "text-anchor" | "stop-color" | "stop-opacity" => {
                    fields.insert(key, val);
                }
                _ => state.warn(n, format!("ignored unsupported inline property {key}"))?,
            }
        }
        let mut expanded = String::new();
        if let Some(value) = special {
            expanded.push_str(&format!(" style=\"{value}\""))
        }
        for (key, val) in fields {
            if let Some(old) = n.attribute_node(key.as_str()) {
                edits.push((old.range(), String::new()))
            }
            expanded.push_str(&format!(" {key}=\"{val}\""))
        }
        edits.push((style.range(), expanded));
    }
    if edits.is_empty() {
        return Ok(None);
    }
    edits.sort_unstable_by_key(|e| e.0.start);
    let mut xml = doc.input_text().to_owned();
    for (range, value) in edits.into_iter().rev() {
        xml.replace_range(range, &value)
    }
    Ok(Some(xml))
}
fn coord(n: Xml, k: &str) -> Res<f32> {
    number(n, n.attribute(k).unwrap_or("0"), -8192., 8192.)
}
pub(super) fn compile(scene: &mut Scene, n: Xml, parent: Option<usize>) -> Res<()> {
    if n.has_tag_name("text") && n.children().any(|c| c.has_tag_name("tspan")) {
        attrs(
            n,
            "x y fill fill-opacity font-size font-family font-style font-weight text-anchor",
        )?;
        if n.has_attribute("id") {
            return Err(err(n, "put the ID on a group around positioned runs"));
        }
        for c in n.children() {
            if c.is_text() && !c.text().unwrap().trim().is_empty() {
                return Err(err(n, "use separately positioned runs"));
            }
            if !c.is_element() {
                continue;
            }
            if !c.has_tag_name("tspan") || !c.has_attribute("x") || !c.has_attribute("y") {
                return Err(err(c, "each tspan requires x and y"));
            }
            compile(scene, c, parent)?;
        }
        return Ok(());
    }
    if scene.nodes.len() >= MAX_NODES {
        return Err(err(n, "budget: reduce marks"));
    }
    if n.children().any(|c| c.is_element()) {
        return Err(err(n, "use a parent for animation"));
    }
    let mut row = [0.; 24];
    row[..6].copy_from_slice(&ID);
    row[7] = coord(n, "x")?;
    row[8] = coord(n, "y")?;
    let mut pixels = vec![];
    let mut text = String::new();
    if n.has_tag_name("text")
        || (n.has_tag_name("tspan") && n.parent().is_some_and(|p| p.has_tag_name("text")))
    {
        attrs(
            n,
            "x y fill fill-opacity font-size font-family font-style font-weight text-anchor",
        )?;
        let chunks = n
            .children()
            .filter_map(|c| c.text().filter(|_| c.is_text()))
            .collect::<String>();
        text = chunks.split_whitespace().collect::<Vec<_>>().join(" ");
        if text.is_empty() || text.chars().count() > 128 {
            return Err(err(n, "use 1..128 characters"));
        }
        let inherited_attr = |key: &str| n.ancestors().find_map(|p| p.attribute(key));
        let choice = |key: &str, default: &str, choices: &str| {
            choices
                .split_whitespace()
                .position(|v| v == inherited_attr(key).unwrap_or(default))
                .map(|i| i as f32)
                .ok_or_else(|| err(n, format!("use {choices}")))
        };
        row[6] = 6.;
        let size = inherited_attr("font-size").unwrap_or("16");
        row[9] = number(n, size.strip_suffix("px").unwrap_or(size), 1., 256.)?;
        row[10] = choice("text-anchor", "start", "start middle end")?;
        let inherited = parent.map(|i| scene.nodes[i].base);
        if inherited.is_some_and(|b| b[13] >= 0.) {
            return Err(err(n, "text strokes unsupported"));
        }
        row[11] = match inherited_attr("fill") {
            Some(v) => paint(n, v)?,
            None => inherited.map_or(0., |b| b[11]),
        };
        row[12] = match inherited_attr("fill-opacity") {
            Some(v) => number(n, v, 0., 1.)?,
            None => inherited.map_or(1., |b| b[12]),
        };
        row[13] = -1.;
        row[16] = choice("font-family", "serif", "serif sans-serif monospace")?;
        row[17] = choice("font-weight", "normal", "normal bold 400 700")? % 2.;
        row[18] = choice("font-style", "normal", "normal italic")?;
    } else {
        attrs(n, "x y width height href preserveAspectRatio")?;
        if scene.nodes.iter().filter(|a| !a.pixels.is_empty()).count() >= 4 {
            return Err(err(n, "four bitmap layers maximum"));
        }
        let map = png(n, attr(n, "href")?)?;
        let (w, h) = (map.width() as f32, map.height() as f32);
        let width = number(n, attr(n, "width")?, 1., 8192.)?;
        let height = number(n, attr(n, "height")?, 1., 8192.)?;
        let ratio: svgtypes::AspectRatio = n
            .attribute("preserveAspectRatio")
            .unwrap_or("xMidYMid meet")
            .parse()
            .map_err(|_| err(n, "invalid image alignment"))?;
        if ratio.slice || ratio.defer {
            return Err(err(n, "use meet or none for images"));
        }
        let [a, _, _, b, x, y] = fit([0., 0., w, h], width, height, ratio);
        row[6] = 5.;
        row[7] += x;
        row[8] += y;
        row[9] = w * a;
        row[10] = h * b;
        row[16] = w;
        row[17] = h;
        pixels = map.take();
    }
    scene.nodes.push(Node {
        offset: None,
        base: row,
        id: n.attribute("id").unwrap_or("").into(),
        parent,
        path: vec![],
        pivot: None,
        pixels,
        text,
    });
    Ok(())
}

pub(super) fn png(n: Xml, url: &str) -> Res<resvg::tiny_skia::Pixmap> {
    if !url.starts_with("data:image/png;base64,") || url.contains('#') {
        return Err(err(n, "use embedded base64 PNG"));
    }
    let bad = || err(n, "invalid or oversized PNG");
    let (data, _) = data_url::DataUrl::process(url)
        .map_err(|_| bad())?
        .decode_to_vec()
        .map_err(|_| bad())?;
    if data.len() < 33 || &data[12..16] != b"IHDR" {
        return Err(bad());
    }
    for i in [16, 20] {
        if !(1..=400).contains(&u32::from_be_bytes(data[i..i + 4].try_into().unwrap())) {
            return Err(bad());
        }
    }
    let map = resvg::tiny_skia::Pixmap::decode_png(&data).map_err(|_| bad())?;

    Ok(map)
}
