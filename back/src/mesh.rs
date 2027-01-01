use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};

use crate::model::MeshNode;

/// Node is considered online if seen within this window.
pub const ONLINE_WINDOW_MS: i64 = 90_000;
/// Sighting is considered fresh enough to compete for optimal source selection.
pub const SIGHTING_FRESH_MS: i64 = 90_000;
/// Default GATT leader lease duration before requiring renewal.
pub const LEASE_TTL_MS: i64 = 45_000;
/// Minimum time a leader keeps its lease before an RSSI-only handoff can preempt it.
pub const MIN_DWELL_MS: i64 = 45_000;
/// Challenger must beat current leader's smoothed RSSI by at least this many dB to trigger handoff.
pub const HANDOFF_HYSTERESIS_DB: f64 = 8.0;
/// Exponential moving average alpha for smoothing BLE RSSI readings.
pub const EMA_ALPHA: f64 = 0.35;

/// Tiempo que se espera a que un nodo vuelva con otra versión antes de dar la actualización por fallida.
const TASK_TIMEOUT_MS: i64 = 10 * 60_000;
/// Cuánto se sigue mostrando el resultado de una tarea terminada.
const TASK_RESULT_SHOWN_MS: i64 = 60 * 60_000;
const TASK_LOG_CHARS: usize = 4_000;

/// Tarea que un administrador deja a un nodo. Solo existe `update`, y no lleva parámetros a propósito:
/// el nodo decide de dónde descarga, así que un servidor comprometido no puede hacerle ejecutar nada.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct MeshTask {
    pub id: String,
    #[serde(rename = "type")]
    pub kind: String,
    /// `pending` (sin entregar), `running`, `done` o `failed`.
    pub status: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub detail: String,
    /// Lo que escribió el actualizador al fallar. Solo lo ve un administrador.
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub log: String,
    #[serde(rename = "requestedAtMs")]
    pub requested_at_ms: i64,
    /// Momento del último cambio de estado.
    #[serde(rename = "updatedAtMs")]
    pub updated_at_ms: i64,
    #[serde(rename = "fromVersion", default)]
    pub from_version: String,
}

/// Lo que el nodo cuenta en su heartbeat sobre la tarea que recibió.
#[derive(Debug, Clone, Deserialize)]
pub struct MeshTaskReport {
    pub id: String,
    pub status: String,
    #[serde(default)]
    pub detail: String,
    #[serde(default)]
    pub log: String,
}

impl MeshTask {
    pub fn update(id: String, from_version: &str, now_ms: i64) -> Self {
        Self {
            id,
            kind: "update".into(),
            status: "pending".into(),
            detail: String::new(),
            log: String::new(),
            requested_at_ms: now_ms,
            updated_at_ms: now_ms,
            from_version: from_version.to_string(),
        }
    }

    fn set(&mut self, status: &str, detail: &str, now_ms: i64) {
        self.status = status.into();
        self.detail = detail.chars().take(80).collect();
        self.updated_at_ms = now_ms;
    }

    /// Cómo se ve la tarea ahora: caduca si el nodo no volvió y desaparece un rato después de terminar.
    /// Va sin el registro, porque la lista de nodos puede ser pública.
    pub fn visible(&self, now_ms: i64) -> Option<Self> {
        let age = now_ms - self.updated_at_ms;
        let mut t = Self { log: String::new(), ..self.clone() };
        match self.status.as_str() {
            "running" if age > TASK_TIMEOUT_MS + TASK_RESULT_SHOWN_MS => None,
            "running" if age > TASK_TIMEOUT_MS => {
                t.status = "failed".into();
                t.detail = "timeout".into();
                Some(t)
            }
            "done" | "failed" if age > TASK_RESULT_SHOWN_MS => None,
            _ => Some(t),
        }
    }

    pub fn is_active(&self, now_ms: i64) -> bool {
        self.visible(now_ms).is_some_and(|t| t.status == "pending" || t.status == "running")
    }

