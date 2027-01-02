// SPDX-License-Identifier: GPL-3.0-or-later
//! Las lecturas de los sensores de este teléfono, en SQLite.
//!
//! Guarda lo que dio el sensor, sin calibrar, y las calibraciones aparte: así se puede cambiar una sin perder el dato. Se
//! llena con una copia del historial del motor de Juggluco (`polls.dat`), que de momento sigue siendo el que manda.

use std::sync::{Mutex, MutexGuard};

use nivela_glucose::{Calibration, Calibrations, SensorCalibration};
use rusqlite::{params, Connection, OptionalExtension};

const SCHEMA: &str = "
CREATE TABLE sensors (
    id           INTEGER PRIMARY KEY,
    name         TEXT NOT NULL UNIQUE,
    generation   INTEGER NOT NULL,
    start        INTEGER NOT NULL,
    calibrations TEXT
);
-- `position` es el lugar en el historial del motor: en casi todos los sensores, el minuto desde que se puso
CREATE TABLE readings (
    sensor   INTEGER NOT NULL REFERENCES sensors(id) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    time     INTEGER NOT NULL,
    mgdl     INTEGER NOT NULL,
    rate     REAL,
    PRIMARY KEY (sensor, position)
) WITHOUT ROWID;
CREATE INDEX readings_by_time ON readings(sensor, time);
CREATE TABLE trials (
    sensor    INTEGER PRIMARY KEY REFERENCES sensors(id) ON DELETE CASCADE,
    since     INTEGER NOT NULL,
    state     TEXT NOT NULL,
    same      INTEGER NOT NULL DEFAULT 0,
    different INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE trial_readings (
    sensor   INTEGER NOT NULL REFERENCES trials(sensor) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    time     INTEGER NOT NULL,
    mgdl     INTEGER NOT NULL,
    rate     REAL,
    PRIMARY KEY (sensor, position)
) WITHOUT ROWID;
CREATE TABLE trial_misses (
    id     INTEGER PRIMARY KEY,
    sensor INTEGER NOT NULL REFERENCES trials(sensor) ON DELETE CASCADE,
    at     INTEGER NOT NULL,
    what   TEXT NOT NULL
);
";
const VERSION: i32 = 1;

/// Un registro del historial del motor (`ScanData`): hora, lugar, mg/dL, tendencia y ritmo, de 4 bytes cada uno.
const RECORD: usize = 20;

#[derive(Debug, Clone, PartialEq, uniffi::Error)]
pub enum StoreError {
    Failed { detail: String },
}

impl std::fmt::Display for StoreError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let Self::Failed { detail } = self;
        write!(f, "{detail}")
    }
}

impl std::error::Error for StoreError {}

impl From<rusqlite::Error> for StoreError {
    fn from(e: rusqlite::Error) -> Self {
        Self::Failed { detail: e.to_string() }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct StoredSensor {
    pub name: String,
    /// El código de familia del motor.
    pub generation: i32,
    /// En segundos; 0 si no se sabe.
    pub start: i64,
}

#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct StoredReading {
    /// En segundos.
    pub time: i64,
    /// Ya calibrada, si había calibración.
    pub mgdl: i32,
}

#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct StoredCalibration {
    pub time_ms: i64,
    pub a: f64,
    /// En mg/dL.
    pub b: f64,
}

/// Cuántas lecturas coinciden entre dos copias del mismo historial.
#[derive(Debug, Clone, Copy, Default, PartialEq, uniffi::Record)]
pub struct StoreCheck {
    pub same: u32,
    pub different: u32,
    /// Están en el motor y aquí no.
    pub absent: u32,
}

#[derive(uniffi::Object)]
pub struct ReadingStore(Mutex<Connection>);

/// Un registro válido de `polls.dat`.
#[derive(Debug, Clone, Copy, PartialEq)]
pub(crate) struct Poll {
    pub position: i32,
    pub time: i64,
    pub mgdl: i32,
    pub rate: Option<f32>,
}

fn fields(record: &[u8]) -> (u32, i32, f32) {
    let n = |at: usize| u32::from_le_bytes([record[at], record[at + 1], record[at + 2], record[at + 3]]);
    (n(0), n(8) as i32, f32::from_bits(n(16)))
}

