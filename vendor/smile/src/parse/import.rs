// SPDX-License-Identifier: MIT
// Copyright (c) 2026 sol pbc
//! Normalize presentation and lift compositing boundaries before compiling.
//! Only the checked paint subset in layer.rs can reach the bitmap renderer.
use super::*;
use std::fmt::Write;

const SVG: &str = "http://www.w3.org/2000/svg";
const XLINK: &str = "http://www.w3.org/1999/xlink";
const PAINT: &str = "fill stroke stroke-width stroke-linecap stroke-linejoin stroke-dasharray stroke-dashoffset stroke-miterlimit opacity fill-opacity stroke-opacity fill-rule";
const FONT: &str = "font-family font-style font-weight font-size text-anchor";
const MARK: &str = "circle rect ellipse polygon polyline path line";
const ANIM: &str = "animate animateTransform set animateMotion";
fn has(set: &str, key: &str) -> bool {
    set.split_whitespace().any(|s| s == key)
}

impl Import {
    pub(super) fn warn(&mut self, n: Xml, msg: impl std::fmt::Display) -> Res<()> {
        let issue = err(n, msg);
        if !self.loose {
            return Err(issue);
        }
        // Coverage is all-or-nothing. Even dropping one property inside a
        // mask could expose content the author meant to conceal.
        for p in n
            .ancestors()
            .filter(|p| p.has_tag_name("mask") || p.has_tag_name("clipPath"))
        {
            self.skipped.insert(attr(p, "id")?.to_string());
        }
        self.record(issue)
    }
    pub(super) fn record(&mut self, issue: String) -> Res<()> {
        if self.warnings.len() >= 64 || issue.len() > 512 {
            return Err("budget: import diagnostics exceeded".into());
        }
        self.warnings.push(issue);
        Ok(())
    }
}
pub(super) fn preflight(doc: &roxmltree::Document) -> Res<()> {
    let mut ids = std::collections::HashSet::new();
    let mut tracks = 0;
    let mut images = 0;
    for n in doc.descendants() {
        if n.is_pi() {
            return Err(err(n, "processing instructions unsupported"));
        }
        if !n.is_element() {
            continue;
        }
        let tag = n.tag_name().name();
        if n.ancestors().count() > 17 {
            return Err(err(n, "budget: reduce nesting"));
        }
        if tag == "style" {
            let css = n
                .descendants()
                .filter(Xml::is_text)
                .filter_map(|v| v.text())
                .collect::<String>()
                .to_ascii_lowercase();
            if css.contains("@import")
                || css.contains("url(")
                || css.contains('@')
                || css.contains('\\')
            {
                return Err(err(n, "external stylesheet syntax unsupported"));
            }
        }
        if tag == "image" {
            images += 1;
            if images > 4 {
                return Err(err(n, "budget: four images"));
            }
            let mut links = n.attributes().filter(|a| a.name() == "href");
            let href = links.next().ok_or_else(|| err(n, "missing PNG"))?;
            if links.next().is_some() {
                return Err(err(n, "ambiguous image source"));
            }
            content::png(n, href.value())?;
        }
        if has(ANIM, tag) {
            for k in ["values", "keyTimes", "keySplines"] {
                if n.attribute(k)
                    .is_some_and(|v| v.trim().trim_end_matches(';').split(';').count() > 64)
                {
                    return Err(err(n, "budget: over 64 keyframes"));
                }
            }
            if n.attribute("attributeName") == Some("d") {
                let mut words = 0;
                for k in ["values", "from", "to"] {
                    for d in n
                        .attribute(k)
                        .into_iter()
                        .flat_map(|v| v.split(';'))
                        .filter(|s| !s.trim().is_empty())
                    {
                        words += path(n, d.trim())?.len();
                        if words > 16384 {
                            return Err(err(n, "budget: over 16384 morph words"));
                        }
                    }
                }
            }
            if let Some(d) = n.attribute("path") {
                path(n, d)?;
            }
            tracks += 1
        }
        if tracks > 128 {
            return Err(err(n, "budget: over 128 tracks"));
        }
        if n.tag_name().namespace() != Some(SVG)
            || matches!(tag, "script" | "foreignObject" | "feImage")
        {
            return Err(err(n, "expected passive SVG"));
        }
        for a in n.attributes() {
            let k = a.name();
            let v = a.value().trim();
            if k == "id"
                && (v != a.value()
                    || v.is_empty()
                    || v.len() > 63
                    || !v
                        .bytes()
                        .all(|c| c.is_ascii_alphanumeric() || b"_-".contains(&c))
                    || !ids.insert(v))
            {
                return Err(err(n, "invalid or duplicate id"));
            }
            if k.starts_with("on")
                || (k == "href"
                    && !(v.starts_with('#')
                        || (tag == "image" && v.starts_with("data:image/png;base64,"))))
                || k == "src"
                || k == "base"
                || (k == "attributeName" && (v.ends_with("href") || v.starts_with("on")))
            {
                return Err(err(n, "active or external content unsupported"));
            }
            if v.to_ascii_lowercase()
                .split("url(")
                .skip(1)
                .any(|s| !s.trim_start().starts_with('#'))
            {
                return Err(err(n, "external paint unsupported"));
            }
            if k != "id"
                && k != "href"
                && v.split(|c: char| c.is_ascii_whitespace() || ",;()".contains(c))
                    .any(|s| s.parse::<f32>().is_ok_and(|v| !v.is_finite()))
            {
                return Err(err(n, "nonfinite value"));
            }
        }
    }
    Ok(())
}

