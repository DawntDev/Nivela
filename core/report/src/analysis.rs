// SPDX-License-Identifier: GPL-3.0-or-later
//! Las cuentas del reporte. Todo en mg/dL.

use crate::calendar::{weekday, Calendar, DAY, HOUR, MINUTE};
use crate::{EventKind, Input, Reading, ReportError};
use chrono::{Days, NaiveDate};

/// Límites del consenso internacional (Battelino et al., 2019). Las metas y los episodios siempre usan estos.
pub const VERY_LOW: f64 = 54.0;
pub const LOW: f64 = 70.0;
pub const TIGHT: f64 = 140.0;
pub const HIGH: f64 = 180.0;
pub const VERY_HIGH: f64 = 250.0;

pub const GMI_GOAL: f64 = 7.0;
pub const CV_GOAL: f64 = 36.0;

/// Un hueco mayor cuenta como tiempo sin sensor. El mismo que usan las gráficas de la app.
pub const GAP: i64 = 25 * MINUTE;
/// Lo que tiene que durar una baja o una alta, y también la recuperación que la termina.
const EPISODE: i64 = 15 * MINUTE;
/// Parte mínima con sensor para comparar dos periodos sin engañar.
const COMPARABLE: f64 = 0.7;
/// Con menos lecturas que estas, una hora o una franja no dice nada.
const ENOUGH: usize = 6;

/// De muy baja a muy alta.
pub const ZONES: usize = 5;

#[derive(Clone, Debug, PartialEq)]
pub struct Stats {
    pub count: usize,
    pub average: f64,
    pub median: f64,
    pub sd: f64,
    pub cv: f64,
    pub gmi: f64,
    pub q1: f64,
    pub q3: f64,
    pub min: f64,
    pub max: f64,
    /// Porcentaje en cada zona, con el rango de la persona.
    pub zones: [f64; ZONES],
}

pub(crate) fn percentile(sorted: &[f64], p: f64) -> f64 {
    let at = p * (sorted.len() - 1) as f64;
    let (lo, hi) = (at.floor() as usize, at.ceil() as usize);
    sorted[lo] + (sorted[hi] - sorted[lo]) * (at - lo as f64)
}

fn median(values: &mut [f64]) -> f64 {
    values.sort_by(f64::total_cmp);
    percentile(values, 0.5)
}

pub(crate) fn zone_of(mgdl: f64, low: f64, high: f64) -> usize {
    if mgdl < VERY_LOW {
        0
    } else if mgdl < low {
        1
    } else if mgdl <= high {
        2
    } else if mgdl <= VERY_HIGH {
        3
    } else {
        4
    }
}

impl Stats {
    fn new<'a>(readings: impl IntoIterator<Item = &'a Reading>, low: f64, high: f64) -> Option<Self> {
        let mut sorted: Vec<f64> = readings.into_iter().map(|r| r.mgdl).collect();
        if sorted.is_empty() {
            return None;
        }
        sorted.sort_by(f64::total_cmp);
        let n = sorted.len() as f64;
        let average = sorted.iter().sum::<f64>() / n;
        let sd = (sorted.iter().map(|v| (v - average).powi(2)).sum::<f64>() / n).sqrt();
        let mut counts = [0usize; ZONES];
        for v in &sorted {
            counts[zone_of(*v, low, high)] += 1;
        }
        Some(Self {
            count: sorted.len(),
            average,
            median: percentile(&sorted, 0.5),
            sd,
            cv: sd / average * 100.0,
            // Bergenstal et al., 2018
            gmi: 3.31 + 0.02392 * average,
            q1: percentile(&sorted, 0.25),
            q3: percentile(&sorted, 0.75),
            min: sorted[0],
            max: sorted[sorted.len() - 1],
            zones: counts.map(|c| c as f64 * 100.0 / n),
        })
    }

    /// Enteros que siempre suman 100: lo que sobra va a los decimales más altos.
    pub fn whole(&self) -> [u32; ZONES] {
        let mut whole = self.zones.map(|z| z.floor() as u32);
        let mut order: Vec<usize> = (0..ZONES).rev().collect();
        order.sort_by(|a, b| self.zones[*b].fract().total_cmp(&self.zones[*a].fract()));
        let missing = 100u32.saturating_sub(whole.iter().sum()) as usize;
        for zone in order.into_iter().take(missing) {
            whole[zone] += 1;
        }
        whole
    }

    pub fn in_range(&self) -> f64 {
        self.zones[2]
    }
}

