use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};
use tracing::{info, warn};

use crate::relay::{CoordinatorClient, MeshDirective};

/// Per-sensor GATT handoff state managed by a single mesh node.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub enum SensorRoleState {
    Passive,
    Leader {
        #[serde(rename = "expiresAtMs")]
        expires_at_ms: i64,
        #[serde(rename = "handoffCount")]
        handoff_count: i64,
    },
}

/// Pluggable active GATT sensor driver hook (Phase 4 `nivela-core` drivers plug in here).
///
/// The mesh coordinator guarantees that AT MOST ONE node holds a GATT lease per sensor,
/// so `on_acquire_leader` and `on_release_leader` never contend with other rooms.
#[allow(dead_code)]
pub trait GattDriverHook: Send + Sync {
    fn on_acquire_leader(&self, sensor_id: &str);
    fn on_release_leader(&self, sensor_id: &str);
}

/// Default hook used until Phase 4 ports individual sensor GATT/crypto drivers into `nivela-core`.
pub struct PassiveOnlyHook;

impl GattDriverHook for PassiveOnlyHook {
    fn on_acquire_leader(&self, sensor_id: &str) {
        info!(
            sensor_id,
            "GATT lease acquired (ready for Phase 4 nivela-core BLE driver)"
        );
    }

    fn on_release_leader(&self, sensor_id: &str) {
        info!(sensor_id, "GATT lease released (clean handoff to passive mode)");
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct LeaseDecision {
    pub granted: bool,
    #[serde(rename = "sensorId")]
    pub sensor_id: String,
    #[serde(rename = "leaderNodeId")]
    pub leader_node_id: String,
    #[serde(rename = "expiresAtMs")]
    pub expires_at_ms: i64,
    #[serde(rename = "handoffCount")]
    pub handoff_count: i64,
    pub reason: String,
}

/// Coordinates exclusive GATT leadership per sensor with `nivela-back`.
pub struct HandoffManager {
    gatt_capable: bool,
    lease_ttl_secs: i64,
    roles: BTreeMap<String, SensorRoleState>,
    hook: Box<dyn GattDriverHook>,
}

impl HandoffManager {
    pub fn new(gatt_capable: bool, lease_ttl_secs: i64) -> Self {
        Self {
            gatt_capable,
            lease_ttl_secs: lease_ttl_secs.clamp(20, 120),
            roles: BTreeMap::new(),
            hook: Box::new(PassiveOnlyHook),
        }
    }

    pub fn snapshot(&self) -> BTreeMap<String, SensorRoleState> {
        self.roles.clone()
    }

    /// Reconcile local GATT leases against fresh coordinator directives.
    pub async fn apply_directives(
        &mut self,
        client: &CoordinatorClient,
        directives: &[MeshDirective],
        rssi_by_sensor: &BTreeMap<String, i32>,
        now_ms: i64,
    ) {
        if !self.gatt_capable {
            for d in directives {
                self.roles
                    .insert(d.sensor_id.clone(), SensorRoleState::Passive);
            }
            return;
        }

        for d in directives {
            let sid = &d.sensor_id;
            let current = self
                .roles
                .get(sid)
                .cloned()
                .unwrap_or(SensorRoleState::Passive);

            if d.role == "leader" {
                let needs_renew = match current {
                    SensorRoleState::Passive => true,
                    SensorRoleState::Leader { expires_at_ms, .. } => {
                        // Renew when less than half TTL remains
                        expires_at_ms - now_ms <= (self.lease_ttl_secs * 1000) / 2
                    }
                };
                if needs_renew {
                    let rssi = rssi_by_sensor.get(sid).copied();
                    match client.acquire_lease(sid, rssi, self.lease_ttl_secs).await {
                        Ok(dec) if dec.granted => {
                            let was_passive = matches!(current, SensorRoleState::Passive);
                            self.roles.insert(
                                sid.clone(),
                                SensorRoleState::Leader {
                                    expires_at_ms: dec.expires_at_ms,
                                    handoff_count: dec.handoff_count,
                                },
                            );
                            if was_passive {
                                self.hook.on_acquire_leader(sid);
                            }
                        }
                        Ok(dec) => {
                            if matches!(current, SensorRoleState::Leader { .. }) {
                                self.hook.on_release_leader(sid);
                                let _ = client.release_lease(sid).await;
                            }
                            self.roles.insert(sid.clone(), SensorRoleState::Passive);
                            info!(
                                sensor_id = %dec.sensor_id,
                                leader = %dec.leader_node_id,
                                reason = %dec.reason,
                                "staying passive per coordinator lease decision"
                            );
                        }
                        Err(e) => {
                            warn!(sensor_id = %sid, error = %e, "lease acquire request failed");
                        }
                    }
                }
            } else {
                // Coordinator assigned passive role -> release immediately if we were leader
                if matches!(current, SensorRoleState::Leader { .. }) {
                    self.hook.on_release_leader(sid);
                    if let Err(e) = client.release_lease(sid).await {
                        warn!(sensor_id = %sid, error = %e, "failed to release GATT lease");
                    }
                }
                self.roles.insert(sid.clone(), SensorRoleState::Passive);
            }
        }
    }

    /// Voluntarily release all held GATT leases during graceful shutdown so another room takes over immediately.
    pub async fn release_all(&mut self, client: &CoordinatorClient) {
        let held: Vec<String> = self
            .roles
            .iter()
            .filter_map(|(sid, st)| match st {
                SensorRoleState::Leader { .. } => Some(sid.clone()),
                SensorRoleState::Passive => None,
            })
            .collect();

        for sid in held {
            self.hook.on_release_leader(&sid);
            let _ = client.release_lease(&sid).await;
            self.roles.insert(sid, SensorRoleState::Passive);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn passive_only_node_never_promotes_to_leader() {
        let mgr = HandoffManager::new(false, 45);
        assert!(!mgr.gatt_capable);
        assert!(mgr.snapshot().is_empty());
    }
}