    /// Avanza la tarea con un heartbeat. Devuelve `true` si hay que entregársela al nodo (solo una vez).
    pub fn on_heartbeat(&mut self, version: &str, report: Option<&MeshTaskReport>, now_ms: i64) -> bool {
        let updated = !version.is_empty() && version != self.from_version;
        match self.status.as_str() {
            "pending" if updated => self.set("done", "", now_ms),
            "pending" => {
                self.set("running", "", now_ms);
                return true;
            }
            "running" if updated => self.set("done", "", now_ms),
            // Falló, pero alguien lo actualizó a mano: el aviso ya no aplica
            "failed" if updated => {
                self.log.clear();
                self.set("done", "", now_ms);
            }
            "running" => {
                if let Some(r) = report.filter(|r| r.id == self.id && (r.status == "done" || r.status == "failed")) {
                    self.set(&r.status, &r.detail, now_ms);
                    self.log = r.log.chars().take(TASK_LOG_CHARS).collect();
                }
            }
            _ => {}
        }
        false
    }
}

/// Passive BLE advertisement sighting reported by a mesh node.
#[derive(Debug, Clone, Deserialize, Serialize)]
pub struct MeshSightingInput {
    #[serde(rename = "sensorId")]
    pub sensor_id: String,
    #[serde(rename = "sensorType", default)]
    pub sensor_type: String,
    #[serde(default)]
    pub mac: String,
    #[serde(default)]
    pub name: String,
    pub rssi: i32,
    #[serde(default)]
    pub connected: bool,
    #[serde(rename = "seenAtMs", default)]
    pub seen_at_ms: Option<i64>,
}

/// Persisted BLE sighting per `(node_id, sensor_id)`.
#[derive(Debug, Clone, Serialize)]
pub struct MeshSighting {
    #[serde(rename = "nodeId")]
    pub node_id: String,
    #[serde(rename = "nodeName")]
    pub node_name: String,
    pub room: String,
    #[serde(rename = "gattCapable")]
    pub gatt_capable: bool,
    #[serde(rename = "sensorId")]
    pub sensor_id: String,
    #[serde(rename = "sensorType", skip_serializing_if = "String::is_empty")]
    pub sensor_type: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub mac: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub name: String,
    pub rssi: i32,
    #[serde(rename = "rssiAvg")]
    pub rssi_avg: f64,
    pub quality: String,
    #[serde(rename = "seenAtMs")]
    pub seen_at_ms: i64,
    #[serde(rename = "ageSeconds")]
    pub age_seconds: i64,
    pub connected: bool,
}

/// Exclusive GATT lease record: ensures at most ONE mesh node holds an active GATT connection per sensor.
#[derive(Debug, Clone, Serialize)]
pub struct MeshLease {
    #[serde(rename = "sensorId")]
    pub sensor_id: String,
    #[serde(rename = "leaderNodeId")]
    pub leader_node_id: String,
    #[serde(rename = "leaderName")]
    pub leader_name: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub rssi: Option<i32>,
    #[serde(rename = "acquiredAtMs")]
    pub acquired_at_ms: i64,
    #[serde(rename = "expiresAtMs")]
    pub expires_at_ms: i64,
    #[serde(rename = "handoffCount")]
    pub handoff_count: i64,
    #[serde(rename = "lastReason")]
    pub last_reason: String,
}

/// Directive returned to a mesh node on every heartbeat/ingest so it knows whether to stay passive or take GATT leadership.
#[derive(Debug, Clone, Serialize)]
pub struct MeshDirective {
    #[serde(rename = "sensorId")]
    pub sensor_id: String,
    /// `"leader"` if this node should own the active GATT link, `"passive"` otherwise.
    pub role: String,
    #[serde(rename = "recommendedNodeId", skip_serializing_if = "Option::is_none")]
    pub recommended_node_id: Option<String>,
    #[serde(rename = "activeLeaderNodeId", skip_serializing_if = "Option::is_none")]
    pub active_leader_node_id: Option<String>,
    #[serde(rename = "leaseExpiresAtMs", skip_serializing_if = "Option::is_none")]
    pub lease_expires_at_ms: Option<i64>,
    pub reason: String,
}

/// Result of a GATT lease acquisition/renewal request.
#[derive(Debug, Clone, Serialize)]
pub struct LeaseDecision {
    pub granted: bool,
    #[serde(rename = "sensorId")]
    pub sensor_id: String,
    #[serde(rename = "leaderNodeId")]
    pub leader_node_id: String,
    #[serde(rename = "leaderName")]
    pub leader_name: String,
    #[serde(rename = "expiresAtMs")]
    pub expires_at_ms: i64,
    #[serde(rename = "handoffCount")]
    pub handoff_count: i64,
    pub reason: String,
}

