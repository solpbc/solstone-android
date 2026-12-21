// SPDX-License-Identifier: MIT
// Copyright (c) 2026 sol pbc
//! Compile bounded, immutable paint into premultiplied sRGB. Never feed the
//! original document to the renderer or allow a resolver to access a file.
use super::*;
use resvg::{tiny_skia, usvg};
use std::fmt::Write;
const EDGE: usize = 400;
const LIMIT: usize = 4;
const GEOMETRY: &str = "circle ellipse rect line polygon polyline path";
fn one_of(s: &str, words: &str) -> bool {
    words.split_whitespace().any(|v| v == s)
}
pub(super) fn resource(n: Xml) -> bool {
    one_of(
        n.tag_name().name(),
        "linearGradient radialGradient pattern clipPath mask filter",
    )
}
pub(super) fn needed(n: Xml) -> bool {
    ["fill", "stroke", "clip-path", "mask", "filter"]
        .iter()
        .any(|k| n.attribute(*k).is_some_and(|v| v.starts_with("url(")))
        || n.has_attribute("style")
        || (n.has_attribute("opacity") && !n.has_tag_name("g") && !n.has_tag_name("use"))
}
fn literal(n: Xml, s: &str) -> Res<()> {
    if s.bytes().all(|v| {
        v.is_ascii_alphanumeric() || b" #(),.%+-:;_".contains(&v) || v.is_ascii_whitespace()
    }) {
        Ok(())
    } else {
        Err(err(n, "unsupported paint syntax"))
    }
}
fn copy_attrs(n: Xml, out: &mut String) {
    for a in n.attributes() {
        write!(out, " {}=\"{}\"", a.name(), a.value()).unwrap()
    }
}
fn bounded(n: Xml, s: &str) -> Res<()> {
    if let Some(p) = s.strip_suffix('%') {
        number(n, p, 0., 100.)?;
    } else {
        number(n, s, 0., 1.)?;
    }
    Ok(())
}
fn definition(n: Xml, view: [f32; 4], out: &mut String) -> Res<()> {
    let tag = n.tag_name().name();
    attr(n, "id")?;
    let children: Vec<_> = n.children().filter(Xml::is_element).collect();
    if !(1..=32).contains(&children.len()) {
        return Err(err(n, "expected 1..32 resource children"));
    }
    write!(out, "<{tag}").unwrap();
    if tag == "filter" {
        attrs(n, "color-interpolation-filters")?;
        if children.len() > 4
            || !one_of(
                n.attribute("color-interpolation-filters")
                    .unwrap_or("linearRGB"),
                "linearRGB sRGB",
            )
        {
            return Err(err(n, "filter needs 1..4 primitives and sRGB or linearRGB"));
        }
        copy_attrs(n, out);
        out.push('>');
        let mut names = std::collections::HashSet::new();
        for c in children {
            if let Some(input) = c.attribute("in")
                && !matches!(input, "SourceAlpha" | "SourceGraphic")
                && !names.contains(input)
            {
                return Err(err(c, "unknown filter input"));
            }
            if let Some(key) = c.attribute("result")
                && (key.is_empty()
                    || key.len() > 63
                    || !key
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b"_-".contains(&b))
                    || key.starts_with("Source")
                    || !names.insert(key))
            {
                return Err(err(c, "invalid filter result"));
            }
            if c.children().any(|v| v.is_element()) {
                return Err(err(c, "expected empty primitive"));
            }
            let name = c.tag_name().name();
            match name {
                "feGaussianBlur" => {
                    attrs(c, "stdDeviation in result")?;
                    number(c, attr(c, "stdDeviation")?, 0., view[2].min(view[3]) * 0.05)?;
                }
                "feOffset" => {
                    attrs(c, "dx dy in result")?;
                    for k in ["dx", "dy"] {
                        number(c, c.attribute(k).unwrap_or("0"), -8192., 8192.)?;
                    }
                }
                "feColorMatrix" => {
                    attrs(c, "type values in result")?;
                    let v = numbers(c, attr(c, "values")?)?;
                    if c.attribute("type").unwrap_or("matrix") != "matrix"
                        || v.len() != 20
                        || v.iter().any(|x| x.abs() > 8.)
                    {
                        return Err(err(c, "expected 20 matrix coefficients in -8..8"));
                    }
                }
                _ => return Err(err(c, "unsupported filter primitive")),
            }
            write!(out, "<{name}").unwrap();
            copy_attrs(c, out);
            out.push_str("/>");
        }
    } else if tag == "clipPath" || tag == "mask" {
        attrs(n, if tag == "mask" { "mask-type" } else { "" })?;
        if !one_of(
            n.attribute("mask-type").unwrap_or("luminance"),
            "luminance alpha",
        ) {
            return Err(err(n, "unknown mask type"));
        }
        copy_attrs(n, out);
        out.push('>');
        for c in children {
            shape(c, false, out)?;
        }
    } else if tag == "pattern" {
        attrs(n, "patternUnits width height x y")?;
        if attr(n, "patternUnits")? != "userSpaceOnUse" {
            return Err(err(n, "use userSpaceOnUse"));
        }
        for (key, side) in [("width", view[2]), ("height", view[3])] {
            number(n, attr(n, key)?, side / EDGE as f32, side)?;
        }
        for key in ["x", "y"] {
            number(n, n.attribute(key).unwrap_or("0"), -8192., 8192.)?;
        }
        copy_attrs(n, out);
        out.push('>');
        for c in children {
            shape(c, false, out)?;
        }
    } else {
        attrs(
            n,
            if tag == "linearGradient" {
                "x1 x2 y1 y2 gradientUnits spreadMethod gradientTransform"
            } else {
                "cx cy r fx fy gradientUnits spreadMethod gradientTransform"
            },
        )?;
        if let Some(v) = n.attribute("gradientTransform") {
            let m = v.parse::<svgtypes::Transform>().map_err(|e| err(n, e))?;
            if [m.a, m.b, m.c, m.d]
                .iter()
                .any(|x| !x.is_finite() || x.abs() > 8.)
                || ![m.e, m.f].iter().all(|x| x.abs() <= 8192.)
                || (m.a * m.d - m.b * m.c).abs() < 1e-5
                || v.matches('(').count() > 8
            {
                return Err(err(n, "gradient transform outside budget"));
            }
        }
        let units = n.attribute("gradientUnits").unwrap_or("objectBoundingBox");
        if !one_of(units, "objectBoundingBox userSpaceOnUse")
            || !one_of(
                n.attribute("spreadMethod").unwrap_or("pad"),
                "pad repeat reflect",
            )
        {
            return Err(err(n, "invalid gradient units or spread"));
        }
        for a in n
            .attributes()
            .filter(|a| one_of(a.name(), "x1 y1 x2 y2 cx cy r fx fy"))
        {
            let num = number(n, a.value().trim_end_matches('%'), -8192., 8192.)?;
            if a.name() == "r" && num <= 0. {
                return Err(err(n, "positive gradient radius required"));
            }
        }
        copy_attrs(n, out);
        out.push('>');
        for c in children {
            if !c.has_tag_name("stop") {
                return Err(err(c, "expected empty stop"));
            }
            attrs(c, "offset stop-color stop-opacity")?;
            bounded(c, attr(c, "offset")?)?;
            if paint(c, attr(c, "stop-color")?)? < 0. {
                return Err(err(c, "solid stops only"));
            }
            number(c, c.attribute("stop-opacity").unwrap_or("1"), 0., 1.)?;
            out.push_str("<stop");
            copy_attrs(c, out);
            out.push_str("/>");
        }
    }
    write!(out, "</{tag}>").unwrap();
    Ok(())
}
pub(super) fn validate(n: Xml, view: [f32; 4]) -> Res<()> {
    definition(n, view, &mut String::new())
}
fn shape(n: Xml, live: bool, out: &mut String) -> Res<()> {
    let tag = n.tag_name().name();
    let specific = match tag {
        "circle" => "cx cy r",
        "ellipse" => "cx cy rx ry",
        "rect" => "x y width height rx ry",
        "line" => "x1 x2 y1 y2",
        "polygon" | "polyline" => "points",
        "path" => "d",
        "g" => "",
        _ => return Err(err(n, "use a static shape in a paint layer")),
    };
    attrs(
        n,
        &format!(
            "{specific} fill stroke stroke-width stroke-linecap stroke-linejoin opacity fill-opacity stroke-opacity fill-rule style clip-path mask filter"
        ),
    )?;
    for key in match tag {
        "circle" => "r",
        "rect" => "width height",
        "ellipse" => "rx ry",
        "path" => "d",
        "polygon" | "polyline" => "points",
        _ => "",
    }
    .split_whitespace()
    {
        attr(n, key)?;
    }
    for a in n.attributes() {
        let v = a.value();
        literal(n, v)?;
        match a.name() {
            "id" => (),
            key @ ("fill" | "stroke" | "filter" | "clip-path" | "mask") => {
                let paint_key = matches!(key, "fill" | "stroke");
                let mask_child = n.parent().is_some_and(|p| p.has_tag_name("mask"));
                if !live && !paint_key {
                    return Err(err(n, "nested effect"));
                }
                if !paint_key || ((live || mask_child) && v.starts_with("url(")) {
                    let expected = match key {
                        "clip-path" => "clipPath",
                        "mask" => "mask",
                        "filter" => "filter",
                        _ if mask_child => "linearGradient radialGradient",
                        _ => "linearGradient radialGradient pattern",
                    };

                    let id = v
                        .strip_prefix("url(#")
                        .and_then(|v| v.strip_suffix(')'))
                        .ok_or_else(|| err(n, "local paint required"))?;
                    if !n.document().descendants().any(|d| {
                        one_of(d.tag_name().name(), expected)
                            && !clip::dynamic(d)
                            && !gradient::animated(d)
                            && d.attribute("id") == Some(id)
                            && d.parent().is_some_and(|p| p.has_tag_name("defs"))
                    }) {
                        return Err(err(n, "missing paint definition"));
                    }
                } else {
                    paint(n, v)?;
                }
            }
            "style" if live && tag == "g" && v == "isolation:isolate" => (),
            "style"
                if n.parent()
                    .is_some_and(|p| p.attribute("style") == Some("isolation:isolate"))
                    && v.strip_prefix("mix-blend-mode:").is_some_and(|mode| {
                        one_of(
                            mode,
                            "multiply screen overlay darken lighten difference exclusion",
                        )
                    }) => {}
            "style" => return Err(err(n, "use mix-blend-mode inside an isolated group")),
            "stroke-linecap" if one_of(v, "butt round square") => (),
            "stroke-linejoin" if one_of(v, "miter round bevel") => (),
            "stroke-linecap" | "stroke-linejoin" => return Err(err(n, "invalid stroke style")),
            "fill-rule" if one_of(v, "nonzero evenodd") => (),
            "fill-rule" => return Err(err(n, "invalid fill rule")),
            "d" => {
                path(n, v)?;
            }
            "points" => {
                let pts = numbers(n, v)?;
                if pts.len() < 4 || pts.len() % 2 != 0 || pts.len() > 2048 {
                    return Err(err(n, "invalid points"));
                }
            }
            "opacity" | "fill-opacity" | "stroke-opacity" => {
                number(n, v, 0., 1.)?;
            }
            "stroke-width" => {
                number(n, v, 0., 256.)?;
            }
            k => {
                number(
                    n,
                    v,
                    if one_of(k, "r rx ry width height") {
                        0.
                    } else {
                        -8192.
                    },
                    8192.,
                )?;
            }
        }
    }
    write!(out, "<{tag}").unwrap();
    copy_attrs(n, out);
    out.push('>');
    for c in n.children().filter(Xml::is_element) {
        if tag != "g" || !(one_of(c.tag_name().name(), GEOMETRY) || c.has_tag_name("g")) {
            return Err(err(c, "put animation on a parent outside the paint layer"));
        }
        shape(c, live, out)?;
    }
    write!(out, "</{tag}>").unwrap();
    Ok(())
}
pub(super) fn compile(scene: &mut Scene, n: Xml, parent: Option<usize>) -> Res<()> {
    if in_defs(n) || scene.nodes.iter().filter(|a| !a.pixels.is_empty()).count() >= LIMIT {
        return Err(err(n, "use up to four paint layers outside defs"));
    }
    if n.descendants().filter(Xml::is_element).count() > 64 {
        return Err(err(n, "over 64 layer elements"));
    }
    if n.descendants()
        .filter(|v| {
            v.has_attribute("filter") || v.has_attribute("mask") || v.has_attribute("clip-path")
        })
        .count()
        > 4
    {
        return Err(err(n, "at most four affected marks per layer"));
    }
    let [x, y, w, h] = scene.view;
    let mut xml = format!(
        "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"{EDGE}\" height=\"{EDGE}\" preserveAspectRatio=\"none\" viewBox=\"{x} {y} {w} {h}\"><defs>"
    );
    for d in n
        .document()
        .root_element()
        .children()
        .filter(|c| c.has_tag_name("defs"))
        .flat_map(|c| c.children())
        .filter(|c| resource(*c) && !clip::dynamic(*c) && !gradient::animated(*c))
    {
        definition(d, scene.view, &mut xml)?;
    }
    xml.push_str("</defs>");
    if let Some(i) = parent {
        let r = scene.nodes[i].base;
        let ink = |v: f32| {
            if v < 0. {
                "none".into()
            } else {
                format!("#{:06x}", v as u32)
            }
        };
        if r[19] + r[20] != 0. || r[22] != 4. {
            return Err(err(n, "unsupported inherited stroke style on layer"));
        }
        write!(xml,"<g stroke-linecap=\"{}\" stroke-linejoin=\"{}\" fill=\"{}\" fill-opacity=\"{}\" stroke=\"{}\" stroke-opacity=\"{}\" stroke-width=\"{}\" fill-rule=\"{}\">",["butt","round","square"][r[16] as usize],["miter","round","bevel"][r[17] as usize],ink(r[11]),r[12],ink(r[13]),r[14],r[15],if r[18]==1.{"evenodd"}else{"nonzero"}).unwrap();
    }
    shape(n, true, &mut xml)?;
    if parent.is_some() {
        xml.push_str("</g>")
    }
    xml.push_str("</svg>");
    let options = usvg::Options {
        image_href_resolver: usvg::ImageHrefResolver {
            resolve_data: Box::new(|_, _, _| None),
            resolve_string: Box::new(|_, _| None),
        },
        ..Default::default()
    };
    let tree = usvg::Tree::from_str(&xml, &options).map_err(|e| err(n, e))?;
    // The parent can move an initially offscreen layer into view. Keep its
    // local bounds, including filter margins and a pixel for antialiasing.
    let bounds = tree.root().abs_layer_bounding_box();
    let left = bounds.left().floor() - 1.;
    let top = bounds.top().floor() - 1.;
    let width = bounds.right().ceil() + 1. - left;
    let height = bounds.bottom().ceil() + 1. - top;
    if !(1.0..=804.).contains(&width) || !(1.0..=804.).contains(&height) {
        return Err(err(n, "paint bounds exceed twice the viewBox"));
    }
    let scale = (EDGE as f32 / width.max(height)).min(1.);
    let pw = ((width * scale).ceil() as u32).min(EDGE as u32);
    let ph = ((height * scale).ceil() as u32).min(EDGE as u32);
    let mut map =
        tiny_skia::Pixmap::new(pw, ph).ok_or_else(|| err(n, "layer allocation failed"))?;
    let transform =
        tiny_skia::Transform::from_row(scale, 0., 0., scale, -left * scale, -top * scale);
    resvg::render(&tree, transform, &mut map.as_mut());
    if map.pixels().iter().all(|p| p.alpha() == 0) {
        return Err(err(n, "empty layer, check paint and viewBox"));
    }
    let mut base = [0.; 24];
    base[..6].copy_from_slice(&ID);
    base[6] = 5.;
    let unit_x = w / EDGE as f32;
    let unit_y = h / EDGE as f32;
    base[7..11].copy_from_slice(&[
        x + left * unit_x,
        y + top * unit_y,
        pw as f32 * unit_x / scale,
        ph as f32 * unit_y / scale,
    ]);
    base[16] = pw as f32;
    base[17] = ph as f32;
    scene.nodes.push(Node {
        offset: None,
        id: String::new(),
        base,
        parent,
        path: vec![],
        pivot: None,
        pixels: map.take(),
        text: String::new(),
    });
    Ok(())
}
