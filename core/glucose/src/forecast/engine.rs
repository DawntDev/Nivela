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

/// Lo mismo para la flecha. Más corta que la de la curva, para que no tarde en girar. Medido en un millón de lecturas de
/// 25 personas (T1D-UOM, BrisT1D y T1GDUJA, CC BY 4.0), frente a comparar con la lectura de 5 minutos antes: acierta la
/// tendencia el 80 % de las veces en vez del 76 % y cambia casi la mitad. Con pesos aprendidos ganaba un punto, pero
/// veía menos bajadas.
const ARROW_MEMORY: f64 = 4.0;

/// Por debajo de estos mg/dL, una bajada que empieza cuenta antes: la flecha toma la pendiente más inmediata si cae más.
/// Sin esto quedaban sin marcar el 13 % de esas bajadas; así, el 9 %.
const ARROW_LOW: f64 = 100.0;
const ARROW_LOW_MEMORY: f64 = 2.5;

/// La tendencia se va apagando: ninguna subida ni bajada sigue recta mucho tiempo.
const DAMPING: f64 = 40.0;

/// Lo que cambia una glucosa sin freno. Más pendiente que esto es ruido del sensor.
const MAX_SLOPE: f64 = 4.0;

/// Error típico a 30 minutos de una proyección que solo mira la tendencia.
const TREND_SPREAD: f64 = 18.0;

/// Una segunda pendiente, que olvida más despacio: comparada con la otra, dice si el cambio se acelera o se frena.
const SLOW_MEMORY: f64 = 20.0;

/// Por debajo de estos mg/dL la glucosa suele rebotar, y por debajo de estos otros las bajadas suelen frenar.
const REBOUND: f64 = 80.0;
const BRAKE: f64 = 130.0;

/// Cuánto cambia la glucosa a los 15 y a los 30 minutos por cada unidad de: la pendiente, la pendiente lenta, la distancia
/// al promedio de 24 horas, lo que falta para [`REBOUND`], y lo que baja por minuto por lo que falta para [`BRAKE`].
///
/// Ajustado con 37 personas con diabetes tipo 1 (T1D-UOM, BrisT1D y T1GDUJA, CC BY 4.0), a medio camino entre la fórmula
/// anterior y lo que mejor encaja en ellas. Con este código, el error a 30 min baja en 36 de las 37.
const CHANGE: [[f64; 5]; 2] = [[18.9, -10.54, 0.0468, 0.0499, 0.0475], [25.97, -13.62, 0.1182, 0.1125, 0.1067]];

/// Lo que falla dos de cada tres veces a los 15 y a los 30 minutos: un mínimo, y más según la pendiente, cuánto ha variado
/// la glucosa en 24 horas y lo alta que está.
const MARGIN: [[f64; 4]; 2] = [[4.35, 3.59, 0.0276, 0.0143], [7.44, 6.17, 0.0818, 0.0253]];

/// Con esta pendiente o más bajada, la curva no puede subir.
const FALLING: f64 = -0.5;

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

/// NV-G30. La curva que se enseña. Mira hacia dónde va la última media hora y si se acelera o se frena, acerca el resultado
/// al promedio de 24 horas y cuenta con que una bajada suele frenar cerca del límite.
///
/// El primer punto es la última lectura, para que la curva continúe sin salto. Vacía si no hay de dónde sacar una
/// tendencia.
pub fn forecast(readings: &[ForecastReading]) -> Vec<ForecastPoint> {
    let Some(recent) = recent_run(readings) else { return Vec::new() };
    let last = recent[recent.len() - 1];
    let day = between(readings, last.time_ms - DAY, last.time_ms);
    let usual = mean(day);
    let varied = (day.iter().map(|r| (r.mgdl - usual).powi(2)).sum::<f64>() / day.len() as f64).sqrt();
    let (slope, slow) = (fit(recent, MEMORY).slope, fit(recent, SLOW_MEMORY).slope);

    let brake = (-slope).max(0.0) * (BRAKE - last.mgdl).max(0.0);
    let seen = [slope, slow, usual - last.mgdl, (REBOUND - last.mgdl).max(0.0), brake];
    let change = CHANGE.map(|weights| dot(&weights, &seen));
    let margin = MARGIN.map(|weights| dot(&weights, &[1.0, slope.abs(), varied, last.mgdl]));
    let mut lowest = f64::INFINITY;
    steps()
        .map(|minute| {
            let mut change = bend(minute, change);
            // Muchas bajas se recuperan solas o se tratan, pero dibujar la subida mientras cae tranquilizaría sin motivo
            if slope <= FALLING {
                lowest = lowest.min(change);
                change = lowest;
            }
            point(last, minute, last.mgdl + change, bend(minute, margin), true)
        })
        .collect()
}

