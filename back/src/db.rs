use std::path::Path;
use std::sync::{Arc, Mutex, RwLock};

use chrono::{DateTime, Duration, Utc};
use nivela_glucose::forecast::{arrow_rates, ForecastReading};
use nivela_glucose::nightscout::Ask;
use nivela_glucose::{Alarm, AlarmMemory, Calibrations, SensorCalibration, SettingsChange, SharedSettings};
use rand::RngCore;
use rusqlite::{params, Connection, OptionalExtension};
use serde::de::DeserializeOwned;
use serde::Serialize;
use sha2::{Digest, Sha256};

use crate::api::backups::PhoneBackup;
use crate::mesh::{
    node_has_gatt, signal_quality, smooth_rssi, MeshLease, MeshSighting, MeshSightingInput, MeshTask, MeshTaskReport,
    ONLINE_WINDOW_MS,
};
use crate::model::{
    direction_from_rate, DeviceTokenSummary, GlucoseEntry, MeshNode, PairCodeInfo, SensorSummary,
    ShareLink, Treatment,
};
use crate::push::{PushSubscription, HIGH_REPEAT_MIN};

/// Dos lecturas del mismo sensor más cerca que esto son la misma medición: los sensores miden como mucho
/// una vez por minuto, y cada nodo o teléfono le pone una hora algo distinta.
const SAME_READING_MS: i64 = 30_000;
/// Un sensor reiniciado vuelve a contar minutos desde cero, así que el mismo `_id` mucho más tarde es otra medición.
const SAME_ID_WINDOW_MS: i64 = 10 * 60_000;

#[derive(Clone)]
pub struct Db {
    conn: Arc<Mutex<Connection>>,
    /// Lo que el teléfono comparte con este servidor. Está también en `server_meta`.
    shared: Arc<RwLock<Shared>>,
    /// Respaldos que mandan los teléfonos: `nivela.backups/`, junto a `nivela.db`.
    backups: Arc<Path>,
}

/// Un registro guardado, corregido o borrado. Los borrados no tienen [`Treatment`].
pub struct TreatmentChange {
    pub id: String,
    pub treatment: Option<Treatment>,
    pub modified_ms: i64,
}

#[derive(Default)]
struct Shared {
    settings: SharedSettings,
    calibrations: Calibrations,
}

/// Cuánto se recuerda que un registro se borró: un teléfono apagado más tiempo lo conserva.
const DELETED_KEPT_MS: i64 = 180 * 86_400_000;
/// Las que lee `row_to_treatment`.
const TREATMENT_COLUMNS: &str = "id, timestamp_ms, created_at, event_type, carbs, insulin, duration, glucose, notes, entered_by, source";
/// Lo guardado antes de que existiera `updated_ms` la tiene a cero.
const MODIFIED: &str = "CASE WHEN updated_ms > 0 THEN updated_ms ELSE timestamp_ms END";
const SETTINGS_KEY: &str = "shared_settings";
const CALIBRATIONS_KEY: &str = "calibrations";

