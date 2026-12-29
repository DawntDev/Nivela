use std::path::Path;
use std::sync::{Arc, Mutex};

use chrono::{DateTime, Duration, Utc};
use rand::RngCore;
use rusqlite::{params, Connection, OptionalExtension};

use crate::model::{direction_from_rate, GlucoseEntry, MeshNode, SensorSummary, ShareLink, Treatment};

#[derive(Clone)]
pub struct Db {
    conn: Arc<Mutex<Connection>>,
}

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

            CREATE TABLE IF NOT EXISTS share_links (
                token         TEXT PRIMARY KEY,
                label         TEXT NOT NULL,
                created_at    TEXT NOT NULL,
                expires_at    TEXT,
                active        INTEGER NOT NULL DEFAULT 1
            );

            CREATE TABLE IF NOT EXISTS mesh_nodes (
                node_id        TEXT PRIMARY KEY,
                name           TEXT NOT NULL,
                last_seen_ms   INTEGER NOT NULL,
                last_sensor_id TEXT,
                last_rssi      INTEGER
            );
            "#,
        )?;

        Ok(Self {
            conn: Arc::new(Mutex::new(conn)),
        })
    }

    pub fn upsert_entries(&self, mut incoming: Vec<GlucoseEntry>) -> rusqlite::Result<usize> {
        if incoming.is_empty() {
            return Ok(0);
        }
        incoming.sort_by_key(|e| e.date);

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
            // Extract sensor ID from Juggluco _id ("x22222PKYVE#68") or Nightscout device field ("x22222PKYVE")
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

            // Compute delta & direction from immediate preceding point of the same sensor (multi-sensor isolated)
            if e.delta == 0.0 || e.direction.is_empty() || e.direction == "NONE" {
                let prev: Option<(i64, i32)> = tx
                    .query_row(
                        "SELECT timestamp_ms, sgv FROM glucose_entries
                         WHERE sensor_id = ?1 AND bucket_15s < ?2 AND timestamp_ms >= ?3
                         ORDER BY timestamp_ms DESC LIMIT 1",
                        params![e.sensor_id, bucket_15s, e.date - 15 * 60_000],
                        |row| Ok((row.get(0)?, row.get(1)?)),
                    )
                    .optional()?;
                if let Some((prev_ts, prev_sgv)) = prev {
                    let dt_min = (e.date - prev_ts) as f64 / 60_000.0;
                    if dt_min > 0.0 {
                        let diff = f64::from(e.sgv - prev_sgv);
                        if e.delta == 0.0 {
                            e.delta = (diff * 10.0).round() / 10.0;
                        }
                        if e.direction.is_empty() || e.direction == "NONE" {
                            e.direction = direction_from_rate(diff / dt_min).to_string();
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
                ON CONFLICT(sensor_id, bucket_15s) DO UPDATE SET
                    sgv = excluded.sgv,
                    direction = CASE WHEN excluded.direction != 'NONE' THEN excluded.direction ELSE glucose_entries.direction END,
                    delta = CASE WHEN excluded.delta != 0.0 THEN excluded.delta ELSE glucose_entries.delta END,
                    rssi = COALESCE(excluded.rssi, glucose_entries.rssi)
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
            ORDER BY timestamp_ms ASC
            LIMIT ?2
            "#,
        )?;
        let rows = stmt.query_map(params![since_ms, limit as i64], row_to_entry)?;
        rows.collect()
    }

    pub fn get_entries_range(
        &self,
        from_ms: i64,
        to_ms: i64,
        sensor_id: Option<&str>,
        limit: usize,
    ) -> rusqlite::Result<Vec<GlucoseEntry>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        if let Some(sensor) = sensor_id.filter(|s| !s.trim().is_empty()) {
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
        }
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
        rows.collect()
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
                     duration, glucose, notes, entered_by, source)
                VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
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
                    t.source
                ],
            )?;
            if changed > 0 {
                added += 1;
            }
        }
        tx.commit()?;
        Ok(added)
    }

    pub fn delete_treatment(&self, id: &str) -> rusqlite::Result<bool> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let changed = conn.execute("DELETE FROM treatments WHERE id = ?1", params![id])?;
        Ok(changed > 0)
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
        let rows = stmt.query_map(params![from_ms, to_ms, limit as i64], |row| {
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
        })?;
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

    pub fn upsert_mesh_node(
        &self,
        node_id: &str,
        name: &str,
        sensor_id: Option<&str>,
        rssi: Option<i32>,
    ) -> rusqlite::Result<()> {
        let now_ms = Utc::now().timestamp_millis();
        let conn = self.conn.lock().expect("db mutex poisoned");
        conn.execute(
            r#"
            INSERT INTO mesh_nodes (node_id, name, last_seen_ms, last_sensor_id, last_rssi)
            VALUES (?1, ?2, ?3, ?4, ?5)
            ON CONFLICT(node_id) DO UPDATE SET
                name = excluded.name,
                last_seen_ms = excluded.last_seen_ms,
                last_sensor_id = COALESCE(excluded.last_sensor_id, mesh_nodes.last_sensor_id),
                last_rssi = COALESCE(excluded.last_rssi, mesh_nodes.last_rssi)
            "#,
            params![node_id, name, now_ms, sensor_id, rssi],
        )?;
        Ok(())
    }

    pub fn list_mesh_nodes(&self) -> rusqlite::Result<Vec<MeshNode>> {
        let conn = self.conn.lock().expect("db mutex poisoned");
        let mut stmt = conn.prepare(
            "SELECT node_id, name, last_seen_ms, last_sensor_id, last_rssi FROM mesh_nodes ORDER BY last_seen_ms DESC",
        )?;
        let rows = stmt.query_map([], |row| {
            Ok(MeshNode {
                node_id: row.get(0)?,
                name: row.get(1)?,
                last_seen_ms: row.get(2)?,
                last_sensor_id: row.get(3)?,
                last_rssi: row.get(4)?,
            })
        })?;
        rows.collect()
    }
}

