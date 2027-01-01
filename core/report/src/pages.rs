// SPDX-License-Identifier: GPL-3.0-or-later
//! El diseño del reporte: un resumen de una hoja, los patrones y cada día con su curva. Siempre en claro, porque se
//! imprime. Los colores son los del tema claro de la app y de la web.

use crate::analysis::*;
use crate::calendar::{HOUR, MINUTE};
use crate::findings::{Chart, Finding, Tone, FEWEST_DAYS};
use crate::scene::{measure, Align, Color, Face, Scene, Shape, HEIGHT, WIDTH};
use crate::words::Words;
use crate::{Detail, EventKind, Reading};
use chrono::DateTime;
use Align::{Center, Left, Right};
use Face::{Body, Bold, Display, Strong};

const INK: Color = Color::hex(0x0c1452);
const MUTED: Color = Color::hex(0x4a5288);
const BORDER: Color = Color::hex(0xcbd6fb);
const CARD: Color = Color::hex(0xeef2ff);
const ACCENT: Color = Color::hex(0x1f3bff);
const OK: Color = Color::hex(0x0f6344);
const MISSED: Color = Color::hex(0xa83216);
const CARBS: Color = Color::hex(0x7a2fd0);
const WHITE: Color = Color::hex(0xffffff);
/// En el mapa de la semana: rango estrecho, resto del rango y alta.
const HEAT: [Color; 3] = [Color::hex(0xc4e6d6), Color::hex(0x6db896), Color::hex(0xdf9a2e)];
const ZONE: [Color; ZONES] = [Color::hex(0x1a3fa8), Color::hex(0x1f6fd0), Color::hex(0x17805a), Color::hex(0xb36b00), Color::hex(0xc8401f)];

const L: f32 = 40.0;
const R: f32 = WIDTH - 40.0;
const W: f32 = R - L;
const FOOT: f32 = HEIGHT - 58.0;

/// Con menos, un perfil o un patrón todavía no representa lo habitual.
const ENOUGH_DAYS: usize = 14;
const DAYS_PER_PAGE: usize = 14;

/// `now` es la hora del reloj local, en milisegundos.
pub fn draw(a: &Analysis, findings: &[Finding], w: &Words, now: i64, detail: Detail) -> Vec<Scene> {
    let many = a.days.len() > 1;
    let mut pages = vec![Scene::default()];
    summary(&mut pages[0], a, w, now);
    if many && detail == Detail::Full {
        if a.with_data() >= FEWEST_DAYS {
            let mut page = Scene::default();
            patterns(&mut page, a, findings, w);
            pages.push(page);
        }
        for days in a.days.chunks(DAYS_PER_PAGE) {
            let mut page = Scene::default();
            daily(&mut page, a, days, w);
            pages.push(page);
        }
    }
    let of = pages.len();
    for (i, page) in pages.iter_mut().enumerate() {
        footer(page, w, i + 1, of);
    }
    pages
}

// --- Piezas

fn logo(s: &mut Scene, x: f32, y: f32, height: f32) {
    s.fill(Shape::parse(include_str!("logo.txt"), height / 256.0, x, y), ACCENT);
}

fn footer(s: &mut Scene, w: &Words, page: usize, of: usize) {
    s.rect(L, FOOT, W, 0.8, BORDER);
    s.write(w.note(), L, FOOT + 15.0, 8.5, Body, MUTED, Left, W - 80.0);
    s.write(&w.method(), L, FOOT + 26.5, 8.0, Body, MUTED, Left, W - 80.0);
    s.write(&w.page(page, of), R, FOOT + 15.0, 8.5, Body, MUTED, Right, 76.0);
}

/// El encabezado de las páginas que siguen a la primera.
fn heading(s: &mut Scene, a: &Analysis, w: &Words, title: &str) {
    s.write(title, L, 56.0, 20.0, Display, INK, Left, 300.0);
    s.write(&w.span(a.from, a.to), R, 55.0, 9.5, Body, MUTED, Right, 200.0);
    s.rect(L, 70.0, W, 0.8, BORDER);
}

fn section(s: &mut Scene, text: &str, y: f32) {
    s.write(text, L, y, 12.5, Display, INK, Left, W);
}

fn card(s: &mut Scene, x: f32, y: f32, width: f32, height: f32) {
    s.fill(Shape::round(x, y, width, height, 9.0), CARD);
}

/// Una palomita o una cruz: el color solo no basta para saber si se cumplió.
fn mark(s: &mut Scene, x: f32, y: f32, met: bool) {
    let (color, shapes) = if met {
        (OK, vec![Shape::default().to(x, y).to(x + 2.3, y + 2.4).to(x + 6.4, y - 2.6)])
    } else {
        (MISSED, vec![Shape::default().to(x + 0.6, y - 2.4).to(x + 5.4, y + 2.4), Shape::default().to(x + 5.4, y - 2.4).to(x + 0.6, y + 2.4)])
    };
    for shape in shapes {
        s.stroke(shape, color, 1.4);
    }
}

/// Una parte por zona, separadas por una línea blanca. Toda zona con algo de tiempo se ve.
fn range_bar(s: &mut Scene, zones: &[f64; ZONES], x: f32, y: f32, width: f32, height: f32, gap: f32) {
    let least = f64::from((gap + 3.0) / width * 100.0).max(1.5);
    let shown = zones.map(|z| if z > 0.0 { z.max(least) } else { 0.0 });
    let total: f64 = shown.iter().sum();
    if total <= 0.0 {
        return;
    }
    s.clip(Shape::round(x, y, width, height, height / 2.0), |s| {
        let mut at = x;
        for (zone, share) in shown.iter().enumerate() {
            let part = (share / total) as f32 * width;
            let last = at + part > x + width - 0.5;
            s.rect(at, y, part - if last { 0.0 } else { gap }, height, ZONE[zone]);
            at += part;
        }
    });
}

// --- Página 1