fn share(readings: &[Reading], inside: impl Fn(f64) -> bool) -> f64 {
    readings.iter().filter(|r| inside(r.mgdl)).count() as f64 * 100.0 / readings.len().max(1) as f64
}

/// Una meta del consenso para la mayoría de los adultos.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Goal {
    pub percent: f64,
    pub limit: f64,
    /// Cierto si hay que superar el límite; falso si hay que quedar por debajo.
    pub above: bool,
}

impl Goal {
    pub fn met(&self) -> bool {
        // Se juzga la cifra que se enseña: «4.0 %» no puede salir como menor de 4
        let shown = (self.percent * 10.0).round() / 10.0;
        if self.above { shown > self.limit } else { shown < self.limit }
    }
}

#[derive(Clone, Debug)]
pub struct Day {
    pub date: NaiveDate,
    pub from_ms: i64,
    pub to_ms: i64,
    pub readings: Vec<Reading>,
    pub stats: Option<Stats>,
    /// Parte con sensor de lo que va del día.
    pub coverage: f64,
}

/// Comida, insulina o ejercicio, para señalarlo bajo la curva de su día.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Logged {
    pub kind: EventKind,
    pub from_ms: i64,
    /// Solo el ejercicio dura.
    pub to_ms: i64,
}

/// Lo que se señala, en el orden de sus renglones.
pub const MARKED: [EventKind; 3] = [EventKind::Carbs, EventKind::Insulin, EventKind::Exercise];

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Episode {
    pub start_ms: i64,
    pub minutes: i64,
    /// La más baja o la más alta.
    pub extreme: f64,
    pub date: NaiveDate,
    /// Franja en que empezó: madrugada, mañana, tarde o noche.
    pub part: usize,
    /// Minuto del día en que empezó.
    pub minute: i64,
}

#[derive(Clone, Debug, Default)]
pub struct Episodes {
    pub all: Vec<Episode>,
    /// Cuántos pasaron de 54 o de 250.
    pub severe: usize,
}

impl Episodes {
    pub fn longest(&self) -> Option<&Episode> {
        self.all.iter().max_by_key(|e| e.minutes)
    }

    /// La franja con más episodios y cuántos; nada si no destaca ninguna.
    pub fn busiest(&self) -> Option<(usize, usize)> {
        let mut counts = [0usize; 4];
        for e in &self.all {
            counts[e.part] += 1;
        }
        let most = *counts.iter().max()?;
        let mut leaders = (0..4).filter(|i| counts[*i] == most);
        let first = leaders.next()?;
        (most >= 2 && leaders.next().is_none()).then_some((first, most))
    }
}

#[derive(Clone, Debug)]
pub struct Part {
    pub stats: Option<Stats>,
    /// Porcentaje por encima de 180.
    pub above: f64,
}

#[derive(Clone, Debug)]
pub struct Weekday {
    pub stats: Option<Stats>,
    pub days: usize,
    /// Promedio de cada hora.
    pub hours: [Option<f64>; 24],
    /// Bajas que empezaron en cada hora.
    pub lows: [usize; 24],
}

#[derive(Clone, Debug)]
pub struct Comparison {
    pub from: NaiveDate,
    pub to: NaiveDate,
    pub stats: Stats,
    /// Porcentaje por debajo de 70.
    pub below: f64,
}

/// Cuánto sube la glucosa de las 2–4 h a las 6–7 h.
#[derive(Clone, Debug, PartialEq)]
pub struct Dawn {
    pub rise: f64,
    pub nights: usize,
    /// Noches en que subió 20 mg/dL o más.
    pub risen: usize,
    /// Lo que cambió cada noche.
    pub each: Vec<(NaiveDate, f64)>,
}

/// Percentiles de una hora del día.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Hour {
    pub p10: f64,
    pub p25: f64,
    pub p50: f64,
    pub p75: f64,
    pub p90: f64,
    pub zones: [f64; ZONES],
}

