// SPDX-License-Identifier: GPL-3.0-or-later
//! Del reloj del mundo al de la persona. Quien llama trae los cambios de hora, porque aquí no hay zonas horarias.

use chrono::{DateTime, Datelike, NaiveDate, NaiveTime};
use serde::{Deserialize, Serialize};

pub const MINUTE: i64 = 60_000;
pub const HOUR: i64 = 60 * MINUTE;
pub const DAY: i64 = 24 * HOUR;

/// Desde `since_ms`, el reloj local se aparta de UTC `offset_ms`.
#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
pub struct Offset {
    pub since_ms: i64,
    pub offset_ms: i64,
}

pub struct Calendar(Vec<Offset>);

impl Calendar {
    pub fn new(offsets: &[Offset]) -> Self {
        let mut offsets = offsets.to_vec();
        offsets.sort_by_key(|o| o.since_ms);
        Self(offsets)
    }

    /// Antes del primer cambio conocido vale el primero; sin ninguno, UTC.
    pub fn offset(&self, ms: i64) -> i64 {
        let after = self.0.partition_point(|o| o.since_ms <= ms);
        self.0.get(after.saturating_sub(1)).map_or(0, |o| o.offset_ms)
    }

    fn local(&self, ms: i64) -> i64 {
        ms + self.offset(ms)
    }

    pub fn date(&self, ms: i64) -> NaiveDate {
        DateTime::from_timestamp_millis(self.local(ms)).map_or(NaiveDate::MIN, |t| t.date_naive())
    }

    /// Minutos desde la medianoche, según el reloj de la pared.
    pub fn minute(&self, ms: i64) -> i64 {
        self.local(ms).rem_euclid(DAY) / MINUTE
    }

    pub fn hour(&self, ms: i64) -> usize {
        (self.minute(ms) / 60) as usize
    }

    /// Cuándo empieza un día: dure 23, 24 o 25 horas.
    pub fn midnight(&self, date: NaiveDate) -> i64 {
        let wall = date.and_time(NaiveTime::MIN).and_utc().timestamp_millis();
        let guess = wall - self.offset(wall);
        wall - self.offset(guess)
    }
}

/// De lunes, 0, a domingo, 6.
pub fn weekday(date: NaiveDate) -> usize {
    date.weekday().num_days_from_monday() as usize
}