fn summary(s: &mut Scene, a: &Analysis, w: &Words, now: i64) {
    let many = a.days.len() > 1;
    logo(s, L, 34.0, 26.0);
    let when = DateTime::from_timestamp_millis(now).map_or(String::new(), |t| format!("{}, {}", w.span(t.date_naive(), t.date_naive()), t.format("%H:%M")));
    s.write(&w.created(&when), R, 52.0, 9.0, Body, MUTED, Right, 260.0);
    s.rect(L, 70.0, W, 0.8, BORDER);
    s.write(&w.title(a), L, 97.0, 20.0, Display, INK, Left, W);
    s.write(&format!("{}    {}", w.period(a), w.target(a)), L, 114.0, 9.5, Body, MUTED, Left, W);

    hero(s, a, w);
    goals(s, a, w, 224.0);
    metrics(s, a, w, 276.0);

    section(s, if many { w.profile() } else { w.curve() }, 411.0);
    let mut frame = Frame { x: L + 28.0, y: 422.0, w: W - 28.0, h: 134.0 };
    if many {
        legend(s, w, 411.0);
        profile(s, a, w, frame);
    } else {
        let scale = scale(a, a.days[0].readings.iter().map(|r| r.mgdl));
        marks_legend(s, a, w, None, 411.0);
        let strip = marks(s, a, &a.days[0], frame, 8.0, 1.5);
        frame.h -= strip;
        axes(s, a, w, frame, scale, strip);
        day_curve(s, a, &a.days[0], frame, scale, 5 * MINUTE, 2.0);
    }

    let half = (W - 8.0) / 2.0;
    episodes(s, a, w, &a.lows, true, L, 582.0, half);
    episodes(s, a, w, &a.highs, false, L + half + 8.0, 582.0, half);
    parts(s, a, w, 688.0);
    if !a.events.is_empty() {
        let logged: Vec<String> = a.events.iter().map(|(kind, count, total)| w.event(*kind, *count, *total)).collect();
        let name = s.write(w.logged(), L, 764.0, 10.0, Display, INK, Left, 80.0);
        s.write(&logged.join("    "), L + name + 12.0, 764.0, 9.0, Body, INK, Left, W - name - 12.0);
    }
}

/// El tiempo en rango en grande, con su barra, como en la web.
fn hero(s: &mut Scene, a: &Analysis, w: &Words) {
    let whole = a.stats.whole();
    let base = 166.0;
    let big = s.write(&w.percent(whole[2]), L - 1.0, base, 46.0, Bold, INK, Left, 180.0);
    let x = L + big + 12.0;
    if let Some(previous) = &a.previous {
        let (change, text) = w.change(a, previous);
        // Menos de 5 puntos es lo normal entre dos periodos: no se pinta como un logro ni como un problema
        let color = if change >= 5 { OK } else if change <= -5 { MISSED } else { MUTED };
        let mut at = x;
        if change != 0 {
            // Sube o baja: un triángulo, para que no dependa solo del color
            let (tip, foot) = if change > 0 { (base - 24.5, base - 18.0) } else { (base - 18.0, base - 24.5) };
            s.fill(Shape::default().to(at, foot).to(at + 7.5, foot).to(at + 3.75, tip).closed(), color);
            at += 12.0;
        }
        s.write(&text, at, base - 17.8, 10.5, Strong, color, Left, R - at);
    }
    s.write(&w.in_range_line(a.low, a.high), x, base, 12.5, Body, INK, Left, R - x);
    range_bar(s, &a.stats.zones, L, 179.0, W, 14.0, 2.0);

    let mut x = L;
    for zone in 0..ZONES {
        s.dot(x + 3.8, 207.6, 3.8, ZONE[zone]);
        x += 12.0;
        x += s.write(w.zone(zone), x, 211.0, 9.8, Body, INK, Left, 90.0) + 5.0;
        x += s.write(&w.whole(whole[zone], a.stats.zones[zone]), x, 211.0, 9.8, Strong, INK, Left, 40.0) + 19.0;
    }
}

fn goals(s: &mut Scene, a: &Analysis, w: &Words, y: f32) {
    card(s, L, y, W, 44.0);
    let cells = [
        (w.below(VERY_LOW), &a.very_low),
        (w.below(LOW), &a.below),
        (w.from_to(LOW, HIGH), &a.in_range),
        (w.above(HIGH), &a.above),
        (w.above(VERY_HIGH), &a.very_high),
    ];
    let width = W / cells.len() as f32;
    for (i, (name, goal)) in cells.iter().enumerate() {
        let x = L + i as f32 * width + 12.0;
        if i > 0 {
            s.rect(x - 12.0, y + 9.0, 0.8, 26.0, BORDER);
        }
        s.write(name, x, y + 13.5, 8.3, Body, MUTED, Left, width - 18.0);
        s.write(&w.tenths(goal.percent), x, y + 26.5, 12.5, Display, INK, Left, width - 18.0);
        mark(s, x, y + 34.6, goal.met());
        s.write(&w.goal(goal.limit, goal.above), x + 10.0, y + 37.5, 8.3, Strong, if goal.met() { OK } else { MISSED }, Left, width - 28.0);
    }
}

fn metrics(s: &mut Scene, a: &Analysis, w: &Words, top: f32) {
    let st = &a.stats;
    let zone = |v: f64| {
        let zone = zone_of(v, a.low, a.high);
        (format!("{}, {}", w.unit(), w.zone(zone).to_lowercase()), Some(zone == 2))
    };
    let (average, average_ok) = zone(st.average);
    let (median, median_ok) = zone(st.median);
    let gmi = (st.gmi * 10.0).round() / 10.0;
    let cv = st.cv.round();
    let cards = [
        (w.average(), w.glucose(st.average), average, average_ok),
        (w.median(), w.glucose(st.median), median, median_ok),
        ("GMI", w.tenths(gmi), format!("{}, {}", w.gmi_note(), w.goal(GMI_GOAL, false).to_lowercase()), Some(gmi < GMI_GOAL)),
        (w.variability(), w.percent(cv), w.stable(cv < CV_GOAL), Some(cv < CV_GOAL)),
        (w.sd(), w.glucose(st.sd), format!("SD, {}", w.unit()), None),
        (w.iqr(), w.glucose(st.q3 - st.q1), w.iqr_note(st), None),
        (w.min_max(), format!("{}–{}", w.glucose(st.min), w.glucose(st.max)), w.unit().into(), None),
        (w.sensor_time(), w.rounded(a.coverage * 100.0), w.readings(st.count), None),
    ];
    let gap = 8.0;
    let width = (W - 3.0 * gap) / 4.0;
    for (i, (name, value, note, good)) in cards.iter().enumerate() {
        let (x, y) = (L + (i % 4) as f32 * (width + gap), top + (i / 4) as f32 * 58.0);
        card(s, x, y, width, 51.0);
        s.write(name, x + 10.0, y + 14.5, 8.5, Body, MUTED, Left, width - 18.0);
        s.write(value, x + 10.0, y + 31.5, 16.0, Display, INK, Left, width - 18.0);
        let mut at = x + 10.0;
        if let Some(good) = good {
            mark(s, at, y + 40.6, *good);
            at += 10.0;
        }
        let color = match good {
            Some(true) => OK,
            Some(false) => MISSED,
            None => MUTED,
        };
        s.write(note, at, y + 43.5, 8.0, Strong, color, Left, x + width - 6.0 - at);
    }
}

// --- Gráficas