pub struct Analysis {
    pub from: NaiveDate,
    pub to: NaiveDate,
    /// El periodo llega hasta hoy.
    pub current: bool,
    pub low: f64,
    pub high: f64,
    pub days: Vec<Day>,
    pub stats: Stats,
    pub coverage: f64,
    /// Porcentajes con los límites fijos del consenso.
    pub in_range: Goal,
    pub below: Goal,
    pub very_low: Goal,
    pub above: Goal,
    pub very_high: Goal,
    /// Porcentaje entre 70 y 140.
    pub tight: f64,
    pub hours: [Option<Hour>; 24],
    pub parts: [Part; 4],
    pub weekdays: [Weekday; 7],
    pub lows: Episodes,
    pub highs: Episodes,
    pub previous: Option<Comparison>,
    pub dawn: Option<Dawn>,
    /// Cuántos registros de cada tipo y cuánto suman.
    pub events: Vec<(EventKind, usize, f64)>,
    pub logged: Vec<Logged>,
}

fn clean(readings: &[Reading]) -> Vec<Reading> {
    let mut readings: Vec<Reading> = readings.iter().copied().filter(|r| r.mgdl.is_finite() && r.mgdl > 0.0).collect();
    readings.sort_by_key(|r| r.time_ms);
    readings.dedup_by_key(|r| r.time_ms);
    readings
}

fn between(readings: &[Reading], from: i64, to: i64) -> &[Reading] {
    let start = readings.partition_point(|r| r.time_ms < from);
    let end = readings.partition_point(|r| r.time_ms < to);
    &readings[start..end.max(start)]
}

/// Milisegundos con sensor.
fn covered(readings: &[Reading], from: i64, to: i64) -> i64 {
    if readings.is_empty() || to <= from {
        return 0;
    }
    let mut missing = 0;
    let mut last = from;
    for at in readings.iter().map(|r| r.time_ms).chain([to]) {
        if at - last > GAP {
            missing += at - last;
        }
        last = at;
    }
    (to - from - missing).max(0)
}

/// Empieza con la primera lectura fuera del límite y termina al recuperarse 15 minutos seguidos. Un hueco la corta.
fn episodes(readings: &[Reading], calendar: &Calendar, outside: impl Fn(f64) -> bool, worse: impl Fn(f64, f64) -> bool, severe: impl Fn(f64) -> bool) -> Episodes {
    struct Open {
        start: i64,
        last: i64,
        extreme: f64,
        back: Option<i64>,
    }
    let mut found = Episodes::default();
    let mut close = |open: Open| {
        let end = open.back.unwrap_or(open.last);
        if end - open.start >= EPISODE {
            found.severe += usize::from(severe(open.extreme));
            found.all.push(Episode {
                start_ms: open.start,
                minutes: (end - open.start) / MINUTE,
                extreme: open.extreme,
                date: calendar.date(open.start),
                part: calendar.hour(open.start) / 6,
                minute: calendar.minute(open.start),
            });
        }
    };
    let mut open: Option<Open> = None;
    let mut last = None;
    for r in readings {
        if last.is_some_and(|last| r.time_ms - last > GAP) {
            open.take().map(&mut close);
        }
        last = Some(r.time_ms);
        if outside(r.mgdl) {
            let now = open.get_or_insert(Open { start: r.time_ms, last: r.time_ms, extreme: r.mgdl, back: None });
            now.last = r.time_ms;
            now.back = None;
            if worse(r.mgdl, now.extreme) {
                now.extreme = r.mgdl;
            }
        } else if let Some(now) = &mut open {
            let back = *now.back.get_or_insert(r.time_ms);
            if r.time_ms - back >= EPISODE {
                open.take().map(&mut close);
            }
        }
    }
    open.take().map(&mut close);
    found
}