/// Las mismas condiciones que `ScanData::valid`.
pub(crate) fn polls(first: i32, raw: &[u8]) -> impl Iterator<Item = Poll> + '_ {
    raw.chunks_exact(RECORD).zip(first..).filter_map(|(record, position)| {
        let (time, mgdl, rate) = fields(record);
        let valid = (1..552).contains(&mgdl) && time > 1_598_911_200 && time < 2_145_909_600;
        valid.then(|| Poll { position, time: time.into(), mgdl, rate: (!rate.is_nan()).then_some(rate) })
    })
}

/// Los lugares de los que aún no llegó nada. Los que el sensor no pudo medir llevan un ritmo NaN y no cuentan.
pub(crate) fn holes(first: i32, raw: &[u8]) -> Vec<i32> {
    raw.chunks_exact(RECORD).zip(first..).filter(|(record, _)| matches!(fields(record), (_, 0, rate) if !rate.is_nan())).map(|(_, at)| at).collect()
}

#[uniffi::export]
impl ReadingStore {
    #[uniffi::constructor]
    pub fn open(path: String) -> Result<Self, StoreError> {
        let mut db = Connection::open(path)?;
        db.pragma_update(None, "journal_mode", "WAL")?;
        db.pragma_update(None, "synchronous", "NORMAL")?;
        db.pragma_update(None, "busy_timeout", 5000)?;
        db.pragma_update(None, "foreign_keys", "ON")?;
        let version: i32 = db.pragma_query_value(None, "user_version", |r| r.get(0))?;
        if version > VERSION {
            return Err(StoreError::Failed { detail: format!("made by a newer version ({version})") });
        }
        if version < 1 {
            let tx = db.transaction()?;
            tx.execute_batch(SCHEMA)?;
            tx.pragma_update(None, "user_version", VERSION)?;
            tx.commit()?;
        }
        Ok(Self(Mutex::new(db)))
    }

    /// Copia un tramo del historial del motor. `first` es el lugar del primer registro de `raw`. Devuelve cuántas
    /// lecturas eran nuevas o cambiaron; lo que ya no esté en el motor se queda.
    pub fn copy(&self, sensor: StoredSensor, first: i32, raw: Vec<u8>) -> Result<u32, StoreError> {
        let mut db = self.lock();
        let tx = db.transaction()?;
        tx.execute(
            "INSERT INTO sensors (name, generation, start) VALUES (?1, ?2, ?3) ON CONFLICT(name) DO UPDATE SET
             generation = excluded.generation, start = CASE WHEN excluded.start > 0 THEN excluded.start ELSE start END",
            params![sensor.name, sensor.generation, sensor.start],
        )?;
        let id = sensor_id(&tx, &sensor.name)?;
        let mut changed = 0;
        {
            let mut put = tx.prepare_cached(
                "INSERT INTO readings (sensor, position, time, mgdl, rate) VALUES (?1, ?2, ?3, ?4, ?5)
                 ON CONFLICT(sensor, position) DO UPDATE SET time = excluded.time, mgdl = excluded.mgdl, rate = excluded.rate
                 WHERE time <> excluded.time OR mgdl <> excluded.mgdl OR rate IS NOT excluded.rate",
            )?;
            for p in polls(first, &raw) {
                changed += put.execute(params![id, p.position, p.time, p.mgdl, p.rate])?;
            }
        }
        tx.commit()?;
        Ok(changed as u32)
    }

    /// Sustituye las calibraciones de un sensor. Sin puntos, se quedan sus lecturas tal cual.
    pub fn set_calibrations(&self, sensor: String, past: bool, points: Vec<StoredCalibration>) -> Result<(), StoreError> {
        let points: Vec<_> = points.into_iter().map(|c| Calibration { time_ms: c.time_ms, a: c.a, b: c.b }).collect();
        let text = (!points.is_empty())
            .then(|| serde_json::to_string(&SensorCalibration { sensor_id: sensor.clone(), past, points }))
            .transpose()
            .map_err(|e| StoreError::Failed { detail: e.to_string() })?;
        self.lock().execute("UPDATE sensors SET calibrations = ?2 WHERE name = ?1 AND calibrations IS NOT ?2", params![sensor, text])?;
        Ok(())
    }