#[derive(Clone, Copy)]
struct Frame {
    x: f32,
    y: f32,
    w: f32,
    h: f32,
}

#[derive(Clone, Copy)]
struct Scale(f64, f64);

/// Siempre incluye el rango objetivo con aire, y crece si las lecturas se salen.
fn scale(a: &Analysis, values: impl Iterator<Item = f64>) -> Scale {
    values.fold(Scale(a.low - 16.0, a.high + 24.0), |s, v| Scale(s.0.min(v - 8.0), s.1.max(v + 12.0)))
}

impl Frame {
    fn at(&self, scale: Scale, mgdl: f64) -> f32 {
        self.y + ((scale.1 - mgdl) / (scale.1 - scale.0)) as f32 * self.h
    }
}

/// `strip` es lo que ocupan las marcas entre la curva y las horas.
fn axes(s: &mut Scene, a: &Analysis, w: &Words, f: Frame, scale: Scale, strip: f32) {
    let (low, high) = (f.at(scale, a.low), f.at(scale, a.high));
    s.rect(f.x, high, f.w, low - high, ZONE[2].alpha(0.10));
    for mgdl in [a.low, a.high, VERY_HIGH, 350.0] {
        let y = f.at(scale, mgdl);
        let limit = mgdl == a.low || mgdl == a.high;
        if y < f.y || (!limit && high - y < 12.0) {
            continue;
        }
        s.rect(f.x, y - 0.3, f.w, if limit { 0.9 } else { 0.5 }, if limit { ZONE[2] } else { BORDER });
        s.write(&w.glucose(mgdl), f.x - 6.0, y + 3.0, 8.5, if limit { Strong } else { Body }, if limit { INK } else { MUTED }, Right, 24.0);
    }
    for hour in (0..=24).step_by(3) {
        let align = if hour == 0 { Left } else if hour == 24 { Right } else { Center };
        s.write(&format!("{hour:02} h"), f.x + f.w * hour as f32 / 24.0, f.y + f.h + strip + 13.0, 8.5, Body, MUTED, align, 40.0);
    }
}

fn legend(s: &mut Scene, w: &Words, y: f32) {
    let mut x = R;
    for (name, alpha) in w.legend().into_iter().zip([1.0, 0.46, 0.16]).rev() {
        x -= s.write(name, x, y, 8.5, Body, MUTED, Right, 90.0) + 5.0;
        let half = if alpha == 1.0 { 1.0 } else { 4.0 };
        s.rect(x - 12.0, y - 3.0 - half, 12.0, 2.0 * half, ACCENT.alpha(alpha));
        x -= 24.0;
    }
}

// --- Comida, insulina y ejercicio

/// Cada tipo con su forma y su color, los mismos de la app: impreso en gris también se distinguen.
fn symbol(s: &mut Scene, kind: EventKind, x: f32, y: f32, size: f32) {
    match kind {
        EventKind::Carbs => s.fill(Shape::parse("M0 -2L2.4 2L-2.4 2Z", size, x, y), CARBS),
        EventKind::Insulin => s.fill(Shape::parse("M0 -2.5C0.9 -1.2 1.8 -0.3 1.8 0.7C1.8 1.7 1 2.5 0 2.5C-1 2.5 -1.8 1.7 -1.8 0.7C-1.8 -0.3 -0.9 -1.2 0 -2.5Z", size, x, y), ACCENT),
        _ => exercise(s, x - 5.0, x + 5.0, y, size),
    }
}

fn exercise(s: &mut Scene, from: f32, to: f32, y: f32, size: f32) {
    s.fill(Shape::round(from, y - size, to - from, 2.0 * size, size), ZONE[2]);
}

/// Un renglón por tipo al pie de `f`, para que la comida y su insulina no se encimen. Devuelve el alto que ocupan.
fn marks(s: &mut Scene, a: &Analysis, day: &Day, f: Frame, row: f32, size: f32) -> f32 {
    let kinds = a.marked();
    let strip = kinds.len() as f32 * row;
    let x = |ms: i64| f.x + f.w * (ms - day.from_ms) as f32 / (day.to_ms - day.from_ms) as f32;
    for (i, kind) in kinds.iter().enumerate() {
        let y = f.y + f.h - strip + row * (i as f32 + 0.5) + 1.0;
        for l in a.logged.iter().filter(|l| l.kind == *kind && l.from_ms < day.to_ms && l.to_ms.max(l.from_ms + 1) > day.from_ms) {
            if *kind == EventKind::Exercise {
                // Uno muy corto o sin duración también se tiene que ver
                let from = x(l.from_ms.max(day.from_ms)).min(f.x + f.w - 3.0 * size);
                exercise(s, from, x(l.to_ms.min(day.to_ms)).max(from + 3.0 * size), y, size);
            } else {
                symbol(s, *kind, x(l.from_ms), y, size);
            }
        }
    }
    strip
}

/// Desde `x` hacia la derecha o, sin él, pegada al margen derecho.
fn marks_legend(s: &mut Scene, a: &Analysis, w: &Words, x: Option<f32>, y: f32) {
    let kinds = a.marked();
    let width = |kind: EventKind| 14.0 + measure(w.marked(kind), 8.5, Body);
    let mut x = x.unwrap_or_else(|| R - kinds.iter().map(|k| width(*k)).sum::<f32>() - 12.0 * kinds.len().saturating_sub(1) as f32);
    for kind in kinds {
        symbol(s, kind, x + 5.0, y - 3.0, 1.4);
        s.write(w.marked(kind), x + 14.0, y, 8.5, Body, MUTED, Left, 60.0);
        x += width(kind) + 12.0;
    }
}

