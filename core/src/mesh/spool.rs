use std::collections::{BTreeMap, HashMap, VecDeque};
use std::fs::{File, OpenOptions};
use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};

use chrono::DateTime;
use serde::{Deserialize, Serialize};
use tracing::warn;

use super::limits::MAX_DELIVERED;

/// Sensor-agnostic CGM reading shape matching `nivela-back` (`/api/nivela/mesh/ingest`).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GlucoseEntry {
    #[serde(rename = "_id", default, skip_serializing_if = "String::is_empty")]
    pub id: String,
    #[serde(rename = "type", default = "default_entry_type")]
    pub entry_type: String,
    pub sgv: i32,
    #[serde(default)]
    pub date: i64,
    #[serde(rename = "dateString", default, skip_serializing_if = "String::is_empty")]
    pub date_string: String,
    #[serde(default = "default_direction")]
    pub direction: String,
    #[serde(default)]
    pub delta: f64,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub device: String,
    #[serde(rename = "sensorId", default, skip_serializing_if = "String::is_empty")]
    pub sensor_id: String,
    #[serde(rename = "sensorType", default, skip_serializing_if = "String::is_empty")]
    pub sensor_type: String,
    #[serde(rename = "nodeId", default, skip_serializing_if = "String::is_empty")]
    pub node_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub rssi: Option<i32>,
    #[serde(default = "default_source")]
    pub source: String,
}

impl GlucoseEntry {
    /// Lectura oída por un nodo Mesh en el minuto `minute` del sensor.
    #[allow(clippy::too_many_arguments)]
    pub fn from_mesh(
        sensor_id: &str,
        minute: u32,
        mgdl: i32,
        time_ms: i64,
        direction: String,
        rssi: i32,
        node_id: &str,
        node_name: &str,
    ) -> Self {
        let name = if node_name.trim().is_empty() { node_id } else { node_name.trim() };
        Self {
            id: format!("{sensor_id}#{minute}"),
            entry_type: default_entry_type(),
            sgv: mgdl,
            date: time_ms,
            date_string: DateTime::from_timestamp_millis(time_ms).map(|dt| dt.to_rfc3339()).unwrap_or_default(),
            direction,
            delta: 0.0,
            device: format!("Nivela Mesh ({name})"),
            sensor_id: sensor_id.to_string(),
            sensor_type: "aidex-x".into(),
            node_id: node_id.to_string(),
            rssi: Some(rssi),
            source: default_source(),
        }
    }
}

fn default_entry_type() -> String {
    "sgv".into()
}
fn default_direction() -> String {
    "NONE".into()
}
fn default_source() -> String {
    "mesh".into()
}

/// Offline-resilient, deduplicating spool for glucose readings awaiting delivery to `nivela-back`.
///
/// Deduplicates by `(sensor_id, date / 15_000)` — matching `nivela-back`'s 15-second bucket key —
/// and optionally persists to a JSONL file so readings survive restarts or Wi-Fi drops.
pub struct EntrySpool {
    path: Option<PathBuf>,
    max_entries: usize,
    pending: BTreeMap<(String, i64), GlucoseEntry>,
    seen_recent: VecDeque<(String, i64)>,
    /// Veces que el servidor rechazó cada lectura enviada sola. No se guarda: tras reiniciar se vuelve a intentar.
    rejections: HashMap<(String, i64), u32>,
}

impl EntrySpool {
    pub fn open(path: Option<PathBuf>, max_entries: usize) -> Self {
        let mut spool = Self {
            path,
            max_entries: max_entries.max(64),
            pending: BTreeMap::new(),
            seen_recent: VecDeque::new(),
            rejections: HashMap::new(),
        };
        if let Some(ref p) = spool.path.clone() {
            spool.load_from_disk(p);
        }
        spool
    }

