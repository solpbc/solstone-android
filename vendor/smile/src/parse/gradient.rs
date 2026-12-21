// SPDX-License-Identifier: MIT
// Copyright (c) 2026 sol pbc
//! Share one ramp between marks. Native canvases resolve its coordinates
//! against the current geometry. More complex paints still use resvg.
use super::*;

pub(super) fn animated(n: Xml) -> bool {
    matches!(n.tag_name().name(), "linearGradient" | "radialGradient")
        && n.children().any(|s| s.children().any(|c| c.is_element()))
}
fn definition<'a, 'b>(n: Xml<'a, 'b>, url: &str) -> Option<Xml<'a, 'b>> {
    let id = url.strip_prefix("url(#")?.strip_suffix(')')?;
    n.document()
        .root_element()
        .children()
        .filter(|d| d.has_tag_name("defs"))
        .flat_map(|d| d.children())
        .find(|g| {
            g.attribute("id") == Some(id)
                && matches!(g.tag_name().name(), "linearGradient" | "radialGradient")
        })
}
fn geometry(g: Xml) -> Option<Row> {
    if g.has_attribute("gradientTransform")
        || g.has_attribute("fx")
        || g.has_attribute("fy")
        || g.attribute("spreadMethod").unwrap_or("pad") != "pad"
        || g.children().filter(Xml::is_element).count() < 2
    {
        return None;
    }
    let radial = g.has_tag_name("radialGradient");
    let bbox = g.attribute("gradientUnits") != Some("userSpaceOnUse");
    let coord = |k: &str, default: &str| {
        let s = g.attribute(k).unwrap_or(default);
        if let Some(p) = s.strip_suffix('%') {
            if !bbox {
                return None;
            }
            return Some(number(g, p, -8192., 8192.).ok()? / 100.);
        }
        number(g, s, -8192., 8192.).ok()
    };
    let mut r = [0.; 24];
    r[..6].copy_from_slice(&ID);
    r[6] = 11.;
    r[16] = u8::from(radial) as f32;
    r[17] = u8::from(bbox) as f32;
    if radial {
        r[7] = coord("cx", "50%")?;
        r[8] = coord("cy", "50%")?;
        r[9] = coord("r", "50%")?;
        if r[9] <= 0. {
            return None;
        }
    } else {
        r[7] = coord("x1", "0")?;
        r[8] = coord("y1", "0")?;
        r[9] = coord("x2", "100%")?;
        r[10] = coord("y2", "0")?;
        if r[7] == r[9] && r[8] == r[10] {
            return None;
        }
    }
    Some(r)
}
pub(super) fn supported_stop(n: Xml) -> bool {
    let Some(g) = n.parent().filter(|g| geometry(*g).is_some()) else {
        return false;
    };
    let Some(id) = g.attribute("id") else {
        return false;
    };
    let url = format!("url(#{id})");
    // A cached consumer must see the same initial stops as every live copy.
    !g.document().descendants().any(|v| {
        (v.attribute("fill") == Some(&url) || v.attribute("stroke") == Some(&url))
            && (!live(v)
                || v.ancestors()
                    .skip(1)
                    .any(|a| layer::resource(a) || layer::needed(a)))
    })
}
pub(super) fn live(n: Xml) -> bool {
    if !matches!(
        n.tag_name().name(),
        "circle" | "ellipse" | "rect" | "path" | "line" | "polygon" | "polyline"
    ) || (n.has_tag_name("rect") && n.has_attribute("ry"))
        || ["style", "clip-path", "mask", "filter", "opacity"]
            .iter()
            .any(|k| n.has_attribute(*k))
    {
        return false;
    }
    let mut found = false;
    for k in ["fill", "stroke"] {
        let Some(url) = n.attribute(k).filter(|v| v.starts_with("url(")) else {
            continue;
        };
        let Some(row) = definition(n, url).and_then(geometry) else {
            return false;
        };
        // Object-bounds radial and diagonal gradients need a uniform scale.
        if row[17] == 1.
            && !n.has_tag_name("circle")
            && !(matches!(n.tag_name().name(), "rect" | "ellipse")
                && row[16] == 0.
                && (row[7] == row[9] || row[8] == row[10]))
        {
            return false;
        }
        found = true;
    }
    found
}
fn add(scene: &mut Scene, n: Xml, base: Row) -> Res<usize> {
    let index = scene.nodes.len();
    if index >= MAX_NODES {
        return Err(err(n, "budget: reduce marks or gradient stops"));
    }
    scene.nodes.push(Node {
        offset: None,
        id: n.attribute("id").unwrap_or("").into(),
        parent: None,
        base,
        pivot: None,
        path: vec![],
        pixels: vec![],
        text: String::new(),
    });
    Ok(index)
}
pub(super) fn compile(scene: &mut Scene, g: Xml) -> Res<usize> {
    let id = attr(g, "id")?;
    if let Some(i) = scene
        .nodes
        .iter()
        .position(|v| v.id == id && v.base[6] == 11.)
    {
        return Ok(i);
    }
    let header =
        geometry(g).ok_or_else(|| err(g, "use a centred pad gradient with two or more stops"))?;
    let i = add(scene, g, header)?;
    let mut last = 0_f32;
    for stop in g.children().filter(Xml::is_element) {
        let mut r = [0.; 24];
        r[..6].copy_from_slice(&ID);
        r[6] = 12.;
        let offset = attr(stop, "offset")?;
        last = last.max(if let Some(s) = offset.strip_suffix('%') {
            number(stop, s, 0., 100.)? / 100.
        } else {
            number(stop, offset, 0., 1.)?
        });
        r[7] = last;
        r[11] = paint(stop, attr(stop, "stop-color")?)?;
        r[12] = number(stop, stop.attribute("stop-opacity").unwrap_or("1"), 0., 1.)?;
        let j = add(scene, stop, r)?;
        for child in stop.children().filter(Xml::is_element) {
            if !matches!(child.tag_name().name(), "animate" | "set") {
                return Err(err(child, "expected animate or set on a stop"));
            }
            scene.animation(child, j, 12, &r)?;
        }
    }
    scene.nodes[i].base[23] = scene.nodes.len() as f32;
    Ok(i)
}
pub(super) fn ink(scene: &mut Scene, n: Xml, s: &str) -> Res<f32> {
    if let Some(g) = definition(n, s) {
        if !live(n) {
            return Err(err(n, "unsupported live gradient geometry"));
        }
        return Ok(-3. - compile(scene, g)? as f32);
    }
    paint(n, s)
}