/// Per-sensor mesh view with optimal source selection and ranked node sightings.
#[derive(Debug, Clone, Serialize)]
pub struct SensorTopology {
    #[serde(rename = "sensorId")]
    pub sensor_id: String,
    #[serde(rename = "sensorType", skip_serializing_if = "String::is_empty")]
    pub sensor_type: String,
    #[serde(rename = "recommendedNodeId", skip_serializing_if = "Option::is_none")]
    pub recommended_node_id: Option<String>,
    #[serde(rename = "recommendedNodeName", skip_serializing_if = "Option::is_none")]
    pub recommended_node_name: Option<String>,
    #[serde(rename = "recommendedRssi", skip_serializing_if = "Option::is_none")]
    pub recommended_rssi: Option<f64>,
    #[serde(rename = "selectionReason")]
    pub selection_reason: String,
    #[serde(rename = "activeLease", skip_serializing_if = "Option::is_none")]
    pub active_lease: Option<MeshLease>,
    pub candidates: Vec<MeshSighting>,
}

/// Full live mesh topology response (`GET /api/nivela/mesh/topology`).
#[derive(Debug, Clone, Serialize)]
pub struct MeshTopologyResponse {
    #[serde(rename = "serverTime")]
    pub server_time: i64,
    #[serde(rename = "onlineNodes")]
    pub online_nodes: usize,
    #[serde(rename = "totalNodes")]
    pub total_nodes: usize,
    #[serde(rename = "activeSensors")]
    pub active_sensors: usize,
    pub nodes: Vec<MeshNode>,
    pub sensors: Vec<SensorTopology>,
}

pub fn smooth_rssi(prev: Option<f64>, current: i32) -> f64 {
    let cur = f64::from(current.clamp(-120, -10));
    let raw = match prev {
        Some(p) => p * (1.0 - EMA_ALPHA) + cur * EMA_ALPHA,
        None => cur,
    };
    (raw * 10.0).round() / 10.0
}

pub fn signal_quality(rssi_avg: f64) -> &'static str {
    if rssi_avg >= -60.0 {
        "excellent"
    } else if rssi_avg >= -72.0 {
        "good"
    } else if rssi_avg >= -84.0 {
        "fair"
    } else {
        "weak"
    }
}

fn has_capability(capabilities: &str, wanted: &str) -> bool {
    capabilities.split(',').any(|c| c.trim().eq_ignore_ascii_case(wanted))
}

pub fn node_has_gatt(capabilities: &str) -> bool {
    has_capability(capabilities, "gatt")
}

/// El nodo sabe actualizarse solo (instalado con los scripts oficiales y desde la v0.2.1).
pub fn node_can_update(capabilities: &str) -> bool {
    has_capability(capabilities, "update")
}

/// Rank fresh candidates for a sensor and choose the optimal source node with hysteresis.
///
/// Rules:
/// 1. Only sightings fresher than `SIGHTING_FRESH_MS` compete.
/// 2. Nodes with `"gatt"` capability are preferred over passive-only nodes when selecting a GATT leader
///    (passive-only nodes still rank for optimal signal/coverage visibility).
/// 3. If there is a valid (non-expired) active lease whose holder still hears the sensor:
///    - Keep the current leader unless a stronger GATT-capable challenger beats it by at least
///      `HANDOFF_HYSTERESIS_DB` AND the current leader has held the lease for >= `MIN_DWELL_MS`.
/// 4. If the active lease expired or the current leader lost sight of the sensor, hand off immediately.
pub fn select_optimal_candidate(
    candidates: &[MeshSighting],
    active_lease: Option<&MeshLease>,
    now_ms: i64,
) -> (Option<MeshSighting>, String) {
    let mut fresh: Vec<MeshSighting> = candidates
        .iter()
        .filter(|s| now_ms - s.seen_at_ms <= SIGHTING_FRESH_MS)
        .cloned()
        .collect();

    if fresh.is_empty() {
        return (None, "no_fresh_sightings".into());
    }

    // Sort: GATT-capable first, then highest smoothed RSSI, then freshest timestamp
    fresh.sort_by(|a, b| {
        b.gatt_capable
            .cmp(&a.gatt_capable)
            .then_with(|| b.rssi_avg.total_cmp(&a.rssi_avg))
            .then_with(|| b.seen_at_ms.cmp(&a.seen_at_ms))
    });

    let best = fresh[0].clone();

    if let Some(lease) = active_lease {
        if lease.expires_at_ms > now_ms {
            if let Some(current) = fresh.iter().find(|c| c.node_id == lease.leader_node_id) {
                if current.node_id == best.node_id {
                    return (Some(current.clone()), "current_leader_strongest".into());
                }
                let dwell_ms = now_ms - lease.acquired_at_ms;
                let rssi_gain = best.rssi_avg - current.rssi_avg;
                let can_preempt = best.gatt_capable
                    && (!current.gatt_capable
                        || (dwell_ms >= MIN_DWELL_MS && rssi_gain >= HANDOFF_HYSTERESIS_DB));
                if !can_preempt {
                    return (
                        Some(current.clone()),
                        format!(
                            "keep_leader_hysteresis(gain={:.1}dB,dwell={}s)",
                            rssi_gain,
                            dwell_ms / 1000
                        ),
                    );
                }
                return (
                    Some(best),
                    format!("handoff_stronger_signal(+{:.1}dB)", rssi_gain),
                );
            } else {
                return (Some(best), "handoff_leader_lost_sensor".into());
            }
        }
        return (Some(best), "handoff_lease_expired".into());
    }

    (Some(best), "best_rssi".into())
}