/// El perfil ambulatorio (AGP): todos los días superpuestos en un solo reloj.
fn profile(s: &mut Scene, a: &Analysis, w: &Words, f: Frame) {
    let scale = scale(a, a.hours.iter().flatten().flat_map(|h| [h.p10, h.p90]));
    axes(s, a, w, f, scale, 0.0);
    type Pick = fn(&Hour) -> f64;
    let middle = |pick: Pick| Some((pick(a.hours[0].as_ref()?) + pick(a.hours[23].as_ref()?)) / 2.0);
    // Una hora sin lecturas corta la curva. Cada tramo se alarga media hora por lado para cubrir sus horas completas,
    // y a medianoche los dos extremos coinciden
    let runs: Vec<std::ops::RangeInclusive<usize>> = (0..24)
        .filter(|h| a.hours[*h].is_some() && (*h == 0 || a.hours[h - 1].is_none()))
        .map(|first| first..=(first..24).take_while(|h| a.hours[*h].is_some()).last().unwrap_or(first))
        .collect();
    let line = |run: &std::ops::RangeInclusive<usize>, pick: Pick| {
        let point = |hour: f32, mgdl: f64| (f.x + f.w * hour / 24.0, f.at(scale, mgdl));
        let value = |h: usize| a.hours[h].as_ref().map_or(0.0, pick);
        let (first, last) = (*run.start(), *run.end());
        let mut points = vec![point(first as f32, middle(pick).filter(|_| first == 0).unwrap_or(value(first)))];
        points.extend(run.clone().map(|h| point(h as f32 + 0.5, value(h))));
        points.push(point(last as f32 + 1.0, middle(pick).filter(|_| last == 23).unwrap_or(value(last))));
        points
    };
    let (mut outer, mut inner, mut median) = (Shape::default(), Shape::default(), Shape::default());
    for run in &runs {
        outer.band(&line(run, |h| h.p90), &line(run, |h| h.p10));
        inner.band(&line(run, |h| h.p75), &line(run, |h| h.p25));
        median.smooth(&line(run, |h| h.p50));
    }
    s.fill(outer, ACCENT.alpha(0.16));
    s.fill(inner, ACCENT.alpha(0.36));
    s.stroke(median, ACCENT, 2.2);
}

/// Promedia por tramos de `step` y corta donde faltan lecturas.
fn runs(readings: &[Reading], step: i64) -> Vec<Vec<(i64, f64)>> {
    let mut runs: Vec<Vec<(i64, f64)>> = Vec::new();
    let mut last: Option<i64> = None;
    let mut bucket: Vec<&Reading> = Vec::new();
    let mut flush = |bucket: &mut Vec<&Reading>, fresh: bool| {
        if fresh {
            runs.push(Vec::new());
        }
        if let Some(run) = runs.last_mut().filter(|_| !bucket.is_empty()) {
            let n = bucket.len() as i64;
            run.push((bucket.iter().map(|r| r.time_ms - bucket[0].time_ms).sum::<i64>() / n + bucket[0].time_ms, bucket.iter().map(|r| r.mgdl).sum::<f64>() / n as f64));
            bucket.clear();
        }
    };
    for r in readings {
        let gap = last.is_none_or(|last| r.time_ms - last > GAP);
        if gap || bucket.first().is_some_and(|b| b.time_ms / step != r.time_ms / step) {
            flush(&mut bucket, false);
        }
        if gap {
            flush(&mut bucket, true);
        }
        bucket.push(r);
        last = Some(r.time_ms);
    }
    flush(&mut bucket, false);
    runs
}

/// Un trazo por zona, recortado a su altura: en papel, un degradado de cortes secos no siempre sale igual.
fn day_curve(s: &mut Scene, a: &Analysis, day: &Day, f: Frame, scale: Scale, step: i64, width: f32) {
    let Some(stats) = &day.stats else { return };
    let length = (day.to_ms - day.from_ms) as f32;
    let mut curve = Shape::default();
    for run in runs(&day.readings, step) {
        let points: Vec<(f32, f32)> = run.iter().map(|(t, v)| (f.x + f.w * (t - day.from_ms) as f32 / length, f.at(scale, *v))).collect();
        curve.smooth(&points);
    }
    let edges = [f64::NEG_INFINITY, VERY_LOW, a.low, a.high, VERY_HIGH, f64::INFINITY];
    for zone in 0..ZONES {
        if stats.zones[zone] == 0.0 {
            continue;
        }
        let y = |mgdl: f64| f.at(scale, mgdl.clamp(scale.0, scale.1));
        let (mut top, mut bottom) = (y(edges[zone + 1]), y(edges[zone]));
        // En los extremos, aire para que el trazo no salga cortado
        if zone == ZONES - 1 || bottom <= f.y {
            top -= width;
        }
        if zone == 0 || top >= f.y + f.h {
            bottom += width;
        }
        if bottom <= top {
            continue;
        }
        let area = Shape::default().to(f.x - 2.0, top).to(f.x + f.w + 2.0, top).to(f.x + f.w + 2.0, bottom).to(f.x - 2.0, bottom).closed();
        s.clip(area, |s| s.stroke(curve.clone(), ZONE[zone], width));
    }
}

// --- Episodios y franjas

#[allow(clippy::too_many_arguments)]
fn episodes(s: &mut Scene, a: &Analysis, w: &Words, e: &Episodes, low: bool, x: f32, y: f32, width: f32) {
    card(s, x, y, width, 86.0);
    let color = ZONE[if low { 1 } else { 3 }];
    s.dot(x + 14.0, y + 14.0, 3.8, color);
    s.write(&if low { w.lows() } else { w.highs() }, x + 22.0, y + 17.2, 9.0, Body, MUTED, Left, width - 30.0);
    let count = s.write(&w.thousands(e.all.len()), x + 10.0, y + 43.0, 24.0, Display, INK, Left, 70.0);
    let Some(longest) = e.longest() else {
        s.write(w.none(), x + 16.0 + count, y + 42.5, 9.5, Body, INK, Left, width - count - 24.0);
        return;
    };
    s.write(w.episodes(e.all.len()), x + 15.0 + count, y + 42.5, 9.5, Body, INK, Left, 60.0);
    let busiest = e.busiest().filter(|_| a.days.len() > 1);
    let mut facts = vec![w.longest(longest.minutes)];
    facts.extend(busiest.map(|(part, most)| w.most_in(part, most)));
    if e.severe > 0 {
        facts.push(if low { w.went_below(e.severe, VERY_LOW) } else { w.went_above(e.severe, VERY_HIGH) });
    }
    for (i, fact) in facts.iter().enumerate() {
        s.write(fact, x + 11.0, y + 56.0 + i as f32 * 11.0, 8.5, Body, INK, Left, 122.0);
    }
    started(s, e, busiest.map(|(part, _)| part), color, Frame { x: x + 138.0, y: y + 34.0, w: width - 150.0, h: 34.0 });
}

/// Cuántos empezaron a cada hora, con la franja que más tiene en color pleno.
fn started(s: &mut Scene, e: &Episodes, main: Option<usize>, color: Color, f: Frame) {
    let mut hours = [0usize; 24];
    for e in &e.all {
        hours[(e.minute / 60) as usize] += 1;
    }
    let most = hours.iter().copied().max().unwrap_or(0).max(1);
    let (slot, bottom) = (f.w / 24.0, f.y + f.h);
    for (hour, count) in hours.iter().enumerate().filter(|(_, count)| **count > 0) {
        let height = *count as f32 / most as f32 * f.h;
        let full = main.is_none_or(|part| hour / 6 == part);
        s.fill(Shape::round(f.x + hour as f32 * slot + 0.5, bottom - height, slot - 1.0, height, 1.2), if full { color } else { color.alpha(0.35) });
    }
    if let Some(hour) = hours.iter().position(|count| *count == most) {
        s.write(&most.to_string(), f.x + (hour as f32 + 0.5) * slot, f.y - 3.0, 8.0, Strong, INK, Center, 20.0);
    }
    s.rect(f.x, bottom - 0.4, f.w, 0.8, MUTED.alpha(0.5));
    for hour in [0, 6, 12, 18, 24] {
        let align = if hour == 0 { Left } else if hour == 24 { Right } else { Center };
        s.write(&format!("{hour:02}"), f.x + f.w * hour as f32 / 24.0, bottom + 9.5, 7.5, Body, MUTED, align, 20.0);
    }
}

