use std::future::Future;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use nivela_core::mesh::silence::{SilenceLimits, SilenceWatch};
use nivela_core::mesh::BleAdvertisement;
use tokio::sync::{mpsc, watch};
use tokio::time::{sleep, sleep_until, timeout};
use tracing::warn;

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

/// Cuánto esperar para repetir un escaneo que falló.
pub const SCAN_RETRY: Duration = Duration::from_secs(10);

/// Cuánto lleva la escucha sin oír ningún aparato. Windows, macOS y BlueZ pueden dejar de entregar anuncios sin avisar.
pub type Silence = Arc<Mutex<SilenceWatch>>;

pub fn new_silence(limits: SilenceLimits) -> Silence {
    Arc::new(Mutex::new(SilenceWatch::for_scan(limits, Instant::now())))
}

pub fn lock(silence: &Silence) -> MutexGuard<'_, SilenceWatch> {
    silence.lock().unwrap_or_else(|e| e.into_inner())
}

/// Mantiene vivo el escaneo hasta que se apague el nodo: lo reinicia si falla o si se queda mudo.
pub async fn keep_scanning<S, F>(
    mut scan: S,
    retry: Duration,
    silence: Silence,
    tx: mpsc::Sender<BleAdvertisement>,
    mut shutdown: watch::Receiver<bool>,
) where
    S: FnMut(mpsc::Sender<BleAdvertisement>, watch::Receiver<bool>) -> F,
    F: Future<Output = Result<(), String>>,
{
    while !*shutdown.borrow() {
        let (ad_tx, mut ad_rx) = mpsc::channel(256);
        let (stop_tx, stop_rx) = watch::channel(false);
        let scanner = scan(ad_tx, stop_rx);
        tokio::pin!(scanner);
        lock(&silence).scan_started(Instant::now());

        let error = loop {
            let restart_at = lock(&silence).restart_at();
            tokio::select! {
                _ = shutdown.changed() => {
                    let _ = stop_tx.send(true);
                    let _ = timeout(Duration::from_secs(5), &mut scanner).await;
                    return;
                }
                ended = &mut scanner => break ended.err().or_else(|| Some("the scan ended on its own".into())),
                Some(ad) = ad_rx.recv() => {
                    lock(&silence).heard(Instant::now());
                    let _ = tx.try_send(ad);
                }
                _ = sleep_until(restart_at.into()) => {
                    let now = Instant::now();
                    let silent_secs = {
                        let mut silence = lock(&silence);
                        if !silence.take_scan_restart(now) {
                            continue;
                        }
                        silence.silent_secs(now)
                    };
                    warn!(silent_secs, "no Bluetooth signal at all; restarting the scan");
                    let _ = stop_tx.send(true);
                    let _ = timeout(Duration::from_secs(5), &mut scanner).await;
                    break None;
                }
            }
        };
        if let Some(error) = error {
            warn!(%error, "BLE passive scanner error; retrying in {}s", retry.as_secs());
            tokio::select! {
                _ = shutdown.changed() => return,
                _ = sleep(retry) => {}
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicUsize, Ordering};

    use super::*;

    const FAST: SilenceLimits = SilenceLimits { first: Duration::from_millis(100), last: Duration::from_millis(400) };

    fn ad() -> BleAdvertisement {
        BleAdvertisement {
            mac: "AA:BB:CC:DD:EE:FF".into(),
            name: String::new(),
            rssi: -60,
            service_uuids: Vec::new(),
            manufacturer_data: Default::default(),
            connected: false,
            seen_at_ms: 0,
        }
    }

    /// Un escáner que manda `ads` anuncios cada 20 ms y luego se queda mudo, como el de Windows al suspender.
    async fn goes_mute(ads: usize, tx: mpsc::Sender<BleAdvertisement>, mut stop: watch::Receiver<bool>) -> Result<(), String> {
        for _ in 0..ads {
            sleep(Duration::from_millis(20)).await;
            let _ = tx.try_send(ad());
        }
        let _ = stop.changed().await;
        Ok(())
    }

    /// Corre `scan` durante `ms` y devuelve cuántas veces arrancó y cuántos anuncios llegaron.
    async fn run<F>(limits: SilenceLimits, ms: u64, mut scan: impl FnMut(usize, mpsc::Sender<BleAdvertisement>, watch::Receiver<bool>) -> F) -> (usize, usize)
    where
        F: Future<Output = Result<(), String>>,
    {
        let starts = Arc::new(AtomicUsize::new(0));
        let count = starts.clone();
        let (tx, mut rx) = mpsc::channel(256);
        let (stop_tx, stop_rx) = watch::channel(false);
        let keep = keep_scanning(move |tx, stop| scan(count.fetch_add(1, Ordering::SeqCst), tx, stop), Duration::from_millis(10), new_silence(limits), tx, stop_rx);
        let stop = async {
            sleep(Duration::from_millis(ms)).await;
            let _ = stop_tx.send(true);
        };
        timeout(Duration::from_secs(5), async { tokio::join!(keep, stop) }).await.expect("se apaga al pedirlo");
        let mut heard = 0;
        while rx.try_recv().is_ok() {
            heard += 1;
        }
        (starts.load(Ordering::SeqCst), heard)
    }

    #[tokio::test]
    async fn a_mute_scan_is_restarted_and_hears_again() {
        let (starts, heard) = run(FAST, 350, |n, tx, stop| goes_mute(if n == 0 { 2 } else { 100 }, tx, stop)).await;
        assert_eq!(starts, 2, "se reinicia una vez y ya no hace falta más");
        assert!(heard > 4, "solo llegaron {heard} anuncios");
    }

    #[tokio::test]
    async fn a_working_scan_is_left_alone() {
        assert_eq!(run(FAST, 400, |_, tx, stop| goes_mute(100, tx, stop)).await.0, 1);
    }

    #[tokio::test]
    async fn waits_longer_each_time_when_nothing_is_near() {
        // Reinicios a los 100, 300 y 700 ms, no cada 100
        assert_eq!(run(FAST, 900, |_, tx, stop| goes_mute(0, tx, stop)).await.0, 4);
    }

    #[tokio::test]
    async fn retries_after_an_error() {
        let (starts, _) = run(SilenceLimits::SCAN, 300, |n, tx, stop| async move {
            if n < 2 { Err("Bluetooth apagado".into()) } else { goes_mute(0, tx, stop).await }
        })
        .await;
        assert_eq!(starts, 3);
    }
}