impl Db {
    pub fn open(path: &Path) -> rusqlite::Result<Self> {
        if let Some(parent) = path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let conn = Connection::open(path)?;
        // WAL mode + NORMAL sync gives crash-safe, concurrent, sub-ms time-series writes/reads
        conn.pragma_update(None, "journal_mode", "WAL")?;
        conn.pragma_update(None, "synchronous", "NORMAL")?;
        conn.pragma_update(None, "busy_timeout", 5000)?;
        conn.pragma_update(None, "foreign_keys", "ON")?;

        conn.execute_batch(
            r#"
            CREATE TABLE IF NOT EXISTS glucose_entries (
                id            TEXT PRIMARY KEY,
                timestamp_ms  INTEGER NOT NULL,
                bucket_15s    INTEGER NOT NULL,
                sgv           INTEGER NOT NULL,
                direction     TEXT NOT NULL DEFAULT 'Flat',
                delta         REAL NOT NULL DEFAULT 0.0,
                device        TEXT NOT NULL DEFAULT 'Juggluco',
                sensor_id     TEXT NOT NULL DEFAULT '',
                sensor_type   TEXT NOT NULL DEFAULT '',
                node_id       TEXT NOT NULL DEFAULT 'direct',
                rssi          INTEGER,
                source        TEXT NOT NULL DEFAULT 'upload',
                date_string   TEXT NOT NULL,
                UNIQUE(sensor_id, bucket_15s)
            );
            CREATE INDEX IF NOT EXISTS idx_glucose_ts ON glucose_entries(timestamp_ms DESC);
            CREATE INDEX IF NOT EXISTS idx_glucose_sensor_ts ON glucose_entries(sensor_id, timestamp_ms DESC);

            CREATE TABLE IF NOT EXISTS phone_backups (
                id            TEXT PRIMARY KEY,
                device_id     TEXT NOT NULL,
                label         TEXT NOT NULL,
                created_ms    INTEGER NOT NULL,
                size          INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS treatments (
                id            TEXT PRIMARY KEY,
                timestamp_ms  INTEGER NOT NULL,
                created_at    TEXT NOT NULL,
                event_type    TEXT NOT NULL,
                carbs         REAL,
                insulin       REAL,
                duration      INTEGER,
                glucose       REAL,
                notes         TEXT,
                entered_by    TEXT NOT NULL DEFAULT 'Nivela',
                source        TEXT NOT NULL DEFAULT 'upload'
            );
            CREATE INDEX IF NOT EXISTS idx_treatments_ts ON treatments(timestamp_ms DESC);

            CREATE TABLE IF NOT EXISTS deleted_treatments (
                id            TEXT PRIMARY KEY,
                deleted_ms    INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS share_links (
                token         TEXT PRIMARY KEY,
                label         TEXT NOT NULL,
                created_at    TEXT NOT NULL,
                expires_at    TEXT,
                active        INTEGER NOT NULL DEFAULT 1
            );

            CREATE TABLE IF NOT EXISTS mesh_nodes (
                node_id         TEXT PRIMARY KEY,
                name            TEXT NOT NULL,
                room            TEXT NOT NULL DEFAULT '',
                platform        TEXT NOT NULL DEFAULT '',
                capabilities    TEXT NOT NULL DEFAULT 'passive',
                last_seen_ms    INTEGER NOT NULL,
                last_sensor_id  TEXT,
                last_rssi       INTEGER,
                entries_relayed INTEGER NOT NULL DEFAULT 0,
                sightings_count INTEGER NOT NULL DEFAULT 0,
                uptime_secs     INTEGER NOT NULL DEFAULT 0,
                version         TEXT NOT NULL DEFAULT '',
                user_locked     INTEGER NOT NULL DEFAULT 0
            );

            CREATE TABLE IF NOT EXISTS pair_codes (
                code            TEXT PRIMARY KEY,
                role            TEXT NOT NULL DEFAULT 'phone',
                room            TEXT NOT NULL DEFAULT '',
                label           TEXT NOT NULL DEFAULT '',
                created_at      TEXT NOT NULL,
                expires_at      TEXT NOT NULL,
                used            INTEGER NOT NULL DEFAULT 0
            );

            CREATE TABLE IF NOT EXISTS device_tokens (
                device_id       TEXT PRIMARY KEY,
                token_hash      TEXT UNIQUE NOT NULL,
                label           TEXT NOT NULL,
                role            TEXT NOT NULL DEFAULT 'phone',
                room            TEXT NOT NULL DEFAULT '',
                created_at      TEXT NOT NULL,
                last_used_at    TEXT,
                active          INTEGER NOT NULL DEFAULT 1
            );

            CREATE TABLE IF NOT EXISTS mesh_sightings (
                node_id         TEXT NOT NULL,
                sensor_id       TEXT NOT NULL,
                sensor_type     TEXT NOT NULL DEFAULT '',
                mac_address     TEXT NOT NULL DEFAULT '',
                device_name     TEXT NOT NULL DEFAULT '',
                rssi            INTEGER NOT NULL,
                rssi_avg        REAL NOT NULL,
                seen_at_ms      INTEGER NOT NULL,
                connected       INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (node_id, sensor_id)
            );
            CREATE INDEX IF NOT EXISTS idx_mesh_sightings_sensor ON mesh_sightings(sensor_id, seen_at_ms DESC);

            CREATE TABLE IF NOT EXISTS mesh_leases (
                sensor_id       TEXT PRIMARY KEY,
                leader_node_id  TEXT NOT NULL,
                leader_name     TEXT NOT NULL,
                rssi            INTEGER,
                acquired_at_ms  INTEGER NOT NULL,
                expires_at_ms   INTEGER NOT NULL,
                handoff_count   INTEGER NOT NULL DEFAULT 0,
                last_reason     TEXT NOT NULL DEFAULT ''
            );

            CREATE TABLE IF NOT EXISTS server_meta (
                key            TEXT PRIMARY KEY,
                value          TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS push_subscriptions (
                endpoint         TEXT PRIMARY KEY,
                p256dh           TEXT NOT NULL,
                auth             TEXT NOT NULL,
                label            TEXT NOT NULL DEFAULT '',
                unit             TEXT NOT NULL DEFAULT 'mg/dL',
                enabled          INTEGER NOT NULL DEFAULT 1,
                very_low_on      INTEGER NOT NULL DEFAULT 1,
                very_low_limit   INTEGER NOT NULL DEFAULT 60,
                very_high_on     INTEGER NOT NULL DEFAULT 1,
                very_high_limit  INTEGER NOT NULL DEFAULT 270,
                high_on          INTEGER NOT NULL DEFAULT 0,
                high_limit       INTEGER NOT NULL DEFAULT 180,
                high_repeat_min  INTEGER NOT NULL DEFAULT 60,
                stale_minutes    INTEGER NOT NULL DEFAULT 0,
                low_on           INTEGER NOT NULL DEFAULT 0,
                low_limit        INTEGER NOT NULL DEFAULT 70,
                forecast_on      INTEGER NOT NULL DEFAULT 0,
                rate_on          INTEGER NOT NULL DEFAULT 0,
                alarm_state      TEXT NOT NULL DEFAULT '',
                last_stale_ms    INTEGER NOT NULL DEFAULT 0,
                created_at       TEXT NOT NULL,
                updated_at       TEXT NOT NULL
            );
            "#,
        )?;

        ensure_mesh_node_columns(&conn)?;
        ensure_push_columns(&conn)?;
        ensure_treatment_columns(&conn)?;

        let db = Self {
            conn: Arc::new(Mutex::new(conn)),
            shared: Arc::default(),
            backups: path.with_extension("backups").into(),
        };
        {
            let mut shared = db.shared.write().expect("shared settings poisoned");
            shared.settings = db.read_json(SETTINGS_KEY)?;
            shared.calibrations = db.read_json(CALIBRATIONS_KEY)?;
        }
        Ok(db)
    }

    fn read_json<T: DeserializeOwned + Default>(&self, key: &str) -> rusqlite::Result<T> {
        Ok(self.get_meta(key)?.and_then(|text| serde_json::from_str(&text).ok()).unwrap_or_default())
    }

    fn write_json(&self, key: &str, value: &impl Serialize) -> rusqlite::Result<()> {
        let text = serde_json::to_string(value).map_err(|e| rusqlite::Error::ToSqlConversionFailure(e.into()))?;
        self.set_meta(key, &text)
    }

    pub fn settings(&self) -> SharedSettings {
        self.shared.read().expect("shared settings poisoned").settings
    }

    /// Devuelve lo que queda guardado, que puede ser un cambio más reciente, y si algo cambió.
    pub fn change_settings(&self, change: SettingsChange) -> rusqlite::Result<(SharedSettings, bool)> {
        let mut shared = self.shared.write().expect("shared settings poisoned");
        let mut settings = shared.settings;
        let changed = settings.receive(change, Utc::now().timestamp_millis());
        if changed {
            self.write_json(SETTINGS_KEY, &settings)?;
            shared.settings = settings;
        }
        Ok((settings, changed))
    }

    /// Las calibraciones que el teléfono tiene de sus sensores. Cierto si algo cambió.
    pub fn set_calibrations(&self, incoming: Vec<SensorCalibration>) -> Result<bool, String> {
        let mut shared = self.shared.write().expect("shared settings poisoned");
        let mut calibrations = shared.calibrations.clone();
        let changed = calibrations.set(incoming)?;
        if changed {
            self.write_json(CALIBRATIONS_KEY, &calibrations).map_err(|e| e.to_string())?;
            shared.calibrations = calibrations;
        }
        Ok(changed)
    }

    /// Las lecturas de los nodos se guardan como las dio el sensor y se calibran al leerlas: así un cambio en el
    /// teléfono vale también para las anteriores. Las del teléfono ya vienen calibradas.
    fn calibrated(&self, mut entries: Vec<GlucoseEntry>) -> Vec<GlucoseEntry> {
        let shared = self.shared.read().expect("shared settings poisoned");
        for e in entries.iter_mut().filter(|e| e.source == "mesh") {
            if let Some(sgv) = shared.calibrations.apply(&e.sensor_id, e.date, e.sgv) {
                e.raw_sgv = Some(std::mem::replace(&mut e.sgv, sgv));
            }
        }
        entries
    }

    /// Lo justo de cada lectura para la predicción: el sensor, la hora y el valor calibrado.
    pub fn forecast_readings(&self, since_ms: i64) -> rusqlite::Result<Vec<(String, ForecastReading)>> {
        let shared = self.shared.read().expect("shared settings poisoned");
        let conn = self.conn.lock().expect("db mutex poisoned");
        let mut stmt = conn.prepare_cached(
            "SELECT sensor_id, timestamp_ms, sgv, source = 'mesh' FROM glucose_entries WHERE timestamp_ms >= ?1 ORDER BY timestamp_ms",
        )?;
        let rows = stmt.query_map(params![since_ms], |row| {
            let (sensor, time_ms, sgv): (String, i64, i32) = (row.get(0)?, row.get(1)?, row.get(2)?);
            let seen = if row.get(3)? { shared.calibrations.apply(&sensor, time_ms, sgv) } else { None };
            Ok((sensor, ForecastReading { time_ms, mgdl: seen.unwrap_or(sgv).into() }))
        })?;
        rows.collect()
    }

    pub fn upsert_entries(&self, mut incoming: Vec<GlucoseEntry>) -> rusqlite::Result<usize> {
        if incoming.is_empty() {
            return Ok(0);
        }
        incoming.sort_by_key(|e| e.date);

        let shared = self.shared.read().expect("shared settings poisoned");
        let seen = |mesh: bool, sensor: &str, time_ms: i64, sgv: i32| {
            mesh.then(|| shared.calibrations.apply(sensor, time_ms, sgv)).flatten().unwrap_or(sgv)
        };
        let mut conn = self.conn.lock().expect("db mutex poisoned");
        let tx = conn.transaction()?;
        let mut inserted = 0usize;

        for mut e in incoming {
            if !(18..=800).contains(&e.sgv) {
                continue;
            }
            if e.date <= 0 {
                if let Ok(dt) = DateTime::parse_from_rfc3339(&e.date_string) {
                    e.date = dt.timestamp_millis();
                } else {
                    e.date = Utc::now().timestamp_millis();
                }
            }
            if e.date_string.is_empty() {
                if let Some(dt) = DateTime::from_timestamp_millis(e.date) {
                    e.date_string = dt.to_rfc3339();
                }
            }
            if e.device.is_empty() {
                e.device = "Juggluco".into();
            }
            if e.source.is_empty() {
                e.source = "upload".into();
            }
            if e.node_id.is_empty() {
                e.node_id = "direct".into();
            }
            // Extract sensor ID from Juggluco _id ("x22000DEMO1#68") or Nightscout device field ("x22000DEMO1")
            if e.sensor_id.is_empty() {
                if let Some((prefix, _)) = e.id.split_once('#') {
                    e.sensor_id = prefix.to_string();
                } else if !e.device.is_empty() && !e.device.eq_ignore_ascii_case("Juggluco") {
                    e.sensor_id = e.device.clone();
                }
            }

            let bucket_15s = e.date / 15_000;
            if e.id.is_empty() {
                e.id = format!("niv_{}_{}", e.date, random_hex(4));
            }
            if !resolve_same_reading(&tx, &mut e, bucket_15s)? {
                continue;
            }

            // The delta uses a ~5 min window (3–15 min) and the arrow the last half hour, so 1-min CGM jitter
            // doesn't turn it around; with less history the arrow uses the delta's window. Fall back to the immediate previous
            // point only when less than 3 minutes of sensor history exists.
            if e.delta == 0.0 || e.direction.is_empty() || e.direction == "NONE" {
                let target_5m = e.date - 5 * 60_000;
                // Con la calibración puesta, para no comparar un valor calibrado con otro que no lo está
                let to_prev = |row: &rusqlite::Row<'_>| {
                    let (ts, sgv): (i64, i32) = (row.get(0)?, row.get(1)?);
                    Ok((ts, seen(row.get(2)?, &e.sensor_id, ts, sgv)))
                };
                let prev_5m: Option<(i64, i32)> = tx
                    .query_row(
                        "SELECT timestamp_ms, sgv, source = 'mesh' FROM glucose_entries
                         WHERE sensor_id = ?1 AND timestamp_ms <= ?2 AND timestamp_ms >= ?3
                         ORDER BY ABS(timestamp_ms - ?4) ASC LIMIT 1",
                        params![e.sensor_id, e.date - 3 * 60_000, e.date - 15 * 60_000, target_5m],
                        to_prev,
                    )
                    .optional()?;
                let prev = match prev_5m {
                    Some(p) => Some(p),
                    None => tx
                        .query_row(
                            "SELECT timestamp_ms, sgv, source = 'mesh' FROM glucose_entries
                             WHERE sensor_id = ?1 AND timestamp_ms <= ?2 AND timestamp_ms >= ?3
                             ORDER BY timestamp_ms DESC LIMIT 1",
                            params![e.sensor_id, e.date - SAME_READING_MS, e.date - 15 * 60_000],
                            to_prev,
                        )
                        .optional()?,
                };
                if let Some((prev_ts, prev_sgv)) = prev {
                    let dt_min = (e.date - prev_ts) as f64 / 60_000.0;
                    if dt_min > 0.0 {
                        let shown = seen(e.source == "mesh", &e.sensor_id, e.date, e.sgv);
                        let diff = f64::from(shown - prev_sgv);
                        if e.delta == 0.0 {
                            e.delta = (diff * 10.0).round() / 10.0;
                        }
                        if e.direction.is_empty() || e.direction == "NONE" {
                            let mut stmt = tx.prepare_cached(
                                "SELECT timestamp_ms, sgv, source = 'mesh' FROM glucose_entries
                                 WHERE sensor_id = ?1 AND timestamp_ms < ?2 AND timestamp_ms >= ?3
                                 ORDER BY timestamp_ms",
                            )?;
                            let mut line = stmt
                                .query_map(params![e.sensor_id, e.date, e.date - 30 * 60_000], to_prev)?
                                .collect::<rusqlite::Result<Vec<_>>>()?;
                            line.push((e.date, shown));
                            let line: Vec<_> =
                                line.iter().map(|&(time_ms, sgv)| ForecastReading { time_ms, mgdl: sgv.into() }).collect();
                            let rate = arrow_rates(&line).pop().flatten().unwrap_or(diff / dt_min);
                            e.direction = direction_from_rate(rate).to_string();
                        }
                    }
                } else if e.direction.is_empty() || e.direction == "NONE" {
                    e.direction = "Flat".into();
                }
            }

            let changed = tx.execute(
                r#"
                INSERT INTO glucose_entries
                    (id, timestamp_ms, bucket_15s, sgv, direction, delta, device,
                     sensor_id, sensor_type, node_id, rssi, source, date_string)
                VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13)
                "#,
                params![
                    e.id,
                    e.date,
                    bucket_15s,
                    e.sgv,
                    e.direction,
                    e.delta,
                    e.device,
                    e.sensor_id,
                    e.sensor_type,
                    e.node_id,
                    e.rssi,
                    e.source,
                    e.date_string
                ],
            )?;
            if changed > 0 {
                inserted += 1;
            }
        }

        tx.commit()?;
        Ok(inserted)
    }

    pub fn get_entries_window(&self, since_ms: i64, limit: usize) -> rusqlite::Result<Vec<GlucoseEntry>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let mut stmt = conn.prepare(
            r#"
            SELECT id, timestamp_ms, sgv, direction, delta, device,
                   sensor_id, sensor_type, node_id, rssi, source, date_string
            FROM glucose_entries
            WHERE timestamp_ms >= ?1
            ORDER BY timestamp_ms DESC
            LIMIT ?2
            "#,
        )?;
        let mut entries: Vec<GlucoseEntry> = stmt
            .query_map(params![since_ms, limit as i64], row_to_entry)?
            .collect::<rusqlite::Result<_>>()?;
        entries.reverse();
        drop(stmt);
        drop(conn);
        Ok(self.calibrated(entries))
    }

