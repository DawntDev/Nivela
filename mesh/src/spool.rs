use std::collections::{BTreeMap, VecDeque};
use std::fs::{File, OpenOptions};
use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use tracing::warn;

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
}

impl EntrySpool {
    pub fn open(path: Option<PathBuf>, max_entries: usize) -> Self {
        let mut spool = Self {
            path,
            max_entries: max_entries.max(64),
            pending: BTreeMap::new(),
            seen_recent: VecDeque::new(),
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
        let _ = std::fs::rename(&tmp, path);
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
    pub fn peek_batch(&self, batch_size: usize) -> Vec<GlucoseEntry> {
        self.pending.values().take(batch_size.max(1)).cloned().collect()
    }

    /// Acknowledge successfully delivered entries, removing them from the spool and remembering their dedup keys.
    pub fn ack_entries(&mut self, delivered: &[GlucoseEntry]) {
        if delivered.is_empty() {
            return;
        }
        for entry in delivered {
            let key = dedup_key(entry);
            self.pending.remove(&key);
            if !self.seen_recent.contains(&key) {
                self.seen_recent.push_back(key);
                if self.seen_recent.len() > 2048 {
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
                mk("x22222PKYVE", base, 118, Some(-72)),
                // Same 15s bucket with stronger RSSI -> replaces metadata, stays 1 item
                mk("x22222PKYVE", base + 2_000, 118, Some(-55)),
                mk("x22222PKYVE", base + 60_000, 120, Some(-56)),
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
}
