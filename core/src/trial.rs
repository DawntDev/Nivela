// SPDX-License-Identifier: GPL-3.0-or-later
//! El motor nuevo en modo sombra: oye lo mismo que el de Juggluco, decide por su cuenta y apunta si coinciden.
//!
//! Nunca le escribe al sensor ni da una lectura por buena. Sirve para saber, con el uso de cada día, si ya puede tomar el
//! relevo.

use std::sync::{Arc, Mutex, MutexGuard};

use rusqlite::{params, OptionalExtension};

use crate::drivers::aidex_session::{AidexClock, AidexNext, AidexPoint, AidexSession, AidexState};
use crate::store::{holes, sensor_id, ReadingStore, StoreError};

/// Diferencias que se guardan para poder investigarlas.
const KEPT_MISSES: i64 = 100;

#[derive(Debug, Clone, Default, PartialEq, uniffi::Record)]
pub struct TrialReport {
    /// En segundos.
    pub since: i64,
    pub readings_same: u32,
    pub readings_different: u32,
    /// Las tiene el motor de siempre y al nuevo se le escaparon.
    pub readings_absent: u32,
    /// Solo las dio el nuevo.
    pub readings_extra: u32,
    /// Respuestas al sensor.
    pub answers_same: u32,
    pub answers_different: u32,
}

#[derive(uniffi::Object)]
pub struct AidexTrial {
    store: Arc<ReadingStore>,
    sensor: String,
    session: Mutex<Option<AidexSession>>,
}

/// Lo que contestó el motor de siempre, como lo da `aidexXprocessHistoryData`: nada es desconectar; vacío, esperar; un
/// byte, el final de desvincular o borrar; y más, la orden que mandó.
fn of_engine(answer: Option<Vec<u8>>) -> Option<AidexNext> {
    Some(match answer.as_deref() {
        None => AidexNext::Disconnect,
        Some([]) => AidexNext::Wait,
        Some([0]) => AidexNext::UnpairFailed,
        Some([1]) => AidexNext::Unpaired,
        Some([2]) => AidexNext::Cleared,
        Some([3]) => AidexNext::ClearFailed,
        Some([_]) => return None,
        Some(command) => AidexNext::Write { command: command.to_vec() },
    })
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

/// Lo que no cambia de una conexión a otra.
fn same_sensor(a: &AidexState, b: &AidexState) -> bool {
    (&a.key, a.start, a.offset, a.shift, a.timed) == (&b.key, b.start, b.offset, b.shift, b.timed)
}

#[uniffi::export]
impl AidexTrial {
    /// `sensor` ya tiene que estar en `store`.
    #[uniffi::constructor]
    pub fn new(store: Arc<ReadingStore>, sensor: String) -> Self {
        Self { store, sensor, session: Mutex::new(None) }
    }

    /// Se abrió la conexión. `engine` es lo que el motor recuerda del sensor y `tail`, su historial desde
    /// `engine.received + 1`. La primera vez en cada arranque se sigue desde ahí; después, solo se compara.
    pub fn connected(&self, engine: AidexState, tail: Vec<u8>, bonded: bool, now: i64) -> Result<(), StoreError> {
        let mut session = self.lock();
        let mine = match &*session {
            Some(s) => Some(s.state()),
            None => self.saved()?,
        };
        let agreed = mine.as_ref().is_none_or(|m| same_sensor(m, &engine));
        if session.is_none() || !agreed {
            let missing = holes(engine.received + 1, &tail);
            *session = Some(AidexSession::new(AidexState { missing, ..engine }));
        }
        let Some(current) = session.as_ref() else { return Ok(()) };
        current.connected(bonded);
        self.save(&current.state(), &[], now, mine.map(|_| agreed), || "it remembered the sensor differently".into())
    }

    /// La clave que llegó por `f001` y el motor aceptó.
    pub fn key(&self, value: Vec<u8>, now: i64) -> Result<(), StoreError> {
        let session = self.lock();
        let Some(s) = &*session else { return Ok(()) };
        let good = s.on_key(value);
        self.save(&s.state(), &[], now, Some(good), || "it refused the sensor key".into())
    }

    /// Lo leído de `f002` y la orden con la que respondió el motor.
    pub fn session_key(&self, value: Vec<u8>, answer: Option<Vec<u8>>, now: i64) -> Result<(), StoreError> {
        let session = self.lock();
        let Some(s) = &*session else { return Ok(()) };
        let next = s.on_session_key(value.clone());
        self.judge(s, "session key", &value, next, of_engine(answer), &[], now)
    }

    pub fn control(&self, value: Vec<u8>, answer: Option<Vec<u8>>, bonded: bool, clock: AidexClock) -> Result<(), StoreError> {
        let session = self.lock();
        let Some(s) = &*session else { return Ok(()) };
        let step = s.on_control(value.clone(), bonded, clock);
        self.judge(s, "control", &value, step.next, of_engine(answer), &step.points, clock.now)
    }

    /// `ended`: el motor cerró la conexión con este mensaje.
    pub fn current(&self, value: Vec<u8>, ended: bool, now: i64) -> Result<(), StoreError> {
        let session = self.lock();
        let Some(s) = &*session else { return Ok(()) };
        let step = s.on_current(value.clone(), now);
        let engine = if ended { AidexNext::Disconnect } else { AidexNext::Wait };
        self.judge(s, "current", &value, step.next, Some(engine), &step.points, now)
    }

    pub fn advert(&self, value: Vec<u8>, now: i64) -> Result<(), StoreError> {
        let session = self.lock();
        let Some(s) = &*session else { return Ok(()) };
        let points = s.on_advert(value, now);
        if points.is_empty() {
            return Ok(());
        }
        self.save(&s.state(), &points, now, None, String::new)
    }

    /// La persona pidió desvincular el sensor, o borrarlo para empezar de nuevo.
    pub fn leave(&self, clear: bool) {
        if let Some(s) = &*self.lock() {
            if clear { s.request_clear() } else { s.request_unpair() }
        }
    }

    pub fn report(&self) -> Result<Option<TrialReport>, StoreError> {
        let db = self.store.lock();
        let id = sensor_id(&db, &self.sensor)?;
        let Some((since, same, different)) = db
            .query_row("SELECT since, same, different FROM trials WHERE sensor = ?1", [id], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))
            .optional()?
        else {
            return Ok(None);
        };
        let (readings_same, readings_different, readings_extra) = db.query_row(
            "SELECT coalesce(sum(good), 0), coalesce(sum(known AND NOT good), 0), coalesce(sum(NOT known AND time < newest), 0)
             FROM (SELECT t.time, r.position IS NOT NULL AS known,
                      coalesce(r.mgdl = t.mgdl AND abs(r.time - t.time) <= 1 AND (t.rate IS NULL OR abs(r.rate - t.rate) < 0.01), 0) AS good,
                      (SELECT max(time) FROM readings WHERE sensor = ?1) AS newest
                   FROM trial_readings t LEFT JOIN readings r ON r.sensor = t.sensor AND r.position = t.position WHERE t.sensor = ?1)",
            [id],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )?;
        // La más nueva puede estar llegando ahora mismo
        let readings_absent = db.query_row(
            "SELECT count(*) FROM readings r WHERE sensor = ?1 AND time > ?2 AND time < (SELECT max(time) FROM readings WHERE sensor = ?1)
             AND NOT EXISTS (SELECT 1 FROM trial_readings t WHERE t.sensor = r.sensor AND t.position = r.position)",
            params![id, since],
            |r| r.get(0),
        )?;
        Ok(Some(TrialReport { since, readings_same, readings_different, readings_absent, readings_extra, answers_same: same, answers_different: different }))
    }

    /// Empieza la cuenta de nuevo. Hace falta tras un rato apagado: lo de ese rato no lo oyó.
    pub fn restart(&self) -> Result<(), StoreError> {
        let mut session = self.lock();
        let db = self.store.lock();
        db.execute("DELETE FROM trials WHERE sensor = ?1", [sensor_id(&db, &self.sensor)?])?;
        *session = None;
        Ok(())
    }
}