/// NV-EL30. Solo la tendencia, sin corregir: es la que usa la alarma de baja en camino. NV-G30 acierta más en promedio, pero
/// justo cuando la glucosa va a caer predice de más y avisaría menos.
pub fn trend(readings: &[ForecastReading]) -> Vec<ForecastPoint> {
    let Some(recent) = recent_run(readings) else { return Vec::new() };
    let last = recent[recent.len() - 1];
    let Line { slope, level, noise } = fit(recent, MEMORY);
    steps()
        .map(|minute| {
            let m = f64::from(minute);
            let settle = (-m / 5.0).exp();
            let mgdl = last.mgdl * settle + level * (1.0 - settle) + slope * DAMPING * (1.0 - (-m / DAMPING).exp());
            point(last, minute, mgdl, noise * (1.0 - settle) + TREND_SPREAD * m / f64::from(FORECAST_MINUTES), true)
        })
        .collect()
}

fn steps() -> impl Iterator<Item = i32> {
    (0..=FORECAST_MINUTES).step_by(5)
}

fn dot<const N: usize>(a: &[f64; N], b: &[f64; N]) -> f64 {
    a.iter().zip(b).map(|(x, y)| x * y).sum()
}

/// La curva que sale de 0 y pasa por lo calculado para los 15 y los 30 minutos.
fn bend(minute: i32, [half, full]: [f64; 2]) -> f64 {
    let t = f64::from(minute) / 15.0;
    half * t * (2.0 - t) + full * t * (t - 1.0) / 2.0
}

/// NV-T. El ritmo de la flecha en cada lectura, en mg/dL por minuto: la pendiente de la última media hora hasta ella, con más
/// peso a lo reciente. Comparar solo dos lecturas enseñaría los baches del sensor. Nada donde falten lecturas seguidas.
///
/// Llega unos minutos tarde a un cambio brusco: las alarmas no deben depender de él.
pub fn arrow_rates(readings: &[ForecastReading]) -> Vec<Option<f64>> {
    (1..=readings.len()).map(|end| recent_run(&readings[..end]).map(arrow_rate)).collect()
}

fn arrow_rate(run: &[ForecastReading]) -> f64 {
    let rate = fit(run, ARROW_MEMORY).slope;
    if run[run.len() - 1].mgdl < ARROW_LOW {
        rate.min(fit(run, ARROW_LOW_MEMORY).slope)
    } else {
        rate
    }
}

/// Una recta: cuánto cambia por minuto, a qué altura llega a la última lectura y cuánto se apartan de ella las demás.
struct Line {
    slope: f64,
    level: f64,
    noise: f64,
}

/// `memory` son los minutos en que una lectura pierde casi dos tercios de su peso.
fn fit(run: &[ForecastReading], memory: f64) -> Line {
    let last = run[run.len() - 1];
    let aged = || {
        run.iter().map(|r| {
            let age = (r.time_ms - last.time_ms) as f64 / MINUTE as f64;
            (age, r.mgdl, (age / memory).exp())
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
    Line { slope, level, noise }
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
