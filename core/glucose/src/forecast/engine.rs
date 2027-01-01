// SPDX-License-Identifier: GPL-3.0-or-later
//! El cálculo de la curva punteada, el mismo para la app y para los dos servidores.
//!
//! Solo mira lecturas ya recibidas, que deben venir en orden. No sabe de comida ni de insulina, y por eso lleva margen.

use serde::Serialize;

/// Una lectura: milisegundos desde 1970 y mg/dL.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct ForecastReading {
    pub time_ms: i64,
    pub mgdl: f64,
}

/// Un punto de la proyección, en mg/dL. `low` y `high` encierran unos dos de cada tres desenlaces.
#[derive(Clone, Copy, Debug, PartialEq, Serialize)]
pub struct ForecastPoint {
    #[serde(rename = "date")]
    pub time_ms: i64,
    pub mgdl: f64,
    pub low: f64,
    pub high: f64,
    /// Falso si queda tan lejos que solo se enseña su margen
    pub line: bool,
}

pub(super) const MINUTE: i64 = 60_000;
pub(super) const DAY: i64 = 1440 * MINUTE;

/// Hasta dónde se proyecta la curva. Más allá, sin saber de comidas ni dosis, sería adivinar.
const FORECAST_MINUTES: i32 = 30;
const WINDOW_MS: i64 = 30 * MINUTE;
const MAX_STEP_MS: i64 = 16 * MINUTE;

/// Peso de una lectura según su edad, en minutos: lo reciente manda.
const MEMORY: f64 = 9.0;

/// La tendencia se va apagando: ninguna subida ni bajada sigue recta mucho tiempo.
const DAMPING: f64 = 40.0;

/// Lo que cambia una glucosa sin freno. Más pendiente que esto es ruido del sensor.
const MAX_SLOPE: f64 = 4.0;

/// Error típico a 30 minutos de una proyección que solo mira la tendencia, y el de la corregida.
const TREND_SPREAD: f64 = 18.0;
const SPREAD: f64 = 16.0;

/// La tendencia sola exagera. Medido en 39 personas con diabetes tipo 1: cuánto de ella se cumple y cuánto vuelve la
/// glucosa a su promedio de 24 horas, a los 15 y a los 30 minutos. Baja el error a 30 min de 24,2 a 22,0 mg/dL.
const KEPT: [f64; 2] = [0.697, 0.623];
const PULL: [f64; 2] = [0.048, 0.115];

/// Las lecturas entre dos momentos, los dos incluidos.
pub(super) fn between(readings: &[ForecastReading], from: i64, to: i64) -> &[ForecastReading] {
    &readings[readings.partition_point(|r| r.time_ms < from)..readings.partition_point(|r| r.time_ms <= to)]
}

pub(super) fn mean(readings: &[ForecastReading]) -> f64 {
    readings.iter().map(|r| r.mgdl).sum::<f64>() / readings.len() as f64
}

/// Las lecturas seguidas de la última media hora; nada si son menos de tres o no llegan a diez minutos.
pub(super) fn recent_run(readings: &[ForecastReading]) -> Option<&[ForecastReading]> {
    let last = readings.last()?;
    let mut first = readings.len() - 1;
    while first > 0
        && last.time_ms - readings[first - 1].time_ms <= WINDOW_MS
        && readings[first].time_ms - readings[first - 1].time_ms <= MAX_STEP_MS
    {
        first -= 1;
    }
    let run = &readings[first..];
    (run.len() >= 3 && last.time_ms - run[0].time_ms >= 10 * MINUTE).then_some(run)
}

/// La curva que se enseña: ajusta una recta a la última media hora, con más peso a lo reciente, la prolonga
/// amortiguada y la acerca al promedio de 24 horas.
///
/// El primer punto es la última lectura, para que la curva continúe sin salto. Vacía si no hay de dónde sacar una
/// tendencia.
pub fn forecast(readings: &[ForecastReading]) -> Vec<ForecastPoint> {
    let Some(last) = readings.last() else { return Vec::new() };
    let day = mean(between(readings, last.time_ms - DAY, last.time_ms));
    project(readings, SPREAD, |minute, value| {
        let far = ((minute - 15.0) / 15.0).clamp(0.0, 1.0);
        let kept = KEPT[0] + (KEPT[1] - KEPT[0]) * far;
        let pull = if minute < 15.0 { PULL[0] * minute / 15.0 } else { PULL[0] + (PULL[1] - PULL[0]) * far };
        last.mgdl + kept * (value - last.mgdl) + pull * (day - last.mgdl)
    })
}

/// Solo la tendencia, sin corregir: es la que usa la alarma de baja en camino. La corregida acierta más en promedio,
/// pero justo cuando la glucosa va a caer predice de más y avisaría menos.
pub fn trend(readings: &[ForecastReading]) -> Vec<ForecastPoint> {
    project(readings, TREND_SPREAD, |_, value| value)
}

fn project(readings: &[ForecastReading], spread: f64, correct: impl Fn(f64, f64) -> f64) -> Vec<ForecastPoint> {
    let Some(recent) = recent_run(readings) else { return Vec::new() };
    let last = recent[recent.len() - 1];

    let aged = || {
        recent.iter().map(|r| {
            let age = (r.time_ms - last.time_ms) as f64 / MINUTE as f64;
            (age, r.mgdl, (age / MEMORY).exp())
        })
    };
    let total: f64 = aged().map(|(_, _, w)| w).sum();
    let mean_x = aged().map(|(x, _, w)| w * x).sum::<f64>() / total;
    let mean_y = aged().map(|(_, y, w)| w * y).sum::<f64>() / total;
    let xy: f64 = aged().map(|(x, y, w)| w * (x - mean_x) * (y - mean_y)).sum();
    let xx: f64 = aged().map(|(x, _, w)| w * (x - mean_x).powi(2)).sum();
    let slope = (xy / xx).clamp(-MAX_SLOPE, MAX_SLOPE);
    let level = mean_y - slope * mean_x;
    let noise = (aged().map(|(x, y, w)| w * (y - level - slope * x).powi(2)).sum::<f64>() / total).sqrt();

    (0..=FORECAST_MINUTES)
        .step_by(5)
        .map(|minute| {
            let m = f64::from(minute);
            let settle = (-m / 5.0).exp();
            let trend = last.mgdl * settle + level * (1.0 - settle) + slope * DAMPING * (1.0 - (-m / DAMPING).exp());
            let margin = noise * (1.0 - settle) + spread * m / f64::from(FORECAST_MINUTES);
            point(last, minute, correct(m, trend), margin, true)
        })
        .collect()
}

/// Dentro de lo que mide un sensor; si la última lectura ya se sale, la curva no la contradice.
pub(super) fn point(last: ForecastReading, minute: i32, mgdl: f64, margin: f64, line: bool) -> ForecastPoint {
    let (floor, ceiling) = (last.mgdl.min(40.0), last.mgdl.max(400.0));
    ForecastPoint {
        time_ms: last.time_ms + i64::from(minute) * MINUTE,
        mgdl: mgdl.clamp(floor, ceiling),
        low: (mgdl - margin).clamp(floor, ceiling),
        high: (mgdl + margin).clamp(floor, ceiling),
        line,
    }
}