    fn load_from_disk(&mut self, path: &Path) {
        let Ok(file) = File::open(path) else {
            return;
        };
        let reader = BufReader::new(file);
        for line in reader.lines().map_while(Result::ok) {
            let trimmed = line.trim();
            if trimmed.is_empty() {
                continue;
            }
            if let Ok(entry) = serde_json::from_str::<GlucoseEntry>(trimmed) {
                let key = dedup_key(&entry);
                self.pending.insert(key, entry);
            }
        }
        self.enforce_limit();
    }

    fn persist_to_disk(&self) {
        let Some(ref path) = self.path else {
            return;
        };
        if let Some(parent) = path.parent() {
            if !parent.as_os_str().is_empty() {
                let _ = std::fs::create_dir_all(parent);
            }
        }
        let tmp = path.with_extension("jsonl.tmp");
        let Ok(mut file) = OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .open(&tmp)
        else {
            warn!(path = %tmp.display(), "failed to open mesh spool temp file");
            return;
        };
        for entry in self.pending.values() {
            if let Ok(line) = serde_json::to_string(entry) {
                let _ = writeln!(file, "{line}");
            }
        }
        let _ = file.flush();
        // El disco del ESP32 no deja renombrar un archivo abierto
        drop(file);
        if let Err(e) = std::fs::rename(&tmp, path) {
            warn!(path = %path.display(), error = %e, "failed to save the mesh spool");
        }
    }

    fn enforce_limit(&mut self) {
        while self.pending.len() > self.max_entries {
            if let Some(oldest_key) = self.pending.keys().next().cloned() {
                self.pending.remove(&oldest_key);
            } else {
                break;
            }
        }
    }

    /// Add entries with deduplication. Returns number of new/updated entries queued.
    pub fn push_entries(&mut self, entries: Vec<GlucoseEntry>) -> usize {
        let mut added = 0usize;
        for entry in entries {
            if !(18..=800).contains(&entry.sgv) {
                continue;
            }
            let key = dedup_key(&entry);
            if self.seen_recent.contains(&key) && !self.pending.contains_key(&key) {
                continue;
            }
            let replace = match self.pending.get(&key) {
                None => true,
                Some(existing) => {
                    // Prefer stronger RSSI metadata if duplicate arrives from another local relay
                    matches!((entry.rssi, existing.rssi), (Some(n), Some(o)) if n > o)
                        || (entry.rssi.is_some() && existing.rssi.is_none())
                }
            };
            if replace {
                self.pending.insert(key, entry);
                added += 1;
            }
        }
        if added > 0 {
            self.enforce_limit();
            self.persist_to_disk();
        }
        added
    }

    pub fn len(&self) -> usize {
        self.pending.len()
    }

    pub fn is_empty(&self) -> bool {
        self.pending.is_empty()
    }

    /// Snapshot up to `batch_size` oldest pending entries without removing them yet.
    /// Las que el servidor ya rechazó van al final, para que nunca frenen a las demás.
    pub fn peek_batch(&self, batch_size: usize) -> Vec<GlucoseEntry> {
        let mut order: Vec<_> = self.pending.iter().collect();
        order.sort_by_key(|(key, _)| self.rejections.get(*key).copied().unwrap_or(0));
        order.into_iter().take(batch_size.max(1)).map(|(_, e)| e.clone()).collect()
    }

    /// Anota que el servidor rechazó esta lectura enviada sola. Devuelve cuántas veces van.
    pub fn note_rejection(&mut self, entry: &GlucoseEntry) -> u32 {
        let count = self.rejections.entry(dedup_key(entry)).or_insert(0);
        *count += 1;
        *count
    }

    /// Saca una lectura de la cola y la guarda en `<cola>.rejected.jsonl` para poder revisarla.
    pub fn set_aside(&mut self, entry: &GlucoseEntry) {
        self.ack_entries(std::slice::from_ref(entry));
        let Some(ref path) = self.path else {
            return;
        };
        let written = serde_json::to_string(entry).map_err(std::io::Error::from).and_then(|line| {
            let mut file = OpenOptions::new().create(true).append(true).open(path.with_extension("rejected.jsonl"))?;
            writeln!(file, "{line}")
        });
        if let Err(e) = written {
            warn!(error = %e, "could not keep a copy of the rejected reading");
        }
    }

