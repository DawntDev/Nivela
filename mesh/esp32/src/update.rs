//! Actualización pedida desde el panel. Descarga la última versión de GitHub, comprueba su suma y la escribe en el hueco
//! libre. La nueva se queda solo si logra hablar con el servidor; si no, vuelve la anterior.

use std::fs;
use std::io::{BufReader, Read};
use std::time::Duration;

use anyhow::{ensure, Context};
use esp_idf_svc::ota::{EspOta, SlotState};
use log::{info, warn};
use nivela_core::mesh::release::{is_newer, latest_version, sha256_for};
use nivela_core::mesh::hex;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

use crate::net::download;

const REPO: &str = "DawntDev/Nivela";
const ASSET: &str = "nivela-mesh-esp32.bin";
const VERSION: &str = env!("CARGO_PKG_VERSION");
/// Tiempo que tiene una versión nueva para hablar con el servidor.
pub const TRIAL: Duration = Duration::from_secs(5 * 60);

#[derive(Deserialize)]
pub struct Task {
    pub id: String,
    #[serde(rename = "type")]
    pub kind: String,
}

/// Resultado para el siguiente pulso, como el de los demás nodos.
#[derive(Serialize)]
pub struct Report {
    id: String,
    status: &'static str,
    detail: &'static str,
    log: String,
}

/// Si sale bien la placa se reinicia y no vuelve de aquí: el servidor la da por hecha al ver la versión nueva.
pub fn run(task: Task, journal: &str) -> Report {
    let report = |status, detail, log| Report { id: task.id.clone(), status, detail, log };
    if task.kind != "update" {
        return report("failed", "not_supported", String::new());
    }
    match install() {
        Ok(None) => report("done", "up_to_date", String::new()),
        Ok(Some(version)) => {
            info!("version {version} is ready; restarting");
            let _ = fs::write(journal, format!("{} {version}", task.id));
            esp_idf_svc::hal::reset::restart()
        }
        Err(e) => {
            warn!("could not update: {e:#}");
            report("failed", "download", format!("{e:#}"))
        }
    }
}

fn install() -> anyhow::Result<Option<String>> {
    let list = format!("https://api.github.com/repos/{REPO}/releases?per_page=30");
    let version = download(&list, |body| Ok(latest_version(BufReader::new(body))?))?.context("no published versions")?;
    if !is_newer(&version, VERSION) {
        return Ok(None);
    }
    info!("downloading version {version}");
    let base = format!("https://github.com/{REPO}/releases/download/mesh-v{version}");
    let mut sums = String::new();
    download(&format!("{base}/SHA256SUMS.txt"), |body| Ok(body.take(16 * 1024).read_to_string(&mut sums)?))?;
    let expected = sha256_for(&sums, ASSET).with_context(|| format!("version {version} does not include {ASSET}"))?;

    let mut ota = EspOta::new()?;
    let mut slot = ota.initiate_update()?;
    let written = download(&format!("{base}/{ASSET}"), |body| {
        let (mut sum, mut buffer) = (Sha256::new(), vec![0; 4096]);
        loop {
            match body.read(&mut buffer)? {
                0 => break,
                n => {
                    sum.update(&buffer[..n]);
                    slot.write(&buffer[..n])?;
                }
            }
        }
        ensure!(hex(&sum.finalize()) == expected, "{ASSET} does not match its SHA-256 checksum");
        Ok(())
    });
    if let Err(e) = written {
        let _ = slot.abort();
        return Err(e);
    }
    slot.finish()?.activate()?;
    Ok(Some(version))
}

/// Una versión recién instalada que todavía no ha demostrado que funciona.
pub fn on_trial() -> bool {
    EspOta::new().and_then(|ota| ota.get_running_slot()).is_ok_and(|slot| slot.state == SlotState::Unverified)
}

pub fn accept(journal: &str) {
    match EspOta::new().and_then(|mut ota| ota.mark_running_slot_valid()) {
        Ok(()) => info!("version {VERSION} works: keeping it"),
        Err(e) => warn!("could not confirm this version: {e}"),
    }
    let _ = fs::remove_file(journal);
}

pub fn go_back() -> ! {
    warn!("version {VERSION} could not reach the server: going back to the previous one");
    if let Ok(mut ota) = EspOta::new() {
        ota.mark_running_slot_invalid_and_reboot();
    }
    esp_idf_svc::hal::reset::restart()
}

/// Al arrancar: la actualización que no salió adelante, para contarla en el panel.
pub fn take_failed(journal: &str) -> Option<Report> {
    let text = fs::read_to_string(journal).ok()?;
    let (id, version) = text.trim().split_once(' ')?;
    if version == VERSION {
        return None;
    }
    let _ = fs::remove_file(journal);
    let log = format!("Version {version} could not reach the server, so the board went back to {VERSION}.");
    Some(Report { id: id.into(), status: "failed", detail: "installer", log })
}