/// Evaluate whether `requester_node_id` may acquire or renew the exclusive GATT lease for `sensor_id`.
pub fn evaluate_lease_request(
    sensor_id: &str,
    requester_node_id: &str,
    requester_name: &str,
    requester_rssi: Option<i32>,
    requester_gatt: bool,
    ttl_ms: i64,
    candidates: &[MeshSighting],
    existing_lease: Option<&MeshLease>,
    now_ms: i64,
) -> (LeaseDecision, Option<MeshLease>) {
    let effective_ttl = ttl_ms.clamp(15_000, 180_000);

    if !requester_gatt {
        let current_leader = existing_lease
            .filter(|l| l.expires_at_ms > now_ms)
            .cloned();
        let (lid, lname, exp, hc) = match current_leader {
            Some(l) => (l.leader_node_id, l.leader_name, l.expires_at_ms, l.handoff_count),
            None => (String::new(), String::new(), 0, 0),
        };
        return (
            LeaseDecision {
                granted: false,
                sensor_id: sensor_id.to_string(),
                leader_node_id: lid,
                leader_name: lname,
                expires_at_ms: exp,
                handoff_count: hc,
                reason: "node_not_gatt_capable".into(),
            },
            None,
        );
    }

    let (recommended, sel_reason) = select_optimal_candidate(candidates, existing_lease, now_ms);

    // Case 1: Requester already holds an active lease -> renew unless coordinator chose another GATT leader
    if let Some(lease) = existing_lease {
        if lease.expires_at_ms > now_ms && lease.leader_node_id == requester_node_id {
            if let Some(ref rec) = recommended {
                if rec.node_id != requester_node_id && rec.gatt_capable {
                    return (
                        LeaseDecision {
                            granted: false,
                            sensor_id: sensor_id.to_string(),
                            leader_node_id: rec.node_id.clone(),
                            leader_name: rec.node_name.clone(),
                            expires_at_ms: lease.expires_at_ms,
                            handoff_count: lease.handoff_count,
                            reason: format!("yield_for_handoff:{sel_reason}"),
                        },
                        None,
                    );
                }
            }
            let renewed = MeshLease {
                sensor_id: sensor_id.to_string(),
                leader_node_id: requester_node_id.to_string(),
                leader_name: requester_name.to_string(),
                rssi: requester_rssi.or(lease.rssi),
                acquired_at_ms: lease.acquired_at_ms,
                expires_at_ms: now_ms + effective_ttl,
                handoff_count: lease.handoff_count,
                last_reason: "renewed".into(),
            };
            return (
                LeaseDecision {
                    granted: true,
                    sensor_id: renewed.sensor_id.clone(),
                    leader_node_id: renewed.leader_node_id.clone(),
                    leader_name: renewed.leader_name.clone(),
                    expires_at_ms: renewed.expires_at_ms,
                    handoff_count: renewed.handoff_count,
                    reason: "renewed".into(),
                },
                Some(renewed),
            );
        }

        // Case 2: Another node currently holds a valid lease
        if lease.expires_at_ms > now_ms && lease.leader_node_id != requester_node_id {
            let allow_takeover = matches!(
                &recommended,
                Some(rec) if rec.node_id == requester_node_id && rec.gatt_capable
            );
            if !allow_takeover {
                return (
                    LeaseDecision {
                        granted: false,
                        sensor_id: sensor_id.to_string(),
                        leader_node_id: lease.leader_node_id.clone(),
                        leader_name: lease.leader_name.clone(),
                        expires_at_ms: lease.expires_at_ms,
                        handoff_count: lease.handoff_count,
                        reason: format!("held_by_other({sel_reason})"),
                    },
                    None,
                );
            }
            // Authorized handoff to stronger/available challenger!
            let handed = MeshLease {
                sensor_id: sensor_id.to_string(),
                leader_node_id: requester_node_id.to_string(),
                leader_name: requester_name.to_string(),
                rssi: requester_rssi,
                acquired_at_ms: now_ms,
                expires_at_ms: now_ms + effective_ttl,
                handoff_count: lease.handoff_count + 1,
                last_reason: sel_reason.clone(),
            };
            return (
                LeaseDecision {
                    granted: true,
                    sensor_id: handed.sensor_id.clone(),
                    leader_node_id: handed.leader_node_id.clone(),
                    leader_name: handed.leader_name.clone(),
                    expires_at_ms: handed.expires_at_ms,
                    handoff_count: handed.handoff_count,
                    reason: sel_reason,
                },
                Some(handed),
            );
        }
    }

    // Case 3: No active lease (none or expired) -> grant if requester is recommended or no better GATT candidate exists
    if let Some(ref rec) = recommended {
        if rec.node_id != requester_node_id && rec.gatt_capable {
            return (
                LeaseDecision {
                    granted: false,
                    sensor_id: sensor_id.to_string(),
                    leader_node_id: rec.node_id.clone(),
                    leader_name: rec.node_name.clone(),
                    expires_at_ms: 0,
                    handoff_count: existing_lease.map(|l| l.handoff_count).unwrap_or(0),
                    reason: format!("prefer_stronger_candidate:{}", rec.node_id),
                },
                None,
            );
        }
    }

    let prev_handoffs = existing_lease
        .map(|l| {
            if l.leader_node_id != requester_node_id {
                l.handoff_count + 1
            } else {
                l.handoff_count
            }
        })
        .unwrap_or(0);

    let acquired = MeshLease {
        sensor_id: sensor_id.to_string(),
        leader_node_id: requester_node_id.to_string(),
        leader_name: requester_name.to_string(),
        rssi: requester_rssi,
        acquired_at_ms: now_ms,
        expires_at_ms: now_ms + effective_ttl,
        handoff_count: prev_handoffs,
        last_reason: "acquired".into(),
    };
    (
        LeaseDecision {
            granted: true,
            sensor_id: acquired.sensor_id.clone(),
            leader_node_id: acquired.leader_node_id.clone(),
            leader_name: acquired.leader_name.clone(),
            expires_at_ms: acquired.expires_at_ms,
            handoff_count: acquired.handoff_count,
            reason: "acquired".into(),
        },
        Some(acquired),
    )
}

