// SPDX-License-Identifier: GPL-3.0-or-later
//! Writes the data behind the charts of `src/pages/modelos.astro`. The readings are made up, except for `real.json`: nights
//! and mornings of someone who uses Nivela and agreed to show them, without dates. The arrows and forecasts come from the
//! real code. After changing a formula, from `docs/scripts/charts/`:
//!
//! ```sh
//! cargo run > ../../src/data/models.json
//! cargo run -- alarms > ../../src/data/alarms.json
//! ```

use nivela_glucose::forecast::{arrow_rates, forecast, trend, ForecastPoint, ForecastReading, Personal};
use nivela_glucose::{pace, PaceLimits};
use serde_json::{json, Value};

const MIN: i64 = 60_000;
const DAY: i64 = 1440;
/// Midnight UTC, and the clock of these people
const START: i64 = 1_766_966_400_000;

/// A smooth hill: 0 far from `at`, 1 on it.
fn hill(minute: f64, at: f64, width: f64) -> f64 {
    (-((minute - at) / width).powi(2)).exp()
}

/// From 0 to 1 around `at`.
fn step(minute: f64, at: f64, width: f64) -> f64 {
    1.0 / (1.0 + (-(minute - at) / width).exp())
}

/// What a sensor adds on its own; always the same for the same minute.
fn jitter(minute: i64) -> f64 {
    let m = minute as f64;
    1.1 * (m / 3.1).sin() + 0.8 * (m / 7.7 + 1.0).sin() + 0.6 * (m / 1.7 + 2.0).sin()
}

/// A reading every `every` minutes, from `from` to `to`.
fn readings(from: i64, to: i64, every: i64, value: impl Fn(f64) -> f64) -> Vec<ForecastReading> {
    (from..=to)
        .step_by(every as usize)
        .map(|m| ForecastReading { time_ms: START + m * MIN, mgdl: (value(m as f64) + jitter(m)).round() })
        .collect()
}

fn minute(time_ms: i64) -> i64 {
    (time_ms - START) / MIN
}

fn round(value: f64, digits: i32) -> f64 {
    let scale = 10f64.powi(digits);
    (value * scale).round() / scale
}

fn points(of: &[ForecastPoint]) -> Vec<Value> {
    of.iter().map(|p| json!([round(p.mgdl, 1), round(p.low, 0) as i64, round(p.high, 0) as i64])).collect()
}

/// Until `end`, as if the rest had not happened yet.
fn known(all: &[ForecastReading], end: i64) -> &[ForecastReading] {
    &all[..all.partition_point(|r| minute(r.time_ms) <= end)]
}

/// The change in the last five minutes, per minute. Nothing after a gap.
fn now_rate(all: &[ForecastReading], i: usize) -> Option<f64> {
    let before = all[..i].iter().rev().find(|r| all[i].time_ms - r.time_ms >= 5 * MIN)?;
    let minutes = (all[i].time_ms - before.time_ms) as f64 / MIN as f64;
    (minutes <= 16.0).then(|| (all[i].mgdl - before.mgdl) / minutes)
}

/// The limits the app starts with.
const LIMITS: PaceLimits = PaceLimits { urgent: 54.0, low: 70.0, high: 250.0 };

/// «Baja en camino», as in `conditions` of `Alarms.kt`.
fn rings(all: &[ForecastReading]) -> bool {
    all[all.len() - 1].mgdl >= LIMITS.low && pace(all, &LIMITS).is_some_and(|p| p.down.coming)
}

/// What the alarms look at on every reading: minute, mg/dL, change per minute over five minutes, NV-T, and the lowest and
/// highest that NV-EL30 expects in half an hour. `src/lib/alarms.ts` turns it into alarms with the limits the reader picks.
fn alarms(all: &[ForecastReading]) -> Value {
    let rates = arrow_rates(all);
    let rows: Vec<Value> = (0..all.len())
        .filter(|&i| minute(all[i].time_ms) >= 0)
        .map(|i| {
            let now = all[i].mgdl;
            let ahead: Vec<f64> = trend(&all[..=i]).iter().rev().take(2).map(|p| p.mgdl).collect();
            let edge = |pick: fn(f64, f64) -> f64| round(ahead.iter().copied().fold(now, pick), 1);
            json!([
                minute(all[i].time_ms), now, now_rate(all, i).map(|r| round(r, 2)), rates[i].map(|r| round(r, 3)), edge(f64::min), edge(f64::max),
            ])
        })
        .collect();
    json!(rows)
}

