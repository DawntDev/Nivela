//! La predicción que se manda a la web y a las apps. La cuenta está en `core/glucose`; aquí se leen los datos y se guarda
//! lo aprendido entre una petición y la siguiente.

use std::sync::{Arc, Mutex, PoisonError};

use nivela_glucose::forecast::{current, one_person, ForecastPoint, ForecastReading, Personal, PERSONAL_DAYS};

use crate::db::Db;

const DAY_MS: i64 = 86_400_000;
/// Lo que pasó a esta hora en los días anteriores tiene que estar dentro.
const LEARN_AGAIN_MS: i64 = 6 * 3_600_000;

struct Learned {
    at_ms: i64,
    sensor: String,
    personal: Option<Personal>,
}

#[derive(Clone, Default)]
pub struct Forecasts(Arc<Mutex<Option<Learned>>>);

impl Forecasts {
    /// La predicción de ahora. La primera vez con el historial, y luego cada seis horas, tarda lo que tarde en aprender.
    pub fn current(&self, db: &Db, now_ms: i64, personal: bool, tz_offset_secs: i32) -> Vec<ForecastPoint> {
        // Un poco más de un día, que es lo que miran las dos
        let recent = db.forecast_readings(now_ms - DAY_MS - DAY_MS / 24).unwrap_or_default();
        let offset_ms = i64::from(tz_offset_secs) * 1000;
        let line = person(&recent);
        let usual = current(&line, now_ms, None, offset_ms);
        let Some((sensor, _)) = recent.last().filter(|_| personal && !usual.is_empty()) else {
            return usual;
        };

        let mut kept = self.0.lock().unwrap_or_else(PoisonError::into_inner);
        if !kept.as_ref().is_some_and(|k| k.sensor == *sensor && (0..LEARN_AGAIN_MS).contains(&(now_ms - k.at_ms))) {
            let history = person(&db.forecast_readings(now_ms - PERSONAL_DAYS * DAY_MS).unwrap_or_default());
            *kept = Some(Learned { at_ms: now_ms, sensor: sensor.clone(), personal: Personal::learn(&history, |_| offset_ms) });
        }
        current(&line, now_ms, kept.as_ref().and_then(|k| k.personal.as_ref()), offset_ms)
    }

    /// Cambió la calibración: lo aprendido era de otros valores.
    pub fn forget(&self) {
        *self.0.lock().unwrap_or_else(PoisonError::into_inner) = None;
    }
}

pub fn person(readings: &[(String, ForecastReading)]) -> Vec<ForecastReading> {
    one_person(readings.iter().map(|(sensor, reading)| (sensor.as_str(), *reading)))
}