/// Build the full mesh topology view across all nodes, sightings, and leases.
pub fn build_topology(
    nodes: Vec<MeshNode>,
    sightings: Vec<MeshSighting>,
    leases: Vec<MeshLease>,
    now_ms: i64,
) -> MeshTopologyResponse {
    let mut by_sensor: BTreeMap<String, Vec<MeshSighting>> = BTreeMap::new();
    for s in sightings {
        by_sensor.entry(s.sensor_id.clone()).or_default().push(s);
    }

    let mut lease_map: BTreeMap<String, MeshLease> = BTreeMap::new();
    for l in leases {
        if !by_sensor.contains_key(&l.sensor_id) && l.expires_at_ms > now_ms {
            by_sensor.entry(l.sensor_id.clone()).or_default();
        }
        lease_map.insert(l.sensor_id.clone(), l);
    }

    let mut sensors = Vec::with_capacity(by_sensor.len());
    for (sensor_id, mut list) in by_sensor {
        list.sort_by(|a, b| {
            b.rssi_avg
                .total_cmp(&a.rssi_avg)
                .then_with(|| b.seen_at_ms.cmp(&a.seen_at_ms))
        });

        let lease = lease_map.get(&sensor_id);
        let active_lease = lease.filter(|l| l.expires_at_ms > now_ms).cloned();
        let (recommended, selection_reason) = select_optimal_candidate(&list, lease, now_ms);

        let sensor_type = list
            .iter()
            .find(|s| !s.sensor_type.is_empty())
            .map(|s| s.sensor_type.clone())
            .unwrap_or_default();

        sensors.push(SensorTopology {
            sensor_id,
            sensor_type,
            recommended_node_id: recommended.as_ref().map(|r| r.node_id.clone()),
            recommended_node_name: recommended.as_ref().map(|r| r.node_name.clone()),
            recommended_rssi: recommended.as_ref().map(|r| r.rssi_avg),
            selection_reason,
            active_lease,
            candidates: list,
        });
    }

    let online_nodes = nodes.iter().filter(|n| n.online).count();
    let total_nodes = nodes.len();
    let active_sensors = sensors.len();

    MeshTopologyResponse {
        server_time: now_ms,
        online_nodes,
        total_nodes,
        active_sensors,
        nodes,
        sensors,
    }
}

