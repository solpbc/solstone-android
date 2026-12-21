// SPDX-License-Identifier: MIT
// Copyright (c) 2026 sol pbc
mod bridge;
mod parse;
use std::sync::Arc;

const MAX_NODES: usize = 384;
pub type Row = [f32; 24];
type Matrix = [f32; 6];
type Value = [f32; 3];
const ID: Matrix = [1., 0., 0., 1., 0., 0.];

fn concat([a, b, c, d, e, f]: Matrix, [g, h, i, j, k, l]: Matrix) -> Matrix {
    [
        a * g + c * h,
        b * g + d * h,
        a * i + c * j,
        b * i + d * j,
        a * k + c * l + e,
        b * k + d * l + f,
    ]
}
fn rotate([deg, x, y]: Value) -> Matrix {
    let (s, c) = deg.to_radians().sin_cos();
    [c, s, -s, c, x - c * x + s * y, y - s * x - c * y]
}

struct Node {
    offset: Option<[f32; 2]>,
    id: String,
    parent: Option<usize>,
    base: Row,
    pivot: Option<Value>,
    path: Vec<f32>,
    pixels: Vec<u8>,
    text: String,
}
#[derive(PartialEq)]
enum Mode {
    Linear,
    Discrete,
    Spline,
}
#[derive(PartialEq)]
enum Restart {
    Always,
    Inactive,
    Never,
}
enum Target {
    Path(Vec<Vec<f32>>),
    Dash,
    Number,
    Color,
    Rotate,
    Translate,
    Scale,
    Motion,
    SkewX,
    SkewY,
}

fn curve(t: f64, a: f64, b: f64) -> f64 {
    let u = 1. - t;
    3. * u * u * t * a + 3. * u * t * t * b + t * t * t
}
fn ease(x: f64, [a, b, c, d]: [f32; 4]) -> f64 {
    let (mut lo, mut hi) = (0., 1.);
    for _ in 0..22 {
        let mid = (lo + hi) * 0.5;
        if curve(mid, a.into(), c.into()) < x {
            lo = mid
        } else {
            hi = mid
        }
    }
    curve((lo + hi) * 0.5, b.into(), d.into())
}

const FOREVER: i64 = i64::MAX / 2;
struct Track {
    mode: Mode,
    restart: Restart,
    target: Target,
    times: Vec<f64>,
    splines: Vec<[f32; 4]>,
    id: String,
    node: usize,
    slot: usize,
    begin: Option<i64>,
    link: Option<(String, bool, i64)>,
    location: String,
    period: Option<i64>,
    manual: Option<(usize, i64)>,
    dur: i64,
    span: i64,
    active_span: i64,
    freeze: bool,
    values: Vec<Value>,
}
impl Track {
    fn active(&self, age: i64) -> bool {
        age >= 0 && age < self.active_span
    }
    // Use the same transition for capacity checks and accepted input.
    fn trigger(&self, e: &Input, start: &mut Option<i64>, stop: &mut Option<i64>) -> bool {
        match e.change {
            Change::Begin
                if start.is_none_or(|at| match self.restart {
                    Restart::Always => true,
                    Restart::Never => false,
                    Restart::Inactive => stop.is_some() || !self.active(e.at - at),
                }) =>
            {
                *stop = None;
                *start = Some(e.at);
                return true;
            }
            Change::End if stop.is_none() => {
                if let Some(at) = *start
                    && self.active(e.at - at)
                {
                    *stop = Some(e.at - at)
                }
            }
            _ => {}
        }
        false
    }
    fn eval(&self, age: i64, span: i64) -> Option<Value> {
        if age >= span && !self.freeze {
            return None;
        }
        let position = age.min(span) % self.dur;
        if age >= span && position == 0 {
            return self.values.last().copied();
        }
        let phase = position as f64 / self.dur as f64;
        let i = self.times.partition_point(|&v| v <= phase) - 1;
        if self.mode == Mode::Discrete {
            return Some(self.values[i]);
        }
        let mut t = (phase - self.times[i]) / (self.times[i + 1] - self.times[i]);
        if self.mode == Mode::Spline {
            t = ease(t, self.splines[i])
        }
        Some(std::array::from_fn(|j| {
            let a = self.values[i][j];
            if j == 2 && matches!(self.target, Target::Motion) {
                return a;
            }
            a + (self.values[i + 1][j] - a) * t as f32
        }))
    }
    fn apply(&self, r: &mut Row, path: &mut [f32], v: Value) {
        let m = match self.target {
            Target::Path(ref frames) => {
                let a = (v[0] as usize).min(frames.len() - 1);
                let b = (a + 1).min(frames.len() - 1);
                let t = v[0].fract();
                for ((out, x), y) in path.iter_mut().zip(&frames[a]).zip(&frames[b]) {
                    *out = x + (y - x) * t;
                }
                return;
            }
            Target::Dash => {
                r[19..21].copy_from_slice(&v[..2]);
                return;
            }
            Target::Number => {
                r[self.slot] = v[0];
                return;
            }
            Target::Color => {
                r[self.slot] = v[0].round() * 65536. + v[1].round() * 256. + v[2].round();
                return;
            }
            Target::Rotate => rotate(v),
            Target::SkewX => [1., 0., v[0].to_radians().tan(), 1., 0., 0.],
            Target::SkewY => [1., v[0].to_radians().tan(), 0., 1., 0., 0.],
            Target::Motion => {
                let mut m = rotate([v[2], 0., 0.]);
                m[4] = v[0];
                m[5] = v[1];
                m
            }
            Target::Translate => [1., 0., 0., 1., v[0], v[1]],
            Target::Scale => [v[0], 0., 0., v[1], 0., 0.],
        };
        r[..6].copy_from_slice(&m)
    }
    fn next(&self, age: i64) -> Option<i64> {
        if age < 0 {
            return Some(-age);
        }
        if age >= self.span {
            return None;
        }
        if self.mode != Mode::Discrete {
            return Some(0);
        }
        if self.values.len() == 1 {
            return (!self.freeze && self.span < FOREVER).then_some(self.span - age);
        }
        let pos = age % self.dur;
        let phase = pos as f64 / self.dur as f64;
        let next = self
            .times
            .iter()
            .find(|&&v| v > phase)
            .copied()
            .unwrap_or(1.);
        // Test the candidate using eval's division. Multiplication can round
        // an integral key just above its millisecond (0.07 * 100).
        let mut tick = (next * self.dur as f64).floor() as i64;
        if (tick as f64 / self.dur as f64) < next {
            tick += 1;
        }
        Some((tick - pos).max(1).min(self.span - age))
    }
}