fn days(readings: &[Reading], calendar: &Calendar, from: NaiveDate, to: NaiveDate, now_ms: i64, low: f64, high: f64) -> (Vec<Day>, f64) {
    let mut total = 0;
    let mut with_sensor = 0;
    let days = from
        .iter_days()
        .take_while(|d| *d <= to)
        .map(|date| {
            let from_ms = calendar.midnight(date);
            let to_ms = date.checked_add_days(Days::new(1)).map_or(from_ms + DAY, |next| calendar.midnight(next));
            let readings = between(readings, from_ms, to_ms).to_vec();
            // De hoy solo cuenta lo que ya pasó
            let end = to_ms.min(now_ms).max(from_ms + 1);
            let sensor = covered(&readings, from_ms, end);
            total += end - from_ms;
            with_sensor += sensor;
            Day { date, from_ms, to_ms, stats: Stats::new(&readings, low, high), readings, coverage: sensor as f64 / (end - from_ms) as f64 }
        })
        .collect();
    (days, with_sensor as f64 / (total as f64).max(1.0))
}

fn dawn(days: &[Day], calendar: &Calendar, input: &Input) -> Option<Dawn> {
    let mean = |day: &Day, from: i64, to: i64| {
        let values: Vec<f64> = day.readings.iter().filter(|r| (from * 60..to * 60).contains(&calendar.minute(r.time_ms))).map(|r| r.mgdl).collect();
        (values.len() >= ENOUGH).then(|| values.iter().sum::<f64>() / values.len() as f64)
    };
    let each: Vec<(NaiveDate, f64)> = days
        .iter()
        // Si comió de madrugada, la subida no es del amanecer
        .filter(|day| {
            !input.events.iter().any(|e| {
                e.kind == EventKind::Carbs && (day.from_ms..day.to_ms).contains(&e.time_ms) && calendar.minute(e.time_ms) < 7 * 60
            })
        })
        .filter_map(|day| Some((day.date, mean(day, 6, 7)? - mean(day, 2, 4)?)))
        .collect();
    let mut rises: Vec<f64> = each.iter().map(|(_, rise)| *rise).collect();
    if rises.len() < 5 {
        return None;
    }
    let risen = rises.iter().filter(|r| **r >= 20.0).count();
    Some(Dawn { nights: rises.len(), risen, rise: median(&mut rises), each })
}

