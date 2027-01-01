// SPDX-License-Identifier: GPL-3.0-or-later
//! Una página como lista de trazos y letras, que sale igual en SVG y en PDF. Medidas en puntos: 72 por pulgada.

use chrono::{DateTime, Datelike, Timelike};
use krilla::color::rgb;
use krilla::geom::{Path as PdfPath, PathBuilder, Point};
use krilla::metadata::Metadata;
use krilla::num::NormalizedF32;
use krilla::page::PageSettings;
use krilla::paint::{Fill, FillRule, LineCap, LineJoin, Stroke};
use krilla::text::{Font, TextDirection};
use krilla::Document;
use std::fmt::Write;

/// A4.
pub const WIDTH: f32 = 595.0;
pub const HEIGHT: f32 = 842.0;

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Color(pub u8, pub u8, pub u8, pub f32);

impl Color {
    pub const fn hex(rgb: u32) -> Self {
        Self((rgb >> 16) as u8, (rgb >> 8) as u8, rgb as u8, 1.0)
    }

    pub const fn alpha(self, alpha: f32) -> Self {
        Self(self.0, self.1, self.2, alpha)
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Face {
    Body,
    Strong,
    Display,
    Bold,
}

const FACES: [Face; 4] = [Face::Body, Face::Strong, Face::Display, Face::Bold];

impl Face {
    fn file(self) -> &'static [u8] {
        match self {
            Self::Body => include_bytes!("../fonts/figtree_400.ttf"),
            Self::Strong => include_bytes!("../fonts/figtree_600.ttf"),
            Self::Display => include_bytes!("../fonts/gabarito_600.ttf"),
            Self::Bold => include_bytes!("../fonts/gabarito_700.ttf"),
        }
    }

    fn css(self) -> &'static str {
        match self {
            Self::Body => "font-family=\"'Figtree Variable',Figtree,sans-serif\" font-weight=\"400\"",
            Self::Strong => "font-family=\"'Figtree Variable',Figtree,sans-serif\" font-weight=\"600\"",
            Self::Display => "font-family=\"'Gabarito Variable',Gabarito,sans-serif\" font-weight=\"600\"",
            Self::Bold => "font-family=\"'Gabarito Variable',Gabarito,sans-serif\" font-weight=\"700\"",
        }
    }
}

/// Ancho del texto, con las mismas reglas con que lo escribe el PDF.
pub fn measure(text: &str, size: f32, face: Face) -> f32 {
    let font = rustybuzz::Face::from_slice(face.file(), 0).expect("la fuente viene dentro");
    let mut buffer = rustybuzz::UnicodeBuffer::new();
    buffer.push_str(text);
    let shaped = rustybuzz::shape(&font, &[], buffer);
    shaped.glyph_positions().iter().map(|p| p.x_advance as f32).sum::<f32>() * size / font.units_per_em() as f32
}

