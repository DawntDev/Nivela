// SPDX-License-Identifier: GPL-3.0-or-later
//! Predicción de glucosa. `engine.rs` tiene la curva de siempre y la tendencia de la alarma; `personal.rs`, la que
//! aprende del historial.

mod engine;
mod personal;
#[cfg(test)]
mod tests;

pub use engine::{arrow_rates, forecast, trend, ForecastPoint, ForecastReading};
pub use personal::{Personal, DAYS as PERSONAL_DAYS};

use engine::DAY;
use std::collections::BTreeMap;

/// Con una lectura más vieja que esto, la tendencia ya no dice nada del presente.
const FRESH_MS: i64 = 10 * engine::MINUTE;

/// La curva que toca enseñar ahora: la aprendida si hay, y si no la de siempre. Vacía si la última lectura es vieja.
pub fn current(readings: &[ForecastReading], now_ms: i64, personal: Option<&Personal>, offset_ms: i64) -> Vec<ForecastPoint> {
    match readings.last() {
        Some(last) if now_ms - last.time_ms <= FRESH_MS => {
            personal.and_then(|p| p.forecast(readings, offset_ms)).unwrap_or_else(|| forecast(readings))
        }
        _ => Vec::new(),
    }
}

/// El historial de quien lleva el sensor de la última lectura, en orden. Un sensor anterior solo cuenta hasta que
/// empezó el siguiente, y el que siguió leyendo más de un día después es de otra persona de la casa.
pub fn one_person<'a>(readings: impl Iterator<Item = (&'a str, ForecastReading)>) -> Vec<ForecastReading> {
    let mut sensors: BTreeMap<&str, Vec<ForecastReading>> = BTreeMap::new();
    for (sensor, reading) in readings {
        sensors.entry(sensor).or_default().push(reading);
    }
    let mut sensors: Vec<_> = sensors.into_values().collect();
    for line in &mut sensors {
        line.sort_by_key(|r| r.time_ms);
        line.dedup_by_key(|r| r.time_ms);
    }
    sensors.sort_by_key(|line| std::cmp::Reverse(line[line.len() - 1].time_ms));
    let mut sensors = sensors.into_iter();
    let mut merged = sensors.next().unwrap_or_default();
    for mut older in sensors {
        let start = merged[0].time_ms;
        if older[older.len() - 1].time_ms <= start + DAY {
            older.retain(|r| r.time_ms < start);
            older.append(&mut merged);
            merged = older;
        }
    }
    merged
}
