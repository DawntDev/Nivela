use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;

use chrono::Utc;
use futures_util::StreamExt;
use tokio::sync::{mpsc, watch, Mutex};
use tracing::{debug, info, warn};
use zbus::fdo::ObjectManagerProxy;
use zbus::message::Type as MessageType;
use zbus::zvariant::{OwnedValue, Value};
use zbus::{proxy, Connection, MatchRule, MessageStream, Proxy};

use crate::aidex_passive::AIDEX_MFG_COMPANY_ID;
use crate::hci_monitor::{self, GlucoseFrame};
use crate::sensors::BleAdvertisement;

#[derive(Debug, Default, Clone)]
struct CachedDevice {
    mac: String,
    name: String,
    rssi: Option<i32>,
    service_uuids: Vec<String>,
    connected: bool,
}

/// Bloques de fabricante que trae este aviso concreto. No se guardan entre avisos: un valor viejo reenviado con la
/// hora de ahora parecería una lectura nueva.
fn manufacturer_data(props: &HashMap<String, OwnedValue>) -> HashMap<u16, Vec<u8>> {
    props
        .get("ManufacturerData")
        .and_then(|v| v.try_clone().ok())
        .and_then(|v| HashMap::<u16, OwnedValue>::try_from(v).ok())
        .into_iter()
        .flatten()
        .filter_map(|(company, val)| Some((company, Vec::<u8>::try_from(val).ok()?)))
        .collect()
}

/// `hci1` o `/org/bluez/hci1` → `1`.
fn adapter_index(adapter_path: &str) -> Option<u16> {
    adapter_path.rsplit('/').next()?.strip_prefix("hci")?.parse().ok()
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
        if props.contains_key("ManufacturerData") {
            interesting = true;
        }
        if let Some(v) = props.get("Connected") {
            if let Ok(conn) = v.try_clone().and_then(bool::try_from) {
                self.connected = conn;
            }
        }
        interesting
    }

    fn to_advertisement(&self, now_ms: i64, manufacturer_data: HashMap<u16, Vec<u8>>) -> Option<BleAdvertisement> {
        let rssi = self.rssi?;
        if self.mac.is_empty() {
            return None;
        }
        Some(BleAdvertisement {
            mac: self.mac.clone(),
            name: self.name.clone(),
            rssi,
            service_uuids: self.service_uuids.clone(),
            manufacturer_data,
            connected: self.connected,
            seen_at_ms: now_ms,
        })
    }
}

/// Pure-Rust BLE advertisement scanner talking directly to Linux BlueZ over System D-Bus (`org.bluez`).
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

    let adapter = proxy::Builder::<Proxy<'_>>::new(&conn)
        .destination("org.bluez")
        .and_then(|b| b.path(adapter_path.as_str()))
        .and_then(|b| b.interface("org.bluez.Adapter1"))
        .map_err(|e| format!("invalid BlueZ adapter {adapter_path}: {e}"))?
        .cache_properties(proxy::CacheProperties::No)
        .build()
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
                // BlueZ no dice de cuándo es lo que ya tenía guardado, así que su glucosa no se usa
                if let Some(ad) = dev.to_advertisement(now_ms, HashMap::new()) {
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

    // 3) Bloques de glucosa leídos directamente del adaptador, porque BlueZ puede perderlos (ver `hci_monitor`)
    let (frame_tx, mut frame_rx) = mpsc::channel::<GlucoseFrame>(64);
    match adapter_index(&adapter_path) {
        Some(index) => match hci_monitor::spawn(index, frame_tx) {
            Ok(()) => info!("direct BLE listener active for AiDEX X glucose"),
            Err(e) => info!(error = %e, "no permission for the direct BLE listener; some AiDEX X readings may be missed"),
        },
        None => debug!(adapter = %adapter_path, "adapter without hci index; using BlueZ only"),
    }

    let mut health = tokio::time::interval(Duration::from_secs(60));
    health.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    health.reset();

    loop {
        tokio::select! {
            _ = shutdown.changed() => {
                if *shutdown.borrow() {
                    break;
                }
            }
            _ = health.tick() => {
                // Si Bluetooth se apagó o bluetoothd se reinició, el escaneo se pierde sin avisar
                match adapter.get_property::<bool>("Discovering").await {
                    Ok(true) => {}
                    Ok(false) => return Err("BlueZ stopped scanning".into()),
                    Err(e) => return Err(format!("BlueZ adapter unavailable: {e}")),
                }
            }
            Some(frame) = frame_rx.recv() => {
                let path = format!("{dev_prefix}{}", frame.mac.replace(':', "_"));
                let mut map = cache.lock().await;
                // El nombre (y con él el serial) solo lo conoce BlueZ
                if let Some(dev) = map.get_mut(&path) {
                    dev.rssi = Some(frame.rssi);
                    let data = HashMap::from([(AIDEX_MFG_COMPANY_ID, frame.payload)]);
                    if let Some(ad) = dev.to_advertisement(Utc::now().timestamp_millis(), data) {
                        let _ = tx.try_send(ad);
                    }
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
                        if let Some(ad) = dev.to_advertisement(now_ms, manufacturer_data(&owned)) {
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
                    if let Some(ad) = dev.to_advertisement(now_ms, manufacturer_data(&changed)) {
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