fn fit([x, y, w, h]: [f32; 4], width: f32, height: f32, ratio: svgtypes::AspectRatio) -> Matrix {
    use svgtypes::Align::*;
    let (mut a, mut b) = (width / w, height / h);
    if ratio.align != None {
        a = if ratio.slice { a.max(b) } else { a.min(b) };
        b = a;
    }
    let dx = match ratio.align {
        XMinYMin | XMinYMid | XMinYMax => 0.,
        XMaxYMin | XMaxYMid | XMaxYMax => 1.,
        _ => 0.5,
    };
    let dy = match ratio.align {
        XMinYMin | XMidYMin | XMaxYMin => 0.,
        XMinYMax | XMidYMax | XMaxYMax => 1.,
        _ => 0.5,
    };
    [
        a,
        0.,
        0.,
        b,
        (width - a * w) * dx - x * a,
        (height - b * h) * dy - y * b,
    ]
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum LoadMode {
    #[default]
    Strict,
    Loose,
}
#[derive(Debug, Clone, Copy, Default)]
pub struct Options {
    pub mode: LoadMode,
    pub color: u32,
}
#[derive(Default)]
struct Import {
    loose: bool,
    skipped: std::collections::HashSet<String>,
    warnings: Vec<String>,
    title: String,
    description: String,
}
pub struct Scene {
    import: Import,
    ratio: svgtypes::AspectRatio,
    view: [f32; 4],
    nodes: Vec<Node>,
    tracks: Vec<Track>,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Change {
    Begin,
    Rotate(f32),
    FillOpacity(f32),
    StrokeOpacity(f32),
    Scale(f32),
    TranslateX(f32),
    TranslateY(f32),
    Opacity(f32),
    Fill(u32),
    Stroke(u32),
    X(f32),
    Y(f32),
    Radius(f32),
    Width(f32),
    Height(f32),
    StrokeWidth(f32),
    End,
    ScaleLocal(f32),
}
#[derive(Clone, Copy, Debug)]
pub struct Input<'a> {
    pub at: i64,
    pub id: &'a str,
    pub change: Change,
}
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Wake {
    Idle,
    At(i64),
    Continuous,
}

pub struct Player {
    scene: Arc<Scene>,
    base: Vec<Row>,
    frame: Vec<Row>,
    paths: Vec<Vec<f32>>,
    starts: Vec<Option<i64>>,
    stops: Vec<Option<i64>>,
    labels: Vec<(usize, String)>,
    delayed: Vec<(usize, std::collections::VecDeque<i64>)>,
    now: i64,
}
impl Scene {
    pub fn parse(xml: &str) -> Result<Arc<Self>, String> {
        Self::parse_with(xml, Options::default())
    }
    pub fn parse_with(xml: &str, options: Options) -> Result<Arc<Self>, String> {
        // Recovery cannot degrade a drawing already in the strict profile.
        if options.mode == LoadMode::Loose
            && let Ok(scene) = parse::compile(
                xml,
                Options {
                    mode: LoadMode::Strict,
                    ..options
                },
            )
        {
            return Ok(Arc::new(scene));
        }
        parse::compile(xml, options).map(Arc::new)
    }
    pub fn warnings(&self) -> &[String] {
        &self.import.warnings
    }
    pub fn title(&self) -> &str {
        &self.import.title
    }
    pub fn description(&self) -> &str {
        &self.import.description
    }
    pub fn player(self: &Arc<Self>) -> Player {
        let base: Vec<_> = self.nodes.iter().map(|n| n.base).collect();
        Player {
            scene: self.clone(),
            paths: self
                .nodes
                .iter()
                .map(|n| {
                    if n.base[6] == 2. && n.base[23] == 1. {
                        n.path.clone()
                    } else {
                        vec![]
                    }
                })
                .collect(),
            frame: base.clone(),
            base,
            stops: vec![None; self.tracks.len()],
            starts: self.tracks.iter().map(|t| t.begin).collect(),
            labels: self
                .nodes
                .iter()
                .enumerate()
                .filter(|(_, n)| !n.text.is_empty())
                .map(|(i, n)| (i, n.text.clone()))
                .collect(),
            delayed: self
                .tracks
                .iter()
                .enumerate()
                .filter(|(_, t)| t.manual.is_some_and(|(_, delay)| delay > 0))
                .map(|(i, _)| (i, std::collections::VecDeque::with_capacity(64)))
                .collect(),
            now: 0,
        }
    }
    pub fn path(&self, index: usize) -> Option<&[f32]> {
        self.nodes.get(index).map(|n| n.path.as_slice())
    }
    pub fn text(&self, index: usize) -> Option<&str> {
        self.nodes
            .get(index)
            .map(|n| n.text.as_str())
            .filter(|v| !v.is_empty())
    }
    pub fn pixels(&self, index: usize) -> Option<&[u8]> {
        self.nodes
            .get(index)
            .map(|n| n.pixels.as_slice())
            .filter(|p| !p.is_empty())
    }
    pub fn cost(&self) -> (usize, usize, usize) {
        (
            self.nodes.len(),
            self.tracks.len(),
            self.nodes.iter().map(|n| n.path.len()).sum(),
        )
    }
}
pub const MAX_TIME: i64 = 1_000_000_000_000;
impl Player {
    pub fn reset(&mut self) {
        for (r, n) in self.base.iter_mut().zip(&self.scene.nodes) {
            *r = n.base
        }
        for (s, t) in self.starts.iter_mut().zip(&self.scene.tracks) {
            *s = t.begin
        }
        for (path, n) in self.paths.iter_mut().zip(&self.scene.nodes) {
            if !path.is_empty() {
                path.copy_from_slice(&n.path)
            }
        }
        self.frame.copy_from_slice(&self.base);
        for (i, text) in &mut self.labels {
            text.clone_from(&self.scene.nodes[*i].text)
        }
        for (_, pending) in &mut self.delayed {
            pending.clear()
        }
        self.stops.fill(None);
        self.now = 0
    }
    pub fn path(&self, index: usize) -> Option<&[f32]> {
        let p = self.paths.get(index)?;
        if p.is_empty() {
            self.scene.path(index)
        } else {
            Some(p)
        }
    }
    pub fn text(&self, index: usize) -> Option<&str> {
        self.labels
            .iter()
            .find(|(i, _)| *i == index)
            .map(|(_, text)| text.as_str())
    }
    /// Replace a label immediately. This is independent of the timed input queue.
    pub fn set_text(&mut self, id: &str, value: &str) -> Result<usize, &'static str> {
        if id.is_empty()
            || value.len() > 512
            || value.chars().count() > 128
            || value
                .chars()
                .any(|c| c.is_control() || matches!(c, '\u{2028}' | '\u{2029}'))
        {
            return Err("expected a named label and up to 128 single-line characters");
        }
        let (i, text) = self
            .labels
            .iter_mut()
            .find(|(i, _)| self.scene.nodes[*i].id == id)
            .ok_or("unknown text id")?;
        text.clear();
        text.push_str(value);
        Ok(*i)
    }
    pub fn rows(&self) -> &[Row] {
        &self.frame
    }
    fn resolve(&self, e: Input) -> Result<usize, &'static str> {
        if e.id.is_empty() {
            return Err("missing id");
        }
        if matches!(e.change, Change::Begin | Change::End) {
            return self
                .scene
                .tracks
                .iter()
                .position(|t| t.id == e.id && t.begin.is_none() && t.manual.is_none())
                .ok_or("expected manual animation id");
        }
        let i = self
            .scene
            .nodes
            .iter()
            .position(|n| n.id == e.id)
            .ok_or("unknown shape or group id")?;
        let n = &self.scene.nodes[i];
        let kind = n.base[6] as u8;
        let mark = (1..=4).contains(&kind);
        let slot = match e.change {
            Change::Scale(v) | Change::ScaleLocal(v)
                if kind == 0 && n.base[9] == 0. && v.abs() <= 8. =>
            {
                0
            }
            Change::TranslateX(v) | Change::TranslateY(v)
                if kind == 0 && n.base[9] == 0. && v.abs() <= 8192. =>
            {
                0
            }
            Change::Opacity(v) if kind == 0 && (0.0..=1.).contains(&v) => 7,
            Change::X(v) if matches!(kind, 1 | 3 | 4 | 6) && v.abs() <= 8192. => 7,
            Change::Y(v) if matches!(kind, 1 | 3 | 4 | 6) && v.abs() <= 8192. => 8,
            Change::Radius(v) if kind == 1 && (0.0..=8192.).contains(&v) => 9,
            Change::Width(v) if kind == 4 && (0.0..=8192.).contains(&v) => 9,
            Change::Height(v) if kind == 4 && (0.0..=8192.).contains(&v) => 10,
            Change::Fill(v) if kind == 11 && v <= 0xffffff => {
                if self
                    .scene
                    .tracks
                    .iter()
                    .any(|t| t.slot == 11 && (i + 1..n.base[23] as usize).contains(&t.node))
                {
                    return Err("gradient stop color already animated");
                }
                return Ok(i);
            }
            Change::Fill(v) if (mark || kind == 6 || kind == 12) && v <= 0xffffff => 11,
            Change::Stroke(v) if mark && v <= 0xffffff => 13,
            Change::StrokeWidth(v) if mark && (0.0..=256.).contains(&v) => 15,
            Change::Rotate(a) if n.pivot.is_some() && a.abs() <= 36000. => 0,
            Change::FillOpacity(v)
                if (mark || kind == 6 || kind == 12) && (0.0..=1.).contains(&v) =>
            {
                12
            }
            Change::StrokeOpacity(v) if mark && (0.0..=1.).contains(&v) => 14,
            _ => return Err("incompatible base property or value out of range"),
        };
        if self
            .scene
            .tracks
            .iter()
            .any(|t| t.node == i && t.slot == slot)
        {
            return Err("property already animated");
        }
        Ok(i)
    }
    pub fn advance(
        &mut self,
        time: i64,
        width: f32,
        height: f32,
        batch: &[Input],
    ) -> Result<Wake, &'static str> {
        if time < self.now || time > MAX_TIME {
            return Err("reset before seeking back or reduce time");
        }
        if ![width, height].iter().all(|&x| x > 0. && x <= 8192.) {
            return Err("invalid viewport");
        }
        let mut ids = [0; 64];
        if batch.len() > ids.len() {
            return Err("split batches above 64 inputs");
        }
        let mut prev = self.now;
        for (e, dest) in batch.iter().zip(&mut ids) {
            if e.at < prev || e.at > time {
                return Err("expected ordered events within this frame");
            }
            *dest = self.resolve(*e)?;
            prev = e.at
        }
        // Validate before touching either the pending clocks or the pose.
        // Only accepted starts reserve a place in a delayed queue.
        for (j, pending) in &self.delayed {
            let (source, delay) = self.scene.tracks[*j].manual.unwrap();
            if pending.len() + batch.len() > 64 {
                let future = pending.iter().filter(|&&at| at > time).count();
                let (mut start, mut stop) = (self.starts[source], self.stops[source]);
                let mut added = 0;
                for (e, i) in batch.iter().zip(ids) {
                    if i == source
                        && self.scene.tracks[source].trigger(e, &mut start, &mut stop)
                        && e.at + delay > time
                    {
                        added += 1;
                    }
                }
                if future + added > 64 {
                    return Err("too many outstanding delayed starts");
                }
            }
        }
        for (j, pending) in &mut self.delayed {
            while pending.front().is_some_and(|&start| start <= time) {
                self.starts[*j] = pending.pop_front()
            }
        }
        for (e, i) in batch.iter().zip(ids) {
            match e.change {
                Change::Begin | Change::End => {
                    if self.scene.tracks[i].trigger(e, &mut self.starts[i], &mut self.stops[i]) {
                        for (j, child) in self.scene.tracks.iter().enumerate() {
                            if child.manual == Some((i, 0)) {
                                self.starts[j] = Some(e.at)
                            }
                        }
                        for (j, pending) in &mut self.delayed {
                            let (source, delay) = self.scene.tracks[*j].manual.unwrap();
                            if source == i {
                                let start = e.at + delay;
                                if start <= time {
                                    self.starts[*j] = Some(start)
                                } else {
                                    pending.push_back(start)
                                }
                            }
                        }
                    }
                }
                Change::Scale(v) => self.base[i][..6].copy_from_slice(&[v, 0., 0., v, 0., 0.]),
                Change::ScaleLocal(v) => self.base[i][..4].copy_from_slice(&[v, 0., 0., v]),
                Change::TranslateX(v) => self.base[i][4] = v,
                Change::TranslateY(v) => self.base[i][5] = v,
                Change::X(v) | Change::Opacity(v) => self.base[i][7] = v,
                Change::Y(v) => self.base[i][8] = v,
                Change::Radius(v) | Change::Width(v) => self.base[i][9] = v,
                Change::Height(v) => self.base[i][10] = v,
                Change::StrokeWidth(v) => self.base[i][15] = v,
                Change::Fill(v) if self.base[i][6] == 11. => {
                    let end = self.base[i][23] as usize;
                    for stop in &mut self.base[i + 1..end] {
                        stop[11] = v as f32
                    }
                }
                Change::Fill(v) => self.base[i][11] = v as f32,
                Change::Stroke(v) => self.base[i][13] = v as f32,
                Change::Rotate(angle) => {
                    let [_, x, y] = self.scene.nodes[i].pivot.unwrap();
                    self.base[i][..6].copy_from_slice(&rotate([angle, x, y]))
                }
                Change::FillOpacity(v) => self.base[i][12] = v,
                Change::StrokeOpacity(v) => self.base[i][14] = v,
            }
        }
        self.now = time;
        self.frame.copy_from_slice(&self.base);
        let mut wake = self
            .delayed
            .iter()
            .filter_map(|(_, q)| q.front().copied())
            .min()
            .map_or(Wake::Idle, Wake::At);
        for ((t, start), stop) in self.scene.tracks.iter().zip(&self.starts).zip(&self.stops) {
            let Some(start) = *start else { continue };
            let mut age = time - start;
            if age >= 0
                && let Some(period) = t.period
            {
                age %= period;
                let next = time + period - age;
                if wake == Wake::Idle || matches!(wake,Wake::At(before) if next<before) {
                    wake = Wake::At(next);
                }
            }
            if matches!(t.target, Target::Path(_)) {
                self.paths[t.node].copy_from_slice(&self.scene.nodes[t.node].path);
            }
            if let Some(last) = *stop {
                if t.freeze
                    && last > 0
                    && let Some(value) = t.eval(last, t.span.min(last))
                {
                    t.apply(&mut self.frame[t.node], &mut self.paths[t.node], value)
                }
                continue;
            }
            if let Some(delay) = t.next(age) {
                if delay == 0 {
                    wake = Wake::Continuous
                } else if wake == Wake::Idle || matches!(wake,Wake::At(before) if time+delay<before)
                {
                    wake = Wake::At(time + delay)
                }
            }
            if age >= 0
                && let Some(value) = t.eval(age, t.span)
            {
                t.apply(&mut self.frame[t.node], &mut self.paths[t.node], value)
            }
        }
        let viewport = fit(self.scene.view, width, height, self.scene.ratio);
        for (i, n) in self.scene.nodes.iter().enumerate() {
            let parent = n
                .parent
                .map_or(viewport, |p| self.frame[p][..6].try_into().unwrap());
            let mut local = self.frame[i][..6].try_into().unwrap();
            if let Some([x, y]) = n.offset {
                local = concat(local, [1., 0., 0., 1., x, y])
            }
            self.frame[i][..6].copy_from_slice(&concat(parent, local))
        }
        Ok(wake)
    }
}