/// Si las cuatro fuentes tienen todas sus letras. Para las pruebas.
#[cfg(test)]
pub fn covers(text: &str) -> bool {
    FACES.iter().all(|face| {
        let font = rustybuzz::ttf_parser::Face::parse(face.file(), 0).expect("la fuente viene dentro");
        text.chars().all(|c| font.glyph_index(c).is_some())
    })
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Align {
    Left,
    Center,
    Right,
}

#[derive(Clone, Copy, Debug)]
enum Step {
    Move(f32, f32),
    Line(f32, f32),
    Cubic(f32, f32, f32, f32, f32, f32),
    Close,
}

#[derive(Clone, Debug, Default)]
pub struct Shape(Vec<Step>);

impl Shape {
    pub fn is_empty(&self) -> bool {
        self.0.is_empty()
    }

    pub fn to(mut self, x: f32, y: f32) -> Self {
        self.0.push(if self.0.is_empty() { Step::Move(x, y) } else { Step::Line(x, y) });
        self
    }

    pub fn closed(mut self) -> Self {
        self.0.push(Step::Close);
        self
    }

    pub fn round(x: f32, y: f32, w: f32, h: f32, r: f32) -> Self {
        let r = r.min(w / 2.0).min(h / 2.0);
        // Un cuarto de círculo con una cúbica
        let k = r * 0.447_7;
        let (right, bottom) = (x + w, y + h);
        Self(vec![
            Step::Move(x + r, y),
            Step::Line(right - r, y),
            Step::Cubic(right - k, y, right, y + k, right, y + r),
            Step::Line(right, bottom - r),
            Step::Cubic(right, bottom - k, right - k, bottom, right - r, bottom),
            Step::Line(x + r, bottom),
            Step::Cubic(x + k, bottom, x, bottom - k, x, bottom - r),
            Step::Line(x, y + r),
            Step::Cubic(x, y + k, x + k, y, x + r, y),
            Step::Close,
        ])
    }

    /// Una curva que pasa por todos los puntos sin inventar picos ni valles.
    pub fn smooth(&mut self, points: &[(f32, f32)]) {
        self.curve(points, true);
    }

    /// La banda entre dos curvas con las mismas horas.
    pub fn band(&mut self, top: &[(f32, f32)], bottom: &[(f32, f32)]) {
        let back: Vec<(f32, f32)> = bottom.iter().rev().copied().collect();
        self.curve(top, true);
        self.curve(&back, false);
        self.0.push(Step::Close);
    }

    fn curve(&mut self, points: &[(f32, f32)], start: bool) {
        let Some(&(x, y)) = points.first() else { return };
        self.0.push(if start { Step::Move(x, y) } else { Step::Line(x, y) });
        if points.len() == 1 {
            self.0.push(Step::Line(x + 0.01, y));
            return;
        }
        let slopes = slopes(points);
        for i in 1..points.len() {
            let ((x0, y0), (x1, y1)) = (points[i - 1], points[i]);
            let h = (x1 - x0) / 3.0;
            self.0.push(Step::Cubic(x0 + h, y0 + slopes[i - 1] * h, x1 - h, y1 - slopes[i] * h, x1, y1));
        }
    }

    /// Un trazo de SVG con órdenes absolutas M, L, H, V, Q y Z: así viene el logotipo.
    pub fn parse(data: &str, scale: f32, dx: f32, dy: f32) -> Self {
        let mut steps = Vec::new();
        let (mut x, mut y) = (0.0f32, 0.0f32);
        let commands = data.char_indices().filter(|(_, c)| c.is_ascii_alphabetic()).collect::<Vec<_>>();
        for (i, (at, command)) in commands.iter().enumerate() {
            let end = commands.get(i + 1).map_or(data.len(), |(next, _)| *next);
            let numbers: Vec<f32> = data[at + 1..end].split([' ', ',']).filter_map(|n| n.parse().ok()).collect();
            let mut line = |x: f32, y: f32| steps.push(Step::Line(x * scale + dx, y * scale + dy));
            match command {
                'M' => {
                    for (k, p) in numbers.chunks_exact(2).enumerate() {
                        (x, y) = (p[0], p[1]);
                        let (px, py) = (x * scale + dx, y * scale + dy);
                        steps.push(if k == 0 { Step::Move(px, py) } else { Step::Line(px, py) });
                    }
                }
                'L' => numbers.chunks_exact(2).for_each(|p| {
                    (x, y) = (p[0], p[1]);
                    line(x, y);
                }),
                'H' => numbers.iter().for_each(|n| {
                    x = *n;
                    line(x, y);
                }),
                'V' => numbers.iter().for_each(|n| {
                    y = *n;
                    line(x, y);
                }),
                'C' => {
                    for p in numbers.chunks_exact(6) {
                        let q: [f32; 6] = std::array::from_fn(|k| p[k] * scale + if k % 2 == 0 { dx } else { dy });
                        steps.push(Step::Cubic(q[0], q[1], q[2], q[3], q[4], q[5]));
                        (x, y) = (p[4], p[5]);
                    }
                }
                'Q' => {
                    for p in numbers.chunks_exact(4) {
                        let near = |from: f32, to: f32| from + (to - from) * 2.0 / 3.0;
                        let (x1, y1, x2, y2) = (near(x, p[0]), near(y, p[1]), near(p[2], p[0]), near(p[3], p[1]));
                        (x, y) = (p[2], p[3]);
                        steps.push(Step::Cubic(x1 * scale + dx, y1 * scale + dy, x2 * scale + dx, y2 * scale + dy, x * scale + dx, y * scale + dy));
                    }
                }
                'Z' => steps.push(Step::Close),
                _ => debug_assert!(false, "orden sin traducir: {command}"),
            }
        }
        Self(steps)
    }
}

fn slopes(points: &[(f32, f32)]) -> Vec<f32> {
    let d: Vec<f32> = points
        .windows(2)
        .map(|p| {
            let width = p[1].0 - p[0].0;
            // Hacia atrás también sirve: el borde de abajo de una banda se recorre al revés
            (p[1].1 - p[0].1) / if width.abs() < 0.001 { 0.001f32.copysign(width) } else { width }
        })
        .collect();
    (0..points.len())
        .map(|i| match i {
            0 => d[0],
            i if i == d.len() => d[i - 1],
            i if d[i - 1] * d[i] <= 0.0 => 0.0,
            i => 2.0 * d[i - 1] * d[i] / (d[i - 1] + d[i]),
        })
        .collect()
}

#[derive(Clone, Debug)]
enum Op {
    Fill(Shape, Color),
    Stroke(Shape, Color, f32),
    Text { text: String, x: f32, y: f32, size: f32, face: Face, color: Color, align: Align, width: f32 },
    Clip(Shape),
    Unclip,
}

#[derive(Clone, Debug, Default)]
pub struct Scene(Vec<Op>);

impl Scene {
    pub fn fill(&mut self, shape: Shape, color: Color) {
        if !shape.is_empty() {
            self.0.push(Op::Fill(shape, color));
        }
    }

    pub fn stroke(&mut self, shape: Shape, color: Color, width: f32) {
        if !shape.is_empty() {
            self.0.push(Op::Stroke(shape, color, width));
        }
    }

    pub fn rect(&mut self, x: f32, y: f32, w: f32, h: f32, color: Color) {
        if w > 0.0 && h > 0.0 {
            self.fill(Shape::default().to(x, y).to(x + w, y).to(x + w, y + h).to(x, y + h).closed(), color);
        }
    }

    pub fn dot(&mut self, x: f32, y: f32, r: f32, color: Color) {
        self.fill(Shape::round(x - r, y - r, 2.0 * r, 2.0 * r, r), color);
    }

    pub fn clip(&mut self, shape: Shape, draw: impl FnOnce(&mut Self)) {
        self.0.push(Op::Clip(shape));
        draw(self);
        self.0.push(Op::Unclip);
    }

    /// Escribe en una línea y devuelve lo que ocupa. Si no cabe en `room`, se achica un poco y, si aún no, se corta.
    #[allow(clippy::too_many_arguments)]
    pub fn write(&mut self, text: &str, x: f32, y: f32, size: f32, face: Face, color: Color, align: Align, room: f32) -> f32 {
        let mut text = text.to_string();
        let mut size = size;
        let mut width = measure(&text, size, face);
        if width > room {
            let smaller = size * (room / width).max(0.8);
            width *= smaller / size;
            size = smaller;
        }
        while width > room + 0.1 && text.chars().count() > 2 {
            text = text.trim_end_matches('…').trim_end().to_string();
            text.pop();
            text.push('…');
            width = measure(&text, size, face);
        }
        self.0.push(Op::Text { text, x, y, size, face, color, align, width });
        width
    }

    /// Lo que dicen las letras, en orden. Para las pruebas.
    #[cfg(test)]
    pub fn texts(&self) -> Vec<(&str, f32, f32, f32, f32)> {
        self.0
            .iter()
            .filter_map(|op| match op {
                Op::Text { text, x, y, size, align, width, .. } => Some((text.as_str(), start(*x, *width, *align), *y, *width, *size)),
                _ => None,
            })
            .collect()
    }
}

fn start(x: f32, width: f32, align: Align) -> f32 {
    match align {
        Align::Left => x,
        Align::Center => x - width / 2.0,
        Align::Right => x - width,
    }
}

// --- SVG

fn number(out: &mut String, value: f32) {
    let rounded = (value * 100.0).round() / 100.0;
    let _ = write!(out, "{rounded}");
}

fn path(shape: &Shape) -> String {
    let mut out = String::new();
    let mut put = |command: char, numbers: &[f32]| {
        out.push(command);
        for (i, n) in numbers.iter().enumerate() {
            if i > 0 {
                out.push(' ');
            }
            number(&mut out, *n);
        }
    };
    for step in &shape.0 {
        match *step {
            Step::Move(x, y) => put('M', &[x, y]),
            Step::Line(x, y) => put('L', &[x, y]),
            Step::Cubic(a, b, c, d, x, y) => put('C', &[a, b, c, d, x, y]),
            Step::Close => put('Z', &[]),
        }
    }
    out
}

fn escape(text: &str) -> String {
    // Varios espacios seguidos se verían como uno
    text.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;").replace('"', "&quot;").replace("  ", "\u{a0}\u{a0}")
}

pub fn svg(scene: &Scene, label: &str) -> String {
    let paint = |c: &Color| {
        let mut out = format!("\"#{:02x}{:02x}{:02x}\"", c.0, c.1, c.2);
        if c.3 < 1.0 {
            let _ = write!(out, " opacity=\"{}\"", c.3);
        }
        out
    };
    let mut out = format!("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 {WIDTH} {HEIGHT}\" role=\"group\" aria-label=\"{}\"><rect width=\"{WIDTH}\" height=\"{HEIGHT}\" fill=\"#fff\"/>", escape(label));
    // Varias páginas comparten documento: los nombres de los recortes no pueden repetirse
    let prefix: String = label.chars().filter(char::is_ascii_alphanumeric).collect();
    let mut clips = 0;
    for op in &scene.0 {
        let _ = match op {
            Op::Fill(shape, color) => write!(out, "<path d=\"{}\" fill={}/>", path(shape), paint(color)),
            Op::Stroke(shape, color, width) => write!(
                out,
                "<path d=\"{}\" fill=\"none\" stroke={} stroke-width=\"{width}\" stroke-linecap=\"round\" stroke-linejoin=\"round\"/>",
                path(shape),
                paint(color)
            ),
            Op::Text { text, x, y, size, face, color, align, .. } => {
                let anchor = match align {
                    Align::Left => "",
                    Align::Center => " text-anchor=\"middle\"",
                    Align::Right => " text-anchor=\"end\"",
                };
                write!(out, "<text x=\"{x:.2}\" y=\"{y:.2}\" font-size=\"{size:.2}\" {}{anchor} fill={}>{}</text>", face.css(), paint(color), escape(text))
            }
            Op::Clip(shape) => {
                clips += 1;
                write!(out, "<clipPath id=\"{prefix}c{clips}\"><path d=\"{}\"/></clipPath><g clip-path=\"url(#{prefix}c{clips})\">", path(shape))
            }
            Op::Unclip => write!(out, "</g>"),
        };
    }
    out.push_str("</svg>");
    out
}

// --- PDF

fn pdf_path(shape: &Shape) -> Option<PdfPath> {
    let mut builder = PathBuilder::new();
    for step in &shape.0 {
        match *step {
            Step::Move(x, y) => builder.move_to(x, y),
            Step::Line(x, y) => builder.line_to(x, y),
            Step::Cubic(a, b, c, d, x, y) => builder.cubic_to(a, b, c, d, x, y),
            Step::Close => builder.close(),
        }
    }
    builder.finish()
}

fn opacity(color: &Color) -> NormalizedF32 {
    NormalizedF32::new(color.3).unwrap_or(NormalizedF32::ONE)
}

fn pdf_fill(color: &Color) -> Fill {
    Fill { paint: rgb::Color::new(color.0, color.1, color.2).into(), opacity: opacity(color), rule: FillRule::NonZero }
}

/// `created` es la hora del reloj local, en milisegundos.
pub fn pdf(pages: &[Scene], title: &str, language: &str, created: i64) -> Result<Vec<u8>, String> {
    let fonts = FACES.map(|face| Font::new(face.file().to_vec().into(), 0).expect("la fuente viene dentro"));
    let mut document = Document::new();
    let mut metadata = Metadata::new().title(title.into()).language(language.into()).creator("Nivela".into());
    if let Some(t) = DateTime::from_timestamp_millis(created) {
        let date = krilla::metadata::DateTime::new(t.year() as u16).month(t.month() as u8).day(t.day() as u8);
        metadata = metadata.creation_date(date.hour(t.hour() as u8).minute(t.minute() as u8).second(t.second() as u8));
    }
    document.set_metadata(metadata);
    for scene in pages {
        let mut page = document.start_page_with(PageSettings::from_wh(WIDTH, HEIGHT).ok_or("page")?);
        let mut surface = page.surface();
        for op in &scene.0 {
            match op {
                Op::Fill(shape, color) => {
                    surface.set_stroke(None);
                    surface.set_fill(Some(pdf_fill(color)));
                    if let Some(path) = pdf_path(shape) {
                        surface.draw_path(&path);
                    }
                }
                Op::Stroke(shape, color, width) => {
                    surface.set_fill(None);
                    surface.set_stroke(Some(Stroke {
                        paint: rgb::Color::new(color.0, color.1, color.2).into(),
                        width: *width,
                        opacity: opacity(color),
                        line_cap: LineCap::Round,
                        line_join: LineJoin::Round,
                        ..Default::default()
                    }));
                    if let Some(path) = pdf_path(shape) {
                        surface.draw_path(&path);
                    }
                }
                Op::Text { text, x, y, size, face, color, align, width } => {
                    surface.set_stroke(None);
                    surface.set_fill(Some(pdf_fill(color)));
                    let font = fonts[FACES.iter().position(|f| f == face).unwrap_or(0)].clone();
                    surface.draw_text(Point::from_xy(start(*x, *width, *align), *y), font, *size, text, false, TextDirection::LeftToRight);
                }
                Op::Clip(shape) => surface.push_clip_path(&pdf_path(shape).ok_or("clip")?, &FillRule::NonZero),
                Op::Unclip => surface.pop(),
            }
        }
        surface.finish();
        page.finish();
    }
    document.finish().map_err(|e| format!("{e:?}"))
}