fn row_to_entry(row: &rusqlite::Row<'_>) -> rusqlite::Result<GlucoseEntry> {
    Ok(GlucoseEntry {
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

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;

    #[test]
    fn sqlite_wal_dedups_and_computes_delta() {
        let tmp: PathBuf = std::env::temp_dir().join(format!("nivela_test_{}.db", random_hex(6)));
        let db = Db::open(&tmp).unwrap();

        let base = 1_798_519_000_000_i64;
        let e1 = GlucoseEntry {
            id: "x22222PKYVE#1".into(),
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
            id: "x22222PKYVE#2".into(),
            sgv: 122,
            date: base + 5 * 60_000,
            ..e1.clone()
        };
        // Duplicate of e2 from another mesh node within 3 seconds
        let e2_dup = GlucoseEntry {
            id: "mesh_dup".into(),
            date: base + 5 * 60_000 + 3_000,
            sensor_id: "x22222PKYVE".into(),
            node_id: "laptop-living".into(),
            ..e2.clone()
        };

        db.upsert_entries(vec![e1, e2, e2_dup]).unwrap();
        let list = db.get_entries_window(0, 10).unwrap();
        assert_eq!(list.len(), 2);
        assert_eq!(list[1].sgv, 122);
        assert_eq!(list[1].delta, 12.0);
        assert_eq!(list[1].direction, "SingleUp");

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
            mk("a1", "x22222PKYVE", base, 100),
            mk("b1", "L3-9999", base + 60_000, 150),
            mk("a2", "x22222PKYVE", base + 5 * 60_000, 104),
            mk("b2", "L3-9999", base + 6 * 60_000, 140),
        ])
        .unwrap();

        let a_entries = db.get_entries_range(0, i64::MAX, Some("x22222PKYVE"), 10).unwrap();
        let b_entries = db.get_entries_range(0, i64::MAX, Some("L3-9999"), 10).unwrap();
        assert_eq!(a_entries.len(), 2);
        assert_eq!(b_entries.len(), 2);
        assert_eq!(a_entries[1].delta, 4.0);
        assert_eq!(b_entries[1].delta, -10.0);

        let sensors = db.list_sensors(None).unwrap();
        assert_eq!(sensors.len(), 2);
        assert_eq!(sensors[0].sensor_id, "L3-9999");
        assert_eq!(sensors[0].last_sgv, 140);
        assert_eq!(sensors[1].sensor_id, "x22222PKYVE");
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
}