/// Compute per-sensor directives for a specific node based on the live topology.
pub fn directives_for_node(
    node_id: &str,
    node_gatt: bool,
    topology: &MeshTopologyResponse,
) -> Vec<MeshDirective> {
    topology
        .sensors
        .iter()
        .filter(|s| {
            s.candidates.iter().any(|c| c.node_id == node_id)
                || s.active_lease
                    .as_ref()
                    .map(|l| l.leader_node_id == node_id)
                    .unwrap_or(false)
        })
        .map(|s| {
            let is_recommended = s.recommended_node_id.as_deref() == Some(node_id);
            let role = if node_gatt && is_recommended {
                "leader"
            } else {
                "passive"
            };
            MeshDirective {
                sensor_id: s.sensor_id.clone(),
                role: role.into(),
                recommended_node_id: s.recommended_node_id.clone(),
                active_leader_node_id: s.active_lease.as_ref().map(|l| l.leader_node_id.clone()),
                lease_expires_at_ms: s.active_lease.as_ref().map(|l| l.expires_at_ms),
                reason: s.selection_reason.clone(),
            }
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk_sighting(node_id: &str, rssi_avg: f64, gatt: bool, seen_at_ms: i64) -> MeshSighting {
        MeshSighting {
            node_id: node_id.into(),
            node_name: node_id.into(),
            room: "room".into(),
            gatt_capable: gatt,
            sensor_id: "x22000DEMO1".into(),
            sensor_type: "aidex-x".into(),
            mac: "AA:BB:CC:DD:EE:FF".into(),
            name: "AiDEX X-22000DEMO1".into(),
            rssi: rssi_avg as i32,
            rssi_avg,
            quality: signal_quality(rssi_avg).into(),
            seen_at_ms,
            age_seconds: 1,
            connected: false,
        }
    }

    #[test]
    fn rssi_smoothing_and_hysteresis_prevent_flapping() {
        let s1 = smooth_rssi(None, -70);
        assert_eq!(s1, -70.0);
        let s2 = smooth_rssi(Some(s1), -60);
        assert!((s2 - -66.5).abs() < 0.2);

        let now = 1_000_000;
        let lease = MeshLease {
            sensor_id: "x22000DEMO1".into(),
            leader_node_id: "node-sala".into(),
            leader_name: "Sala".into(),
            rssi: Some(-66),
            acquired_at_ms: now - 60_000, // held > MIN_DWELL_MS
            expires_at_ms: now + 30_000,
            handoff_count: 0,
            last_reason: "acquired".into(),
        };

        // +5 dB stronger is BELOW 8 dB hysteresis -> keep current leader
        let candidates = vec![
            mk_sighting("node-sala", -66.0, true, now - 2_000),
            mk_sighting("node-cuarto", -61.0, true, now - 2_000),
        ];
        let (rec, reason) = select_optimal_candidate(&candidates, Some(&lease), now);
        assert_eq!(rec.unwrap().node_id, "node-sala");
        assert!(reason.starts_with("keep_leader_hysteresis"));

        // +12 dB stronger after dwell -> handoff to node-cuarto!
        let candidates_handoff = vec![
            mk_sighting("node-sala", -70.0, true, now - 2_000),
            mk_sighting("node-cuarto", -58.0, true, now - 2_000),
        ];
        let (rec2, reason2) = select_optimal_candidate(&candidates_handoff, Some(&lease), now);
        assert_eq!(rec2.unwrap().node_id, "node-cuarto");
        assert!(reason2.starts_with("handoff_stronger_signal"));
    }

    #[test]
    fn lease_mutual_exclusion_and_handoff() {
        let now = 2_000_000;
        let cands = vec![
            mk_sighting("node-a", -60.0, true, now - 1_000),
            mk_sighting("node-b", -74.0, true, now - 1_000),
        ];

        // node-a acquires first
        let (dec_a, lease_a) = evaluate_lease_request(
            "x22000DEMO1",
            "node-a",
            "Node A",
            Some(-60),
            true,
            45_000,
            &cands,
            None,
            now,
        );
        assert!(dec_a.granted);
        let lease_a = lease_a.unwrap();

        // node-b cannot steal while weaker and lease valid
        let (dec_b, lease_b) = evaluate_lease_request(
            "x22000DEMO1",
            "node-b",
            "Node B",
            Some(-74),
            true,
            45_000,
            &cands,
            Some(&lease_a),
            now + 5_000,
        );
        assert!(!dec_b.granted);
        assert!(lease_b.is_none());
        assert_eq!(dec_b.leader_node_id, "node-a");

        // Later, user walks to room B (-52 vs -76) after dwell -> node-b takes over cleanly
        let later = now + 50_000;
        let lease_a_renewed = MeshLease {
            expires_at_ms: later + 30_000,
            ..lease_a
        };
        let moved_cands = vec![
            mk_sighting("node-a", -76.0, true, later - 1_000),
            mk_sighting("node-b", -52.0, true, later - 1_000),
        ];
        let (dec_b2, lease_b2) = evaluate_lease_request(
            "x22000DEMO1",
            "node-b",
            "Node B",
            Some(-52),
            true,
            45_000,
            &moved_cands,
            Some(&lease_a_renewed),
            later,
        );
        assert!(dec_b2.granted);
        assert_eq!(lease_b2.unwrap().handoff_count, 1);
    }

    #[test]
    fn update_task_is_delivered_once_and_finishes_with_the_new_version() {
        let mut t = MeshTask::update("t1".into(), "0.2.1", 0);
        assert!(t.on_heartbeat("0.2.1", None, 10));
        assert!(!t.on_heartbeat("0.2.1", None, 20), "no se entrega dos veces");
        assert!(t.is_active(30));
        assert!(!t.on_heartbeat("0.2.2", None, 40));
        assert_eq!(t.visible(50).unwrap().status, "done");
        assert!(t.visible(40 + TASK_RESULT_SHOWN_MS + 1).is_none());
    }

    #[test]
    fn update_task_reports_failure_and_times_out() {
        let report = |id: &str| MeshTaskReport { id: id.into(), status: "failed".into(), detail: "checksum".into(), log: "falló".into() };
        let mut t = MeshTask::update("t1".into(), "0.2.1", 0);
        t.on_heartbeat("0.2.1", None, 10);
        t.on_heartbeat("0.2.1", Some(&report("otra")), 20);
        assert_eq!(t.status, "running");
        let late = t.visible(10 + TASK_TIMEOUT_MS + 1).unwrap();
        assert_eq!((late.status.as_str(), late.detail.as_str()), ("failed", "timeout"));
        t.on_heartbeat("0.2.1", Some(&report("t1")), 30);
        assert_eq!((t.status.as_str(), t.detail.as_str()), ("failed", "checksum"));
        assert_eq!((t.log.as_str(), t.visible(40).unwrap().log.as_str()), ("falló", ""));

        // Con la misma versión sigue fallida; con otra, ya se actualizó
        t.on_heartbeat("0.2.1", None, 50);
        assert_eq!(t.status, "failed");
        t.on_heartbeat("0.2.2", None, 60);
        assert_eq!((t.status.as_str(), t.detail.as_str(), t.log.as_str()), ("done", "", ""));
    }
}