fn parts(s: &mut Scene, a: &Analysis, w: &Words, top: f32) {
    section(s, w.parts(), top);
    let width = W / 4.0;
    for (i, part) in a.parts.iter().enumerate() {
        let x = L + i as f32 * width;
        s.write(&format!("{}, {}", w.part(i), w.part_hours(i)), x, top + 16.0, 9.0, Body, MUTED, Left, width - 10.0);
        let Some(st) = &part.stats else {
            s.write(w.no_data(), x, top + 33.0, 12.0, Display, MUTED, Left, width - 10.0);
            continue;
        };
        s.write(&w.with_unit(st.average), x, top + 32.0, 13.0, Display, INK, Left, width - 10.0);
        range_bar(s, &st.zones, x, top + 38.0, width - 22.0, 5.0, 1.0);
        s.write(&w.share_in_range(st.whole()[2]), x, top + 54.0, 9.0, Body, INK, Left, width - 10.0);
    }
}

// --- Página 2

fn patterns(s: &mut Scene, a: &Analysis, findings: &[Finding], w: &Words) {
    heading(s, a, w, w.patterns());
    section(s, w.repeats(), 94.0);
    if a.with_data() < ENOUGH_DAYS {
        s.write(w.few_days(), R, 94.0, 8.5, Body, MUTED, Right, 330.0);
    }
    let mut y = 104.0;
    if findings.is_empty() {
        s.write(w.nothing_repeats(), L, y + 14.0, 10.5, Body, INK, Left, W);
        y += 26.0;
    }
    let (gap, tall) = (8.0, 128.0);
    for pair in findings.chunks(2) {
        // El que queda solo ocupa todo el ancho
        let width = (W - gap * (pair.len() - 1) as f32) / pair.len() as f32;
        for (i, finding) in pair.iter().enumerate() {
            finding_card(s, a, w, finding, Frame { x: L + i as f32 * (width + gap), y, w: width, h: tall });
        }
        y += tall + gap;
    }

    y += 15.0;
    section(s, w.by_weekday(), y);
    week(s, a, w, y);
    y += 151.0;
    section(s, w.by_hour(), y);
    by_hour(s, a, Frame { x: L, y: y + 9.0, w: W, h: 64.0 });
    y += 97.0;
    facts(s, a, w, y);
    y += 74.0;
    versus(s, a, w, y);
}

/// Parte una frase en las líneas que hagan falta para que quepa.
fn lines(text: &str, size: f32, face: Face, room: f32) -> Vec<String> {
    let mut lines: Vec<String> = Vec::new();
    for word in text.split(' ') {
        match lines.last_mut() {
            Some(line) if measure(&format!("{line} {word}"), size, face) <= room => {
                line.push(' ');
                line.push_str(word);
            }
            _ => lines.push(word.into()),
        }
    }
    lines
}

fn finding_card(s: &mut Scene, a: &Analysis, w: &Words, finding: &Finding, at: Frame) {
    card(s, at.x, at.y, at.w, at.h);
    let color = match finding.tone {
        Tone::Low => ZONE[1],
        Tone::High => ZONE[3],
        Tone::Plain => ACCENT,
        Tone::Good => ZONE[2],
    };
    let (x, room) = (at.x + 12.0, at.w - 24.0);
    let mut y = at.y + 17.5;
    s.dot(x + 3.8, y - 3.6, 3.8, color);
    for line in lines(&finding.text, 10.5, Strong, room - 13.0) {
        s.write(&line, x + 13.0, y, 10.5, Strong, INK, Left, room - 13.0);
        y += 12.5;
    }
    s.write(&finding.proof, x + 13.0, y, 8.5, Body, MUTED, Left, room - 13.0);
    y += 9.0;
    let f = Frame { x, y, w: room, h: at.y + at.h - 17.0 - y };
    match finding.chart {
        Chart::Lows => lows_chart(s, a, w, f),
        Chart::LowsByPart(part) => {
            let counts: [usize; 4] = std::array::from_fn(|p| a.lows.all.iter().filter(|e| e.part == p).count());
            part_bars(s, w, f, counts.map(|c| (c as f64, c.to_string())), part, color);
        }
        Chart::HighsByPart(part) => part_bars(s, w, f, std::array::from_fn(|p| (a.parts[p].above, w.rounded(a.parts[p].above))), part, color),
        Chart::Dawn => dawn_chart(s, a, w, f),
        Chart::Versus => {
            if let Some(previous) = &a.previous {
                let rows = [(w.before(), &previous.stats), (w.now(), &a.stats)];
                for (i, (name, stats)) in rows.into_iter().enumerate() {
                    let y = row(s, f, i, name, &w.percent(stats.whole()[2]));
                    range_bar(s, &stats.zones, f.x + 52.0, y, f.w - 84.0, 11.0, 1.4);
                }
            }
        }
        Chart::Weekend(free, work) => {
            for (i, (name, share)) in w.week_parts().into_iter().zip([free, work]).enumerate() {
                let y = row(s, f, i, name, &w.rounded(share));
                let width = f.w - 84.0;
                s.clip(Shape::round(f.x + 52.0, y, width, 11.0, 5.5), |s| {
                    s.rect(f.x + 52.0, y, width, 11.0, BORDER);
                    s.rect(f.x + 52.0, y, width * (share / 100.0) as f32, 11.0, ZONE[2]);
                });
            }
        }
        Chart::Variability => variability_chart(s, a, w, f),
        Chart::BestDay => {
            if let Some((day, stats)) = a.best_day().and_then(|d| Some((d, d.stats.as_ref()?))) {
                let scale = scale(a, [stats.min, stats.max].into_iter());
                small_axes(s, a, f, scale, 0.0);
                day_curve(s, a, day, f, scale, HOUR / 6, 1.8);
            }
        }
    }
}