    pub fn get_entries_range(
        &self,
        from_ms: i64,
        to_ms: i64,
        sensor_id: Option<&str>,
        limit: usize,
    ) -> rusqlite::Result<Vec<GlucoseEntry>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let entries: rusqlite::Result<Vec<_>> = if let Some(sensor) = sensor_id.filter(|s| !s.trim().is_empty()) {
            let mut stmt = conn.prepare(
                r#"
                SELECT id, timestamp_ms, sgv, direction, delta, device,
                       sensor_id, sensor_type, node_id, rssi, source, date_string
                FROM glucose_entries
                WHERE timestamp_ms >= ?1 AND timestamp_ms <= ?2
                  AND (sensor_id = ?3 OR device = ?3)
                ORDER BY timestamp_ms ASC
                LIMIT ?4
                "#,
            )?;
            let rows = stmt.query_map(params![from_ms, to_ms, sensor.trim(), limit as i64], row_to_entry)?;
            rows.collect()
        } else {
            let mut stmt = conn.prepare(
                r#"
                SELECT id, timestamp_ms, sgv, direction, delta, device,
                       sensor_id, sensor_type, node_id, rssi, source, date_string
                FROM glucose_entries
                WHERE timestamp_ms >= ?1 AND timestamp_ms <= ?2
                ORDER BY timestamp_ms ASC
                LIMIT ?3
                "#,
            )?;
            let rows = stmt.query_map(params![from_ms, to_ms, limit as i64], row_to_entry)?;
            rows.collect()
        };
        drop(conn);
        Ok(self.calibrated(entries?))
    }


    pub fn list_sensors(&self, since_ms: Option<i64>) -> rusqlite::Result<Vec<SensorSummary>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let min_ts = since_ms.unwrap_or(0);
        let mut stmt = conn.prepare(
            r#"
            WITH labeled AS (
                SELECT
                    CASE
                        WHEN sensor_id != '' THEN sensor_id
                        WHEN sensor_type != '' THEN sensor_type
                        ELSE device
                    END AS sid,
                    sensor_type,
                    device,
                    timestamp_ms,
                    sgv
                FROM glucose_entries
                WHERE timestamp_ms >= ?1
            ),
            agg AS (
                SELECT
                    sid,
                    MIN(timestamp_ms) AS first_seen_ms,
                    MAX(timestamp_ms) AS last_seen_ms,
                    COUNT(*) AS cnt
                FROM labeled
                GROUP BY sid
            )
            SELECT
                a.sid,
                COALESCE((
                    SELECT l.sensor_type FROM labeled l
                    WHERE l.sid = a.sid AND l.sensor_type != ''
                    ORDER BY l.timestamp_ms DESC LIMIT 1
                ), '') AS sensor_type,
                COALESCE((
                    SELECT l.device FROM labeled l
                    WHERE l.sid = a.sid
                    ORDER BY l.timestamp_ms DESC LIMIT 1
                ), '') AS device,
                a.first_seen_ms,
                a.last_seen_ms,
                COALESCE((
                    SELECT l.sgv FROM labeled l
                    WHERE l.sid = a.sid
                    ORDER BY l.timestamp_ms DESC LIMIT 1
                ), 0) AS last_sgv,
                a.cnt
            FROM agg a
            ORDER BY a.last_seen_ms DESC
            "#,
        )?;
        let rows = stmt.query_map(params![min_ts], |row| {
            let first_seen_ms: i64 = row.get(3)?;
            let last_seen_ms: i64 = row.get(4)?;
            let span_ms = (last_seen_ms - first_seen_ms).max(0) as f64;
            let active_days = ((span_ms / 86_400_000.0) * 10.0).round() / 10.0;
            Ok(SensorSummary {
                sensor_id: row.get(0)?,
                sensor_type: row.get(1)?,
                device: row.get(2)?,
                first_seen_ms,
                last_seen_ms,
                last_sgv: row.get(5)?,
                count: row.get::<_, i64>(6)? as usize,
                active_days,
            })
        })?;
        rows.collect()
    }

    pub fn checkpoint_wal(&self) -> rusqlite::Result<()> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        conn.execute_batch("PRAGMA wal_checkpoint(TRUNCATE);")
    }

    pub fn backups_dir(&self) -> &Path {
        &self.backups
    }

    /// Apunta un respaldo y devuelve los que sobran de ese teléfono, ya borrados de la lista.
    pub fn add_phone_backup(&self, device_id: &str, b: &PhoneBackup, keep: usize) -> rusqlite::Result<Vec<String>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        conn.execute(
            "INSERT INTO phone_backups (id, device_id, label, created_ms, size) VALUES (?1, ?2, ?3, ?4, ?5)",
            params![b.id, device_id, b.label, b.created_ms, b.size],
        )?;
        let old: Vec<String> = conn
            .prepare("SELECT id FROM phone_backups WHERE device_id = ?1 ORDER BY created_ms DESC, rowid DESC LIMIT -1 OFFSET ?2")?
            .query_map(params![device_id, keep as i64], |row| row.get(0))?
            .collect::<rusqlite::Result<_>>()?;
        for id in &old {
            conn.execute("DELETE FROM phone_backups WHERE id = ?1", params![id])?;
        }
        Ok(old)
    }

    /// Los de un teléfono revocado también: es justo cuando hacen falta.
    pub fn list_phone_backups(&self) -> rusqlite::Result<Vec<PhoneBackup>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let found = conn
            .prepare("SELECT id, label, created_ms, size FROM phone_backups ORDER BY created_ms DESC, rowid DESC")?
            .query_map([], |row| Ok(PhoneBackup { id: row.get(0)?, label: row.get(1)?, created_ms: row.get(2)?, size: row.get(3)? }))?
            .collect();
        found
    }

    pub fn backup_to(&self, dest: &Path) -> rusqlite::Result<()> {
        if let Some(parent) = dest.parent() {
            if !parent.as_os_str().is_empty() {
                let _ = std::fs::create_dir_all(parent);
            }
        }
        if dest.exists() {
            let _ = std::fs::remove_file(dest);
        }
        let dest_str = dest.to_string_lossy().to_string();
        let conn = self.conn.lock().expect("db mutex poisoned");
        conn.execute("VACUUM INTO ?1", params![dest_str])?;
        Ok(())
    }

    pub fn get_recent_entries_desc(&self, count: usize) -> rusqlite::Result<Vec<GlucoseEntry>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let mut stmt = conn.prepare(
            r#"
            SELECT id, timestamp_ms, sgv, direction, delta, device,
                   sensor_id, sensor_type, node_id, rssi, source, date_string
            FROM glucose_entries
            ORDER BY timestamp_ms DESC
            LIMIT ?1
            "#,
        )?;
        let rows = stmt.query_map(params![count as i64], row_to_entry)?;
        let entries = rows.collect::<rusqlite::Result<_>>()?;
        drop(stmt);
        drop(conn);
        Ok(self.calibrated(entries))
    }

    pub fn latest_entry(&self) -> rusqlite::Result<Option<GlucoseEntry>> {
        let mut list = self.get_recent_entries_desc(1)?;
        Ok(list.pop())
    }

    pub fn active_sensors(&self, since_ms: i64) -> rusqlite::Result<Vec<String>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let mut stmt = conn.prepare(
            r#"
            SELECT DISTINCT
                CASE
                    WHEN sensor_id != '' THEN sensor_id
                    WHEN sensor_type != '' THEN sensor_type
                    ELSE device
                END AS label
            FROM glucose_entries
            WHERE timestamp_ms >= ?1
            ORDER BY label ASC
            "#,
        )?;
        let rows = stmt.query_map(params![since_ms], |row| row.get::<_, String>(0))?;
        rows.collect()
    }

    pub fn add_treatments(&self, incoming: Vec<Treatment>) -> rusqlite::Result<usize> {
        if incoming.is_empty() {
            return Ok(0);
        }
        let mut conn = self.conn.lock().expect("db mutex poisoned");
        let tx = conn.transaction()?;
        let mut added = 0usize;

        for mut t in incoming {
            if t.timestamp <= 0 {
                if let Ok(dt) = DateTime::parse_from_rfc3339(&t.created_at) {
                    t.timestamp = dt.timestamp_millis();
                } else {
                    t.timestamp = Utc::now().timestamp_millis();
                }
            }
            if t.created_at.is_empty() {
                if let Some(dt) = DateTime::from_timestamp_millis(t.timestamp) {
                    t.created_at = dt.to_rfc3339();
                }
            }
            if t.id.is_empty() {
                t.id = format!("trt_{}_{}", t.timestamp, random_hex(4));
            }
            if t.event_type.is_empty() {
                t.event_type = "Note".into();
            }
            if t.entered_by.is_empty() {
                t.entered_by = "Nivela".into();
            }
            if t.source.is_empty() {
                t.source = "upload".into();
            }

            let changed = tx.execute(
                r#"
                INSERT OR REPLACE INTO treatments
                    (id, timestamp_ms, created_at, event_type, carbs, insulin,
                     duration, glucose, notes, entered_by, source, updated_ms)
                VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12)
                "#,
                params![
                    t.id,
                    t.timestamp,
                    t.created_at,
                    t.event_type,
                    t.carbs,
                    t.insulin,
                    t.duration,
                    t.glucose,
                    t.notes,
                    t.entered_by,
                    t.source,
                    Utc::now().timestamp_millis()
                ],
            )?;
            // Deshacer un borrado lo vuelve a mandar con el mismo id
            tx.execute("DELETE FROM deleted_treatments WHERE id = ?1", params![t.id])?;
            if changed > 0 {
                added += 1;
            }
        }
        tx.commit()?;
        Ok(added)
    }

    pub fn delete_treatment(&self, id: &str) -> rusqlite::Result<bool> {
        let mut conn = self.conn.lock().expect("db mutex poisoned");
        let now_ms = Utc::now().timestamp_millis();
        let tx = conn.transaction()?;
        let changed = tx.execute("DELETE FROM treatments WHERE id = ?1", params![id])?;
        if changed > 0 {
            tx.execute("INSERT OR REPLACE INTO deleted_treatments (id, deleted_ms) VALUES (?1, ?2)", params![id, now_ms])?;
            tx.execute("DELETE FROM deleted_treatments WHERE deleted_ms < ?1", params![now_ms - DELETED_KEPT_MS])?;
        }
        tx.commit()?;
        Ok(changed > 0)
    }

    /// Lo guardado o corregido, y los ids de lo borrado, desde `since_ms`. Los teléfonos tienen su propia copia del
    /// diario: así se enteran de lo que se cambió en la web o en otro equipo.
    pub fn treatment_changes(&self, since_ms: i64) -> rusqlite::Result<(Vec<Treatment>, Vec<String>)> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let changed = conn
            .prepare(
                r#"
                SELECT id, timestamp_ms, created_at, event_type, carbs, insulin,
                       duration, glucose, notes, entered_by, source
                FROM treatments
                WHERE updated_ms >= ?1
                ORDER BY updated_ms ASC
                "#,
            )?
            .query_map(params![since_ms], row_to_treatment)?
            .collect::<rusqlite::Result<_>>()?;
        let deleted = conn
            .prepare("SELECT id FROM deleted_treatments WHERE deleted_ms >= ?1 ORDER BY deleted_ms ASC")?
            .query_map(params![since_ms], |row| row.get(0))?
            .collect::<rusqlite::Result<_>>()?;
        Ok((changed, deleted))
    }

    /// Lo que pide una ruta de Nightscout: las `most` primeras entre dos horas, por el lado que se diga.
    pub fn entries_between(&self, ask: Ask) -> rusqlite::Result<Vec<GlucoseEntry>> {
        let order = if ask.oldest_first { "ASC" } else { "DESC" };
        let conn = self.conn.lock().expect("db mutex poisoned");
        let entries = conn
            .prepare(&format!(
                r#"
                SELECT id, timestamp_ms, sgv, direction, delta, device,
                       sensor_id, sensor_type, node_id, rssi, source, date_string
                FROM glucose_entries
                WHERE timestamp_ms >= ?1 AND timestamp_ms <= ?2
                ORDER BY timestamp_ms {order}
                LIMIT ?3
                "#
            ))?
            .query_map(params![ask.from_ms, ask.to_ms, ask.most as i64], row_to_entry)?
            .collect::<rusqlite::Result<_>>()?;
        drop(conn);
        Ok(self.calibrated(entries))
    }

    /// Como [`Self::entries_between`], con la hora en que se guardó o corrigió cada uno.
    pub fn treatments_between(&self, ask: Ask) -> rusqlite::Result<Vec<(Treatment, i64)>> {
        let order = if ask.oldest_first { "ASC" } else { "DESC" };
        let conn = self.conn.lock().expect("db mutex poisoned");
        let mut stmt = conn.prepare(&format!(
            "SELECT {TREATMENT_COLUMNS}, {MODIFIED} FROM treatments WHERE timestamp_ms >= ?1 AND timestamp_ms <= ?2 ORDER BY timestamp_ms {order} LIMIT ?3"
        ))?;
        let rows = stmt.query_map(params![ask.from_ms, ask.to_ms, ask.most as i64], |row| Ok((row_to_treatment(row)?, row.get(11)?)))?;
        rows.collect()
    }

    /// Lo que cambió después de `since_ms`, en orden.
    pub fn treatments_changed_after(&self, since_ms: i64) -> rusqlite::Result<Vec<TreatmentChange>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let mut all = conn
            .prepare(&format!("SELECT {TREATMENT_COLUMNS}, {MODIFIED} FROM treatments WHERE {MODIFIED} > ?1"))?
            .query_map(params![since_ms], |row| {
                Ok(TreatmentChange { id: row.get(0)?, treatment: Some(row_to_treatment(row)?), modified_ms: row.get(11)? })
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        let mut deleted = conn.prepare("SELECT id, deleted_ms FROM deleted_treatments WHERE deleted_ms > ?1")?;
        for gone in deleted.query_map(params![since_ms], |row| Ok(TreatmentChange { id: row.get(0)?, treatment: None, modified_ms: row.get(1)? }))? {
            all.push(gone?);
        }
        all.sort_by_key(|c| c.modified_ms);
        Ok(all)
    }

    pub fn treatments_modified_ms(&self) -> rusqlite::Result<i64> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let latest = format!("SELECT MAX(COALESCE((SELECT MAX({MODIFIED}) FROM treatments), 0), COALESCE((SELECT MAX(deleted_ms) FROM deleted_treatments), 0))");
        conn.query_row(&latest, [], |row| row.get(0))
    }

    pub fn get_treatments_window(&self, since_ms: i64, limit: usize) -> rusqlite::Result<Vec<Treatment>> {
        self.get_treatments_range(since_ms, i64::MAX, limit)
    }

    pub fn get_treatments_range(
        &self,
        from_ms: i64,
        to_ms: i64,
        limit: usize,
    ) -> rusqlite::Result<Vec<Treatment>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let mut stmt = conn.prepare(
            r#"
            SELECT id, timestamp_ms, created_at, event_type, carbs, insulin,
                   duration, glucose, notes, entered_by, source
            FROM treatments
            WHERE timestamp_ms >= ?1 AND timestamp_ms <= ?2
            ORDER BY timestamp_ms DESC
            LIMIT ?3
            "#,
        )?;
        let rows = stmt.query_map(params![from_ms, to_ms, limit as i64], row_to_treatment)?;
        rows.collect()
    }

    pub fn create_share(&self, label: String, expire_hours: Option<i64>) -> rusqlite::Result<ShareLink> {
        let now = Utc::now();
        let token = random_hex(12);
        let label = if label.trim().is_empty() {
            "Enlace compartido".into()
        } else {
            label.trim().to_string()
        };
        let created_at = now.to_rfc3339();
        let expires_at = expire_hours
            .filter(|&h| h > 0)
            .map(|h| (now + Duration::hours(h)).to_rfc3339());

        let conn = self.conn.lock().expect("db mutex poisoned");
        conn.execute(
            "INSERT INTO share_links (token, label, created_at, expires_at, active) VALUES (?1, ?2, ?3, ?4, 1)",
            params![token, label, created_at, expires_at],
        )?;

        Ok(ShareLink {
            token,
            label,
            created_at,
            expires_at,
            active: true,
        })
    }

    pub fn list_shares(&self) -> rusqlite::Result<Vec<ShareLink>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let mut stmt = conn.prepare(
            "SELECT token, label, created_at, expires_at, active FROM share_links ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(ShareLink {
                token: row.get(0)?,
                label: row.get(1)?,
                created_at: row.get(2)?,
                expires_at: row.get(3)?,
                active: row.get::<_, i32>(4)? != 0,
            })
        })?;
        rows.collect()
    }

    pub fn validate_share(&self, token: &str) -> rusqlite::Result<Option<ShareLink>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let found: Option<ShareLink> = conn
            .query_row(
                "SELECT token, label, created_at, expires_at, active FROM share_links WHERE token = ?1",
                params![token],
                |row| {
                    Ok(ShareLink {
                        token: row.get(0)?,
                        label: row.get(1)?,
                        created_at: row.get(2)?,
                        expires_at: row.get(3)?,
                        active: row.get::<_, i32>(4)? != 0,
                    })
                },
            )
            .optional()?;

        if let Some(sh) = found {
            if !sh.active {
                return Ok(None);
            }
            if let Some(ref exp) = sh.expires_at {
                if let Ok(dt) = DateTime::parse_from_rfc3339(exp) {
                    if Utc::now() > dt.with_timezone(&Utc) {
                        return Ok(None);
                    }
                }
            }
            return Ok(Some(sh));
        }
        Ok(None)
    }

    pub fn revoke_share(&self, token: &str) -> rusqlite::Result<bool> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let changed = conn.execute("DELETE FROM share_links WHERE token = ?1", params![token])?;
        Ok(changed > 0)
    }

    #[allow(dead_code)]
    pub fn upsert_mesh_node(
        &self,
        node_id: &str,
        name: &str,
        sensor_id: Option<&str>,
        rssi: Option<i32>,
    ) -> rusqlite::Result<()> {
        self.upsert_mesh_node_full(node_id, name, "", "", "passive", sensor_id, rssi, 0, "", 0, 0)
    }

    #[allow(clippy::too_many_arguments)]
    pub fn upsert_mesh_node_full(
        &self,
        node_id: &str,
        name: &str,
        room: &str,
        platform: &str,
        capabilities: &str,
        sensor_id: Option<&str>,
        rssi: Option<i32>,
        uptime_secs: i64,
        version: &str,
        entries_added: i64,
        sightings_added: i64,
    ) -> rusqlite::Result<()> {
        let now_ms = Utc::now().timestamp_millis();
        let cap = if capabilities.trim().is_empty() {
            "passive"
        } else {
            capabilities.trim()
        };
        let conn = self.conn.lock().expect("db mutex poisoned");
        conn.execute(
            r#"
            INSERT INTO mesh_nodes (
                node_id, name, room, platform, capabilities, last_seen_ms,
                last_sensor_id, last_rssi, entries_relayed, sightings_count, uptime_secs, version
            )
            VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12)
            ON CONFLICT(node_id) DO UPDATE SET
                name = CASE WHEN mesh_nodes.user_locked = 1 THEN mesh_nodes.name WHEN excluded.name != '' THEN excluded.name ELSE mesh_nodes.name END,
                room = CASE WHEN mesh_nodes.user_locked = 1 THEN mesh_nodes.room WHEN excluded.room != '' THEN excluded.room ELSE mesh_nodes.room END,
                platform = CASE WHEN excluded.platform != '' THEN excluded.platform ELSE mesh_nodes.platform END,
                capabilities = CASE WHEN excluded.capabilities != '' THEN excluded.capabilities ELSE mesh_nodes.capabilities END,
                last_seen_ms = excluded.last_seen_ms,
                last_sensor_id = COALESCE(excluded.last_sensor_id, mesh_nodes.last_sensor_id),
                last_rssi = COALESCE(excluded.last_rssi, mesh_nodes.last_rssi),
                entries_relayed = mesh_nodes.entries_relayed + excluded.entries_relayed,
                sightings_count = mesh_nodes.sightings_count + excluded.sightings_count,
                uptime_secs = CASE WHEN excluded.uptime_secs > 0 THEN excluded.uptime_secs ELSE mesh_nodes.uptime_secs END,
                version = CASE WHEN excluded.version != '' THEN excluded.version ELSE mesh_nodes.version END
            "#,
            params![
                node_id,
                name,
                room.trim(),
                platform.trim(),
                cap,
                now_ms,
                sensor_id,
                rssi,
                entries_added.max(0),
                sightings_added.max(0),
                uptime_secs.max(0),
                version.trim()
            ],
        )?;
        Ok(())
    }

    /// Lo que dijo el nodo en su último pulso sobre cualquier aparato Bluetooth, no solo los sensores.
    pub fn set_node_bluetooth(&self, node_id: &str, heard_ms: Option<i64>) -> rusqlite::Result<()> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        conn.execute("UPDATE mesh_nodes SET bluetooth_heard_ms = ?2 WHERE node_id = ?1", params![node_id, heard_ms])?;
        Ok(())
    }

    pub fn get_mesh_node(&self, node_id: &str) -> rusqlite::Result<Option<MeshNode>> {
        let now_ms = Utc::now().timestamp_millis();
        let conn = self.conn.lock().expect("db mutex poisoned");
        conn.query_row(
            r#"
            SELECT node_id, name, room, platform, capabilities, last_seen_ms,
                   last_sensor_id, last_rssi, entries_relayed, sightings_count, uptime_secs, version, task_json,
                   (SELECT MAX(seen_at_ms) FROM mesh_sightings s WHERE s.node_id = mesh_nodes.node_id), bluetooth_heard_ms
            FROM mesh_nodes
            WHERE node_id = ?1
            "#,
            params![node_id],
            |row| row_to_mesh_node(row, now_ms),
        )
        .optional()
    }

    pub fn list_mesh_nodes(&self) -> rusqlite::Result<Vec<MeshNode>> {
        let now_ms = Utc::now().timestamp_millis();
        let conn = self.conn.lock().expect("db mutex poisoned");
        let mut stmt = conn.prepare(
            r#"
            SELECT node_id, name, room, platform, capabilities, last_seen_ms,
                   last_sensor_id, last_rssi, entries_relayed, sightings_count, uptime_secs, version, task_json,
                   (SELECT MAX(seen_at_ms) FROM mesh_sightings s WHERE s.node_id = mesh_nodes.node_id), bluetooth_heard_ms
            FROM mesh_nodes
            ORDER BY last_seen_ms DESC
            "#,
        )?;
        let rows = stmt.query_map([], |row| row_to_mesh_node(row, now_ms))?;
        rows.collect()
    }

    pub fn rename_mesh_node(
        &self,
        node_id: &str,
        name: Option<&str>,
        room: Option<&str>,
    ) -> rusqlite::Result<Option<MeshNode>> {
        let now_ms = Utc::now().timestamp_millis();
        let conn = self.conn.lock().expect("db mutex poisoned");
        let changed = conn.execute(
            r#"
            UPDATE mesh_nodes
            SET
                name = COALESCE(?2, name),
                room = COALESCE(?3, room),
                user_locked = 1
            WHERE node_id = ?1
            "#,
            params![
                node_id,
                name.map(str::trim).filter(|s| !s.is_empty()),
                room.map(str::trim),
            ],
        )?;
        if changed == 0 {
            return Ok(None);
        }
        conn.query_row(
            r#"
            SELECT node_id, name, room, platform, capabilities, last_seen_ms,
                   last_sensor_id, last_rssi, entries_relayed, sightings_count, uptime_secs, version, task_json,
                   (SELECT MAX(seen_at_ms) FROM mesh_sightings s WHERE s.node_id = mesh_nodes.node_id), bluetooth_heard_ms
            FROM mesh_nodes
            WHERE node_id = ?1
            "#,
            params![node_id],
            |row| row_to_mesh_node(row, now_ms),
        )
        .optional()
    }

    pub fn create_pair_code(
        &self,
        role: &str,
        room: &str,
        label: &str,
        ttl_minutes: i64,
    ) -> rusqlite::Result<PairCodeInfo> {
        const ALPHABET: &[u8] = b"23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
        let mut raw = [0u8; 6];
        rand::rng().fill_bytes(&mut raw);
        let code: String = raw
            .iter()
            .map(|&b| ALPHABET[(b as usize) % ALPHABET.len()] as char)
            .collect();

        let clean_role = match role.trim().to_ascii_lowercase().as_str() {
            "mesh-node" | "mesh" | "node" => "mesh-node",
            "phone-admin" | "admin" => "phone-admin",
            _ => "phone",
        };
        let now = Utc::now();
        let created_at = now.to_rfc3339();
        let expires_at = (now + Duration::minutes(ttl_minutes.clamp(1, 60))).to_rfc3339();

        let conn = self.conn.lock().expect("db mutex poisoned");
        conn.execute(
            "INSERT INTO pair_codes (code, role, room, label, created_at, expires_at, used) VALUES (?1, ?2, ?3, ?4, ?5, ?6, 0)",
            params![code, clean_role, room.trim(), label.trim(), created_at, expires_at],
        )?;

        Ok(PairCodeInfo {
            code,
            role: clean_role.into(),
            room: room.trim().into(),
            label: label.trim().into(),
            created_at,
            expires_at,
        })
    }

    pub fn redeem_pair_code(
        &self,
        code: &str,
        override_label: Option<&str>,
        override_room: Option<&str>,
    ) -> rusqlite::Result<Option<(DeviceTokenSummary, String)>> {
        let clean_code = code.trim().to_ascii_uppercase();
        if clean_code.is_empty() {
            return Ok(None);
        }
        let mut conn = self.conn.lock().expect("db mutex poisoned");
        let tx = conn.transaction()?;

        let found: Option<(String, String, String, String, i32)> = tx
            .query_row(
                "SELECT role, room, label, expires_at, used FROM pair_codes WHERE code = ?1",
                params![clean_code],
                |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?, row.get(4)?)),
            )
            .optional()?;

        let Some((role, room, label, expires_at, used)) = found else {
            return Ok(None);
        };
        if used != 0 {
            return Ok(None);
        }
        if let Ok(exp) = DateTime::parse_from_rfc3339(&expires_at) {
            if Utc::now() > exp.with_timezone(&Utc) {
                return Ok(None);
            }
        }

        tx.execute("UPDATE pair_codes SET used = 1 WHERE code = ?1", params![clean_code])?;

        let device_id = format!("dev_{}", random_hex(6));
        let raw_token = format!("niv_dev_{}", random_hex(24));
        let token_hash = sha256_hex(&raw_token);
        let final_label = override_label
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(if label.is_empty() { "Dispositivo Nivela" } else { &label })
            .to_string();
        let final_room = override_room
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(&room)
            .to_string();
        let now_iso = Utc::now().to_rfc3339();

        tx.execute(
            r#"
            INSERT INTO device_tokens (device_id, token_hash, label, role, room, created_at, last_used_at, active)
            VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?6, 1)
            "#,
            params![device_id, token_hash, final_label, role, final_room, now_iso],
        )?;
        tx.commit()?;

        Ok(Some((
            DeviceTokenSummary {
                device_id,
                label: final_label,
                role,
                room: final_room,
                created_at: now_iso.clone(),
                last_used_at: Some(now_iso),
                active: true,
            },
            raw_token,
        )))
    }

    pub fn validate_device_token(&self, raw_token: &str) -> rusqlite::Result<Option<DeviceTokenSummary>> {
        if !raw_token.starts_with("niv_dev_") {
            return Ok(None);
        }
        let hash = sha256_hex(raw_token);
        let conn = self.conn.lock().expect("db mutex poisoned");
        let found: Option<DeviceTokenSummary> = conn
            .query_row(
                r#"
                SELECT device_id, label, role, room, created_at, last_used_at, active
                FROM device_tokens
                WHERE token_hash = ?1 AND active = 1
                "#,
                params![hash],
                |row| {
                    Ok(DeviceTokenSummary {
                        device_id: row.get(0)?,
                        label: row.get(1)?,
                        role: row.get(2)?,
                        room: row.get(3)?,
                        created_at: row.get(4)?,
                        last_used_at: row.get(5)?,
                        active: row.get::<_, i32>(6)? != 0,
                    })
                },
            )
            .optional()?;

        if let Some(ref dev) = found {
            let _ = conn.execute(
                "UPDATE device_tokens SET last_used_at = ?2 WHERE device_id = ?1",
                params![dev.device_id, Utc::now().to_rfc3339()],
            );
        }
        Ok(found)
    }

    pub fn list_devices(&self) -> rusqlite::Result<Vec<DeviceTokenSummary>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let mut stmt = conn.prepare(
            "SELECT device_id, label, role, room, created_at, last_used_at, active FROM device_tokens ORDER BY created_at DESC",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(DeviceTokenSummary {
                device_id: row.get(0)?,
                label: row.get(1)?,
                role: row.get(2)?,
                room: row.get(3)?,
                created_at: row.get(4)?,
                last_used_at: row.get(5)?,
                active: row.get::<_, i32>(6)? != 0,
            })
        })?;
        rows.collect()
    }

    pub fn revoke_device(&self, device_id: &str) -> rusqlite::Result<bool> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let changed = conn.execute(
            "DELETE FROM device_tokens WHERE device_id = ?1",
            params![device_id],
        )?;
        Ok(changed > 0)
    }

    /// Deja a un nodo la tarea de actualizarse. Si ya tiene una en marcha, no crea otra.
    pub fn request_node_update(&self, node_id: &str, now_ms: i64) -> rusqlite::Result<()> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let (raw, version): (Option<String>, String) = conn.query_row(
            "SELECT task_json, version FROM mesh_nodes WHERE node_id = ?1",
            params![node_id],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )?;
        if parse_task(raw).is_some_and(|t| t.is_active(now_ms)) {
            return Ok(());
        }
        save_task(&conn, node_id, &MeshTask::update(random_hex(6), &version, now_ms))
    }

    /// Añade el registro de las actualizaciones que fallaron. Solo para respuestas a un administrador.
    pub fn add_task_logs(&self, nodes: &mut [MeshNode]) -> rusqlite::Result<()> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        for node in nodes {
            let Some(shown) = node.task.as_mut() else { continue };
            let raw: Option<String> = conn
                .query_row("SELECT task_json FROM mesh_nodes WHERE node_id = ?1", params![node.node_id], |row| row.get(0))
                .optional()?
                .flatten();
            if let Some(saved) = parse_task(raw).filter(|t| t.id == shown.id) {
                shown.log = saved.log;
            }
        }
        Ok(())
    }

    /// Avanza la tarea del nodo con lo que dice su heartbeat. Devuelve la tarea si toca entregársela.
    pub fn advance_node_task(
        &self,
        node_id: &str,
        version: &str,
        report: Option<&MeshTaskReport>,
        now_ms: i64,
    ) -> rusqlite::Result<Option<MeshTask>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let raw: Option<String> = conn
            .query_row("SELECT task_json FROM mesh_nodes WHERE node_id = ?1", params![node_id], |row| row.get(0))
            .optional()?
            .flatten();
        let Some(mut task) = parse_task(raw) else {
            return Ok(None);
        };
        let before = task.clone();
        let deliver = task.on_heartbeat(version, report, now_ms);
        if task != before {
            save_task(&conn, node_id, &task)?;
        }
        Ok(deliver.then_some(task))
    }

    pub fn delete_mesh_node(&self, node_id: &str) -> rusqlite::Result<bool> {
        let mut conn = self.conn.lock().expect("db mutex poisoned");
        let tx = conn.transaction()?;
        tx.execute("DELETE FROM mesh_sightings WHERE node_id = ?1", params![node_id])?;
        tx.execute("DELETE FROM mesh_leases WHERE leader_node_id = ?1", params![node_id])?;
        let changed = tx.execute("DELETE FROM mesh_nodes WHERE node_id = ?1", params![node_id])?;
        tx.commit()?;
        Ok(changed > 0)
    }

    pub fn upsert_mesh_sightings(
        &self,
        node_id: &str,
        sightings: &[MeshSightingInput],
        now_ms: i64,
    ) -> rusqlite::Result<usize> {
        if sightings.is_empty() {
            return Ok(0);
        }
        let mut conn = self.conn.lock().expect("db mutex poisoned");
        let tx = conn.transaction()?;
        let mut updated = 0usize;
        for s in sightings {
            let sid = s.sensor_id.trim();
            if sid.is_empty() {
                continue;
            }
            let prev_avg: Option<f64> = tx
                .query_row(
                    "SELECT rssi_avg FROM mesh_sightings WHERE node_id = ?1 AND sensor_id = ?2",
                    params![node_id, sid],
                    |row| row.get(0),
                )
                .optional()?;
            let avg = smooth_rssi(prev_avg, s.rssi);
            let seen_at = s.seen_at_ms.filter(|&t| t > 0).unwrap_or(now_ms);
            tx.execute(
                r#"
                INSERT INTO mesh_sightings
                    (node_id, sensor_id, sensor_type, mac_address, device_name, rssi, rssi_avg, seen_at_ms, connected)
                VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9)
                ON CONFLICT(node_id, sensor_id) DO UPDATE SET
                    sensor_type = CASE WHEN excluded.sensor_type != '' THEN excluded.sensor_type ELSE mesh_sightings.sensor_type END,
                    mac_address = CASE WHEN excluded.mac_address != '' THEN excluded.mac_address ELSE mesh_sightings.mac_address END,
                    device_name = CASE WHEN excluded.device_name != '' THEN excluded.device_name ELSE mesh_sightings.device_name END,
                    rssi = excluded.rssi,
                    rssi_avg = excluded.rssi_avg,
                    seen_at_ms = excluded.seen_at_ms,
                    connected = excluded.connected
                "#,
                params![
                    node_id,
                    sid,
                    s.sensor_type.trim(),
                    s.mac.trim(),
                    s.name.trim(),
                    s.rssi.clamp(-120, -10),
                    avg,
                    seen_at,
                    if s.connected { 1 } else { 0 }
                ],
            )?;
            updated += 1;
        }
        tx.commit()?;
        Ok(updated)
    }

    pub fn list_mesh_sightings(&self, since_ms: i64, now_ms: i64) -> rusqlite::Result<Vec<MeshSighting>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let mut stmt = conn.prepare(
            r#"
            SELECT
                s.node_id,
                COALESCE(n.name, s.node_id) AS node_name,
                COALESCE(n.room, '') AS room,
                COALESCE(n.capabilities, 'passive') AS capabilities,
                s.sensor_id,
                s.sensor_type,
                s.mac_address,
                s.device_name,
                s.rssi,
                s.rssi_avg,
                s.seen_at_ms,
                s.connected
            FROM mesh_sightings s
            LEFT JOIN mesh_nodes n ON n.node_id = s.node_id
            WHERE s.seen_at_ms >= ?1
            ORDER BY s.rssi_avg DESC, s.seen_at_ms DESC
            "#,
        )?;
        let rows = stmt.query_map(params![since_ms], |row| {
            let caps: String = row.get(3)?;
            let rssi_avg: f64 = row.get(9)?;
            let seen_at_ms: i64 = row.get(10)?;
            Ok(MeshSighting {
                node_id: row.get(0)?,
                node_name: row.get(1)?,
                room: row.get(2)?,
                gatt_capable: node_has_gatt(&caps),
                sensor_id: row.get(4)?,
                sensor_type: row.get(5)?,
                mac: row.get(6)?,
                name: row.get(7)?,
                rssi: row.get(8)?,
                rssi_avg,
                quality: signal_quality(rssi_avg).into(),
                seen_at_ms,
                age_seconds: ((now_ms - seen_at_ms) / 1000).max(0),
                connected: row.get::<_, i32>(11)? != 0,
            })
        })?;
        rows.collect()
    }

    pub fn get_mesh_lease(&self, sensor_id: &str) -> rusqlite::Result<Option<MeshLease>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        conn.query_row(
            r#"
            SELECT sensor_id, leader_node_id, leader_name, rssi,
                   acquired_at_ms, expires_at_ms, handoff_count, last_reason
            FROM mesh_leases
            WHERE sensor_id = ?1
            "#,
            params![sensor_id],
            row_to_mesh_lease,
        )
        .optional()
    }

    pub fn list_mesh_leases(&self) -> rusqlite::Result<Vec<MeshLease>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let mut stmt = conn.prepare(
            r#"
            SELECT sensor_id, leader_node_id, leader_name, rssi,
                   acquired_at_ms, expires_at_ms, handoff_count, last_reason
            FROM mesh_leases
            ORDER BY sensor_id ASC
            "#,
        )?;
        let rows = stmt.query_map([], row_to_mesh_lease)?;
        rows.collect()
    }

    pub fn upsert_mesh_lease(&self, lease: &MeshLease) -> rusqlite::Result<()> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        conn.execute(
            r#"
            INSERT INTO mesh_leases
                (sensor_id, leader_node_id, leader_name, rssi, acquired_at_ms, expires_at_ms, handoff_count, last_reason)
            VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
            ON CONFLICT(sensor_id) DO UPDATE SET
                leader_node_id = excluded.leader_node_id,
                leader_name = excluded.leader_name,
                rssi = COALESCE(excluded.rssi, mesh_leases.rssi),
                acquired_at_ms = excluded.acquired_at_ms,
                expires_at_ms = excluded.expires_at_ms,
                handoff_count = excluded.handoff_count,
                last_reason = excluded.last_reason
            "#,
            params![
                lease.sensor_id,
                lease.leader_node_id,
                lease.leader_name,
                lease.rssi,
                lease.acquired_at_ms,
                lease.expires_at_ms,
                lease.handoff_count,
                lease.last_reason
            ],
        )?;
        Ok(())
    }

    pub fn release_mesh_lease(&self, sensor_id: &str, node_id: &str) -> rusqlite::Result<bool> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let changed = conn.execute(
            "DELETE FROM mesh_leases WHERE sensor_id = ?1 AND leader_node_id = ?2",
            params![sensor_id, node_id],
        )?;
        Ok(changed > 0)
    }

    pub fn get_meta(&self, key: &str) -> rusqlite::Result<Option<String>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        conn.query_row(
            "SELECT value FROM server_meta WHERE key = ?1",
            params![key],
            |row| row.get(0),
        )
        .optional()
    }

    pub fn set_meta(&self, key: &str, value: &str) -> rusqlite::Result<()> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        conn.execute(
            "INSERT INTO server_meta (key, value) VALUES (?1, ?2) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![key, value],
        )?;
        Ok(())
    }

    pub fn upsert_push_subscription(&self, sub: &PushSubscription) -> rusqlite::Result<PushSubscription> {
        let now = Utc::now().to_rfc3339();
        let low_limit = sub.very_low_limit.clamp(40, 120);
        let high_limit = sub.very_high_limit.clamp(130, 400);
        let stale_min = sub.stale_minutes.clamp(0, 240);
        let high_repeat = sub.high_repeat_minutes.clamp(*HIGH_REPEAT_MIN.start(), *HIGH_REPEAT_MIN.end());
        let unit = if sub.unit.eq_ignore_ascii_case("mmol/L") {
            "mmol/L"
        } else {
            "mg/dL"
        };
        let conn = self.conn.lock().expect("db mutex poisoned");
        conn.execute(
            r#"
            INSERT INTO push_subscriptions
                (endpoint, p256dh, auth, label, unit, enabled,
                 very_low_on, very_low_limit, very_high_on, very_high_limit,
                 stale_minutes, created_at, updated_at,
                 high_on, high_limit, high_repeat_min, low_on, low_limit, forecast_on, rate_on)
            VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?12, ?13, ?14, ?15, ?16, ?17, ?18, ?19)
            ON CONFLICT(endpoint) DO UPDATE SET
                p256dh = excluded.p256dh,
                auth = excluded.auth,
                label = CASE WHEN excluded.label != '' THEN excluded.label ELSE push_subscriptions.label END,
                unit = excluded.unit,
                enabled = excluded.enabled,
                very_low_on = excluded.very_low_on,
                very_low_limit = excluded.very_low_limit,
                very_high_on = excluded.very_high_on,
                very_high_limit = excluded.very_high_limit,
                stale_minutes = excluded.stale_minutes,
                high_on = excluded.high_on,
                high_limit = excluded.high_limit,
                high_repeat_min = excluded.high_repeat_min,
                low_on = excluded.low_on,
                low_limit = excluded.low_limit,
                forecast_on = excluded.forecast_on,
                rate_on = excluded.rate_on,
                updated_at = excluded.updated_at
            "#,
            params![
                sub.endpoint,
                sub.p256dh,
                sub.auth,
                sub.label,
                unit,
                if sub.enabled { 1 } else { 0 },
                if sub.very_low_on { 1 } else { 0 },
                low_limit,
                if sub.very_high_on { 1 } else { 0 },
                high_limit,
                stale_min,
                now,
                sub.high_on,
                sub.high_limit.clamp(130, 400),
                high_repeat,
                sub.low_on,
                sub.low_limit.clamp(45, 125),
                sub.forecast_on,
                sub.rate_on
            ],
        )?;
        drop(conn);
        Ok(self
            .get_push_subscription(&sub.endpoint)?
            .unwrap_or_else(|| sub.clone()))
    }

    pub fn get_push_subscription(&self, endpoint: &str) -> rusqlite::Result<Option<PushSubscription>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        conn.query_row(
            r#"
            SELECT endpoint, p256dh, auth, label, unit, enabled,
                   very_low_on, very_low_limit, very_high_on, very_high_limit,
                   stale_minutes, alarm_state, last_stale_ms, created_at, updated_at,
                   high_on, high_limit, high_repeat_min, low_on, low_limit, forecast_on, rate_on
            FROM push_subscriptions
            WHERE endpoint = ?1
            "#,
            params![endpoint],
            row_to_push_sub,
        )
        .optional()
    }

    pub fn list_push_subscriptions(&self) -> rusqlite::Result<Vec<PushSubscription>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let mut stmt = conn.prepare(
            r#"
            SELECT endpoint, p256dh, auth, label, unit, enabled,
                   very_low_on, very_low_limit, very_high_on, very_high_limit,
                   stale_minutes, alarm_state, last_stale_ms, created_at, updated_at,
                   high_on, high_limit, high_repeat_min, low_on, low_limit, forecast_on, rate_on
            FROM push_subscriptions
            ORDER BY updated_at DESC
            "#,
        )?;
        let rows = stmt.query_map([], row_to_push_sub)?;
        rows.collect()
    }

    /// Saves what the alarms remember, unless it changed since `before` was read: silencing while a notification is being
    /// sent must not be lost.
    pub fn update_push_alarms(&self, endpoint: &str, before: &str, memory: &AlarmMemory) -> rusqlite::Result<bool> {
        let after = serde_json::to_string(memory).unwrap_or_default();
        let conn = self.conn.lock().expect("db mutex poisoned");
        let changed = conn.execute(
            "UPDATE push_subscriptions SET alarm_state = ?3 WHERE endpoint = ?1 AND alarm_state = ?2",
            params![endpoint, before, after],
        )?;
        Ok(changed > 0)
    }

    /// The person attended `alarm`, or the one that rang last. It rests what each alarm rests, or `minutes`.
    pub fn silence_push_alarm(&self, endpoint: &str, alarm: Option<Alarm>, minutes: Option<i64>, now_ms: i64) -> rusqlite::Result<bool> {
        let mgdl = self.latest_entry()?.map(|e| f64::from(e.sgv));
        loop {
            let Some(sub) = self.get_push_subscription(endpoint)? else { return Ok(false) };
            let mut memory = sub.memory();
            memory.silence(&sub.rules(), alarm.zip(mgdl), minutes.map(|m| m.clamp(1, 240)), now_ms);
            if self.update_push_alarms(endpoint, &sub.alarm_state, &memory)? {
                return Ok(true);
            }
        }
    }

    pub fn update_push_stale(&self, endpoint: &str, last_stale_ms: i64) -> rusqlite::Result<()> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        conn.execute(
            "UPDATE push_subscriptions SET last_stale_ms = ?2 WHERE endpoint = ?1",
            params![endpoint, last_stale_ms],
        )?;
        Ok(())
    }

    pub fn delete_push_subscription(&self, endpoint: &str) -> rusqlite::Result<bool> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let changed = conn.execute(
            "DELETE FROM push_subscriptions WHERE endpoint = ?1",
            params![endpoint],
        )?;
        Ok(changed > 0)
    }
}

