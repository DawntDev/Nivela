use btleplug::api::{Central, CentralEvent, Manager as _, Peripheral as _, ScanFilter};
use btleplug::platform::{Adapter, Manager, PeripheralId};
use chrono::Utc;
use futures_util::StreamExt;
use tokio::sync::{mpsc, watch};
use tracing::{debug, info};

use crate::sensors::BleAdvertisement;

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
                let maybe_id: Option<PeripheralId> = match ev {
                    CentralEvent::DeviceDiscovered(id)
                    | CentralEvent::DeviceUpdated(id)
                    | CentralEvent::ManufacturerDataAdvertisement { id, .. }
                    | CentralEvent::ServiceDataAdvertisement { id, .. }
                    | CentralEvent::ServicesAdvertisement { id, .. } => Some(id),
                    _ => None,
                };
                if let Some(id) = maybe_id {
                    emit_peripheral(&adapter, &id, &tx).await;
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
    let connected = peripheral.is_connected().await.unwrap_or(false);

    let _ = tx.try_send(BleAdvertisement {
        mac,
        name,
        rssi: i32::from(rssi),
        service_uuids,
        connected,
        seen_at_ms: Utc::now().timestamp_millis(),
    });
}