fn escape(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('"', "&quot;")
}
fn put(out: &mut String, k: &str, v: &str) {
    write!(out, " {k}=\"{}\"", escape(v)).unwrap()
}
fn current(n: Xml, host: u32) -> Res<String> {
    for ancestor in n.ancestors() {
        if let Some(v) = ancestor.attribute("color")
            && !v.eq_ignore_ascii_case("currentColor")
        {
            let rgb = paint(ancestor, v.trim())?;
            if rgb < 0. {
                return Err(err(ancestor, "expected RGB color"));
            }
            return Ok(format!("#{:06x}", rgb as u32));
        }
    }
    Ok(format!("#{host:06x}"))
}
fn known(tag: &str) -> bool {
    has(MARK, tag)
        || has(ANIM, tag)
        || has(
            "g use symbol defs text tspan image clipPath mask pattern filter linearGradient radialGradient stop feGaussianBlur feOffset feColorMatrix mpath",
            tag,
        )
}
fn allowed(tag: &str, k: &str) -> bool {
    if k == "id" || k == "color" {
        return true;
    }
    if has(ANIM, tag) {
        return has(
            "begin end min max dur repeatDur repeatCount restart fill attributeName attributeType type path rotate calcMode values from to keyTimes keySplines",
            k,
        );
    }
    if has(MARK, tag) || has("use symbol g", tag) {
        return has(PAINT, k)
            || has(FONT, k)
            || has("transform style clip-path filter mask", k)
            || has(
                match tag {
                    "circle" => "cx cy r",
                    "ellipse" => "cx cy rx ry",
                    "line" => "x1 x2 y1 y2",
                    "rect" => "x y rx width height",
                    "path" => "d",
                    "polygon" | "polyline" => "points",
                    "use" => "x y width height href",
                    "symbol" => "viewBox preserveAspectRatio",
                    _ => "",
                },
                k,
            );
    }
    if has("text tspan", tag) {
        return has(FONT, k) || has("x y fill fill-opacity opacity transform", k);
    }
    true
}

