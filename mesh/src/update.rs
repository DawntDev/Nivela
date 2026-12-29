//! Tarea «actualizar» que un administrador lanza desde la app o la web.
//!
//! El servidor solo dice «actualízate». De dónde se descarga y qué se ejecuta lo decide el nodo: siempre la última
//! versión publicada en el repositorio de Nivela, a través del comando `nivela update` que dejó el instalador
//! (que comprueba la suma SHA-256 antes de sustituir nada).

use std::path::PathBuf;
use std::time::Duration;

use serde::{Deserialize, Serialize};
use tokio::process::Command;
use tracing::{info, warn};

const DEFAULT_REPO: &str = "DawntDev/Nivela";

/// Tarea recibida en la respuesta de un heartbeat.
#[derive(Debug, Clone, Deserialize)]
pub struct MeshTask {
    pub id: String,
    #[serde(rename = "type")]
    pub kind: String,
}

/// Resultado que se manda en el siguiente heartbeat.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct TaskReport {
    pub id: String,
    pub status: &'static str,
    pub detail: &'static str,
}

/// Dónde está la CLI `nivela`, si este nodo se instaló con los scripts oficiales y puede actualizarse solo.
pub fn installed_cli() -> Option<PathBuf> {
    let exe = std::env::current_exe().ok()?;
    let dir = exe.parent()?;
    #[cfg(windows)]
    let cli = dir.join("nivela-cli.ps1");
    #[cfg(not(windows))]
    let cli = dir.join("nivela");
    // En Linux el servicio corre como root; ejecutado a mano no podría reemplazar el binario ni usar systemd-run
    #[cfg(target_os = "linux")]
    if dir != std::path::Path::new("/usr/local/bin") || !std::path::Path::new("/run/systemd/system").exists() || !is_root() {
        return None;
    }
    cli.is_file().then_some(cli)
}

#[cfg(target_os = "linux")]
fn is_root() -> bool {
    // SAFETY: geteuid no recibe argumentos y no puede fallar
    unsafe { libc::geteuid() == 0 }
}

/// Atiende la tarea. Si todo va bien el proceso muere al reiniciarse y no llega a devolver nada:
/// el servidor la da por hecha cuando el nodo vuelve con otra versión.
pub async fn run_task(task: MeshTask) -> TaskReport {
    let report = |status, detail| TaskReport { id: task.id.clone(), status, detail };
    if task.kind != "update" {
        return report("failed", "not_supported");
    }
    let Some(cli) = installed_cli() else {
        return report("failed", "not_supported");
    };
    match latest_version().await {
        Err(e) => {
            warn!(error = %e, "could not check the latest Nivela Mesh release");
            return report("failed", "download");
        }
        Ok(latest) if !is_newer(&latest, env!("CARGO_PKG_VERSION")) => {
            info!(%latest, "already running the latest version");
            return report("done", "up_to_date");
        }
        Ok(latest) => info!(%latest, "updating Nivela Mesh"),
    }
    match updater(&cli).status().await {
        Ok(st) if st.success() => report("done", ""),
        Ok(st) => {
            warn!(status = %st, "`nivela update` failed; this version keeps running");
            report("failed", "installer")
        }
        Err(e) => {
            warn!(error = %e, "could not launch `nivela update`");
            report("failed", "installer")
        }
    }
}

/// El actualizador reinicia este servicio, así que tiene que vivir fuera de él para no morir a medias.
#[cfg(target_os = "linux")]
fn updater(cli: &std::path::Path) -> Command {
    let mut cmd = Command::new("systemd-run");
    cmd.args(["--quiet", "--wait", "--collect", "--unit=nivela-mesh-update"]).arg(cli).arg("update");
    cmd
}

#[cfg(all(unix, not(target_os = "linux")))]
fn updater(cli: &std::path::Path) -> Command {
    let mut cmd = Command::new(cli);
    cmd.arg("update").process_group(0).stdin(std::process::Stdio::null());
    cmd
}

#[cfg(windows)]
fn updater(cli: &std::path::Path) -> Command {
    const CREATE_NEW_PROCESS_GROUP: u32 = 0x0000_0200;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let mut cmd = Command::new("powershell.exe");
    cmd.args(["-NoProfile", "-ExecutionPolicy", "Bypass", "-File"])
        .arg(cli)
        .arg("update")
        .stdin(std::process::Stdio::null())
        .creation_flags(CREATE_NEW_PROCESS_GROUP | CREATE_NO_WINDOW);
    cmd
}

async fn latest_version() -> Result<String, String> {
    #[derive(Deserialize)]
    struct Release {
        tag_name: String,
        #[serde(default)]
        draft: bool,
        #[serde(default)]
        prerelease: bool,
    }
    let repo = std::env::var("NIVELA_GITHUB_REPO").ok().filter(|r| !r.is_empty()).unwrap_or_else(|| DEFAULT_REPO.into());
    let releases: Vec<Release> = reqwest::Client::builder()
        .timeout(Duration::from_secs(20))
        .user_agent("nivela-mesh")
        .build()
        .map_err(|e| e.to_string())?
        .get(format!("https://api.github.com/repos/{repo}/releases?per_page=30"))
        .send()
        .await
        .and_then(|r| r.error_for_status())
        .map_err(|e| e.to_string())?
        .json()
        .await
        .map_err(|e| e.to_string())?;
    releases
        .into_iter()
        .filter(|r| !r.draft && !r.prerelease)
        .find_map(|r| r.tag_name.strip_prefix("mesh-v").map(str::to_string))
        .ok_or_else(|| "no mesh-v* release found".into())
}

fn is_newer(candidate: &str, current: &str) -> bool {
    let parse = |v: &str| -> Option<Vec<u32>> { v.split('.').map(|p| p.parse().ok()).collect() };
    matches!((parse(candidate), parse(current)), (Some(a), Some(b)) if a > b)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compares_versions_as_numbers() {
        assert!(is_newer("0.10.0", "0.9.9"));
        assert!(!is_newer("0.2.1", "0.2.1"));
        assert!(!is_newer("0.2.0", "0.2.1"));
        assert!(!is_newer("basura", "0.2.1"));
    }

    #[tokio::test]
    async fn unknown_tasks_are_refused() {
        let r = run_task(MeshTask { id: "t".into(), kind: "shell".into() }).await;
        assert_eq!((r.status, r.detail), ("failed", "not_supported"));
    }
}