/// El nombre y la cifra de una de las dos barras que se comparan. Devuelve la altura de la barra.
fn row(s: &mut Scene, f: Frame, i: usize, name: &str, value: &str) -> f32 {
    let y = f.y + f.h / 2.0 - 15.0 + i as f32 * 24.0;
    s.write(name, f.x, y + 8.7, 9.0, Body, INK, Left, 48.0);
    s.write(value, f.x + f.w, y + 8.9, 10.0, Strong, INK, Right, 30.0);
    y
}

/// Un punto por baja: más a la derecha, más tarde; más abajo, más profunda.
fn lows_chart(s: &mut Scene, a: &Analysis, w: &Words, f: Frame) {
    let f = Frame { x: f.x + 22.0, w: f.w - 22.0, ..f };
    let deepest = a.lows.all.iter().map(|e| e.extreme).fold(VERY_LOW - 6.0, f64::min);
    let scale = Scale(deepest - 4.0, LOW + 2.0);
    let (limit, severe) = (f.at(scale, LOW), f.at(scale, VERY_LOW));
    s.rect(f.x, limit, f.w, severe - limit, ZONE[1].alpha(0.08));
    s.rect(f.x, severe, f.w, f.y + f.h - severe, ZONE[1].alpha(0.20));
    small_hours(s, f);
    for (mgdl, y, color) in [(LOW, limit, ZONE[1]), (VERY_LOW, severe, ZONE[0])] {
        s.rect(f.x, y - 0.35, f.w, 0.7, color);
        s.write(&w.glucose(mgdl), f.x - 5.0, y + 2.8, 8.0, Strong, INK, Right, 20.0);
    }
    for e in &a.lows.all {
        // Sin salirse por los lados si empezó justo a medianoche
        let x = f.x + (f.w * e.minute as f32 / 1440.0).clamp(4.0, f.w - 4.0);
        let y = f.at(scale, e.extreme);
        let (size, color) = if e.extreme < VERY_LOW { (3.8, ZONE[0]) } else { (3.0, ZONE[1]) };
        s.dot(x, y, size + 1.0, WHITE);
        s.dot(x, y, size, color);
    }
}

/// Una barra por franja del día, con la que importa en color pleno.
fn part_bars(s: &mut Scene, w: &Words, f: Frame, values: [(f64, String); 4], main: usize, color: Color) {
    let most = values.iter().map(|(v, _)| *v).fold(1.0, f64::max);
    // Debajo van el nombre y sus horas
    let f = Frame { h: f.h - 8.5, ..f };
    let (slot, bottom) = (f.w / 4.0, f.y + f.h);
    for (i, (value, label)) in values.iter().enumerate() {
        let (middle, width) = (f.x + (i as f32 + 0.5) * slot, 34.0);
        let height = (value / most) as f32 * (f.h - 13.0);
        // Redonda arriba y recta en la base
        s.clip(Shape::default().to(f.x, f.y).to(f.x + f.w, f.y).to(f.x + f.w, bottom).to(f.x, bottom).closed(), |s| {
            if height > 0.0 {
                s.fill(Shape::round(middle - width / 2.0, bottom - height, width, height + 4.0, 4.0), if i == main { color } else { color.alpha(0.35) });
            }
        });
        s.write(label, middle, bottom - height - 3.5, 9.5, Strong, if i == main { INK } else { MUTED }, Center, slot - 6.0);
        s.write(w.part(i), middle, bottom + 10.0, 8.0, if i == main { Strong } else { Body }, if i == main { INK } else { MUTED }, Center, slot - 4.0);
        s.write(&w.part_hours(i), middle, bottom + 19.0, 7.5, Body, MUTED, Center, slot - 4.0);
    }
    s.rect(f.x, bottom - 0.4, f.w, 0.8, MUTED.alpha(0.5));
}

/// Una barra por noche, en su fecha; las que subieron 20 o más, en color pleno.
fn dawn_chart(s: &mut Scene, a: &Analysis, w: &Words, f: Frame) {
    let Some(dawn) = &a.dawn else { return };
    let f = Frame { x: f.x + 22.0, w: f.w - 22.0, ..f };
    let scale = dawn.each.iter().fold(Scale(0.0, 26.0), |s, (_, rise)| Scale(s.0.min(*rise), s.1.max(*rise)));
    let (zero, risen) = (f.at(scale, 0.0), f.at(scale, 20.0));
    let slot = f.w / a.days.len() as f32;
    for (date, rise) in &dawn.each {
        let x = f.x + (*date - a.from).num_days() as f32 * slot + slot * 0.14;
        let y = f.at(scale, *rise);
        s.fill(Shape::round(x, y.min(zero), slot * 0.72, (y - zero).abs().max(0.6), 2.5), if *rise >= 20.0 { ZONE[3] } else { ZONE[3].alpha(0.35) });
    }
    s.rect(f.x, zero - 0.4, f.w, 0.8, MUTED.alpha(0.5));
    s.rect(f.x, risen - 0.35, f.w, 0.7, INK);
    s.write(&format!("+{}", w.glucose(20.0)), f.x - 5.0, risen + 2.8, 8.0, Strong, INK, Right, 20.0);
    s.write(&w.date(a.from), f.x, f.y + f.h + 10.0, 8.0, Body, MUTED, Left, 60.0);
    s.write(w.dawn_note(), f.x + f.w / 2.0, f.y + f.h + 10.0, 8.0, Body, MUTED, Center, f.w - 110.0);
    s.write(&w.date(a.to), f.x + f.w, f.y + f.h + 10.0, 8.0, Body, MUTED, Right, 60.0);
}

/// El CV en una regla, con el límite de lo estable.
fn variability_chart(s: &mut Scene, a: &Analysis, w: &Words, f: Frame) {
    let most = (a.stats.cv + 6.0).max(60.0);
    let x = |cv: f64| f.x + (cv / most) as f32 * f.w;
    let (y, goal, here) = (f.y + f.h / 2.0 - 2.0, x(CV_GOAL), x(a.stats.cv));
    s.clip(Shape::round(f.x, y, f.w, 12.0, 6.0), |s| {
        s.rect(f.x, y, goal - f.x - 1.0, 12.0, ZONE[2].alpha(0.45));
        s.rect(goal + 1.0, y, f.x + f.w - goal, 12.0, ZONE[3].alpha(0.45));
    });
    s.fill(Shape::round(here - 3.0, y - 4.0, 6.0, 20.0, 3.0), WHITE);
    s.fill(Shape::round(here - 1.7, y - 4.0, 3.4, 20.0, 1.7), INK);
    s.write(&w.rounded(a.stats.cv), here, y - 8.5, 12.0, Display, INK, Center, 40.0);
    s.write(&w.stable(true), f.x, y + 24.5, 8.5, Body, MUTED, Left, 90.0);
}