pub(super) fn prepare(
    doc: &roxmltree::Document,
    options: Options,
    state: &mut Import,
) -> Res<String> {
    let root = doc.root_element();
    if options.color > 0xffffff || !root.has_tag_name("svg") {
        return Err(err(root, "expected svg and 24-bit host color"));
    }
    let mut out = format!("<svg xmlns=\"{SVG}\"");
    if state.loose {
        for def in root
            .children()
            .filter(|c| c.has_tag_name("defs"))
            .flat_map(|d| d.children())
            .filter(|c| layer::resource(*c))
        {
            let unsupported = def
                .descendants()
                .filter(Xml::is_element)
                .any(|c| !known(c.tag_name().name()))
                || (clip::dynamic(def) && !clip::stencil(def) && clip::shape(def).is_err())
                || (!clip::dynamic(def)
                    && !has("linearGradient radialGradient", def.tag_name().name())
                    && def.descendants().any(|c| has(ANIM, c.tag_name().name())));
            let mut prior = std::collections::HashSet::new();
            let mut bad_filter = false;
            if def.has_tag_name("filter") {
                for child in def.children().filter(Xml::is_element) {
                    if child
                        .attribute("in")
                        .is_some_and(|v| !has("SourceGraphic SourceAlpha", v) && !prior.contains(v))
                    {
                        bad_filter = true
                    }
                    if let Some(v) = child.attribute("result") {
                        prior.insert(v);
                    }
                }
            }
            if unsupported || bad_filter {
                let id = attr(def, "id")?;
                state.warn(def, format!("omitted unsupported resource #{id}"))?;
                state.skipped.insert(id.to_string());
            }
        }
    }
    let mut group = String::new();
    let mut dims = [None; 2];
    for a in root.attributes() {
        let k = a.name();
        let v = a.value().trim();
        if a.namespace().is_some() {
            state.warn(root, format!("skipped namespaced {k}"))?;
            continue;
        }
        match k {
            "clip-path" | "mask" => return Err(err(root, "put the root cutout on a group")),
            "width" | "height" => {
                if v.ends_with('%') && root.has_attribute("viewBox") {
                    number(root, v.trim_end_matches('%'), 0.01, 8192.)?;
                    state.warn(root, format!("used host viewport for {k}"))?;
                } else if let Ok(x) = number(root, v.strip_suffix("px").unwrap_or(v), 1., 8192.) {
                    dims[usize::from(k == "height")] = Some(x)
                } else if root.has_attribute("viewBox")
                    && ["cm", "mm", "in", "pt", "pc", "em"].iter().any(|u| {
                        v.strip_suffix(u)
                            .is_some_and(|s| number(root, s, 0.01, 8192.).is_ok())
                    })
                {
                    state.warn(root, format!("used viewBox instead of {k}"))?
                } else {
                    return Err(err(root, format!("invalid {k}")));
                }
            }
            "viewBox" | "preserveAspectRatio" | "id" => put(&mut out, k, v),
            "version" if matches!(v, "1.0" | "1.1" | "2.0") => (),
            "color" => {
                current(root, options.color)?;
            }
            "font-family" => {
                if let Some(font) = v
                    .split(',')
                    .map(str::trim)
                    .find(|s| has("serif sans-serif monospace", s))
                {
                    put(&mut group, k, font)
                } else {
                    state.warn(root, "used default font family")?
                }
            }
            _ if has(PAINT, k) || has(FONT, k) => {
                let value = if v.eq_ignore_ascii_case("currentColor") {
                    current(root, options.color)?
                } else {
                    v.to_owned()
                };
                put(&mut group, k, &value)
            }
            _ => state.warn(root, format!("skipped root attribute {k}"))?,
        }
    }
    if !root.has_attribute("viewBox") {
        if let [Some(w), Some(h)] = dims {
            put(&mut out, "viewBox", &format!("0 0 {w} {h}"))
        } else {
            return Err(err(root, "expected viewBox or width and height"));
        }
    }
    out.push('>');
    for c in root.children() {
        if c.is_text() && !c.text().unwrap().trim().is_empty() {
            return Err(err(root, "unexpected text"));
        }
        if c.has_tag_name("defs") {
            element(c, &mut out, state, options.color)?
        }
        if c.has_tag_name("title") || c.has_tag_name("desc") {
            attrs(c, "")?;
            if c.children().any(|v| v.is_element()) {
                return Err(err(c, "plain metadata required"));
            }
            let value = c
                .children()
                .filter(Xml::is_text)
                .filter_map(|v| v.text())
                .collect::<String>();
            let slot = if c.has_tag_name("title") {
                &mut state.title
            } else {
                &mut state.description
            };
            if !slot.is_empty() || value.len() > 2048 {
                return Err(err(c, "expected a single metadata field up to 2048 bytes"));
            }
            *slot = value;
        }
    }
    if !group.is_empty() {
        write!(out, "<g{group}>").unwrap()
    }
    for c in root
        .children()
        .filter(Xml::is_element)
        .filter(|n| !has("defs title desc", n.tag_name().name()))
    {
        element(c, &mut out, state, options.color)?
    }
    if !group.is_empty() {
        out.push_str("</g>")
    }
    out.push_str("</svg>");
    if out.len() > 262144 {
        return Err(err(root, "budget: expanded document too large"));
    }
    Ok(out)
}