fn alarm_scenes() -> Value {
    let real: serde_json::Map<String, Value> = serde_json::from_str(include_str!("real.json")).expect("valid real.json");
    let mut scenes: serde_json::Map<String, Value> = real
        .iter()
        .map(|(id, rows)| {
            let number = |v: &Value| v.as_f64().expect("a number");
            let rows = rows.as_array().expect("readings");
            let all: Vec<ForecastReading> =
                rows.iter().map(|r| ForecastReading { time_ms: START + number(&r[0]) as i64 * MIN, mgdl: number(&r[1]) }).collect();
            (id.clone(), alarms(&all))
        })
        .collect();
    let mut add = |id: &str, to: i64, value: &dyn Fn(f64) -> f64| scenes.insert(id.into(), alarms(&readings(-90, to, 1, value)));
    add("fast", 150, &|m| 152.0 - 106.0 * step(m, 48.0, 10.0) + 72.0 * step(m, 100.0, 8.0));
    add("slow", 180, &|m| 112.0 - 60.0 * step(m, 75.0, 22.0));
    add("false", 120, &|m| 130.0 - 50.0 * step(m, 42.0, 8.0));
    add("low", 180, &|m| 96.0 - 31.0 * step(m, 28.0, 8.0));
    add("urgent", 180, &|m| 96.0 - 47.0 * step(m, 32.0, 9.0));
    add("meal", 260, &|m| 125.0 + 165.0 * step(m, 52.0, 10.0) - 150.0 * step(m, 180.0, 18.0));
    add("high", 330, &|m| 190.0 + 95.0 * step(m, 42.0, 13.0));
    let mut gap = readings(-90, 120, 1, |m| 122.0 + 10.0 * (m / 31.0).sin());
    gap.retain(|r| !(25..=78).contains(&minute(r.time_ms)));
    scenes.insert("gap".into(), alarms(&gap));
    json!(scenes)
}

fn arrow(name: &str, all: &[ForecastReading], from: i64) -> Value {
    let rates = arrow_rates(all);
    let rows: Vec<Value> = (0..all.len())
        .filter(|&i| minute(all[i].time_ms) >= from)
        .map(|i| json!([minute(all[i].time_ms) - from, all[i].mgdl, now_rate(all, i).map(|r| round(r, 2)), rates[i].map(|r| round(r, 2))]))
        .collect();
    json!({ "id": name, "rows": rows })
}

/// Every reading from `from` to `to`, and what each model said at each of them.
fn film(
    name: &str,
    all: &[ForecastReading],
    from: i64,
    to: i64,
    models: &[(&str, &dyn Fn(&[ForecastReading]) -> Vec<ForecastPoint>)],
) -> Value {
    let shown: Vec<Value> =
        all.iter().filter(|r| (from..=to).contains(&minute(r.time_ms))).map(|r| json!([minute(r.time_ms) - from, r.mgdl])).collect();
    let moments: Vec<i64> = (from + 30..=to).step_by(5).collect();
    let said: serde_json::Map<String, Value> = models
        .iter()
        .map(|(model, run)| (model.to_string(), moments.iter().map(|&m| json!(points(&run(known(all, m))))).collect()))
        .collect();
    let rings: Vec<i64> = moments.into_iter().filter(|&m| rings(known(all, m))).map(|m| m - from).collect();
    json!({ "id": name, "start": from.rem_euclid(DAY), "readings": shown, "first": 30, "said": said, "rings": rings })
}

/// What NV-G30 says at one moment, after half an hour that went as `path` says (0 is now, -30 half an hour ago) and a day
/// around `usual`.
fn variant(name: &str, usual: f64, path: impl Fn(f64) -> f64) -> Value {
    let all: Vec<ForecastReading> = (-DAY..=0)
        .step_by(5)
        .map(|m| {
            let m = m as f64;
            let mgdl = if m < -30.0 { usual + 30.0 * (m / 40.0).sin() } else { path(m) };
            ForecastReading { time_ms: START + m as i64 * MIN, mgdl }
        })
        .collect();
    let shown: Vec<Value> = all[all.len() - 7..].iter().map(|r| json!([minute(r.time_ms), round(r.mgdl, 1)])).collect();
    json!({ "name": name, "readings": shown, "said": points(&forecast(&all)) })
}