/// El color de un promedio en el mapa de la semana: la zona, y dentro del rango, el estrecho más claro.
fn heat(a: &Analysis) -> Vec<(Option<f64>, Option<f64>, Color)> {
    let mut bands = vec![(None, Some(a.low), ZONE[1])];
    if a.low < TIGHT && TIGHT < a.high {
        bands.push((Some(a.low), Some(TIGHT), HEAT[0]));
        bands.push((Some(TIGHT), Some(a.high), HEAT[1]));
    } else {
        bands.push((Some(a.low), Some(a.high), HEAT[0]));
    }
    if a.high < VERY_HIGH {
        bands.push((Some(a.high), Some(VERY_HIGH), HEAT[2]));
    }
    bands.push((Some(VERY_HIGH.max(a.high)), None, ZONE[4]));
    bands
}

/// Cada día de la semana en una fila y cada hora en una columna. El título va a la altura `y`.
fn week(s: &mut Scene, a: &Analysis, w: &Words, y: f32) {
    let bands = heat(a);
    let mut x = R - s.write(w.low_started(), R, y, 8.5, Body, MUTED, Right, 90.0) - 8.0;
    low_mark(s, x, y - 3.0);
    x -= 15.0;
    for (from, to, color) in bands.iter().rev() {
        x -= s.write(&w.band(*from, *to), x, y, 8.5, Body, MUTED, Right, 50.0) + 4.0;
        s.fill(Shape::round(x - 9.0, y - 7.0, 9.0, 9.0, 2.0), *color);
        x -= 18.0;
    }

    let (left, slot, row) = (L + 98.0, 11.6, 16.0);
    let top = y + 10.0;
    for (day, some) in a.weekdays.iter().enumerate() {
        let (y, base) = (top + day as f32 * row, top + day as f32 * row + 10.8);
        s.write(w.weekday(day), L, base, 9.5, Strong, INK, Left, 60.0);
        s.write(&w.day_count(some.days), L + 62.0, base, 8.5, Body, MUTED, Left, 34.0);
        for (hour, average) in some.hours.iter().enumerate() {
            let x = left + hour as f32 * slot;
            // Los mismos bordes que las zonas: el límite alto todavía está en rango
            let color = average.map_or(CARD, |v| {
                let inside = |(from, to, _): &&(Option<f64>, Option<f64>, Color)| {
                    from.is_none_or(|from| v >= from) && to.is_none_or(|to| if to == a.low { v < to } else { v <= to })
                };
                bands.iter().find(inside).map_or(ZONE[4], |band| band.2)
            });
            s.fill(Shape::round(x, y, slot - 1.4, row - 1.6, 2.0), color);
            if some.lows[hour] > 0 {
                low_mark(s, x + (slot - 1.4) / 2.0, y + (row - 1.6) / 2.0);
            }
        }
        match &some.stats {
            Some(st) => {
                s.write(&w.share_in_range(st.whole()[2]), left + 24.0 * slot + 8.0, base, 9.5, Strong, INK, Left, 76.0);
                s.write(&w.with_unit(st.average), R, base, 9.0, Body, INK, Right, 52.0);
            }
            None => {
                s.write(w.no_data(), left + 24.0 * slot + 8.0, base, 9.0, Body, MUTED, Left, 76.0);
            }
        }
    }
    for hour in (0..24).step_by(3) {
        s.write(&format!("{hour:02} h"), left + hour as f32 * slot, top + 7.0 * row + 9.0, 8.0, Body, MUTED, Left, 30.0);
    }
}

fn low_mark(s: &mut Scene, x: f32, y: f32) {
    s.dot(x, y, 3.9, WHITE);
    s.dot(x, y, 2.9, ZONE[0]);
}

fn by_hour(s: &mut Scene, a: &Analysis, f: Frame) {
    let slot = f.w / 24.0;
    for (h, hour) in a.hours.iter().enumerate() {
        let x = f.x + h as f32 * slot + 1.5;
        let width = slot - 3.0;
        s.clip(Shape::round(x, f.y, width, f.h, 3.0), |s| {
            let Some(hour) = hour else { return s.rect(x, f.y, width, f.h, CARD) };
            let mut bottom = f.y + f.h;
            for (zone, share) in hour.zones.iter().enumerate() {
                let height = (*share / 100.0) as f32 * f.h;
                bottom -= height;
                s.rect(x, bottom, width, height - if height > 1.5 { 0.8 } else { 0.0 }, ZONE[zone]);
            }
        });
        if h % 3 == 0 {
            s.write(&format!("{h:02} h"), x, f.y + f.h + 11.0, 8.0, Body, MUTED, Left, 30.0);
        }
    }
}

/// Tres cifras, cada una con su dibujo a la derecha.
fn facts(s: &mut Scene, a: &Analysis, w: &Words, y: f32) {
    let (width, tall, side) = ((W - 16.0) / 3.0, 54.0, 50.0);
    let best = a.best_day().and_then(|d| Some((d, d.stats.as_ref()?)));
    let cards = [
        (w.dawn(), a.dawn.as_ref().map_or(w.no_data().into(), |d| format!("{} {}", w.glucose_change(d.rise, 0.0), w.unit())), w.dawn_note().to_string()),
        (w.tight(), w.rounded(a.tight), w.tight_note()),
        (w.best_day(), best.map_or(w.no_data().into(), |(d, _)| w.day(d.date)), best.map_or(String::new(), |(_, st)| w.share_in_range(st.whole()[2]))),
    ];
    for (i, (name, value, note)) in cards.iter().enumerate() {
        let x = L + i as f32 * (width + 8.0);
        let room = width - side - 24.0;
        card(s, x, y, width, tall);
        s.write(name, x + 11.0, y + 15.0, 8.5, Body, MUTED, Left, room);
        s.write(value, x + 11.0, y + 32.5, 15.0, Display, INK, Left, room);
        if !note.is_empty() {
            s.write(note, x + 11.0, y + 45.0, 8.0, Strong, MUTED, Left, room);
        }
        let f = Frame { x: x + width - side - 10.0, y: y + 10.0, w: side, h: tall - 20.0 };
        match i {
            0 => {
                // La misma inclinación para el mismo cambio en todos los reportes
                let Some(dawn) = &a.dawn else { continue };
                let (tilt, middle) = ((dawn.rise / 60.0).clamp(-1.0, 1.0) as f32 * f.h / 2.0, f.y + f.h / 2.0);
                let color = if dawn.rise >= 20.0 { ZONE[3] } else { ACCENT };
                let (from, to) = ((f.x + 5.0, middle + tilt), (f.x + f.w - 5.0, middle - tilt));
                s.stroke(Shape::default().to(from.0, from.1).to(to.0, to.1), color, 2.0);
                for (x, y) in [from, to] {
                    s.dot(x, y, 4.0, color);
                    s.dot(x, y, 2.0, CARD);
                }
            }
            1 => {
                let (cx, cy) = (f.x + f.w - 18.0, f.y + f.h / 2.0);
                ring(s, cx, cy, 14.5, 1.0, BORDER);
                ring(s, cx, cy, 14.5, (a.tight / 100.0) as f32, ZONE[2]);
            }
            _ => {
                let Some((day, st)) = best else { continue };
                let scale = scale(a, [st.min, st.max].into_iter());
                let (low, high) = (f.at(scale, a.low), f.at(scale, a.high));
                s.rect(f.x, high, f.w, low - high, ZONE[2].alpha(0.16));
                day_curve(s, a, day, f, scale, HOUR / 2, 1.5);
            }
        }
    }
}