/// Busca lo que ya hay guardado de esta misma medición y decide quién se queda.
///
/// - El teléfono manda sobre la mesh: su valor lleva la calibración del usuario; el del nodo es crudo.
/// - Entre nodos se conserva la primera lectura, con el nodo y el RSSI de mejor señal.
/// - Entre subidas directas gana la última (así llega un valor recalibrado).
///
/// Devuelve `false` si `e` no debe guardarse. Si devuelve `true`, las filas a las que sustituye ya se
/// borraron y ni el `id` ni el bloque de 15 s pueden chocar al insertar.
fn resolve_same_reading(conn: &Connection, e: &mut GlucoseEntry, bucket_15s: i64) -> rusqlite::Result<bool> {
    struct Row {
        id: String,
        ts: i64,
        bucket: i64,
        node_id: String,
        rssi: Option<i32>,
        from_mesh: bool,
    }
    let to_row = |r: &rusqlite::Row<'_>| {
        Ok(Row {
            id: r.get(0)?,
            ts: r.get(1)?,
            bucket: r.get(2)?,
            node_id: r.get(3)?,
            rssi: r.get(4)?,
            from_mesh: r.get::<_, String>(5)? == "mesh",
        })
    };

    let mut same: Vec<Row> = conn
        .prepare_cached(
            "SELECT id, timestamp_ms, bucket_15s, node_id, rssi, source FROM glucose_entries
             WHERE sensor_id = ?1 AND timestamp_ms > ?2 AND timestamp_ms < ?3
             ORDER BY ABS(timestamp_ms - ?4)",
        )?
        .query_map(
            params![e.sensor_id, e.date - SAME_READING_MS, e.date + SAME_READING_MS, e.date],
            to_row,
        )?
        .collect::<rusqlite::Result<_>>()?;

    if !same.iter().any(|r| r.id == e.id) {
        let by_id = conn
            .prepare_cached("SELECT id, timestamp_ms, bucket_15s, node_id, rssi, source FROM glucose_entries WHERE id = ?1")?
            .query_row(params![e.id], to_row)
            .optional()?;
        if let Some(row) = by_id {
            if (row.ts - e.date).abs() < SAME_ID_WINDOW_MS {
                same.push(row);
            } else {
                e.id = format!("{}@{}", e.id, e.date);
            }
        }
    }
    if same.is_empty() {
        return Ok(true);
    }

    if e.source == "mesh" {
        if same.iter().all(|r| r.from_mesh) {
            let kept = &same[0];
            if e.rssi.is_some_and(|new| kept.rssi.is_none_or(|old| new > old)) {
                conn.execute(
                    "UPDATE glucose_entries SET node_id = ?2, rssi = ?3 WHERE id = ?1",
                    params![kept.id, e.node_id, e.rssi],
                )?;
            }
        }
        return Ok(false);
    }

    // De las subidas directas solo se sustituye la más cercana; las de la mesh sobran todas
    let mut direct_replaced = false;
    for r in &same {
        let must_go = r.from_mesh || !direct_replaced || r.id == e.id || r.bucket == bucket_15s;
        if !must_go {
            continue;
        }
        if !r.from_mesh {
            direct_replaced = true;
            if e.rssi.is_none() && r.rssi.is_some() {
                e.rssi = r.rssi;
                e.node_id = r.node_id.clone();
            }
        }
        conn.execute("DELETE FROM glucose_entries WHERE id = ?1", params![r.id])?;
    }
    Ok(true)
}