fn main() {
    if std::env::args().nth(1).as_deref() == Some("alarms") {
        return println!("{}", alarm_scenes());
    }

    // A sensor that reports every minute
    let bump = readings(-120, 75, 1, |m| 150.0 - 19.0 * hill(m, 31.0, 4.5) + 9.0 * hill(m, 41.0, 4.0));
    let meal = readings(-120, 75, 1, |m| 112.0 + 88.0 * step(m, 38.0, 8.0));
    let low = readings(-120, 75, 1, |m| 104.0 - 44.0 * step(m, 42.0, 9.0));
    let gentle = readings(-120, 75, 1, |m| 118.0 + 62.0 * step(m, 40.0, 13.0));
    let turn = readings(-120, 75, 1, |m| 130.0 + 78.0 * step(m, 26.0, 6.0) - 82.0 * step(m, 54.0, 6.0));
    let mut gap = readings(-120, 75, 1, |m| 168.0 - 46.0 * step(m, 36.0, 13.0));
    gap.retain(|r| !(21..=44).contains(&minute(r.time_ms)));
    let five = readings(-120, 75, 5, |m| 112.0 + 88.0 * step(m, 38.0, 8.0));

    // A sensor that reports every five, with a whole day behind it
    let rise = readings(-DAY, 210, 5, |m| 125.0 + 85.0 * (step(m, 70.0, 12.0) - 0.75 * step(m, 165.0, 16.0)));
    let steady = readings(-DAY, 210, 5, |m| 118.0 + 9.0 * (m / 31.0).sin());
    let fast = readings(-DAY, 210, 5, |m| 172.0 - 114.0 * step(m, 90.0, 7.5) + 48.0 * step(m, 145.0, 9.0));
    let slow = readings(-DAY, 210, 5, |m| 150.0 - 88.0 * step(m, 105.0, 28.0));

    let brakes = readings(-DAY, 210, 5, |m| 120.0 + 95.0 * step(m, 75.0, 11.0) - 30.0 * step(m, 190.0, 18.0));
    let high = readings(-DAY, 210, 5, |m| if m < -180.0 { 150.0 } else { 242.0 + 6.0 * (m / 27.0).sin() });
    let under = readings(-DAY, 210, 5, |m| 138.0 - 82.0 * step(m, 72.0, 15.0) + 70.0 * step(m, 142.0, 10.0));
    let noisy = readings(-DAY, 210, 5, |m| 140.0 + 9.0 * (m / 4.1).sin() + 7.0 * (m * 1.3).cos());
    let above = readings(-DAY, 210, 5, |m| 262.0 - 118.0 * step(m, 90.0, 8.0));
    let stops = readings(-DAY, 210, 5, |m| 152.0 - 76.0 * step(m, 88.0, 6.5) + 12.0 * step(m, 150.0, 12.0));

    // A month of someone who has breakfast at 8:00, lunch at 14:00 and dinner at 20:30, never exactly the same
    let today = 29 * DAY;
    let life = |m: f64, fasting: bool| {
        let day = (m / DAY as f64).floor();
        let clock = m - day * DAY as f64;
        let differs = |k: f64| (day * 2.4 + k).sin() * 0.6 + (day * 5.3 + 3.0 * k).sin() * 0.4;
        let eaten = |at: f64, rise: f64, k: f64| {
            let since = clock - at - 25.0 * differs(k);
            rise * (1.0 + 0.5 * differs(k + 1.0)) * (step(since, 38.0, 9.0) - step(since, 130.0, 22.0))
        };
        // What no clock explains: it wanders all day
        let wanders =
            13.0 * (m / 29.3).sin() * (m / 611.0).sin() + 11.0 * (m / 21.7 + 1.0).sin() * (m / 437.0).cos() + 8.0 * (m / 83.0).sin();
        let breakfast = if fasting && m >= today as f64 { 0.0 } else { eaten(480.0, 85.0, 0.0) };
        118.0 + wanders + breakfast + eaten(840.0, 62.0, 2.0) + eaten(1230.0, 70.0, 4.0)
    };
    let month = readings(0, 30 * DAY, 5, |m| life(m, false));
    // The same month, but today there is no breakfast
    let fasting = readings(0, 30 * DAY, 5, |m| life(m, true));
    // Learned the night before: nothing of the day on the chart
    let learned = Personal::learn(known(&month, today - 1), |_| 0).expect("a month of readings");
    let history = |r: &[ForecastReading]| learned.forecast(r, 0).unwrap_or_default();
    let days: Vec<ForecastReading> = month.iter().copied().filter(|r| minute(r.time_ms) >= today - 2 * DAY).collect();
    let started = Personal::learn(known(&days, today - 1), |_| 0).expect("two days of readings");
    let beginner = |r: &[ForecastReading]| started.forecast(r, 0).unwrap_or_default();

    // All of them reach their value now; what changes is one thing at a time
    let variants = json!([
        { "id": "path", "options": [
            variant("Todo al final", 150.0, |m| 150.0 + m.max(-10.0) * 2.0),
            variant("Parejo", 150.0, |m| 150.0 + m * 2.0 / 3.0),
            variant("Todo al principio", 150.0, |m| 150.0 + (m + 20.0).min(0.0) * 2.0),
        ] },
        { "id": "speed", "options": [
            variant("3 por minuto", 150.0, |m| 150.0 + 3.0 * m),
            variant("2 por minuto", 150.0, |m| 150.0 + 2.0 * m),
            variant("1 por minuto", 150.0, |m| 150.0 + m),
            variant("Quieta", 150.0, |_| 150.0),
        ] },
        { "id": "level", "options": [
            variant("Desde 200", 140.0, |m| 200.0 - 1.5 * m),
            variant("Desde 140", 140.0, |m| 140.0 - 1.5 * m),
            variant("Desde 100", 140.0, |m| 100.0 - 1.5 * m),
            variant("Desde 65", 140.0, |m| 65.0 - 1.5 * m),
        ] },
        { "id": "usual", "options": [
            variant("Promedio de 220", 220.0, |_| 150.0),
            variant("Promedio de 150", 150.0, |_| 150.0),
            variant("Promedio de 100", 100.0, |_| 150.0),
        ] },
    ]);

    let out = json!({
        "arrow": [
            arrow("bump", &bump, 0), arrow("meal", &meal, 0), arrow("gentle", &gentle, 0), arrow("turn", &turn, 0),
            arrow("low", &low, 0), arrow("five", &five, 0), arrow("gap", &gap, 0),
        ],
        "variants": variants,
        "g30": [
            film("rise", &rise, 0, 210, &[("g30", &forecast)]),
            film("brakes", &brakes, 0, 210, &[("g30", &forecast)]),
            film("steady", &steady, 0, 210, &[("g30", &forecast)]),
            film("high", &high, 0, 210, &[("g30", &forecast)]),
            film("fall", &fast, 0, 210, &[("g30", &forecast)]),
            film("under", &under, 0, 210, &[("g30", &forecast)]),
            film("noisy", &noisy, 0, 210, &[("g30", &forecast)]),
        ],
        "g120": [
            film("breakfast", &month, today + 420, today + 720, &[("g30", &forecast), ("g120", &history)]),
            film("lunch", &month, today + 780, today + 1080, &[("g30", &forecast), ("g120", &history)]),
            film("fasting", &fasting, today + 420, today + 720, &[("g30", &forecast), ("g120", &history)]),
            film("beginner", &days, today + 420, today + 720, &[("g30", &forecast), ("g120", &beginner)]),
            film("night", &month, today + 120, today + 420, &[("g30", &forecast), ("g120", &history)]),
        ],
        "el30": [
            film("fast", &fast, 0, 210, &[("g30", &forecast), ("el30", &trend)]),
            film("slow", &slow, 0, 210, &[("g30", &forecast), ("el30", &trend)]),
            film("above", &above, 0, 210, &[("g30", &forecast), ("el30", &trend)]),
            film("stops", &stops, 0, 210, &[("g30", &forecast), ("el30", &trend)]),
        ],
    });
    println!("{out}");
}
