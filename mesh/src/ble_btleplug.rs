use std::collections::HashMap;

use btleplug::api::{Central, CentralEvent, Manager as _, Peripheral as _, ScanFilter};
use btleplug::platform::{Adapter, Manager, PeripheralId};
use chrono::Utc;
use futures_util::StreamExt;
use nivela_core::mesh::BleAdvertisement;
use tokio::sync::{mpsc, watch};
use tracing::{debug, info};

/// Cross-platform passive BLE scanner for Windows (WinRT) and macOS (CoreBluetooth) via `btleplug`.
///
/// Never calls `peripheral.connect()` — strictly passive advertisement observation.
pub async fn run_btleplug_passive_scanner(
    adapter_hint: String,
    tx: mpsc::Sender<BleAdvertisement>,
    mut shutdown: watch::Receiver<bool>,
) -> Result<(), String> {
    let manager = Manager::new()
        .await
        .map_err(|e| format!("failed to initialize Bluetooth manager: {e}"))?;
    let adapters = manager
        .adapters()
        .await
        .map_err(|e| format!("failed to list Bluetooth adapters: {e}"))?;

    if adapters.is_empty() {
        return Err("no Bluetooth LE adapter found on this machine".into());
    }

    let adapter = select_adapter(adapters, &adapter_hint).await;
    let info_str = adapter
        .adapter_info()
        .await
        .unwrap_or_else(|_| "default".into());

    let mut events = adapter
        .events()
        .await
        .map_err(|e| format!("failed to subscribe to BLE adapter events: {e}"))?;

    adapter
        .start_scan(ScanFilter::default())
        .await
        .map_err(|e| format!("failed to start passive BLE scan on {info_str}: {e}"))?;

    info!(adapter = %info_str, "native passive BLE discovery started");

    loop {
        tokio::select! {
            _ = shutdown.changed() => {
                if *shutdown.borrow() {
                    break;
                }
            }
            Some(ev) = events.next() => {
                let (maybe_id, ev_mfg): (Option<PeripheralId>, Option<HashMap<u16, Vec<u8>>>) = match ev {
                    CentralEvent::ManufacturerDataAdvertisement { id, manufacturer_data } => {
                        (Some(id), Some(manufacturer_data))
                    }
                    CentralEvent::DeviceDiscovered(id)
                    | CentralEvent::DeviceUpdated(id)
                    | CentralEvent::ServiceDataAdvertisement { id, .. }
                    | CentralEvent::ServicesAdvertisement { id, .. } => (Some(id), None),
                    _ => (None, None),
                };
                if let Some(id) = maybe_id {
                    emit_peripheral(&adapter, &id, ev_mfg, &tx).await;
                }
            }
        }
    }

    if let Err(e) = adapter.stop_scan().await {
        debug!(error = %e, "stop_scan returned notice");
    } else {
        info!(adapter = %info_str, "native passive BLE discovery stopped cleanly");
    }

    Ok(())
}

async fn select_adapter(adapters: Vec<Adapter>, hint: &str) -> Adapter {
    let trimmed = hint.trim().to_ascii_lowercase();
    if !trimmed.is_empty() && trimmed != "hci0" && trimmed != "default" {
        for a in &adapters {
            if let Ok(info) = a.adapter_info().await {
                if info.to_ascii_lowercase().contains(&trimmed) {
                    return a.clone();
                }
            }
        }
    }
    adapters.into_iter().next().expect("non-empty adapters")
}

async fn emit_peripheral(
    adapter: &Adapter,
    id: &PeripheralId,
    ev_mfg: Option<HashMap<u16, Vec<u8>>>,
    tx: &mpsc::Sender<BleAdvertisement>,
) {
    let Ok(peripheral) = adapter.peripheral(id).await else {
        return;
    };
    let Ok(Some(props)) = peripheral.properties().await else {
        return;
    };
    let Some(rssi) = props.rssi else {
        return;
    };
    let mac = props.address.to_string();
    let name = props.local_name.unwrap_or_default();
    let service_uuids: Vec<String> = props.services.iter().map(|u| u.to_string()).collect();
    let mut manufacturer_data = props.manufacturer_data;
    if let Some(fresh_mfg) = ev_mfg {
        for (company_id, bytes) in fresh_mfg {
            manufacturer_data.insert(company_id, bytes);
        }
    }
    let connected = peripheral.is_connected().await.unwrap_or(false);

    let _ = tx.try_send(BleAdvertisement {
        mac,
        name,
        rssi: i32::from(rssi),
        service_uuids,
        manufacturer_data,
        connected,
        seen_at_ms: Utc::now().timestamp_millis(),
    });
}
