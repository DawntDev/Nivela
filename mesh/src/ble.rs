use tokio::sync::{mpsc, watch};

use nivela_core::mesh::BleAdvertisement;

#[cfg(target_os = "linux")]
#[path = "ble_bluez.rs"]
mod platform_ble;

#[cfg(any(target_os = "windows", target_os = "macos"))]
#[path = "ble_btleplug.rs"]
mod platform_ble;

pub fn platform_tag() -> &'static str {
    #[cfg(target_os = "linux")]
    {
        "linux-bluez"
    }
    #[cfg(target_os = "windows")]
    {
        "windows-winrt"
    }
    #[cfg(target_os = "macos")]
    {
        "macos-corebluetooth"
    }
    #[cfg(not(any(target_os = "linux", target_os = "windows", target_os = "macos")))]
    {
        "unknown-ble"
    }
}

pub async fn run_passive_scanner(
    adapter_name: String,
    tx: mpsc::Sender<BleAdvertisement>,
    shutdown: watch::Receiver<bool>,
) -> Result<(), String> {
    #[cfg(target_os = "linux")]
    {
        platform_ble::run_bluez_passive_scanner(adapter_name, tx, shutdown).await
    }
    #[cfg(any(target_os = "windows", target_os = "macos"))]
    {
        platform_ble::run_btleplug_passive_scanner(adapter_name, tx, shutdown).await
    }
    #[cfg(not(any(target_os = "linux", target_os = "windows", target_os = "macos")))]
    {
        let _ = (adapter_name, tx, shutdown);
        Err("BLE passive scanning is not supported on this OS; run with --no-ble for LAN relay mode".into())
    }
}