fn element(n: Xml, out: &mut String, state: &mut Import, host: u32) -> Res<()> {
    if out.len() > 262144 {
        return Err(err(n, "budget: expanded document too large"));
    }
    let tag = n.tag_name().name();
    if !known(tag) {
        return state.warn(n, format!("skipped unsupported {tag} subtree"));
    }
    if n.attribute("id")
        .is_some_and(|id| state.skipped.contains(id))
    {
        return Ok(());
    }
    let start = out.len();
    let mut fallback = None;
    if state.loose {
        if has(ANIM, tag) && n.attributes().any(|a| a.name() == "href") {
            return state.warn(n, "omitted animation targeting another element");
        }
        if (n.has_attribute("mask") || n.has_attribute("clip-path"))
            && !has(MARK, tag)
            && !has("g text", tag)
        {
            return state.warn(n, "omitted content with unsupported cutout");
        }
        if tag == "g"
            && n.has_attribute("clip-path")
            && clip::lookup(n)?.is_none()
            && n.descendants().any(|c| c.has_tag_name("text"))
        {
            return state.warn(n, "omitted clipped text group");
        }
        if tag == "text"
            && (n.has_attribute("mask") || n.has_attribute("clip-path"))
            && clip::lookup(n)?.is_none()
        {
            return state.warn(n, "omitted text with unsupported cutout");
        }
        if tag == "text"
            && n.children().any(|c| {
                c.has_tag_name("tspan")
                    && (c.attribute("x").is_none() || c.attribute("y").is_none())
            })
        {
            if n.descendants()
                .any(|c| c.has_attribute("clip-path") || c.has_attribute("mask"))
            {
                return state.warn(n, "omitted flowing text with a cutout");
            }
            state.warn(n, "flattened flowing text runs to one baseline")?;
            out.push_str("<text");
            for k in ["x", "y", "font-size", "text-anchor", "fill"] {
                if let Some(v) = n.attribute(k) {
                    put(out, k, v)
                }
            }
            out.push('>');
            for c in n.descendants().filter(Xml::is_text) {
                out.push_str(&escape(c.text().unwrap()))
            }
            out.push_str("</text>");
            return Ok(());
        }
        for k in ["clip-path", "mask", "fill", "stroke"] {
            if let Some(id) = n
                .attribute(k)
                .and_then(|v| v.strip_prefix("url(#"))
                .and_then(|v| v.strip_suffix(')'))
                && (state.skipped.contains(id)
                    || !n
                        .document()
                        .descendants()
                        .any(|d| d.attribute("id") == Some(id) && layer::resource(d)))
            {
                return state.warn(n, format!("omitted subtree using unavailable {k} #{id}"));
            }
        }
        if n.has_tag_name("path") && !n.has_attribute("d") {
            if let Some(first) = n
                .children()
                .find(|c| c.has_tag_name("animate") && c.attribute("attributeName") == Some("d"))
                .and_then(|c| c.attribute("values"))
                .and_then(|v| v.split(';').next())
            {
                state.warn(n, "used first path keyframe as base geometry")?;
                fallback = Some(first)
            } else {
                return state.warn(n, "omitted path without base geometry");
            }
        }
        if n.has_tag_name("use") && reference(n).is_err() {
            return state.warn(n, "omitted unresolved instance");
        }
        if has(ANIM, tag)
            && (n.has_attribute("additive")
                || n.has_attribute("by")
                || n.has_attribute("accumulate"))
        {
            return state.warn(n, "omitted additive animation");
        }
    }
    let text_clip = tag == "text" && clip::lookup(n)?.is_some();
    let marked = has(MARK, tag);
    let skip_filter = state.loose
        && n.attribute("filter").is_some_and(|v| {
            v.strip_prefix("url(#")
                .and_then(|v| v.strip_suffix(')'))
                .is_none_or(|id| {
                    state.skipped.contains(id)
                        || !n
                            .document()
                            .descendants()
                            .any(|d| d.attribute("id") == Some(id) && d.has_tag_name("filter"))
                })
        });
    let cached = !in_defs(n)
        && !gradient::live(n)
        && (n.has_attribute("style")
            || ["stroke", "fill", "clip-path", "mask", "filter"]
                .iter()
                .any(|&k| {
                    !(k == "filter" && skip_filter)
                        && n.attribute(k).is_some_and(|v| v.starts_with("url("))
                }));
    let wrap_fade = (marked || has("image text", tag))
        && (!in_defs(n) || n.ancestors().any(clip::stencil))
        && (n.has_attribute("opacity")
            || n.children()
                .any(|c| c.attribute("attributeName") == Some("opacity")));
    let rigid = (cached || has("image text", tag))
        && (n.has_attribute("transform")
            || n.children()
                .any(|c| c.has_tag_name("animateTransform") || c.has_tag_name("animateMotion")));
    let lift = |c: Xml| {
        (wrap_fade && c.attribute("attributeName") == Some("opacity"))
            || (rigid && (c.has_tag_name("animateTransform") || c.has_tag_name("animateMotion")))
    };
    if wrap_fade || rigid {
        out.push_str("<g");
        if wrap_fade && let Some(v) = n.attribute("opacity") {
            put(out, "opacity", v)
        }
        if rigid && let Some(v) = n.attribute("transform") {
            put(out, "transform", v)
        }
        out.push('>');
        for c in n.children().filter(Xml::is_element).filter(|c| lift(*c)) {
            element(c, out, state, host)?
        }
    }
    if text_clip {
        out.push_str("<g");
        for k in ["clip-path", "mask"] {
            if let Some(v) = n.attribute(k) {
                put(out, k, v)
            }
        }
        out.push('>');
    }
    write!(out, "<{tag}").unwrap();
    if let Some(d) = fallback {
        put(out, "d", d)
    }
    for a in n.attributes() {
        let k = a.name();
        let v = a.value();
        if a.namespace().is_some()
            && !(a.namespace() == Some(XLINK)
                && k == "href"
                && !n
                    .attributes()
                    .any(|a| a.name() == "href" && a.namespace().is_none()))
        {
            state.warn(n, format!("skipped namespaced {k}"))?;
            continue;
        }
        if text_clip && matches!(k, "clip-path" | "mask") {
            continue;
        }
        if skip_filter && k == "filter" {
            state.warn(n, "omitted unsupported filter")?;
            continue;
        }
        if state.loose
            && k == "style"
            && v.starts_with("mix-blend-mode:")
            && (n
                .parent()
                .is_none_or(|p| p.attribute("style") != Some("isolation:isolate"))
                || !has(
                    "multiply screen overlay darken lighten difference exclusion",
                    v.trim_start_matches("mix-blend-mode:"),
                ))
        {
            state.warn(n, "used normal blending")?;
            continue;
        }
        if state.loose
            && has("fill stroke", k)
            && !has(ANIM, tag)
            && !v.starts_with("url(")
            && !v.eq_ignore_ascii_case("currentColor")
            && paint(n, v).is_err()
        {
            state.warn(n, format!("inherited unsupported {k} paint"))?;
            continue;
        }
        if k == "color" {
            current(n, host)?;
            continue;
        }
        if (wrap_fade && k == "opacity") || (rigid && k == "transform") {
            continue;
        }
        if has(ANIM, tag) && k == "attributeType" && has("auto XML CSS", v) {
            continue;
        }
        if state.loose && k == "font-weight" && !has("normal bold 400 700", v) {
            let weight = number(n, v, 1., 1000.)?;
            state.warn(n, "mapped font weight to regular or bold")?;
            put(out, k, if weight >= 600. { "bold" } else { "normal" });
            continue;
        }
        if state.loose && !allowed(tag, k) {
            state.warn(n, format!("ignored unsupported attribute {k}"))?;
            continue;
        }
        if state.loose && tag == "text" && k == "fill" && v.starts_with("url(") {
            state.warn(n, "replaced text paint server with host color")?;
            put(out, k, &current(n, host)?);
            continue;
        }
        if has("fill stroke stop-color", k) && v.eq_ignore_ascii_case("currentColor") {
            put(out, k, &current(n, host)?)
        } else if k == "font-family" {
            let font = v
                .split(',')
                .map(str::trim)
                .find(|s| has("serif sans-serif monospace", s));
            if let Some(font) = font {
                put(out, k, font)
            } else {
                state.warn(n, "used default font family")?
            }
        } else if has("keyTimes keySplines", k) {
            put(out, k, v.trim().strip_suffix(';').unwrap_or(v))
        } else {
            put(out, k, v)
        }
    }
    out.push('>');
    for c in n.children() {
        if state.loose
            && has("linearGradient radialGradient", tag)
            && has(ANIM, c.tag_name().name())
        {
            state.warn(c, "kept initial gradient transform")?;
            continue;
        }
        if state.loose
            && tag == "stop"
            && has(ANIM, c.tag_name().name())
            && (!gradient::supported_stop(n)
                || !has(
                    "stop-opacity stop-color",
                    c.attribute("attributeName").unwrap_or(""),
                ))
        {
            state.warn(n, "kept the initial gradient stop")?;
            continue;
        }
        if c.is_text() {
            out.push_str(&escape(c.text().unwrap()))
        }
        if state.loose
            && has(ANIM, c.tag_name().name())
            && !lift(c)
            && (has("text image", tag) || (cached && clip::lookup(n)?.is_none()))
        {
            state.warn(c, "omitted animation inside static content")?;
            continue;
        }
        if c.is_element() && !lift(c) {
            element(c, out, state, host)?
        }
    }
    write!(out, "</{tag}>").unwrap();
    if text_clip {
        out.push_str("</g>")
    }
    if wrap_fade || rigid {
        out.push_str("</g>")
    }
    if n.attribute("id")
        .is_some_and(|id| state.skipped.contains(id))
    {
        out.truncate(start)
    }
    Ok(())
}