impl AidexTrial {
    fn lock(&self) -> MutexGuard<'_, Option<AidexSession>> {
        self.session.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn saved(&self) -> Result<Option<AidexState>, StoreError> {
        let db = self.store.lock();
        let id = sensor_id(&db, &self.sensor)?;
        let text: Option<String> = db.query_row("SELECT state FROM trials WHERE sensor = ?1", [id], |r| r.get(0)).optional()?;
        Ok(text.and_then(|t| serde_json::from_str(&t).ok()))
    }

    #[allow(clippy::too_many_arguments)]
    fn judge(
        &self, s: &AidexSession, what: &str, value: &[u8], mine: AidexNext, engine: Option<AidexNext>, points: &[AidexPoint], now: i64,
    ) -> Result<(), StoreError> {
        // Cifrado: sin la clave no dice nada, pero permite repetir el caso
        let miss = || format!("{what} {}: new {mine:?}, engine {engine:?}", hex(value));
        self.save(&s.state(), points, now, Some(engine.as_ref() == Some(&mine)), miss)
    }

    fn save(&self, state: &AidexState, points: &[AidexPoint], now: i64, same: Option<bool>, miss: impl FnOnce() -> String) -> Result<(), StoreError> {
        let state = serde_json::to_string(state).map_err(|e| StoreError::Failed { detail: e.to_string() })?;
        let mut db = self.store.lock();
        let tx = db.transaction()?;
        let id = sensor_id(&tx, &self.sensor)?;
        tx.prepare_cached(
            "INSERT INTO trials (sensor, since, state, same, different) VALUES (?1, ?2, ?3, ?4, ?5) ON CONFLICT(sensor) DO UPDATE
             SET state = excluded.state, same = same + excluded.same, different = different + excluded.different",
        )?
        .execute(params![id, now, state, i32::from(same == Some(true)), i32::from(same == Some(false))])?;
        for p in points {
            // El historial no pisa una lectura del momento
            tx.prepare_cached(
                "INSERT INTO trial_readings (sensor, position, time, mgdl, rate) VALUES (?1, ?2, ?3, ?4, ?5)
                 ON CONFLICT(sensor, position) DO UPDATE SET time = excluded.time, mgdl = excluded.mgdl, rate = excluded.rate
                 WHERE excluded.rate IS NOT NULL OR rate IS NULL",
            )?
            .execute(params![id, p.minute, p.time, p.mgdl, p.rate])?;
        }
        if same == Some(false) {
            tx.execute("INSERT INTO trial_misses (sensor, at, what) VALUES (?1, ?2, ?3)", params![id, now, miss()])?;
            tx.execute("DELETE FROM trial_misses WHERE id <= (SELECT max(id) FROM trial_misses) - ?1", [KEPT_MISSES])?;
        }
        tx.commit()?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::drivers::aidex_session::tests::{current, history, latest, session_key, START};
    use crate::store::tests::{run, sensor, store, NAME};

    fn engine(count: i32) -> AidexState {
        AidexState { serial: NAME.into(), key: vec![7; 16], start: START, timed: true, received: count - 1, present: count - 1, count, ..Default::default() }
    }

    fn trial() -> (Arc<ReadingStore>, AidexTrial) {
        let store = Arc::new(store());
        store.copy(sensor(), 0, vec![]).unwrap();
        (store.clone(), AidexTrial::new(store, NAME.into()))
    }

    fn clock(now: i64) -> AidexClock {
        AidexClock { now, utc_offset: 0, summer_time: false }
    }

    /// Lo que contestaría el motor si funciona igual.
    fn answer(next: AidexNext) -> Option<Vec<u8>> {
        match next {
            AidexNext::Write { command } => Some(command),
            AidexNext::Wait => Some(vec![]),
            _ => None,
        }
    }

    #[test]
    fn counts_what_matches_and_what_does_not() {
        let (store, t) = trial();
        let twin = AidexSession::new(engine(100));
        assert_eq!(t.report(), Ok(None));
        t.connected(engine(100), vec![], true, START + 6000).unwrap();
        twin.connected(true);
        t.session_key(session_key(), answer(twin.on_session_key(session_key())), START + 6000).unwrap();
        let value = latest(103, 130);
        let said = twin.on_control(value.clone(), true, clock(START + 6200));
        t.control(value, answer(said.next), true, clock(START + 6200)).unwrap();
        t.control(history(100, &[110, 111, 112, 130]), Some(vec![]), true, clock(START + 6201)).unwrap();
        t.current(current(1, 104, 140), false, START + 6240).unwrap();
        store.copy(sensor(), 100, run(100, &[110, 111, 112, 130, 140])).unwrap();
        let r = t.report().unwrap().unwrap();
        assert_eq!((r.since, r.answers_same, r.answers_different), (START + 6000, 4, 0));
        assert_eq!((r.readings_same, r.readings_different, r.readings_absent, r.readings_extra), (5, 0, 0, 0));

        store.copy(sensor(), 104, run(104, &[141, 150, 151])).unwrap();
        t.current(current(1, 107, 152), true, START + 6420).unwrap();
        store.copy(sensor(), 108, run(108, &[153])).unwrap();
        let r = t.report().unwrap().unwrap();
        assert_eq!((r.answers_same, r.answers_different), (4, 1), "el motor cortó y el nuevo no");
        assert_eq!((r.readings_same, r.readings_different, r.readings_absent, r.readings_extra), (4, 1, 2, 1));
        t.restart().unwrap();
        assert_eq!(t.report(), Ok(None));
    }

    #[test]
    fn continues_after_a_restart_and_notices_if_it_remembers_something_else() {
        let (store, t) = trial();
        t.connected(engine(100), vec![], true, START).unwrap();
        let t = AidexTrial::new(store.clone(), NAME.into());
        t.connected(engine(120), vec![], true, START + 60).unwrap();
        let r = t.report().unwrap().unwrap();
        assert_eq!((r.since, r.answers_same, r.answers_different), (START, 1, 0));
        t.connected(AidexState { start: START + 5, ..engine(120) }, vec![], true, START + 120).unwrap();
        assert_eq!(t.report().unwrap().unwrap().answers_different, 1);
        t.connected(AidexState { start: START + 5, ..engine(120) }, vec![], true, START + 180).unwrap();
        assert_eq!(t.report().unwrap().unwrap().answers_different, 1, "sigue desde lo que dice el motor");
    }

    #[test]
    fn it_starts_knowing_which_minutes_are_missing() {
        let (_, t) = trial();
        let mut tail = run(90, &[100, 0, 102]);
        tail.extend(crate::store::tests::record(START + 93 * 60, 93, 0, f32::NAN));
        t.connected(AidexState { received: 89, ..engine(94) }, tail, true, START).unwrap();
        assert_eq!(t.lock().as_ref().unwrap().state().missing, [91], "el 93 no se pudo medir: no falta");
    }

    #[test]
    fn nothing_is_judged_before_the_first_connection() {
        let (_, t) = trial();
        t.current(current(1, 104, 140), false, START).unwrap();
        t.control(vec![1, 2, 3], None, true, clock(START)).unwrap();
        t.advert(vec![0; 62], START).unwrap();
        assert_eq!(t.report(), Ok(None));
    }
}