impl Analysis {
    pub(crate) fn new(input: &Input, from: NaiveDate, to: NaiveDate) -> Result<Self, ReportError> {
        let calendar = Calendar::new(&input.offsets);
        let today = calendar.date(input.now_ms);
        let to = to.min(today);
        if from > to || (to - from).num_days() > 3_660 {
            return Err(ReportError::Period);
        }
        let (low, high) = (input.low, input.high);
        let all = clean(&input.readings);
        let (days, coverage) = self::days(&all, &calendar, from, to, input.now_ms, low, high);
        let (start, end) = (days[0].from_ms, days[days.len() - 1].to_ms);
        let readings = between(&all, start, end);
        let stats = Stats::new(readings, low, high).ok_or(ReportError::Empty)?;

        let mut by_hour: [Vec<Reading>; 24] = Default::default();
        for r in readings {
            by_hour[calendar.hour(r.time_ms)].push(*r);
        }
        let hours = std::array::from_fn(|h| {
            let mut sorted: Vec<f64> = by_hour[h].iter().map(|r| r.mgdl).collect();
            sorted.sort_by(f64::total_cmp);
            let zones = Stats::new(&by_hour[h], low, high)?.zones;
            let p = |p| percentile(&sorted, p);
            Some(Hour { p10: p(0.10), p25: p(0.25), p50: p(0.50), p75: p(0.75), p90: p(0.90), zones })
        });
        let parts = std::array::from_fn(|p| {
            let some = by_hour[p * 6..p * 6 + 6].concat();
            Part { stats: Stats::new(&some, low, high), above: share(&some, |v| v > HIGH) }
        });
        let lows = episodes(readings, &calendar, |v| v < LOW, |a, b| a < b, |v| v < VERY_LOW);
        let weekdays = std::array::from_fn(|w| {
            let some: Vec<&Day> = days.iter().filter(|d| weekday(d.date) == w && d.stats.is_some()).collect();
            let mut sums = [(0.0, 0usize); 24];
            for r in some.iter().flat_map(|d| &d.readings) {
                let (sum, count) = &mut sums[calendar.hour(r.time_ms)];
                *sum += r.mgdl;
                *count += 1;
            }
            let mut started = [0; 24];
            for e in lows.all.iter().filter(|e| weekday(e.date) == w) {
                started[(e.minute / 60) as usize] += 1;
            }
            Weekday {
                stats: Stats::new(some.iter().flat_map(|d| &d.readings), low, high),
                days: some.len(),
                hours: sums.map(|(sum, count)| (count > 0).then(|| sum / count as f64)),
                lows: started,
            }
        });

        let count = days.len() as u64;
        let previous = from.checked_sub_days(Days::new(count)).zip(from.pred_opt()).and_then(|(from, to)| {
            let (before, covered) = self::days(&all, &calendar, from, to, input.now_ms, low, high);
            let readings = between(&all, before[0].from_ms, before[before.len() - 1].to_ms);
            let stats = Stats::new(readings, low, high)?;
            (covered >= COMPARABLE && coverage >= COMPARABLE).then(|| Comparison { from, to, stats, below: share(readings, |v| v < LOW) })
        });

        let goal = |percent, limit, above| Goal { percent, limit, above };
        let events = [EventKind::Carbs, EventKind::Insulin, EventKind::Exercise, EventKind::Fingerstick, EventKind::Note]
            .into_iter()
            .filter_map(|kind| {
                let some: Vec<f64> = input
                    .events
                    .iter()
                    .filter(|e| e.kind == kind && (start..end).contains(&e.time_ms))
                    .map(|e| e.amount.filter(|a| a.is_finite()).unwrap_or(0.0))
                    .collect();
                // Sumar gramos, unidades y minutos tiene sentido; sumar glucosas de glucómetro, no
                let summed = !matches!(kind, EventKind::Fingerstick | EventKind::Note);
                (!some.is_empty()).then(|| (kind, some.len(), if summed { some.iter().sum() } else { 0.0 }))
            })
            .collect();

        let logged = input
            .events
            .iter()
            .filter(|e| MARKED.contains(&e.kind) && (start..end).contains(&e.time_ms))
            .map(|e| {
                let minutes = e.amount.filter(|a| e.kind == EventKind::Exercise && a.is_finite()).unwrap_or(0.0).clamp(0.0, 1_440.0);
                Logged { kind: e.kind, from_ms: e.time_ms, to_ms: e.time_ms + (minutes * MINUTE as f64) as i64 }
            })
            .collect();

        Ok(Self {
            from,
            to,
            current: to == today,
            low,
            high,
            in_range: goal(share(readings, |v| (LOW..=HIGH).contains(&v)), 70.0, true),
            below: goal(share(readings, |v| v < LOW), 4.0, false),
            very_low: goal(share(readings, |v| v < VERY_LOW), 1.0, false),
            above: goal(share(readings, |v| v > HIGH), 25.0, false),
            very_high: goal(share(readings, |v| v > VERY_HIGH), 5.0, false),
            tight: share(readings, |v| (LOW..=TIGHT).contains(&v)),
            lows,
            highs: episodes(readings, &calendar, |v| v > HIGH, |a, b| a > b, |v| v > VERY_HIGH),
            dawn: dawn(&days, &calendar, input),
            hours,
            parts,
            weekdays,
            previous,
            stats,
            coverage,
            events,
            logged,
            days,
        })
    }

    /// Los tipos que hay en el periodo: cada uno lleva su renglón, el mismo en todos los días.
    pub fn marked(&self) -> Vec<EventKind> {
        MARKED.into_iter().filter(|kind| self.logged.iter().any(|l| l.kind == *kind)).collect()
    }

    pub fn with_data(&self) -> usize {
        self.days.iter().filter(|d| d.stats.is_some()).count()
    }

    /// El de más tiempo en rango, entre los que tienen sensor casi todo el día.
    pub fn best_day(&self) -> Option<&Day> {
        let whole = self.days.iter().filter(|d| d.coverage >= COMPARABLE && d.to_ms - d.from_ms > 20 * HOUR);
        whole.filter(|d| d.stats.is_some()).max_by(|a, b| {
            let of = |d: &Day| d.stats.as_ref().map_or(0.0, Stats::in_range);
            of(a).total_cmp(&of(b))
        })
    }
}