    /// Acknowledge successfully delivered entries, removing them from the spool and remembering their dedup keys.
    pub fn ack_entries(&mut self, delivered: &[GlucoseEntry]) {
        if delivered.is_empty() {
            return;
        }
        for entry in delivered {
            let key = dedup_key(entry);
            self.pending.remove(&key);
            self.rejections.remove(&key);
            if !self.seen_recent.contains(&key) {
                self.seen_recent.push_back(key);
                if self.seen_recent.len() > MAX_DELIVERED {
                    self.seen_recent.pop_front();
                }
            }
        }
        self.persist_to_disk();
    }
}

fn dedup_key(entry: &GlucoseEntry) -> (String, i64) {
    let sid = if !entry.sensor_id.is_empty() {
        entry.sensor_id.clone()
    } else if !entry.device.is_empty() {
        entry.device.clone()
    } else {
        "default".into()
    };
    (sid, entry.date / 15_000)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk(sid: &str, ts: i64, sgv: i32, rssi: Option<i32>) -> GlucoseEntry {
        GlucoseEntry {
            id: String::new(),
            entry_type: "sgv".into(),
            sgv,
            date: ts,
            date_string: String::new(),
            direction: "Flat".into(),
            delta: 0.0,
            device: sid.into(),
            sensor_id: sid.into(),
            sensor_type: "aidex-x".into(),
            node_id: "node-1".into(),
            rssi,
            source: "mesh".into(),
        }
    }

    #[test]
    fn spool_dedups_persists_and_acknowledges() {
        let tmp = std::env::temp_dir().join(format!(
            "nivela_mesh_spool_{}.jsonl",
            chrono::Utc::now().timestamp_nanos_opt().unwrap_or(1)
        ));
        {
            let mut sp = EntrySpool::open(Some(tmp.clone()), 100);
            let base = 1_798_528_000_000_i64;
            let added = sp.push_entries(vec![
                mk("x22000DEMO1", base, 118, Some(-72)),
                // Same 15s bucket with stronger RSSI -> replaces metadata, stays 1 item
                mk("x22000DEMO1", base + 2_000, 118, Some(-55)),
                mk("x22000DEMO1", base + 60_000, 120, Some(-56)),
            ]);
            assert_eq!(added, 3);
            assert_eq!(sp.len(), 2);
            let batch = sp.peek_batch(10);
            assert_eq!(batch[0].rssi, Some(-55));
        }

        // Reload from disk after simulated restart
        {
            let mut sp = EntrySpool::open(Some(tmp.clone()), 100);
            assert_eq!(sp.len(), 2);
            let batch = sp.peek_batch(1);
            sp.ack_entries(&batch);
            assert_eq!(sp.len(), 1);
            // Re-pushing acknowledged bucket is ignored (deduped)
            assert_eq!(sp.push_entries(batch), 0);
        }

        let _ = std::fs::remove_file(&tmp);
    }

    #[test]
    fn rejected_readings_go_last_and_can_be_set_aside() {
        let tmp = std::env::temp_dir().join(format!("nivela_mesh_rejected_{}.jsonl", std::process::id()));
        let mut sp = EntrySpool::open(Some(tmp.clone()), 100);
        let base = 1_798_528_000_000_i64;
        sp.push_entries((0..3).map(|i| mk("x", base + i * 60_000, 100 + i as i32, None)).collect());
        let bad = sp.peek_batch(1).remove(0);
        assert_eq!(sp.note_rejection(&bad), 1);
        assert_eq!(sp.peek_batch(10).iter().map(|e| e.sgv).collect::<Vec<_>>(), [101, 102, 100]);
        sp.set_aside(&bad);
        assert_eq!(sp.len(), 2);
        let aside = tmp.with_extension("rejected.jsonl");
        assert!(std::fs::read_to_string(&aside).unwrap().contains("\"sgv\":100"));
        let _ = std::fs::remove_file(&tmp);
        let _ = std::fs::remove_file(&aside);
    }
}
