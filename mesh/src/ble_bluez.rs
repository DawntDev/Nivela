use std::collections::HashMap;
use std::sync::Arc;

use chrono::Utc;
use futures_util::StreamExt;
use tokio::sync::{mpsc, watch, Mutex};
use tracing::{debug, info, warn};
use zbus::fdo::ObjectManagerProxy;
use zbus::message::Type as MessageType;
use zbus::zvariant::{OwnedValue, Value};
use zbus::{Connection, MatchRule, MessageStream, Proxy};

use crate::sensors::BleAdvertisement;

#[derive(Debug, Default, Clone)]
struct CachedDevice {
    mac: String,
    name: String,
    rssi: Option<i32>,
    service_uuids: Vec<String>,
    manufacturer_data: HashMap<u16, Vec<u8>>,
    connected: bool,
}

impl CachedDevice {
    fn update_from_props(&mut self, props: &HashMap<String, OwnedValue>) -> bool {
        let mut interesting = false;

        if let Some(v) = props.get("Address") {
            if let Ok(mac) = v.try_clone().and_then(String::try_from) {
                self.mac = mac;
            }
        }
        if let Some(v) = props.get("Name") {
            if let Ok(name) = v.try_clone().and_then(String::try_from) {
                if !name.trim().is_empty() {
                    self.name = name;
                    interesting = true;
                }
            }
        }
        if self.name.is_empty() {
            if let Some(v) = props.get("Alias") {
                if let Ok(alias) = v.try_clone().and_then(String::try_from) {
                    if !alias.trim().is_empty() {
                        self.name = alias;
                    }
                }
            }
        }
        if let Some(v) = props.get("RSSI") {
            if let Ok(rssi) = v.try_clone().and_then(i16::try_from) {
                self.rssi = Some(i32::from(rssi));
                interesting = true;
            }
        }
        if let Some(v) = props.get("UUIDs") {
            if let Ok(uuids) = v.try_clone().and_then(Vec::<String>::try_from) {
                if !uuids.is_empty() {
                    self.service_uuids = uuids;
                    interesting = true;
                }
            }
        }
        if let Some(v) = props.get("ManufacturerData") {
            if let Ok(raw_map) = v.try_clone().and_then(HashMap::<u16, OwnedValue>::try_from) {
                for (company_id, val) in raw_map {
                    if let Ok(bytes) = Vec::<u8>::try_from(val) {
                        self.manufacturer_data.insert(company_id, bytes);
                        interesting = true;
                    }
                }
            }
        }
        if let Some(v) = props.get("Connected") {
            if let Ok(conn) = v.try_clone().and_then(bool::try_from) {
                self.connected = conn;
            }
        }
        interesting
    }

    fn to_advertisement(&self, now_ms: i64) -> Option<BleAdvertisement> {
        let rssi = self.rssi?;
        if self.mac.is_empty() {
            return None;
        }
        Some(BleAdvertisement {
            mac: self.mac.clone(),
            name: self.name.clone(),
            rssi,
            service_uuids: self.service_uuids.clone(),
            manufacturer_data: self.manufacturer_data.clone(),
            connected: self.connected,
            seen_at_ms: now_ms,
        })
    }
}

