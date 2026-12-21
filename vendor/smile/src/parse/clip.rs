// SPDX-License-Identifier: MIT
// Copyright (c) 2026 sol pbc
//! A single moving cutout uses native geometric clipping. An opaque white
//! mask also needs its explicit user-space mask region before that clip.
use super::*;

pub(super) fn dynamic(n: Xml) -> bool {
    (n.has_tag_name("clipPath") || n.has_tag_name("mask"))
        && n.descendants()
            .any(|c| c.has_tag_name("animate") || c.has_tag_name("set"))
}
pub(super) fn shape<'a, 'b>(n: Xml<'a, 'b>) -> Res<Xml<'a, 'b>> {
    let mask = n.has_tag_name("mask");
    attr(n, "id")?;
    if mask {
        attrs(n, "maskUnits x y width height")?;
        if n.attribute("maskUnits") != Some("userSpaceOnUse") {
            return Err(err(n, "expected userSpaceOnUse on a moving mask"));
        }
        for k in ["x", "y", "width", "height"] {
            number(
                n,
                attr(n, k)?,
                if matches!(k, "x" | "y") { -8192. } else { 0. },
                8192.,
            )?;
        }
    } else {
        attrs(n, "")?
    }
    let mut children = n.children().filter(Xml::is_element);
    let c = children.next().ok_or_else(|| err(n, "missing cutout"))?;
    if children.next().is_some() || !(c.has_tag_name("rect") || c.has_tag_name("circle")) {
        return Err(err(n, "use one rectangle or circle for a moving cutout"));
    }
    let allowed = if c.has_tag_name("rect") {
        "x y width height"
    } else {
        "cx cy r"
    };
    attrs(c, &format!("{allowed} fill"))?;
    if c.attribute("fill").is_some_and(|v| v.starts_with("url(")) {
        return Err(err(c, "use a solid fill for cutout geometry"));
    }
    if mask && paint(c, attr(c, "fill")?)? != 0xffffff as f32 {
        return Err(err(c, "moving masks require opaque white"));
    }
    if c.children().filter(Xml::is_element).any(|v| {
        !(v.has_tag_name("animate") || v.has_tag_name("set"))
            || !allowed
                .split_whitespace()
                .any(|k| Some(k) == v.attribute("attributeName"))
            || v.attribute("begin") == Some("indefinite")
    }) {
        return Err(err(c, "only clocked cutout geometry is supported"));
    }
    Ok(c)
}
pub(super) fn lookup<'a, 'b>(n: Xml<'a, 'b>) -> Res<Option<Xml<'a, 'b>>> {
    for (key, tag) in [("clip-path", "clipPath"), ("mask", "mask")] {
        if let Some(id) = n
            .attribute(key)
            .and_then(|v| v.strip_prefix("url(#"))
            .and_then(|v| v.strip_suffix(')'))
            && let Some(def) = n.document().descendants().find(|c| {
                c.attribute("id") == Some(id)
                    && (dynamic(*c)
                        || (c.has_tag_name("clipPath")
                            && shape(*c).is_ok()
                            && (n.has_tag_name("text") || n.has_tag_name("g"))
                            && n.descendants().any(|d| d.has_tag_name("text"))))
            })
        {
            if !def.has_tag_name(tag)
                || !def.parent().is_some_and(|c| c.has_tag_name("defs"))
                || in_defs(n)
                || n.has_attribute("transform")
                || n.has_attribute("filter")
                || n.has_attribute("style")
                || (n.has_attribute("mask") && n.has_attribute("clip-path"))
                || n.children()
                    .any(|c| c.has_tag_name("animateTransform") || c.has_tag_name("animateMotion"))
            {
                return Err(err(n, "use a separate group for a moving cutout"));
            }
            return Ok(Some(def));
        }
    }
    Ok(None)
}

impl Scene {
    pub(super) fn clipped(
        &mut self,
        n: Xml,
        parent: Option<usize>,
        depth: usize,
        def: Xml,
    ) -> Res<()> {
        let c = shape(def)?;
        let first = self.nodes.len();
        let mut ancestor = parent;
        if def.has_tag_name("mask") {
            let mut base = [0.; 24];
            base[..6].copy_from_slice(&ID);
            base[6] = 7.;
            for (j, k) in ["x", "y", "width", "height"].into_iter().enumerate() {
                base[7 + j] = number(def, attr(def, k)?, -8192., 8192.)?;
            }
            self.nodes.push(Node {
                offset: None,
                base,
                parent,
                id: String::new(),
                pivot: None,
                path: vec![],
                pixels: vec![],
                text: String::new(),
            });
            ancestor = Some(first);
        }
        let i = self.nodes.len();
        self.visit(c, ancestor, depth + 1)?;
        if self.nodes.len() != i + 1 || !matches!(self.nodes[i].base[6] as i32, 1 | 4) {
            return Err(err(c, "expected a single cutout shape"));
        }
        self.nodes[i].base[6] = if c.has_tag_name("rect") { 7. } else { 8. };
        let mut inherited = [0.; 24];
        inherited[11..16].copy_from_slice(&[0., 1., -1., 1., 1.]);
        inherited[22] = 4.;
        if let Some(p) = parent {
            inherited = self.nodes[p].base
        }
        for row in &mut self.nodes[first..] {
            row.base[11..23].copy_from_slice(&inherited[11..23])
        }
        self.vector(n, Some(i), depth + 1, true)?;
        let end = self.nodes.len();
        for row in &mut self.nodes[first..=i] {
            row.base[23] = end as f32
        }
        Ok(())
    }
}