    pub fn sensors(&self) -> Result<Vec<StoredSensor>, StoreError> {
        let db = self.lock();
        let mut find = db.prepare_cached("SELECT name, generation, start FROM sensors ORDER BY start DESC, id DESC")?;
        let found = find.query_map([], |r| Ok(StoredSensor { name: r.get(0)?, generation: r.get(1)?, start: r.get(2)? }))?;
        Ok(found.collect::<Result<_, _>>()?)
    }

    pub fn count(&self) -> Result<u32, StoreError> {
        Ok(self.lock().query_row("SELECT count(*) FROM readings", [], |r| r.get(0))?)
    }

    /// Las lecturas de un sensor desde esa hora, ya calibradas, de la más antigua a la más reciente.
    pub fn history(&self, sensor: String, from: i64) -> Result<Vec<StoredReading>, StoreError> {
        let db = self.lock();
        let Some((id, saved)) = db
            .query_row("SELECT id, calibrations FROM sensors WHERE name = ?1", [&sensor], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, Option<String>>(1)?)))
            .optional()?
        else {
            return Ok(Vec::new());
        };
        let mut calibrations = Calibrations::default();
        if let Some(saved) = saved.and_then(|text| serde_json::from_str(&text).ok()) {
            calibrations.set(vec![saved]).map_err(|e| StoreError::Failed { detail: e.to_owned() })?;
        }
        let mut find = db.prepare_cached("SELECT time, mgdl FROM readings WHERE sensor = ?1 AND time >= ?2 ORDER BY time, position")?;
        let found = find.query_map([id, from], |r| {
            let (time, mgdl) = (r.get::<_, i64>(0)?, r.get(1)?);
            Ok(StoredReading { time, mgdl: calibrations.apply(&sensor, time * 1000, mgdl).unwrap_or(mgdl) })
        })?;
        Ok(found.collect::<Result<_, _>>()?)
    }

    /// Compara [`history`](Self::history) con lo que el motor enseña para las mismas fechas.
    pub fn check(&self, sensor: String, from: i64, engine: Vec<StoredReading>) -> Result<StoreCheck, StoreError> {
        let mut mine: std::collections::HashMap<i64, Vec<i32>> = Default::default();
        // Dos lecturas pueden llevar la misma hora
        self.history(sensor, from)?.into_iter().for_each(|r| mine.entry(r.time).or_default().push(r.mgdl));
        let mut found = StoreCheck::default();
        for r in engine {
            match mine.get(&r.time) {
                Some(values) if values.contains(&r.mgdl) => found.same += 1,
                Some(_) => found.different += 1,
                None => found.absent += 1,
            }
        }
        Ok(found)
    }
}

impl ReadingStore {
    pub(crate) fn lock(&self) -> MutexGuard<'_, Connection> {
        self.0.lock().unwrap_or_else(|e| e.into_inner())
    }
}