/// Pure-Rust passive BLE scanner talking directly to Linux BlueZ over System D-Bus (`org.bluez`).
///
/// Guarantees:
/// - Never calls `Connect()` or `Pair()` — zero GATT contention with active phones or leader nodes.
/// - Enables `Transport = "le"` and `DuplicateData = true` so live RSSI updates stream continuously.
/// - Gracefully coexists if another service already started discovery on the adapter.
pub async fn run_bluez_passive_scanner(
    adapter_name: String,
    tx: mpsc::Sender<BleAdvertisement>,
    mut shutdown: watch::Receiver<bool>,
) -> Result<(), String> {
    let conn = Connection::system()
        .await
        .map_err(|e| format!("failed to connect to System D-Bus (is bluetoothd running?): {e}"))?;

    let adapter_path = if adapter_name.starts_with('/') {
        adapter_name.clone()
    } else {
        format!("/org/bluez/{}", adapter_name.trim())
    };
    let dev_prefix = format!("{adapter_path}/dev_");

    let adapter = Proxy::new(&conn, "org.bluez", adapter_path.as_str(), "org.bluez.Adapter1")
        .await
        .map_err(|e| format!("failed to create BlueZ Adapter1 proxy for {adapter_path}: {e}"))?;

    // Set LE passive discovery filter with DuplicateData=true for continuous RSSI tracking
    let mut filter: HashMap<&str, Value<'_>> = HashMap::new();
    filter.insert("Transport", Value::from("le"));
    filter.insert("DuplicateData", Value::from(true));
    if let Err(e) = adapter.call::<_, _, ()>("SetDiscoveryFilter", &(filter,)).await {
        warn!(adapter = %adapter_path, error = %e, "SetDiscoveryFilter warning (continuing)");
    }

    let started_by_us = match adapter.call::<_, _, ()>("StartDiscovery", &()).await {
        Ok(()) => {
            info!(adapter = %adapter_path, "BlueZ passive BLE discovery started (Transport=le, DuplicateData=true)");
            true
        }
        Err(e) => {
            let msg = e.to_string();
            if msg.contains("InProgress") {
                info!(adapter = %adapter_path, "BlueZ discovery already in progress; attaching passively");
                false
            } else {
                return Err(format!("StartDiscovery failed on {adapter_path}: {e}"));
            }
        }
    };

    let cache: Arc<Mutex<HashMap<String, CachedDevice>>> = Arc::new(Mutex::new(HashMap::new()));

    // 1) Snapshot already-known BlueZ Device1 objects
    let om = ObjectManagerProxy::builder(&conn)
        .destination("org.bluez")
        .map_err(|e| format!("ObjectManager destination error: {e}"))?
        .path("/")
        .map_err(|e| format!("ObjectManager path error: {e}"))?
        .build()
        .await
        .map_err(|e| format!("ObjectManager build error: {e}"))?;

    if let Ok(managed) = om.get_managed_objects().await {
        let now_ms = Utc::now().timestamp_millis();
        let mut map = cache.lock().await;
        for (obj_path, ifaces) in managed {
            let path_str = obj_path.as_str();
            if !path_str.starts_with(&dev_prefix) {
                continue;
            }
            if let Some(dev_props) = ifaces
                .iter()
                .find(|(k, _)| k.as_str() == "org.bluez.Device1")
                .map(|(_, v)| v)
            {
                let mut dev = CachedDevice::default();
                dev.update_from_props(dev_props);
                if let Some(ad) = dev.to_advertisement(now_ms) {
                    let _ = tx.try_send(ad);
                }
                map.insert(path_str.to_string(), dev);
            }
        }
        debug!(known_devices = map.len(), "loaded initial BlueZ device cache");
    }

    // 2) Subscribe to InterfacesAdded (new BLE devices) and PropertiesChanged (live RSSI/UUIDs)
    let mut added_stream = om
        .receive_interfaces_added()
        .await
        .map_err(|e| format!("failed to subscribe to InterfacesAdded: {e}"))?;

    let prop_rule = MatchRule::builder()
        .msg_type(MessageType::Signal)
        .interface("org.freedesktop.DBus.Properties")
        .map_err(|e| format!("match rule interface error: {e}"))?
        .member("PropertiesChanged")
        .map_err(|e| format!("match rule member error: {e}"))?
        .build();
    let mut prop_stream = MessageStream::for_match_rule(prop_rule, &conn, Some(512))
        .await
        .map_err(|e| format!("failed to subscribe to PropertiesChanged: {e}"))?;

    loop {
        tokio::select! {
            _ = shutdown.changed() => {
                if *shutdown.borrow() {
                    break;
                }
            }
            Some(sig) = added_stream.next() => {
                if let Ok(args) = sig.args() {
                    let path_str = args.object_path().as_str();
                    if !path_str.starts_with(&dev_prefix) {
                        continue;
                    }
                    let ifaces = args.interfaces_and_properties();
                    if let Some(dev_props) = ifaces.get("org.bluez.Device1") {
                        let owned: HashMap<String, OwnedValue> = dev_props
                            .iter()
                            .filter_map(|(k, v)| OwnedValue::try_from(v).ok().map(|ov| (k.to_string(), ov)))
                            .collect();
                        let now_ms = Utc::now().timestamp_millis();
                        let mut map = cache.lock().await;
                        let dev = map.entry(path_str.to_string()).or_default();
                        dev.update_from_props(&owned);
                        if let Some(ad) = dev.to_advertisement(now_ms) {
                            let _ = tx.try_send(ad);
                        }
                    }
                }
            }
            Some(msg_res) = prop_stream.next() => {
                let Ok(msg) = msg_res else { continue };
                let Some(path_str) = msg.header().path().map(|p| p.as_str().to_string()) else { continue };
                if !path_str.starts_with(&dev_prefix) {
                    continue;
                }
                let Ok((iface, changed, _invalidated)) =
                    msg.body().deserialize::<(String, HashMap<String, OwnedValue>, Vec<String>)>()
                else {
                    continue;
                };
                if iface != "org.bluez.Device1" {
                    continue;
                }
                let now_ms = Utc::now().timestamp_millis();
                let mut map = cache.lock().await;
                let dev = map.entry(path_str).or_default();
                if dev.update_from_props(&changed) {
                    if let Some(ad) = dev.to_advertisement(now_ms) {
                        let _ = tx.try_send(ad);
                    }
                }
            }
        }
    }

    if started_by_us {
        if let Err(e) = adapter.call::<_, _, ()>("StopDiscovery", &()).await {
            debug!(error = %e, "StopDiscovery finished with notice");
        } else {
            info!(adapter = %adapter_path, "BlueZ passive BLE discovery stopped cleanly");
        }
    }

    Ok(())
}