fn ensure_push_columns(conn: &Connection) -> rusqlite::Result<()> {
    ensure_columns(
        conn,
        "push_subscriptions",
        &[
            ("high_on", "INTEGER NOT NULL DEFAULT 0"),
            ("high_limit", "INTEGER NOT NULL DEFAULT 180"),
            ("high_repeat_min", "INTEGER NOT NULL DEFAULT 60"),
            ("low_on", "INTEGER NOT NULL DEFAULT 0"),
            ("low_limit", "INTEGER NOT NULL DEFAULT 70"),
            ("forecast_on", "INTEGER NOT NULL DEFAULT 0"),
            ("rate_on", "INTEGER NOT NULL DEFAULT 0"),
            ("alarm_state", "TEXT NOT NULL DEFAULT ''"),
        ],
    )
}

fn ensure_mesh_node_columns(conn: &Connection) -> rusqlite::Result<()> {
    ensure_columns(
        conn,
        "mesh_nodes",
        &[
            ("room", "TEXT NOT NULL DEFAULT ''"),
            ("platform", "TEXT NOT NULL DEFAULT ''"),
            ("capabilities", "TEXT NOT NULL DEFAULT 'passive'"),
            ("entries_relayed", "INTEGER NOT NULL DEFAULT 0"),
            ("sightings_count", "INTEGER NOT NULL DEFAULT 0"),
            ("uptime_secs", "INTEGER NOT NULL DEFAULT 0"),
            ("version", "TEXT NOT NULL DEFAULT ''"),
            ("user_locked", "INTEGER NOT NULL DEFAULT 0"),
            ("task_json", "TEXT"),
            ("bluetooth_heard_ms", "INTEGER"),
        ],
    )
}