pub(crate) fn sensor_id(db: &Connection, name: &str) -> Result<i64, StoreError> {
    Ok(db.query_row("SELECT id FROM sensors WHERE name = ?1", [name], |r| r.get(0))?)
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;

    pub(crate) const T0: i64 = 1_798_515_542;
    pub(crate) const NAME: &str = "x22000DEMO1";

    /// Un registro como los del motor.
    pub(crate) fn record(time: i64, position: i32, mgdl: i32, rate: f32) -> Vec<u8> {
        [(time as u32).to_le_bytes(), position.to_le_bytes(), mgdl.to_le_bytes(), 3i32.to_le_bytes(), rate.to_le_bytes()].concat()
    }

    pub(crate) fn run(first: i32, values: &[i32]) -> Vec<u8> {
        values.iter().zip(first..).flat_map(|(mgdl, at)| record(T0 + i64::from(at) * 60, at, *mgdl, 0.5)).collect()
    }

    pub(crate) fn sensor() -> StoredSensor {
        StoredSensor { name: NAME.into(), generation: 0x50, start: T0 }
    }

    pub(crate) fn store() -> ReadingStore {
        ReadingStore::open(":memory:".into()).unwrap()
    }

    fn values(s: &ReadingStore, from: i64) -> Vec<i32> {
        s.history(NAME.into(), from).unwrap().iter().map(|r| r.mgdl).collect()
    }

    #[test]
    fn copies_only_what_changed() {
        let s = store();
        assert_eq!(s.copy(sensor(), 1, run(1, &[100, 0, 102, 600, 104])), Ok(3), "ni huecos ni valores imposibles");
        assert_eq!(s.copy(sensor(), 1, run(1, &[100, 101, 102, 0, 105])), Ok(2), "uno recuperado y otro corregido");
        assert_eq!(s.copy(sensor(), 1, run(1, &[100, 101, 102, 0, 105])), Ok(0));
        assert_eq!(s.copy(sensor(), 3, run(3, &[0, 103])), Ok(1));
        assert_eq!(values(&s, 0), [100, 101, 102, 103, 105], "lo que ya no está en el motor se queda");
        assert_eq!(values(&s, T0 + 240), [103, 105]);
        assert_eq!(s.sensors().unwrap(), [sensor()]);
        assert!(s.history("otro".into(), 0).unwrap().is_empty());
    }

    #[test]
    fn a_later_copy_learns_the_start_but_never_forgets_it() {
        let s = store();
        s.copy(StoredSensor { start: 0, ..sensor() }, 0, vec![]).unwrap();
        s.copy(sensor(), 0, vec![]).unwrap();
        s.copy(StoredSensor { start: 0, ..sensor() }, 0, vec![1, 2, 3]).unwrap();
        assert_eq!(s.sensors().unwrap()[0].start, T0);
    }

    #[test]
    fn calibrations_apply_on_reading_and_keep_the_original() {
        let s = store();
        s.copy(sensor(), 1, run(1, &[100, 100, 100])).unwrap();
        let point = |b: f64| vec![StoredCalibration { time_ms: (T0 + 120) * 1000, a: 1.0, b }];
        s.set_calibrations(NAME.into(), false, point(20.0)).unwrap();
        assert_eq!(values(&s, 0), [100, 100, 120]);
        s.set_calibrations(NAME.into(), true, point(10.0)).unwrap();
        assert_eq!(values(&s, 0), [110, 110, 110]);
        s.set_calibrations(NAME.into(), false, vec![]).unwrap();
        assert_eq!(values(&s, 0), [100, 100, 100]);
    }

    #[test]
    fn checks_against_the_engine() {
        let s = store();
        s.copy(sensor(), 1, run(1, &[100, 101, 102])).unwrap();
        let engine = [(60, 100), (120, 999), (180, 102), (240, 103)].map(|(at, mgdl)| StoredReading { time: T0 + at, mgdl });
        assert_eq!(s.check(NAME.into(), 0, engine.to_vec()), Ok(StoreCheck { same: 2, different: 1, absent: 1 }));
    }

    #[test]
    fn reopens_what_it_saved_and_refuses_newer_files() {
        let path = std::env::temp_dir().join(format!("nivela-store-{}.db", std::process::id()));
        let open = || ReadingStore::open(path.to_string_lossy().into_owned());
        open().unwrap().copy(sensor(), 1, run(1, &[100, 101])).unwrap();
        let s = open().unwrap();
        assert_eq!(s.count(), Ok(2));
        s.lock().pragma_update(None, "user_version", VERSION + 1).unwrap();
        drop(s);
        assert!(open().is_err());
        for end in ["", "-wal", "-shm"] {
            let _ = std::fs::remove_file(format!("{}{end}", path.display()));
        }
    }

    /// Como `real_trace`: el historial real de un teléfono, que nunca va al repositorio.
    #[test]
    #[ignore]
    fn real_history_is_copied_whole() {
        let raw = std::fs::read(std::path::PathBuf::from(std::env::var("NIVELA_AIDEX_TRACE").unwrap()).join("polls.dat")).unwrap();
        let s = store();
        let started = std::time::Instant::now();
        let copied = s.copy(sensor(), 0, raw.clone()).unwrap();
        println!("{copied} lecturas copiadas en {:?}", started.elapsed());
        assert_eq!(copied as usize, polls(0, &raw).count());
        let started = std::time::Instant::now();
        assert_eq!(s.copy(sensor(), 0, raw.clone()), Ok(0));
        println!("repasar todo sin cambios: {:?}", started.elapsed());
        let all = s.history(NAME.into(), 0).unwrap();
        assert!(all.iter().zip(polls(0, &raw)).all(|(a, b)| (a.time, a.mgdl) == (b.time, b.mgdl)));
    }
}