/// Una parte de un anillo, desde arriba y como el reloj.
fn ring(s: &mut Scene, x: f32, y: f32, r: f32, part: f32, color: Color) {
    let steps = (part.clamp(0.0, 1.0) * 72.0).ceil() as usize;
    if part <= 0.0 {
        return;
    }
    let arc = (0..=steps).fold(Shape::default(), |arc, i| {
        let turn = part.min(1.0) * i as f32 / steps as f32 * std::f32::consts::TAU;
        arc.to(x + r * turn.sin(), y - r * turn.cos())
    });
    s.stroke(arc, color, 5.5);
}

/// Los dos periodos, uno debajo del otro. El título va a la altura `y`.
fn versus(s: &mut Scene, a: &Analysis, w: &Words, y: f32) {
    section(s, w.versus(), y);
    let Some(p) = &a.previous else {
        s.write(w.not_comparable(), L, y + 17.0, 9.5, Body, MUTED, Left, W);
        return;
    };
    let edges = [L + 345.0, L + 400.0, L + 465.0, R];
    for (name, edge) in [w.in_range().to_string(), w.average().to_string(), w.below(LOW), "CV".to_string()].iter().zip(edges) {
        s.write(name, edge, y, 8.5, Body, MUTED, Right, 52.0);
    }
    let rows = [(w.span(p.from, p.to), &p.stats, p.below, Body), (w.span(a.from, a.to), &a.stats, a.below.percent, Strong)];
    for (i, (dates, st, below, face)) in rows.iter().enumerate() {
        let y = y + 17.0 + i as f32 * 16.0;
        s.write(dates, L, y, 9.0, *face, INK, Left, 112.0);
        range_bar(s, &st.zones, L + 118.0, y - 8.0, 182.0, 10.0, 1.4);
        let values = [w.percent(st.whole()[2]), w.glucose(st.average), w.rounded(*below), w.rounded(st.cv)];
        for (value, edge) in values.iter().zip(edges) {
            s.write(value, edge, y, 9.5, *face, INK, Right, 48.0);
        }
    }
    let points = |now: f64, before: f64| w.points(now.round() as i64 - before.round() as i64);
    let changes = [
        w.points(i64::from(a.stats.whole()[2]) - i64::from(p.stats.whole()[2])),
        w.glucose_change(a.stats.average, p.stats.average),
        points(a.below.percent, p.below),
        points(a.stats.cv, p.stats.cv),
    ];
    s.write(w.difference(), L, y + 49.0, 9.0, Body, MUTED, Left, 90.0);
    for (change, edge) in changes.iter().zip(edges) {
        s.write(change, edge, y + 49.0, 8.5, Body, MUTED, Right, 52.0);
    }
}

// --- Cada día

/// El rango y las horas de una gráfica pequeña.
fn small_axes(s: &mut Scene, a: &Analysis, f: Frame, scale: Scale, strip: f32) {
    let (low, high) = (f.at(scale, a.low), f.at(scale, a.high));
    s.rect(f.x, high, f.w, low - high, ZONE[2].alpha(0.10));
    s.rect(f.x, high - 0.3, f.w, 0.6, ZONE[2].alpha(0.5));
    s.rect(f.x, low - 0.3, f.w, 0.6, ZONE[2].alpha(0.5));
    small_hours(s, Frame { h: f.h + strip, ..f });
}

fn small_hours(s: &mut Scene, f: Frame) {
    for hour in [0, 6, 12, 18, 24] {
        let at = f.x + f.w * hour as f32 / 24.0;
        let align = if hour == 0 { Left } else if hour == 24 { Right } else { Center };
        if hour % 24 != 0 {
            s.rect(at - 0.25, f.y, 0.5, f.h, BORDER);
        }
        s.write(&format!("{hour:02}"), at, f.y + f.h + 9.5, 7.5, Body, MUTED, align, 20.0);
    }
}

fn daily(s: &mut Scene, a: &Analysis, days: &[Day], w: &Words) {
    heading(s, a, w, w.day_by_day());
    marks_legend(s, a, w, Some(L + measure(w.day_by_day(), 20.0, Display) + 18.0), 55.0);
    let (gap, row) = (22.0, 99.5);
    let width = (W - gap) / 2.0;
    // La misma escala en todos: una curva más alta es de verdad más alta
    let scale = scale(a, a.days.iter().filter_map(|d| d.stats.as_ref()).flat_map(|st| [st.min, st.max]));
    for (i, day) in days.iter().enumerate() {
        let (x, y) = (L + (i % 2) as f32 * (width + gap), 82.0 + (i / 2) as f32 * row);
        let name = s.write(&w.day(day.date), x, y + 11.0, 10.5, Display, INK, Left, 90.0);
        let strip = 5.0 * a.marked().len() as f32;
        // Con marcas, la curva cede una parte; el resto sale del aire entre días
        let f = Frame { x, y: y + 17.0, w: width, h: if strip > 0.0 { 65.0 } else { 60.0 } - strip };
        small_axes(s, a, f, scale, strip);
        marks(s, a, day, Frame { h: f.h + strip, ..f }, 5.0, 1.0);
        let Some(st) = &day.stats else {
            s.write(w.no_data(), f.x + f.w / 2.0, f.at(scale, (a.low + a.high) / 2.0) + 3.0, 9.5, Body, MUTED, Center, 100.0);
            continue;
        };
        let share = w.share_in_range(st.whole()[2]);
        let average = s.write(&w.with_unit(st.average), x + width, y + 11.0, 9.0, Body, MUTED, Right, 70.0);
        s.write(&share, x + width - average - 10.0, y + 11.0, 9.0, Strong, INK, Right, width - average - name - 20.0);
        // Un sensor de cada minuto no cabe en una gráfica tan pequeña
        day_curve(s, a, day, f, scale, HOUR / 6, 1.5);
    }
}