/// Adds the columns that a database from an earlier version lacks.
fn ensure_columns(conn: &Connection, table: &str, additions: &[(&str, &str)]) -> rusqlite::Result<()> {
    let mut stmt = conn.prepare(&format!("PRAGMA table_info({table})"))?;
    let existing: Vec<String> = stmt
        .query_map([], |row| row.get::<_, String>(1))?
        .collect::<rusqlite::Result<_>>()?;
    drop(stmt);

    for (col, def) in additions {
        if !existing.iter().any(|c| c == col) {
            conn.execute(&format!("ALTER TABLE {table} ADD COLUMN {col} {def}"), [])?;
        }
    }
    Ok(())
}

/// Lo anterior a esta columna queda en 0: nadie pregunta por cambios tan viejos.
fn ensure_treatment_columns(conn: &Connection) -> rusqlite::Result<()> {
    ensure_columns(conn, "treatments", &[("updated_ms", "INTEGER NOT NULL DEFAULT 0")])?;
    conn.execute("CREATE INDEX IF NOT EXISTS idx_treatments_updated ON treatments(updated_ms)", [])?;
    Ok(())
}

fn row_to_treatment(row: &rusqlite::Row<'_>) -> rusqlite::Result<Treatment> {
    Ok(Treatment {
        id: row.get(0)?,
        timestamp: row.get(1)?,
        created_at: row.get(2)?,
        event_type: row.get(3)?,
        carbs: row.get(4)?,
        insulin: row.get(5)?,
        duration: row.get(6)?,
        glucose: row.get(7)?,
        notes: row.get(8)?,
        entered_by: row.get(9)?,
        source: row.get(10)?,
    })
}

