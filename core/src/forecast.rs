// SPDX-License-Identifier: GPL-3.0-or-later
//! La predicción de `core/glucose`, para la app por UniFFI.

use nivela_glucose::forecast as engine;
use std::sync::Arc;

/// Una lectura: milisegundos desde 1970 y mg/dL.
#[derive(Clone, Copy, Debug, PartialEq, uniffi::Record)]
pub struct ForecastReading {
    pub time_ms: i64,
    pub mgdl: f64,
}

/// Un punto de la proyección, en mg/dL. `low` y `high` encierran unos dos de cada tres desenlaces.
#[derive(Clone, Copy, Debug, PartialEq, uniffi::Record)]
pub struct ForecastPoint {
    pub time_ms: i64,
    pub mgdl: f64,
    pub low: f64,
    pub high: f64,
    /// Falso si queda tan lejos que solo se enseña su margen
    pub line: bool,
}

fn given(readings: &[ForecastReading]) -> Vec<engine::ForecastReading> {
    readings.iter().map(|r| engine::ForecastReading { time_ms: r.time_ms, mgdl: r.mgdl }).collect()
}

fn shown(points: Vec<engine::ForecastPoint>) -> Vec<ForecastPoint> {
    points.into_iter().map(|p| ForecastPoint { time_ms: p.time_ms, mgdl: p.mgdl, low: p.low, high: p.high, line: p.line }).collect()
}

/// La curva que se enseña por defecto. Basta con las lecturas de las últimas 24 horas.
#[uniffi::export]
pub fn forecast(readings: Vec<ForecastReading>) -> Vec<ForecastPoint> {
    shown(engine::forecast(&given(&readings)))
}

/// Solo la tendencia, para la alarma de baja en camino.
#[uniffi::export]
pub fn trend_forecast(readings: Vec<ForecastReading>) -> Vec<ForecastPoint> {
    shown(engine::trend(&given(&readings)))
}

/// El ritmo de la flecha en cada lectura, en mg/dL por minuto; nada donde aún no hay de dónde sacarlo.
#[uniffi::export]
pub fn arrow_rates(readings: Vec<ForecastReading>) -> Vec<Option<f64>> {
    engine::arrow_rates(&given(&readings))
}

/// Lo aprendido del historial de una persona. Se puede preguntar desde varios hilos a la vez.
#[derive(uniffi::Object)]
pub struct PersonalForecaster(engine::Personal);

/// Aprende de los últimos 30 días; tarda. `utc_offsets_ms` trae, para cada lectura, cuánto se aparta el reloj local de
/// UTC a esa hora: si faltan, cuentan como 0. Nada sin lecturas.
#[uniffi::export]
pub fn learn_forecast(history: Vec<ForecastReading>, utc_offsets_ms: Vec<i32>) -> Option<Arc<PersonalForecaster>> {
    let learned = engine::Personal::learn(&given(&history), |i| utc_offsets_ms.get(i).copied().unwrap_or(0).into())?;
    Some(Arc::new(PersonalForecaster(learned)))
}

#[uniffi::export]
impl PersonalForecaster {
    /// La línea a una hora y el margen a dos. Nada si no hay de dónde sacar una tendencia.
    pub fn forecast(&self, readings: Vec<ForecastReading>, utc_offset_ms: i32) -> Option<Vec<ForecastPoint>> {
        self.0.forecast(&given(&readings), utc_offset_ms.into()).map(shown)
    }
}

impl PersonalForecaster {
    /// Lo mismo, para el servidor del teléfono.
    #[cfg(feature = "embedded-server")]
    pub(crate) fn learned(&self) -> &engine::Personal {
        &self.0
    }
}