// An opaque solid rectangle tinted through a black-and-white mask can be
// composited directly in an isolated layer. White adds ink, black removes
// it. An eraser inside a translucent subgroup would break that equivalence.
pub(super) fn stencil(n: Xml) -> bool {
    dynamic(n) && n.has_tag_name("mask") && !n.has_attribute("maskUnits")
}
pub(super) fn check_stencil(n: Xml) -> Res<()> {
    attrs(n, "")?;
    attr(n, "id")?;
    if n.descendants().filter(Xml::is_element).count() > 64 {
        return Err(err(n, "budget: over 64 stencil elements"));
    }
    for c in n.descendants().skip(1).filter(Xml::is_element) {
        let name = c.tag_name().name();
        if !matches!(
            name,
            "circle"
                | "rect"
                | "ellipse"
                | "path"
                | "polygon"
                | "polyline"
                | "line"
                | "g"
                | "animate"
                | "animateTransform"
                | "set"
        ) || layer::needed(c)
            || c.has_attribute("id")
            || c.attribute("begin") == Some("indefinite")
            || matches!(c.attribute("attributeName"), Some("stroke" | "fill"))
        {
            return Err(err(c, "unsupported moving mask content"));
        }
    }
    Ok(())
}
impl Scene {
    pub(super) fn draw_stencil(
        &mut self,
        n: Xml,
        parent: Option<usize>,
        depth: usize,
        def: Xml,
    ) -> Res<()> {
        check_stencil(def)?;
        let [x, y, w, h] = self.view;
        let rect = if n.has_tag_name("path") {
            attrs(n, "d fill mask")?;
            path(n, attr(n, "d")?)? == [0., x, y, 1., x + w, y, 1., x + w, y + h, 1., x, y + h, 4.]
        } else if n.has_tag_name("rect") {
            attrs(n, "x y width height fill mask")?;
            ["x", "y", "width", "height"]
                .into_iter()
                .zip(self.view)
                .all(|(k, v)| number(n, n.attribute(k).unwrap_or("0"), -8192., 8192.) == Ok(v))
        } else {
            false
        };
        let ink = if let Some(value) = n.attribute("fill") {
            paint(n, value)?
        } else {
            parent.map_or(0., |i| self.nodes[i].base[11])
        };
        if !rect
            || ink < 0.
            || n.children().any(|c| c.is_element())
            || parent.is_some_and(|i| self.nodes[i].base[13] >= 0. || self.nodes[i].base[12] != 1.)
        {
            return Err(err(n, "use solid viewBox rectangle with a moving stencil"));
        }
        self.stencil_nodes(def, parent, depth, ink)
    }
    pub(super) fn stencil_nodes(
        &mut self,
        def: Xml,
        parent: Option<usize>,
        depth: usize,
        ink: f32,
    ) -> Res<()> {
        if self.nodes.iter().filter(|n| n.base[6] == 9.).count() >= 4 {
            return Err(err(def, "budget: four moving stencils"));
        }
        let first = self.nodes.len();
        let mut base = [0.; 24];
        base[..6].copy_from_slice(&ID);
        base[6] = 9.;
        base[7..11].copy_from_slice(&self.view);
        base[11..16].copy_from_slice(&[0., 1., -1., 1., 1.]);
        base[22] = 4.;
        self.nodes.push(Node {
            offset: None,
            id: String::new(),
            parent,
            base,
            path: vec![],
            pixels: vec![],
            text: String::new(),
            pivot: None,
        });
        for c in def.children().filter(Xml::is_element) {
            self.visit(c, Some(first), depth + 1)?;
        }
        let end = self.nodes.len();
        self.nodes[first].base[23] = end as f32;
        let mut erase_until = 0;
        for i in first + 1..end {
            if self.nodes[i].base[6] == 0. {
                let stop = self.nodes[i].base[23] as usize;
                if i >= erase_until
                    && (self.nodes[i].base[7] != 1.
                        || self.tracks.iter().any(|t| t.node == i && t.slot == 7))
                {
                    let mut black = false;
                    let mut white = false;
                    for node in self.nodes[i + 1..stop].iter().filter(|n| n.base[6] != 0.) {
                        for c in [node.base[11], node.base[13]] {
                            black |= c == 0.;
                            white |= c > 0.;
                        }
                    }
                    if black && white {
                        return Err(err(def, "mixed ink and erasure inside fading group"));
                    }
                    if black {
                        self.nodes[i].base[6] = 10.;
                        erase_until = stop;
                    }
                }
                continue;
            }
            for j in [11, 13] {
                let color = self.nodes[i].base[j];
                self.nodes[i].base[j] = if color == 0. {
                    if i < erase_until { 0. } else { -2. }
                } else if color == 0xffffff as f32 {
                    ink
                } else if color == -1. {
                    -1.
                } else {
                    return Err(err(def, "use black and white mask paints"));
                }
            }
        }
        Ok(())
    }
}