fn save_task(conn: &Connection, node_id: &str, task: &MeshTask) -> rusqlite::Result<()> {
    conn.execute(
        "UPDATE mesh_nodes SET task_json = ?2 WHERE node_id = ?1",
        params![node_id, serde_json::to_string(task).unwrap_or_default()],
    )?;
    Ok(())
}

fn parse_task(raw: Option<String>) -> Option<MeshTask> {
    raw.and_then(|json| serde_json::from_str(&json).ok())
}

fn row_to_mesh_node(row: &rusqlite::Row<'_>, now_ms: i64) -> rusqlite::Result<MeshNode> {
    let last_seen_ms: i64 = row.get(5)?;
    let age_ms = (now_ms - last_seen_ms).max(0);
    Ok(MeshNode {
        node_id: row.get(0)?,
        name: row.get(1)?,
        room: row.get(2)?,
        platform: row.get(3)?,
        capabilities: row.get(4)?,
        last_seen_ms,
        age_seconds: age_ms / 1000,
        online: age_ms <= ONLINE_WINDOW_MS,
        last_sensor_id: row.get(6)?,
        last_rssi: row.get(7)?,
        sensor_age_seconds: row.get::<_, Option<i64>>(13)?.map(|seen| (now_ms - seen).max(0) / 1000),
        bluetooth_age_seconds: row.get::<_, Option<i64>>(14)?.map(|heard| (now_ms - heard).max(0) / 1000),
        entries_relayed: row.get(8)?,
        sightings_count: row.get(9)?,
        uptime_secs: row.get(10)?,
        version: row.get(11)?,
        task: parse_task(row.get(12)?).and_then(|t| t.visible(now_ms)),
    })
}

fn row_to_mesh_lease(row: &rusqlite::Row<'_>) -> rusqlite::Result<MeshLease> {
    Ok(MeshLease {
        sensor_id: row.get(0)?,
        leader_node_id: row.get(1)?,
        leader_name: row.get(2)?,
        rssi: row.get(3)?,
        acquired_at_ms: row.get(4)?,
        expires_at_ms: row.get(5)?,
        handoff_count: row.get(6)?,
        last_reason: row.get(7)?,
    })
}

fn row_to_push_sub(row: &rusqlite::Row<'_>) -> rusqlite::Result<PushSubscription> {
    Ok(PushSubscription {
        endpoint: row.get(0)?,
        p256dh: row.get(1)?,
        auth: row.get(2)?,
        label: row.get(3)?,
        unit: row.get(4)?,
        enabled: row.get::<_, i32>(5)? != 0,
        very_low_on: row.get::<_, i32>(6)? != 0,
        very_low_limit: row.get(7)?,
        very_high_on: row.get::<_, i32>(8)? != 0,
        very_high_limit: row.get(9)?,
        stale_minutes: row.get(10)?,
        alarm_state: row.get(11)?,
        last_stale_ms: row.get(12)?,
        created_at: row.get(13)?,
        updated_at: row.get(14)?,
        high_on: row.get(15)?,
        high_limit: row.get(16)?,
        high_repeat_minutes: row.get(17)?,
        low_on: row.get(18)?,
        low_limit: row.get(19)?,
        forecast_on: row.get(20)?,
        rate_on: row.get(21)?,
    })
}

fn row_to_entry(row: &rusqlite::Row<'_>) -> rusqlite::Result<GlucoseEntry> {
    Ok(GlucoseEntry {
        raw_sgv: None,
        id: row.get(0)?,
        entry_type: "sgv".into(),
        date: row.get(1)?,
        sgv: row.get(2)?,
        direction: row.get(3)?,
        delta: row.get(4)?,
        device: row.get(5)?,
        sensor_id: row.get(6)?,
        sensor_type: row.get(7)?,
        node_id: row.get(8)?,
        rssi: row.get(9)?,
        source: row.get(10)?,
        date_string: row.get(11)?,
    })
}

pub(crate) fn random_hex(n_bytes: usize) -> String {
    let mut buf = vec![0u8; n_bytes];
    rand::rng().fill_bytes(&mut buf);
    hex::encode(buf)
}

fn sha256_hex(input: &str) -> String {
    let mut h = Sha256::new();
    h.update(input.as_bytes());
    hex::encode(h.finalize())
}

#[cfg(test)]
mod tests {
    use super::*;
    use nivela_glucose::AlarmOutput;
    use std::path::PathBuf;

    #[test]
    fn sqlite_wal_dedups_and_computes_delta() {
        let tmp: PathBuf = std::env::temp_dir().join(format!("nivela_test_{}.db", random_hex(6)));
        let db = Db::open(&tmp).unwrap();

        let base = 1_798_519_000_000_i64;
        let e1 = GlucoseEntry {
            raw_sgv: None,
            id: "x22000DEMO1#1".into(),
            entry_type: "sgv".into(),
            sgv: 110,
            date: base,
            date_string: String::new(),
            direction: "NONE".into(),
            delta: 0.0,
            device: "Juggluco".into(),
            sensor_id: String::new(),
            sensor_type: String::new(),
            node_id: "phone".into(),
            rssi: Some(-62),
            source: "upload".into(),
        };
        let e2 = GlucoseEntry {
            id: "x22000DEMO1#2".into(),
            sgv: 122,
            date: base + 5 * 60_000,
            ..e1.clone()
        };
        // Duplicate of e2 from another mesh node within 3 seconds
        let e2_dup = GlucoseEntry {
            id: "mesh_dup".into(),
            date: base + 5 * 60_000 + 3_000,
            sensor_id: "x22000DEMO1".into(),
            node_id: "laptop-living".into(),
            ..e2.clone()
        };

        db.upsert_entries(vec![e1, e2, e2_dup]).unwrap();
        let list = db.get_entries_window(0, 10).unwrap();
        assert_eq!(list.len(), 2);
        assert_eq!(list[1].sgv, 122);
        assert_eq!(list[1].delta, 12.0);
        assert_eq!(list[1].direction, "SingleUp");

        // When capped by limit, get_entries_window keeps the NEWEST readings in ASC order
        let newest_only = db.get_entries_window(0, 1).unwrap();
        assert_eq!(newest_only.len(), 1);
        assert_eq!(newest_only[0].sgv, 122);

        let _ = std::fs::remove_file(&tmp);
        let _ = std::fs::remove_file(format!("{}-wal", tmp.display()));
        let _ = std::fs::remove_file(format!("{}-shm", tmp.display()));
    }

    #[test]
    fn multi_sensor_deltas_are_isolated_and_backup_is_valid() {
        let tmp: PathBuf = std::env::temp_dir().join(format!("nivela_ms_{}.db", random_hex(6)));
        let bak: PathBuf = std::env::temp_dir().join(format!("nivela_bak_{}.db", random_hex(6)));
        let db = Db::open(&tmp).unwrap();

        let base = 1_798_519_000_000_i64;
        let mk = |id: &str, sid: &str, ts: i64, sgv: i32| GlucoseEntry {
            raw_sgv: None,
            id: id.into(),
            entry_type: "sgv".into(),
            sgv,
            date: ts,
            date_string: String::new(),
            direction: "NONE".into(),
            delta: 0.0,
            device: sid.into(),
            sensor_id: sid.into(),
            sensor_type: if sid.starts_with("L3") { "Libre3".into() } else { "AiDEX-X".into() },
            node_id: "phone".into(),
            rssi: None,
            source: "upload".into(),
        };

        // Interleaved readings from two different sensors:
        // Sensor A: 100 -> 104 (+4)
        // Sensor B: 150 -> 140 (-10)
        db.upsert_entries(vec![
            mk("a1", "x22000DEMO1", base, 100),
            mk("b1", "L3-9999", base + 60_000, 150),
            mk("a2", "x22000DEMO1", base + 5 * 60_000, 104),
            mk("b2", "L3-9999", base + 6 * 60_000, 140),
        ])
        .unwrap();

        let a_entries = db.get_entries_range(0, i64::MAX, Some("x22000DEMO1"), 10).unwrap();
        let b_entries = db.get_entries_range(0, i64::MAX, Some("L3-9999"), 10).unwrap();
        assert_eq!(a_entries.len(), 2);
        assert_eq!(b_entries.len(), 2);
        assert_eq!(a_entries[1].delta, 4.0);
        assert_eq!(b_entries[1].delta, -10.0);

        let sensors = db.list_sensors(None).unwrap();
        assert_eq!(sensors.len(), 2);
        assert_eq!(sensors[0].sensor_id, "L3-9999");
        assert_eq!(sensors[0].last_sgv, 140);
        assert_eq!(sensors[1].sensor_id, "x22000DEMO1");
        assert_eq!(sensors[1].last_sgv, 104);

        // WAL-safe backup via VACUUM INTO
        db.backup_to(&bak).unwrap();
        db.checkpoint_wal().unwrap();
        let restored = Db::open(&bak).unwrap();
        assert_eq!(restored.get_entries_window(0, 10).unwrap().len(), 4);

        for p in [&tmp, &bak] {
            let _ = std::fs::remove_file(p);
            let _ = std::fs::remove_file(format!("{}-wal", p.display()));
            let _ = std::fs::remove_file(format!("{}-shm", p.display()));
        }
    }

    #[test]
    fn one_minute_jump_uses_five_minute_window_for_direction() {
        let tmp: PathBuf = std::env::temp_dir().join(format!("nivela_trend_{}.db", random_hex(6)));
        let db = Db::open(&tmp).unwrap();
        let base = 1_798_519_000_000_i64;
        // 1-min sensor: 99 -> 100 -> 101 -> 102 -> 101 -> 106
        // Last 1-min jump is +5 mg/dL, but 5-min rate is (106-99)/5 = +1.4 mg/dL/min -> FortyFiveUp
        let vals = [99, 100, 101, 102, 101, 106];
        let entries: Vec<GlucoseEntry> = vals
            .iter()
            .enumerate()
            .map(|(i, &sgv)| GlucoseEntry {
                raw_sgv: None,
                id: format!("t_{i}"),
                entry_type: "sgv".into(),
                sgv,
                date: base + (i as i64) * 60_000,
                date_string: String::new(),
                direction: "NONE".into(),
                delta: 0.0,
                device: "Nivela Android".into(),
                sensor_id: "x22000DEMO1".into(),
                sensor_type: "cgm".into(),
                node_id: "direct".into(),
                rssi: None,
                source: "upload".into(),
            })
            .collect();
        db.upsert_entries(entries).unwrap();
        let list = db.get_entries_window(0, 10).unwrap();
        let last = list.last().unwrap();
        assert_eq!(last.sgv, 106);
        assert_eq!(last.delta, 7.0);
        assert_eq!(last.direction, "FortyFiveUp");

        let _ = std::fs::remove_file(&tmp);
        let _ = std::fs::remove_file(format!("{}-wal", tmp.display()));
        let _ = std::fs::remove_file(format!("{}-shm", tmp.display()));
    }

    #[test]
    fn alarms_survive_an_update_of_the_server_and_silencing_wins() {
        let tmp: PathBuf = std::env::temp_dir().join(format!("nivela_push_{}.db", random_hex(6)));
        {
            let old = Connection::open(&tmp).unwrap();
            old.execute_batch(
                "CREATE TABLE push_subscriptions (endpoint TEXT PRIMARY KEY, p256dh TEXT NOT NULL, auth TEXT NOT NULL,
                    label TEXT NOT NULL DEFAULT '', unit TEXT NOT NULL DEFAULT 'mg/dL', enabled INTEGER NOT NULL DEFAULT 1,
                    very_low_on INTEGER NOT NULL DEFAULT 1, very_low_limit INTEGER NOT NULL DEFAULT 60,
                    very_high_on INTEGER NOT NULL DEFAULT 1, very_high_limit INTEGER NOT NULL DEFAULT 270,
                    stale_minutes INTEGER NOT NULL DEFAULT 0, last_zone TEXT, next_at_ms INTEGER NOT NULL DEFAULT 0,
                    last_stale_ms INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL, updated_at TEXT NOT NULL);
                 INSERT INTO push_subscriptions (endpoint, p256dh, auth, very_low_limit, last_zone, created_at, updated_at)
                    VALUES ('https://nivela.example.com/push/a', 'k', 's', 65, 'very-low', '', '');",
            )
            .unwrap();
        }
        let db = Db::open(&tmp).unwrap();
        let sub = db.get_push_subscription("https://nivela.example.com/push/a").unwrap().unwrap();
        assert_eq!((sub.very_low_limit, sub.low_on, sub.low_limit, sub.forecast_on, sub.rate_on), (65, false, 70, false, false));

        let now = 1_800_000_000_000;
        let low = [ForecastReading { time_ms: now, mgdl: 55.0 }];
        let ring = |sub: &PushSubscription, now| {
            let mut memory = sub.memory();
            (memory.check(&low, None, &sub.rules(), AlarmOutput::Notification, now).fire, memory)
        };
        let (fire, memory) = ring(&sub, now);
        assert_eq!(fire, Some(Alarm::VeryLow));
        assert!(db.update_push_alarms(&sub.endpoint, &sub.alarm_state, &memory).unwrap());
        // Someone silences it while another notification is on its way: what the sender remembers is old
        let sub = db.get_push_subscription(&sub.endpoint).unwrap().unwrap();
        assert!(db.silence_push_alarm(&sub.endpoint, None, None, now).unwrap());
        assert!(!db.update_push_alarms(&sub.endpoint, &sub.alarm_state, &memory).unwrap());
        let sub = db.get_push_subscription(&sub.endpoint).unwrap().unwrap();
        assert_eq!(ring(&sub, now + 14 * 60_000).0, None);
        assert_eq!(ring(&sub, now + 15 * 60_000).0, Some(Alarm::VeryLow));

        // Changing a limit keeps what was silenced
        db.upsert_push_subscription(&PushSubscription { low_on: true, low_limit: 80, ..sub.clone() }).unwrap();
        let again = db.get_push_subscription(&sub.endpoint).unwrap().unwrap();
        assert_eq!((again.low_on, again.low_limit, again.alarm_state), (true, 80, sub.alarm_state));
        assert!(!db.silence_push_alarm("https://nivela.example.com/push/other", None, None, now).unwrap());
        let _ = std::fs::remove_file(&tmp);
    }

    #[test]
    fn a_bump_barely_turns_the_arrow_of_a_node() {
        let tmp: PathBuf = std::env::temp_dir().join(format!("nivela_arrow_{}.db", random_hex(6)));
        let db = Db::open(&tmp).unwrap();
        // Rises 18 in five minutes after a slow fall: two readings alone would say DoubleUp
        let vals = [258, 258, 258, 258, 257, 257, 255, 252, 246, 244, 246, 256, 262, 264, 264, 264];
        let entries = vals.iter().enumerate().map(|(i, &sgv)| GlucoseEntry {
            direction: "NONE".into(),
            ..entry(&format!("b_{i}"), 1_798_519_000_000 + i as i64 * 60_000, sgv, "pi", "mesh", None)
        });
        db.upsert_entries(entries.collect()).unwrap();
        let list = db.get_entries_window(0, 20).unwrap();
        let last = list.last().unwrap();
        assert_eq!((last.sgv, last.direction.as_str()), (264, "FortyFiveUp"));
        for end in ["", "-wal", "-shm"] {
            let _ = std::fs::remove_file(format!("{}{end}", tmp.display()));
        }
    }

    fn entry(id: &str, date: i64, sgv: i32, node: &str, source: &str, rssi: Option<i32>) -> GlucoseEntry {
        GlucoseEntry {
            raw_sgv: None,
            id: id.into(),
            entry_type: "sgv".into(),
            sgv,
            date,
            date_string: String::new(),
            direction: "Flat".into(),
            delta: 0.0,
            device: "d".into(),
            sensor_id: "x22000DEMO1".into(),
            sensor_type: "aidex-x".into(),
            node_id: node.into(),
            rssi,
            source: source.into(),
        }
    }

    fn with_db(f: impl FnOnce(&Db)) {
        let tmp: PathBuf = std::env::temp_dir().join(format!("nivela_same_{}.db", random_hex(6)));
        f(&Db::open(&tmp).unwrap());
        for suffix in ["", "-wal", "-shm"] {
            let _ = std::fs::remove_file(format!("{}{suffix}", tmp.display()));
        }
    }

    const T: i64 = 1_800_000_000_000;

    #[test]
    fn a_live_node_that_stopped_hearing_says_since_when() {
        with_db(|db| {
            let beat = || db.upsert_mesh_node_full("pc", "PC", "", "", "passive", None, None, 1, "", 0, 0).unwrap();
            beat();
            assert_eq!(db.get_mesh_node("pc").unwrap().unwrap().sensor_age_seconds, None);

            let now = Utc::now().timestamp_millis();
            let heard = |id: &str, ago_s: i64| MeshSightingInput {
                sensor_id: id.into(),
                sensor_type: String::new(),
                mac: String::new(),
                name: String::new(),
                rssi: -93,
                connected: false,
                seen_at_ms: Some(now - ago_s * 1000),
            };
            db.upsert_mesh_sightings("pc", &[heard("viejo", 9_000), heard("x22000DEMO1", 3_600)], now).unwrap();
            db.upsert_mesh_sightings("otro", &[heard("x22000DEMO1", 5)], now).unwrap();
            beat();
            // Sigue en línea, pero no se hace pasar por uno que oye: ni con su pulso ni con lo que oye otro nodo
            let node = db.list_mesh_nodes().unwrap().remove(0);
            assert!(node.online);
            assert!((3_600..3_610).contains(&node.sensor_age_seconds.unwrap()), "{:?}", node.sensor_age_seconds);
        });
    }

    #[test]
    fn a_node_says_when_it_last_heard_any_device() {
        with_db(|db| {
            db.upsert_mesh_node_full("esp32", "Sala", "", "", "passive", None, None, 1, "", 0, 0).unwrap();
            let age = || db.list_mesh_nodes().unwrap().remove(0).bluetooth_age_seconds;
            assert_eq!(age(), None);
            db.set_node_bluetooth("esp32", Some(Utc::now().timestamp_millis() - 400_000)).unwrap();
            assert!((400..410).contains(&age().unwrap()));
            db.set_node_bluetooth("esp32", None).unwrap();
            assert_eq!(age(), None);
        });
    }

    #[test]
    fn repeated_mesh_minute_never_fails_the_batch() {
        with_db(|db| {
            assert_eq!(db.upsert_entries(vec![entry("x22000DEMO1#200", T + 3_000, 118, "a", "mesh", Some(-70))]).unwrap(), 1);
            // El mismo minuto desde otro nodo, 37 s más tarde, junto con una lectura nueva
            let stored = db
                .upsert_entries(vec![
                    entry("x22000DEMO1#200", T + 40_000, 118, "b", "mesh", Some(-55)),
                    entry("x22000DEMO1#201", T + 63_000, 119, "b", "mesh", Some(-55)),
                ])
                .unwrap();
            assert_eq!(stored, 1);
            let rows = db.get_entries_window(0, 10).unwrap();
            assert_eq!(rows.iter().map(|r| (r.sgv, r.date)).collect::<Vec<_>>(), [(118, T + 3_000), (119, T + 63_000)]);
            // La hora es la primera; el nodo, el que mejor lo oye
            assert_eq!((rows[0].node_id.as_str(), rows[0].rssi), ("b", Some(-55)));
        });
    }

    #[test]
    fn phone_value_wins_over_mesh_in_any_order() {
        with_db(|db| {
            // Primero el teléfono, luego la mesh (mismo bloque y bloque vecino)
            db.upsert_entries(vec![entry("p1", T, 100, "direct", "upload", None)]).unwrap();
            assert_eq!(db.upsert_entries(vec![entry("x#1", T + 3_000, 130, "b", "mesh", Some(-50))]).unwrap(), 0);
            assert_eq!(db.upsert_entries(vec![entry("x#1", T + 20_000, 130, "b", "mesh", Some(-50))]).unwrap(), 0);
            // Primero la mesh, luego el teléfono
            db.upsert_entries(vec![entry("x#2", T + 80_000, 131, "b", "mesh", Some(-50))]).unwrap();
            assert_eq!(db.upsert_entries(vec![entry("p2", T + 60_000, 101, "direct", "upload", None)]).unwrap(), 1);
            let rows = db.get_entries_window(0, 10).unwrap();
            assert_eq!(rows.iter().map(|r| (r.id.as_str(), r.sgv, r.source.as_str())).collect::<Vec<_>>(),
                [("p1", 100, "upload"), ("p2", 101, "upload")]);
        });
    }

    #[test]
    fn phone_resends_update_and_one_minute_readings_stay_apart() {
        with_db(|db| {
            let day: Vec<_> = (0..60).map(|i| entry(&format!("p{i}"), T + i * 60_000, 100, "direct", "upload", None)).collect();
            db.upsert_entries(day.clone()).unwrap();
            let recalibrated: Vec<_> = day.into_iter().map(|e| GlucoseEntry { sgv: 110, ..e }).collect();
            assert_eq!(db.upsert_entries(recalibrated).unwrap(), 60);
            let rows = db.get_entries_window(0, 100).unwrap();
            assert_eq!(rows.len(), 60);
            assert!(rows.iter().all(|r| r.sgv == 110));
        });
    }

    #[test]
    fn restarted_sensor_may_reuse_its_minute_ids() {
        with_db(|db| {
            let later = T + 15 * 24 * 3_600_000;
            db.upsert_entries(vec![entry("x#200", T, 118, "a", "mesh", None)]).unwrap();
            for _ in 0..2 {
                db.upsert_entries(vec![entry("x#200", later, 95, "a", "mesh", None)]).unwrap();
            }
            assert_eq!(db.get_entries_window(0, 10).unwrap().len(), 2);
        });
    }
}
