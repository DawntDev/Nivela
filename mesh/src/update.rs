//! Actualización automática, configuración local y CLI unificada para Windows, Linux y macOS
//! (`nivela status | log | capture | start | stop | restart | update | deactivate`).
//!
//! Integrar toda la CLI y la actualización en el propio binario evita mantener tres scripts distintos (PowerShell +
//! bash Linux + bash macOS) y elimina en Windows los scripts `.ps1`/`.vbs` que disparan falsos positivos en antivirus.

use std::collections::HashMap;
use std::fs;
#[cfg(not(target_os = "linux"))]
use std::fs::File;
#[cfg(not(target_os = "linux"))]
use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::time::Duration;

use chrono::{DateTime, Local, Utc};
use serde::{Deserialize, Serialize};
use tokio::process::Command;
use tracing::{info, warn};

#[cfg(not(target_os = "linux"))]
use crate::daemon::{self, DaemonState};

const DEFAULT_REPO: &str = "DawntDev/Nivela";
#[cfg(windows)]
const DEFAULT_TASK_NAME: &str = "NivelaMeshNode";
#[cfg(target_os = "linux")]
const LINUX_ENV_FILE: &str = "/etc/nivela-mesh.env";
#[cfg(target_os = "linux")]
const LINUX_SERVICE_FILE: &str = "/etc/systemd/system/nivela-mesh.service";
#[cfg(target_os = "linux")]
const LINUX_STATS_FILE: &str = "/run/nivela-mesh/network";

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
    /// Lo que escribió el actualizador, para saber por qué falló sin ir hasta el equipo.
    #[serde(skip_serializing_if = "String::is_empty")]
    pub log: String,
}

const TASK_LOG_CHARS: usize = 2_000;

/// Registro de la actualización pedida desde el servidor. Vive en disco porque el actualizador detiene al nodo: si vuelve
/// con la misma versión, todavía puede contar qué pasó.
#[derive(Debug, Clone)]
pub struct UpdateJournal {
    log: PathBuf,
    task: PathBuf,
}

impl UpdateJournal {
    pub fn new(dir: &Path) -> Self {
        Self { log: dir.join("update.log"), task: dir.join("update-task") }
    }

    fn begin(&self, task_id: &str) -> std::io::Result<fs::File> {
        let log = fs::File::create(&self.log)?;
        fs::write(&self.task, task_id)?;
        Ok(log)
    }

    fn finish(&self) -> String {
        let _ = fs::remove_file(&self.task);
        self.read_log()
    }

    fn read_log(&self) -> String {
        let raw = fs::read(&self.log).unwrap_or_default();
        shareable_log(&String::from_utf8_lossy(&raw), &home_dir())
    }

    /// Al arrancar: la actualización que dejó a medias el nodo anterior. Si sí cambió de versión, el servidor la da por
    /// hecha y no mira este resultado.
    pub fn take_interrupted(&self) -> Option<TaskReport> {
        let id = fs::read_to_string(&self.task).ok()?.trim().to_string();
        let log = self.finish();
        (!id.is_empty()).then_some(TaskReport { id, status: "failed", detail: "installer", log })
    }
}

fn home_dir() -> String {
    std::env::var(if cfg!(windows) { "USERPROFILE" } else { "HOME" }).unwrap_or_default()
}

/// El final del texto, que es donde está el error, y sin la carpeta personal, que lleva el nombre del usuario.
fn shareable_log(text: &str, home: &str) -> String {
    let text = if home.len() > 3 { text.replace(home, "~") } else { text.to_string() };
    let text = text.trim();
    let skip = text.chars().count().saturating_sub(TASK_LOG_CHARS);
    text.chars().skip(skip).collect()
}

/// Configuración persistida por el instalador (`config.json` en Windows, `.env` en Linux/macOS).
#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NodeConfig {
    #[serde(default)]
    pub server: String,
    #[serde(default)]
    pub token: String,
    #[serde(default)]
    pub node_id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub room: String,
    #[serde(default)]
    pub repo: String,
    #[serde(default)]
    pub watch_sensors: Vec<String>,
    #[serde(default)]
    pub relay_addr: Option<String>,
    #[serde(default)]
    pub relay_key: String,
    #[serde(default)]
    pub spool_path: Option<PathBuf>,
    #[serde(default)]
    pub stats_path: Option<PathBuf>,
    #[serde(default)]
    pub log_path: Option<PathBuf>,
    #[allow(dead_code)]
    #[serde(default)]
    pub task_name: String,
    #[serde(default)]
    pub heartbeat_secs: Option<u64>,
}

impl NodeConfig {
    pub fn load(path: &Path) -> Result<Self, String> {
        let raw = fs::read_to_string(path).map_err(|e| format!("no se pudo leer {}: {e}", path.display()))?;
        let trimmed = raw.trim_start_matches('\u{feff}');
        if path.extension().and_then(|s| s.to_str()).is_some_and(|e| e.eq_ignore_ascii_case("json"))
            || trimmed.trim_start().starts_with('{')
        {
            serde_json::from_str(trimmed).map_err(|e| format!("configuración inválida en {}: {e}", path.display()))
        } else {
            Ok(Self::from_env_text(trimmed))
        }
    }

    pub fn from_env_text(text: &str) -> Self {
        let mut cfg = Self::default();
        for line in text.lines() {
            let line = line.trim();
            if line.is_empty() || line.starts_with('#') {
                continue;
            }
            let Some((k, v)) = line.split_once('=') else { continue };
            let v = v.trim().trim_matches('"').to_string();
            match k.trim() {
                "NIVELA_SERVER" => cfg.server = v,
                "NIVELA_API_SECRET" => cfg.token = v,
                "NIVELA_NODE_ID" => cfg.node_id = v,
                "NIVELA_NODE_NAME" => cfg.name = v,
                "NIVELA_ROOM" => cfg.room = v,
                "NIVELA_GITHUB_REPO" => cfg.repo = v,
                "NIVELA_WATCH_SENSORS" => {
                    cfg.watch_sensors = v.split(',').map(|s| s.trim().to_string()).filter(|s| !s.is_empty()).collect();
                }
                "NIVELA_RELAY_ADDR" if !v.is_empty() => cfg.relay_addr = Some(v),
                "NIVELA_RELAY_KEY" => cfg.relay_key = v,
                "NIVELA_SPOOL_PATH" if !v.is_empty() => cfg.spool_path = Some(PathBuf::from(v)),
                "NIVELA_STATS_PATH" if !v.is_empty() => cfg.stats_path = Some(PathBuf::from(v)),
                "NIVELA_LOG_FILE" if !v.is_empty() => cfg.log_path = Some(PathBuf::from(v)),
                "NIVELA_HEARTBEAT_SECS" => cfg.heartbeat_secs = v.parse().ok(),
                _ => {}
            }
        }
        cfg
    }

    #[cfg(windows)]
    pub fn effective_task_name(&self) -> &str {
        if self.task_name.trim().is_empty() { DEFAULT_TASK_NAME } else { self.task_name.trim() }
    }

    pub fn effective_repo(&self) -> String {
        if !self.repo.trim().is_empty() {
            return self.repo.trim().to_string();
        }
        std::env::var("NIVELA_GITHUB_REPO")
            .ok()
            .filter(|r| !r.trim().is_empty())
            .unwrap_or_else(|| DEFAULT_REPO.to_string())
    }
}

#[cfg(not(target_os = "linux"))]
pub fn exe_dir() -> Result<PathBuf, String> {
    let exe = std::env::current_exe().map_err(|e| format!("no se pudo ubicar el binario: {e}"))?;
    exe.parent().map(Path::to_path_buf).ok_or_else(|| "carpeta del binario no disponible".into())
}

#[cfg(target_os = "macos")]
fn macos_data_dir() -> PathBuf {
    let home = std::env::var("HOME").unwrap_or_default();
    PathBuf::from(home).join("Library/Application Support/NivelaMesh")
}

#[cfg(target_os = "macos")]
fn macos_plist_path() -> PathBuf {
    let home = std::env::var("HOME").unwrap_or_default();
    PathBuf::from(home).join("Library/LaunchAgents/dev.dawnt.nivela-mesh.plist")
}

pub fn default_config_path() -> Result<PathBuf, String> {
    #[cfg(windows)]
    {
        Ok(exe_dir()?.join("config.json"))
    }
    #[cfg(target_os = "linux")]
    {
        Ok(PathBuf::from(LINUX_ENV_FILE))
    }
    #[cfg(target_os = "macos")]
    {
        Ok(macos_data_dir().join("config.env"))
    }
    #[cfg(not(any(windows, target_os = "linux", target_os = "macos")))]
    {
        Ok(exe_dir()?.join("config.json"))
    }
}

/// Carpeta donde el nodo deja su marca de que está corriendo.
#[cfg(not(target_os = "linux"))]
pub fn daemon_dir() -> Option<PathBuf> {
    #[cfg(target_os = "macos")]
    {
        Some(macos_data_dir())
    }
    #[cfg(not(target_os = "macos"))]
    {
        exe_dir().ok()
    }
}

fn default_stats_path(cfg: &NodeConfig) -> PathBuf {
    if let Some(ref p) = cfg.stats_path {
        return p.clone();
    }
    #[cfg(target_os = "linux")]
    {
        PathBuf::from(LINUX_STATS_FILE)
    }
    #[cfg(target_os = "macos")]
    {
        macos_data_dir().join("network")
    }
    #[cfg(not(any(target_os = "linux", target_os = "macos")))]
    {
        exe_dir().unwrap_or_else(|_| PathBuf::from(".")).join("network")
    }
}

/// Nombres para el programa anterior en Windows: el primero puede seguir en uso por una consola con `nivela log -f`.
fn previous_binaries(exe: &Path) -> impl Iterator<Item = PathBuf> + '_ {
    ["old", "old1", "old2", "old3"].into_iter().map(|ext| PathBuf::from(format!("{}.{ext}", exe.display())))
}

/// Elimina los binarios anteriores que dejó una autoactualización en Windows (`nivela-mesh.exe.old`).
pub fn cleanup_previous_binary() {
    if let Ok(exe) = std::env::current_exe() {
        for old in previous_binaries(&exe).filter(|p| p.is_file()) {
            let _ = fs::remove_file(old);
        }
    }
}

/// El programa que corre como nodo, aunque se haya llamado por el enlace `nivela`: en macOS, `current_exe` devuelve el
/// enlace, y al actualizar se cambiaría el enlace en vez del programa.
#[cfg(unix)]
fn node_binary() -> std::io::Result<PathBuf> {
    let exe = std::env::current_exe()?.canonicalize()?;
    Ok(node_binary_for(&exe))
}

#[cfg(unix)]
fn node_binary_for(exe: &Path) -> PathBuf {
    if exe.file_name().is_some_and(|n| n == "nivela") { exe.with_file_name("nivela-mesh") } else { exe.to_path_buf() }
}

/// La 0.2.2 podía convertir el enlace `nivela` en una copia suelta del programa.
#[cfg(unix)]
fn cli_link_is_broken(node: &Path) -> bool {
    fs::symlink_metadata(node.with_file_name("nivela")).is_ok_and(|m| m.is_file())
}

#[cfg(unix)]
fn repair_cli_link(node: &Path) -> std::io::Result<()> {
    let link = node.with_file_name("nivela");
    let next = node.with_file_name("nivela.new");
    let _ = fs::remove_file(&next);
    std::os::unix::fs::symlink(node, &next)?;
    fs::rename(&next, &link)
}

/// Dónde está la CLI `nivela`, si este nodo se instaló con los scripts oficiales y puede actualizarse solo.
pub fn installed_cli() -> Option<PathBuf> {
    let exe = std::env::current_exe().ok()?;
    let dir = exe.parent()?;
    #[cfg(windows)]
    let cli = if dir.join("config.json").is_file() { exe } else { return None };
    #[cfg(target_os = "linux")]
    let cli = {
        if dir != Path::new("/usr/local/bin")
            || !Path::new("/run/systemd/system").exists()
            || !is_root()
            || !dir.join("nivela").exists()
        {
            return None;
        }
        exe
    };
    #[cfg(all(unix, not(target_os = "linux")))]
    let cli = {
        if !dir.join("nivela").exists() {
            return None;
        }
        exe
    };
    cli.is_file().then_some(cli)
}

#[cfg(target_os = "linux")]
fn is_root() -> bool {
    // SAFETY: geteuid no recibe argumentos y no puede fallar
    unsafe { libc::geteuid() == 0 }
}

/// Atiende la tarea. Si todo va bien el proceso muere al reiniciarse y no llega a devolver nada:
/// el servidor la da por hecha cuando el nodo vuelve con otra versión.
pub async fn run_task(task: MeshTask, journal: Option<UpdateJournal>) -> TaskReport {
    let report = |status, detail, log: String| TaskReport { id: task.id.clone(), status, detail, log };
    if task.kind != "update" {
        return report("failed", "not_supported", String::new());
    }
    let Some(cli) = installed_cli() else {
        return report("failed", "not_supported", String::new());
    };
    let repo = std::env::var("NIVELA_GITHUB_REPO")
        .ok()
        .filter(|r| !r.is_empty())
        .unwrap_or_else(|| DEFAULT_REPO.into());
    match latest_release_tag(&repo).await {
        Err(e) => {
            warn!(error = %e, "could not check the latest Nivela Mesh release");
            return report("failed", "download", shareable_log(&format!("Error consultando GitHub: {e}"), &home_dir()));
        }
        Ok(tag) if !is_newer(tag.strip_prefix("mesh-v").unwrap_or(&tag), env!("CARGO_PKG_VERSION")) => {
            info!(%tag, "already running the latest version");
            return report("done", "up_to_date", String::new());
        }
        Ok(tag) => info!(%tag, "updating Nivela Mesh"),
    }
    let output = journal.as_ref().and_then(|j| match j.begin(&task.id) {
        Ok(file) => Some(file),
        Err(e) => {
            warn!(error = %e, "could not save the update log");
            None
        }
    });
    let result = run_updater(updater(&cli), output).await;
    let log = journal.map(|j| j.finish()).unwrap_or_default();
    match result {
        Ok(st) if st.success() => report("done", "", String::new()),
        Ok(st) => {
            warn!(status = %st, %log, "`nivela update` failed; this version keeps running");
            report("failed", "installer", format!("{log}\nEl actualizador terminó con error ({st}).").trim().to_string())
        }
        Err(e) => {
            warn!(error = %e, "could not launch `nivela update`");
            report("failed", "installer", format!("No se pudo abrir el actualizador: {e}"))
        }
    }
}

/// La salida va a un archivo, nunca heredada ni por tubería. En Windows el nodo soltó su consola, y heredar esa salida
/// impide que el actualizador arranque; una tubería se rompería en cuanto el actualizador detiene al nodo.
async fn run_updater(mut cmd: Command, output: Option<fs::File>) -> std::io::Result<std::process::ExitStatus> {
    use std::process::Stdio;
    let (out, err) = match output {
        Some(file) => (Stdio::from(file.try_clone()?), Stdio::from(file)),
        None => (Stdio::null(), Stdio::null()),
    };
    cmd.stdin(Stdio::null()).stdout(out).stderr(err).status().await
}

/// El actualizador reinicia este servicio, así que tiene que vivir fuera de él para no morir a medias.
#[cfg(target_os = "linux")]
fn updater(cli: &Path) -> Command {
    let mut cmd = Command::new("systemd-run");
    cmd.args(["--quiet", "--wait", "--collect", "--pipe", "--unit=nivela-mesh-update"]).arg(cli).arg("update");
    cmd
}

#[cfg(all(unix, not(target_os = "linux")))]
fn updater(cli: &Path) -> Command {
    let mut cmd = Command::new(cli);
    cmd.arg("update").process_group(0);
    cmd
}

#[cfg(windows)]
fn updater(cli: &Path) -> Command {
    const CREATE_NEW_PROCESS_GROUP: u32 = 0x0000_0200;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let mut cmd = Command::new(cli);
    cmd.arg("update").creation_flags(CREATE_NEW_PROCESS_GROUP | CREATE_NO_WINDOW);
    cmd
}

fn github_client() -> Result<reqwest::Client, String> {
    reqwest::Client::builder()
        .timeout(Duration::from_secs(60))
        .user_agent(format!("nivela-mesh/{}", env!("CARGO_PKG_VERSION")))
        .build()
        .map_err(|e| e.to_string())
}

async fn latest_release_tag(repo: &str) -> Result<String, String> {
    #[derive(Deserialize)]
    struct Release {
        tag_name: String,
        #[serde(default)]
        draft: bool,
        #[serde(default)]
        prerelease: bool,
    }
    let releases: Vec<Release> = github_client()?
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
        .filter(|r| !r.draft && !r.prerelease && r.tag_name.starts_with("mesh-v"))
        .map(|r| r.tag_name)
        .next()
        .ok_or_else(|| "no se encontró ninguna versión mesh-v* en GitHub".into())
}

fn is_newer(candidate: &str, current: &str) -> bool {
    let parse = |v: &str| -> Option<Vec<u32>> { v.split('.').map(|p| p.parse().ok()).collect() };
    matches!((parse(candidate), parse(current)), (Some(a), Some(b)) if a > b)
}

fn expected_asset_name() -> Option<&'static str> {
    match (std::env::consts::OS, std::env::consts::ARCH) {
        ("windows", "x86_64") => Some("nivela-mesh-windows-x86_64.exe"),
        ("linux", "x86_64") => Some("nivela-mesh-linux-x86_64"),
        ("linux", "aarch64") => Some("nivela-mesh-linux-aarch64"),
        ("macos", "aarch64") => Some("nivela-mesh-macos-arm64"),
        ("macos", "x86_64") => Some("nivela-mesh-macos-x86_64"),
        _ => None,
    }
}

/// SHA-256 estándar (FIPS 180-4) en Rust puro para comprobar `SHA256SUMS.txt` sin añadir dependencias.
pub fn sha256_hex(data: &[u8]) -> String {
    const K: [u32; 64] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
    ];
    let mut h: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
    ];
    let bit_len = (data.len() as u64).wrapping_mul(8);
    let mut buf = Vec::with_capacity(((data.len() + 9 + 63) / 64) * 64);
    buf.extend_from_slice(data);
    buf.push(0x80);
    while (buf.len() % 64) != 56 {
        buf.push(0);
    }
    buf.extend_from_slice(&bit_len.to_be_bytes());

    let mut w = [0u32; 64];
    for chunk in buf.chunks_exact(64) {
        for (i, slot) in w[..16].iter_mut().enumerate() {
            let b = &chunk[i * 4..i * 4 + 4];
            *slot = u32::from_be_bytes([b[0], b[1], b[2], b[3]]);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16].wrapping_add(s0).wrapping_add(w[i - 7]).wrapping_add(s1);
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut hh] = h;
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let temp1 = hh.wrapping_add(s1).wrapping_add(ch).wrapping_add(K[i]).wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let temp2 = s0.wrapping_add(maj);
            hh = g;
            g = f;
            f = e;
            e = d.wrapping_add(temp1);
            d = c;
            c = b;
            b = a;
            a = temp1.wrapping_add(temp2);
        }
        for (dst, add) in h.iter_mut().zip([a, b, c, d, e, f, g, hh]) {
            *dst = dst.wrapping_add(add);
        }
    }
    h.iter().map(|v| format!("{v:08x}")).collect()
}

fn find_sha256_for_asset(sums_text: &str, asset: &str) -> Option<String> {
    for line in sums_text.lines() {
        let mut parts = line.split_whitespace();
        let Some(hash) = parts.next() else { continue };
        let Some(name) = parts.next() else { continue };
        if name.trim_start_matches('*') == asset {
            return Some(hash.to_ascii_lowercase());
        }
    }
    None
}

fn read_network_stats(stats_path: &Path) -> HashMap<String, String> {
    let mut map = HashMap::new();
    let Ok(raw) = fs::read_to_string(stats_path) else {
        return map;
    };
    for line in raw.lines() {
        if let Some((k, v)) = line.split_once('=') {
            map.insert(k.trim().to_string(), v.trim().to_string());
        }
    }
    map
}

fn format_bytes(mut bytes: f64) -> String {
    let units = ["B", "KB", "MB", "GB", "TB"];
    let mut i = 0;
    while bytes >= 1024.0 && i < units.len() - 1 {
        bytes /= 1024.0;
        i += 1;
    }
    if i == 0 { format!("{bytes:.0} B") } else { format!("{bytes:.1} {}", units[i]) }
}

fn format_age(sec: i64) -> String {
    let sec = sec.max(0);
    if sec < 60 {
        format!("hace {sec} s")
    } else if sec < 3600 {
        format!("hace {} min", sec / 60)
    } else {
        format!("hace {} h", sec / 3600)
    }
}

fn format_signal(rssi: i64) -> String {
    let label = if rssi >= -60 {
        "excelente"
    } else if rssi >= -75 {
        "buena"
    } else {
        "débil"
    };
    format!("{rssi} dBm · {label}")
}

/// PID del nodo en segundo plano. Nunca el de otra consola con `nivela log -f` o `nivela capture`.
#[cfg(target_os = "linux")]
async fn daemon_pid() -> Option<u32> {
    let out = Command::new("systemctl")
        .args(["show", "-p", "MainPID", "--value", "nivela-mesh.service"])
        .output()
        .await
        .ok()?;
    String::from_utf8_lossy(&out.stdout).trim().parse().ok().filter(|&pid| pid > 0)
}

#[cfg(not(target_os = "linux"))]
async fn daemon_pid() -> Option<u32> {
    match daemon::state(&daemon_dir()?) {
        DaemonState::Running(pid) => Some(pid),
        DaemonState::Stopped => None,
        DaemonState::Untracked => untracked_daemon_pid().await,
    }
}

/// Solo para un nodo 0.2.2 o anterior que siga corriendo: esas versiones no dejaban ninguna marca.
#[cfg(windows)]
async fn untracked_daemon_pid() -> Option<u32> {
    let my_pid = std::process::id();
    let out = Command::new("tasklist.exe")
        .args(["/FI", "IMAGENAME eq nivela-mesh.exe", "/NH", "/FO", "CSV"])
        .output()
        .await
        .ok()?;
    String::from_utf8_lossy(&out.stdout)
        .lines()
        .filter_map(|line| {
            let mut cols = line.split(',').map(|s| s.trim().trim_matches('"'));
            cols.next().filter(|name| name.eq_ignore_ascii_case("nivela-mesh.exe"))?;
            cols.next()?.parse().ok()
        })
        .find(|&pid| pid != my_pid)
}

#[cfg(all(unix, not(target_os = "linux")))]
async fn untracked_daemon_pid() -> Option<u32> {
    let my_pid = std::process::id();
    let out = Command::new("pgrep").args(["-x", "nivela-mesh"]).output().await.ok()?;
    String::from_utf8_lossy(&out.stdout).lines().filter_map(|l| l.trim().parse().ok()).find(|&pid| pid != my_pid)
}

/// Espera a que haya un nodo distinto de `before` y comprueba que siga vivo unos segundos después.
async fn wait_until_running(before: Option<u32>, limit: Duration) -> Option<u32> {
    let deadline = tokio::time::Instant::now() + limit;
    loop {
        if let Some(pid) = daemon_pid().await.filter(|&pid| Some(pid) != before) {
            tokio::time::sleep(Duration::from_secs(3)).await;
            return daemon_pid().await.filter(|&now| now == pid);
        }
        if tokio::time::Instant::now() >= deadline {
            return None;
        }
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
}

#[cfg(not(target_os = "linux"))]
async fn wait_until_stopped() -> bool {
    for _ in 0..40 {
        if daemon_pid().await.is_none() {
            return true;
        }
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
    false
}

const START_LIMIT: Duration = Duration::from_secs(12);

fn report_running(pid: Option<u32>, done: &str) -> i32 {
    match pid {
        Some(pid) => {
            println!("Nivela Mesh {done} (PID {pid}).");
            0
        }
        None => {
            eprintln!("Nivela Mesh no arrancó. Mira el motivo con: nivela log");
            1
        }
    }
}

pub async fn run_status() -> i32 {
    let Ok(cfg_path) = default_config_path() else {
        eprintln!("No se pudo ubicar la configuración.");
        return 1;
    };
    let cfg = match NodeConfig::load(&cfg_path) {
        Ok(c) => c,
        Err(e) => {
            #[cfg(target_os = "linux")]
            if !is_root() {
                eprintln!("No se pudo leer {LINUX_ENV_FILE}. Prueba con: sudo nivela status");
                return 1;
            }
            eprintln!("Nivela Mesh no está configurado en este equipo ({e}).");
            return 1;
        }
    };
    let stats_path = default_stats_path(&cfg);
    let net = read_network_stats(&stats_path);
    let stats_pid = net.get("pid").and_then(|v| v.parse::<u32>().ok());
    let running_pid = daemon_pid().await;

    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct RemoteNode {
        node_id: String,
        last_seen_ms: Option<i64>,
        version: Option<String>,
        last_sensor_id: Option<String>,
        last_rssi: Option<i64>,
        entries_relayed: Option<i64>,
        entries_ingested: Option<i64>,
    }

    let server = cfg.server.trim_end_matches('/');
    let mut remote: Option<RemoteNode> = None;
    let mut server_err: Option<String> = None;
    if !server.is_empty() {
        let client = reqwest::Client::builder()
            .timeout(Duration::from_secs(8))
            .user_agent(format!("nivela-mesh/{}", env!("CARGO_PKG_VERSION")))
            .build();
        match client {
            Ok(http) => match http
                .get(format!("{server}/api/nivela/mesh/nodes"))
                .header("api-secret", &cfg.token)
                .send()
                .await
                .and_then(|r| r.error_for_status())
            {
                Ok(resp) => match resp.json::<Vec<RemoteNode>>().await {
                    Ok(nodes) => remote = nodes.into_iter().find(|n| n.node_id == cfg.node_id),
                    Err(e) => server_err = Some(e.to_string()),
                },
                Err(e) => server_err = Some(e.to_string()),
            },
            Err(e) => server_err = Some(e.to_string()),
        }
    }

    println!();
    println!("  nivela mesh status (v{})", env!("CARGO_PKG_VERSION"));
    println!("  ────────────────────────────────────────────");
    if let Some(ref n) = remote {
        let last_ms = n.last_seen_ms.unwrap_or(0);
        let age = (Utc::now().timestamp_millis() - last_ms) / 1000;
        if running_pid.is_some() && age <= 90 {
            println!("  ● En línea · llegó al servidor {}", format_age(age));
        } else if age <= 90 {
            println!("  ▲ Llegó al servidor {} (proceso local detenido)", format_age(age));
        } else {
            println!("  ▲ Sin pulso reciente · último {}", format_age(age));
        }
    } else if server_err.is_some() {
        println!("  ✗ Sin conexión con el servidor");
    } else if running_pid.is_some() {
        println!("  ▲ Corriendo · esperando el primer pulso en el servidor");
    } else {
        println!("  ✗ Detenido · nunca ha reportado al servidor");
    }

    println!();
    let label_name = if cfg.name.is_empty() { &cfg.node_id } else { &cfg.name };
    println!("  {:<12}{} ({})", "Nodo", label_name, cfg.node_id);
    if !cfg.room.is_empty() {
        println!("  {:<12}{}", "Habitación", cfg.room);
    }
    println!("  {:<12}{}", "Servidor", cfg.server);
    if let Some(pid) = running_pid {
        println!("  {:<12}✓ Corriendo (PID {pid})", "Proceso");
        if stats_pid == Some(pid) {
            let parse_f = |k: &str| net.get(k).and_then(|v| v.parse::<f64>().ok()).unwrap_or(0.0);
            // Un nodo 0.2.2 o anterior no los apunta
            if net.contains_key("cpu") {
                println!("  {:<12}{:.1} % de un núcleo", "CPU", parse_f("cpu"));
                println!("  {:<12}{}", "RAM", format_bytes(parse_f("ram")));
            }
            println!(
                "  {:<12}↑ {}/s  ↓ {}/s (media del último minuto)",
                "Red",
                format_bytes(parse_f("up_rate")),
                format_bytes(parse_f("down_rate"))
            );
            println!(
                "  {:<12}↑ {}  ↓ {} desde que arrancó",
                "",
                format_bytes(parse_f("up")),
                format_bytes(parse_f("down"))
            );
        } else {
            println!("  {:<12}Sin datos todavía", "Red");
        }
    } else {
        println!("  {:<12}✗ Detenido", "Proceso");
    }

    if let Some(ref n) = remote {
        if let Some(last_ms) = n.last_seen_ms {
            let age = (Utc::now().timestamp_millis() - last_ms) / 1000;
            let local_str = DateTime::from_timestamp_millis(last_ms)
                .map(|dt| dt.with_timezone(&Local).format("%Y-%m-%d %H:%M:%S").to_string())
                .unwrap_or_default();
            println!("  {:<12}{local_str} ({})", "Últ. pulso", format_age(age));
        }
        if let Some(ref v) = n.version {
            println!("  {:<12}{v}", "Versión");
        }
        if let Some(ref s) = n.last_sensor_id {
            let sig = n.last_rssi.map(|r| format!(" · {}", format_signal(r))).unwrap_or_default();
            println!("  {:<12}{s}{sig}", "Sensor");
        }
        if let Some(count) = n.entries_relayed.or(n.entries_ingested) {
            println!("  {:<12}{count} enviadas", "Lecturas");
        }
    } else if let Some(ref err) = server_err {
        println!("  {:<12}{err}", "Error");
    }

    let log_path = resolve_log_path(&cfg);
    if let Some(path) = log_path {
        if let Ok(content) = fs::read_to_string(&path) {
            if let Some(last) = content.lines().rev().find(|l| !l.trim().is_empty()) {
                println!();
                println!("  Último log");
                println!("  › {last}");
            }
        }
    }
    println!();
    0
}

fn resolve_log_path(cfg: &NodeConfig) -> Option<PathBuf> {
    if let Some(ref p) = cfg.log_path {
        return Some(p.clone());
    }
    #[cfg(windows)]
    {
        exe_dir().ok().map(|d| d.join("nivela-mesh.log"))
    }
    #[cfg(target_os = "macos")]
    {
        let data = macos_data_dir();
        let err = data.join("stderr.log");
        if err.is_file() { Some(err) } else { Some(data.join("stdout.log")) }
    }
    #[cfg(not(any(windows, target_os = "macos")))]
    {
        None
    }
}

pub async fn run_log(follow: bool, lines: usize) -> i32 {
    #[cfg(target_os = "linux")]
    {
        let mut cmd = Command::new("journalctl");
        cmd.args(["-u", "nivela-mesh", "--no-pager", "-n", &lines.to_string()]);
        if follow {
            cmd.arg("-f");
        }
        match cmd.status().await {
            Ok(st) if st.success() => return 0,
            Ok(st) => return st.code().unwrap_or(1),
            Err(e) => {
                eprintln!("No se pudo ejecutar journalctl: {e}");
                return 1;
            }
        }
    }

    #[cfg(not(target_os = "linux"))]
    {
        let cfg = default_config_path().ok().and_then(|p| NodeConfig::load(&p).ok()).unwrap_or_default();
        let Some(log_path) = resolve_log_path(&cfg) else {
            eprintln!("No se encontró archivo de log.");
            return 1;
        };
        if !log_path.is_file() {
            eprintln!("Todavía no hay logs en {}", log_path.display());
            return 1;
        }
        let Ok(content) = fs::read_to_string(&log_path) else {
            eprintln!("No se pudo leer {}", log_path.display());
            return 1;
        };
        let all: Vec<&str> = content.lines().collect();
        let start = all.len().saturating_sub(lines);
        for line in &all[start..] {
            println!("{line}");
        }
        if !follow {
            return 0;
        }
        let mut offset = content.len() as u64;
        loop {
            tokio::select! {
                _ = tokio::signal::ctrl_c() => break,
                _ = tokio::time::sleep(Duration::from_millis(250)) => {
                    if let Ok(mut f) = File::open(&log_path) {
                        if let Ok(meta) = f.metadata() {
                            if meta.len() < offset {
                                offset = 0;
                            }
                            if meta.len() > offset && f.seek(SeekFrom::Start(offset)).is_ok() {
                                let mut chunk = String::new();
                                if f.read_to_string(&mut chunk).is_ok() && !chunk.is_empty() {
                                    print!("{chunk}");
                                    offset = meta.len();
                                }
                            }
                        }
                    }
                }
            }
        }
        0
    }
}

/// Detiene solo el nodo: una consola abierta con `nivela log -f` sigue como estaba.
#[cfg(windows)]
async fn stop_daemon() -> bool {
    let Some(pid) = daemon_pid().await else { return true };
    let _ = Command::new("taskkill.exe")
        .args(["/F", "/PID", &pid.to_string()])
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .status()
        .await;
    wait_until_stopped().await
}

/// `launchctl load` y `unload` devuelven éxito aunque fallen, así que se usan las órdenes que sí avisan.
#[cfg(target_os = "macos")]
async fn launchctl(args: &[&str]) -> bool {
    Command::new("launchctl")
        .args(args)
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .status()
        .await
        .is_ok_and(|st| st.success())
}

#[cfg(target_os = "macos")]
fn launchd_domain() -> String {
    // SAFETY: getuid no recibe argumentos y no puede fallar
    format!("gui/{}", unsafe { libc::getuid() })
}

#[cfg(target_os = "macos")]
fn launchd_service() -> String {
    format!("{}/dev.dawnt.nivela-mesh", launchd_domain())
}

#[cfg(target_os = "macos")]
async fn stop_daemon() -> bool {
    let service = launchd_service();
    if launchctl(&["print", &service]).await && !launchctl(&["bootout", &service]).await {
        // `bootout` puede avisar de que sigue en curso: lo que cuenta es si el nodo se detuvo
        warn!("launchctl bootout did not finish cleanly");
    }
    wait_until_stopped().await
}

pub async fn run_start() -> i32 {
    #[cfg(target_os = "linux")]
    if !is_root() {
        eprintln!("Ejecuta con sudo: sudo nivela start");
        return 1;
    }
    if let Some(pid) = daemon_pid().await {
        println!("Nivela Mesh ya está corriendo (PID {pid}).");
        return 0;
    }
    #[cfg(windows)]
    {
        let Ok(cfg_path) = default_config_path() else {
            eprintln!("No se encontró config.json.");
            return 1;
        };
        let cfg = match NodeConfig::load(&cfg_path) {
            Ok(c) => c,
            Err(e) => {
                eprintln!("{e}");
                return 1;
            }
        };
        let dir = cfg_path.parent().unwrap_or_else(|| Path::new("."));
        let task_ok = Command::new("schtasks.exe")
            .args(["/Run", "/TN", cfg.effective_task_name()])
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .status()
            .await
            .map(|s| s.success())
            .unwrap_or(false);
        let mut pid = if task_ok { wait_until_running(None, START_LIMIT).await } else { None };
        // Windows puede aceptar la tarea sin lanzarla, por ejemplo si aún da por viva la anterior
        if pid.is_none() {
            let Ok(exe) = std::env::current_exe() else { return 1 };
            let log_path = cfg.log_path.unwrap_or_else(|| dir.join("nivela-mesh.log"));
            const CREATE_NEW_PROCESS_GROUP: u32 = 0x0000_0200;
            const CREATE_NO_WINDOW: u32 = 0x0800_0000;
            let _ = Command::new(&exe)
                .arg("--config")
                .arg(&cfg_path)
                .arg("--log-file")
                .arg(&log_path)
                .arg("--background")
                .stdin(std::process::Stdio::null())
                .stdout(std::process::Stdio::null())
                .stderr(std::process::Stdio::null())
                .creation_flags(CREATE_NEW_PROCESS_GROUP | CREATE_NO_WINDOW)
                .spawn();
            pid = wait_until_running(None, START_LIMIT).await;
        }
        report_running(pid, "iniciado")
    }
    #[cfg(target_os = "linux")]
    {
        let ok = Command::new("systemctl").args(["start", "nivela-mesh.service"]).status().await.is_ok_and(|s| s.success());
        let pid = if ok { wait_until_running(None, START_LIMIT).await } else { None };
        report_running(pid, "iniciado")
    }
    #[cfg(target_os = "macos")]
    {
        let service = launchd_service();
        let plist = macos_plist_path();
        let ok = if launchctl(&["print", &service]).await {
            launchctl(&["kickstart", &service]).await
        } else {
            launchctl(&["enable", &service]).await;
            launchctl(&["bootstrap", &launchd_domain(), &plist.to_string_lossy()]).await
        };
        let pid = if ok { wait_until_running(None, START_LIMIT).await } else { None };
        report_running(pid, "iniciado")
    }
    #[cfg(not(any(windows, target_os = "linux", target_os = "macos")))]
    {
        1
    }
}

pub async fn run_stop() -> i32 {
    #[cfg(target_os = "linux")]
    let stopped = {
        if !is_root() {
            eprintln!("Ejecuta con sudo: sudo nivela stop");
            return 1;
        }
        Command::new("systemctl").args(["stop", "nivela-mesh.service"]).status().await.is_ok_and(|s| s.success())
    };
    #[cfg(any(windows, target_os = "macos"))]
    let stopped = stop_daemon().await;
    #[cfg(not(any(windows, target_os = "linux", target_os = "macos")))]
    let stopped = false;

    if stopped {
        println!("Nivela Mesh detenido.");
        0
    } else {
        eprintln!("No se pudo detener Nivela Mesh.");
        1
    }
}

pub async fn run_restart() -> i32 {
    #[cfg(target_os = "linux")]
    {
        if !is_root() {
            eprintln!("Ejecuta con sudo: sudo nivela restart");
            return 1;
        }
        let before = daemon_pid().await;
        let ok =
            Command::new("systemctl").args(["restart", "nivela-mesh.service"]).status().await.is_ok_and(|s| s.success());
        let pid = if ok { wait_until_running(before, START_LIMIT).await } else { None };
        report_running(pid, "reiniciado")
    }
    #[cfg(target_os = "macos")]
    {
        let service = launchd_service();
        if !launchctl(&["print", &service]).await {
            return run_start().await;
        }
        let before = daemon_pid().await;
        let ok = launchctl(&["kickstart", "-k", &service]).await;
        let pid = if ok { wait_until_running(before, START_LIMIT).await } else { None };
        report_running(pid, "reiniciado")
    }
    #[cfg(not(any(target_os = "linux", target_os = "macos")))]
    {
        let code = run_stop().await;
        if code != 0 {
            return code;
        }
        run_start().await
    }
}

pub async fn run_update_cmd(force: bool) -> i32 {
    #[cfg(target_os = "linux")]
    if !is_root() {
        eprintln!("Ejecuta con sudo: sudo nivela update");
        return 1;
    }

    cleanup_previous_binary();
    let cfg = default_config_path().ok().and_then(|p| NodeConfig::load(&p).ok()).unwrap_or_default();
    let repo = cfg.effective_repo();
    let current = env!("CARGO_PKG_VERSION");
    println!("Actual: v{current}");

    let tag = match latest_release_tag(&repo).await {
        Ok(t) => t,
        Err(e) => {
            eprintln!("Error consultando GitHub: {e}");
            return 1;
        }
    };
    let candidate = tag.strip_prefix("mesh-v").unwrap_or(&tag);
    println!("Última: {tag}");
    #[cfg(unix)]
    let exe = node_binary();
    #[cfg(not(unix))]
    let exe = std::env::current_exe();
    let Ok(exe) = exe else {
        eprintln!("No se pudo ubicar el binario actual.");
        return 1;
    };
    #[cfg(unix)]
    let force = force || cli_link_is_broken(&exe);
    if !force && !is_newer(candidate, current) {
        println!("Ya estás en la última versión.");
        return 0;
    }
    let Some(asset) = expected_asset_name() else {
        eprintln!("Plataforma sin binario oficial para autoactualización.");
        return 1;
    };

    let client = match github_client() {
        Ok(c) => c,
        Err(e) => {
            eprintln!("{e}");
            return 1;
        }
    };
    let base = format!("https://github.com/{repo}/releases/download/{tag}");
    println!("Descargando y comprobando SHA-256...");
    let sums = match client.get(format!("{base}/SHA256SUMS.txt")).send().await.and_then(|r| r.error_for_status()) {
        Ok(r) => match r.text().await {
            Ok(t) => t,
            Err(e) => {
                eprintln!("Error leyendo SHA256SUMS.txt: {e}");
                return 1;
            }
        },
        Err(e) => {
            eprintln!("Error descargando SHA256SUMS.txt: {e}");
            return 1;
        }
    };
    let Some(expected_hash) = find_sha256_for_asset(&sums, asset) else {
        eprintln!("No se encontró {asset} en SHA256SUMS.txt.");
        return 1;
    };
    let bytes = match client.get(format!("{base}/{asset}")).send().await.and_then(|r| r.error_for_status()) {
        Ok(r) => match r.bytes().await {
            Ok(b) => b,
            Err(e) => {
                eprintln!("Error leyendo {asset}: {e}");
                return 1;
            }
        },
        Err(e) => {
            eprintln!("Error descargando {asset}: {e}");
            return 1;
        }
    };
    let actual_hash = sha256_hex(&bytes);
    if actual_hash != expected_hash {
        eprintln!("{asset} no coincide con su suma SHA-256. No se cambió nada.");
        return 1;
    }

    let new_path = PathBuf::from(format!("{}.new", exe.display()));
    if let Err(e) = fs::write(&new_path, &bytes) {
        eprintln!("No se pudo escribir {}: {e}", new_path.display());
        return 1;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(&new_path, fs::Permissions::from_mode(0o755));
        if let Err(e) = fs::rename(&new_path, &exe) {
            let _ = fs::remove_file(&new_path);
            eprintln!("No se pudo reemplazar {}: {e}", exe.display());
            return 1;
        }
        if cli_link_is_broken(&exe) {
            if let Err(e) = repair_cli_link(&exe) {
                eprintln!("No se pudo reparar el comando nivela: {e}");
            }
        }
        if run_restart().await != 0 {
            eprintln!("Se instaló {tag}, pero el nodo no quedó corriendo.");
            return 1;
        }
    }

    #[cfg(windows)]
    {
        if !stop_daemon().await {
            let _ = fs::remove_file(&new_path);
            eprintln!("No se pudo detener el nodo. Sigue instalada la versión anterior.");
            return 1;
        }
        let old_path = previous_binaries(&exe)
            .find(|p| !p.exists() || fs::remove_file(p).is_ok())
            .unwrap_or_else(|| PathBuf::from(format!("{}.old", exe.display())));
        let mut swapped = false;
        for _ in 0..20 {
            if fs::rename(&exe, &old_path).is_ok() {
                match fs::rename(&new_path, &exe) {
                    Ok(()) => {
                        swapped = true;
                        break;
                    }
                    Err(_) => {
                        let _ = fs::rename(&old_path, &exe);
                    }
                }
            }
            tokio::time::sleep(Duration::from_millis(500)).await;
        }
        if !swapped {
            let _ = fs::remove_file(&new_path);
            eprintln!("No se pudo reemplazar {}. Sigue instalada la versión anterior.", exe.display());
            run_start().await;
            return 1;
        }
        if run_start().await != 0 {
            eprintln!("Se instaló {tag}, pero el nodo no quedó corriendo.");
            return 1;
        }
    }

    println!("Actualizado correctamente a {tag}.");
    0
}

pub async fn run_deactivate() -> i32 {
    #[cfg(windows)]
    {
        let dir = match exe_dir() {
            Ok(d) => d,
            Err(e) => {
                eprintln!("{e}");
                return 1;
            }
        };
        let cfg = default_config_path().ok().and_then(|p| NodeConfig::load(&p).ok()).unwrap_or_default();
        if !stop_daemon().await {
            eprintln!("No se pudo detener el nodo. No se borró nada.");
            return 1;
        }
        println!("Proceso detenido.");

        let _ = Command::new("schtasks.exe")
            .args(["/Delete", "/TN", cfg.effective_task_name(), "/F"])
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .status()
            .await;
        if let Ok(appdata) = std::env::var("APPDATA") {
            let legacy_vbs = PathBuf::from(appdata)
                .join(r"Microsoft\Windows\Start Menu\Programs\Startup\NivelaMesh.vbs");
            let _ = fs::remove_file(legacy_vbs);
        }
        println!("Inicio automático eliminado.");

        for file in [
            "config.json",
            "spool.jsonl",
            "network",
            "nivela-mesh.log",
            "nivela.cmd",
            "nivela-mesh.exe.old",
            "node.lock",
            "node.pid",
            "update.log",
            "update-task",
            "run-hidden.vbs",
            "start-node.cmd",
            "nivela-cli.ps1",
        ] {
            let _ = fs::remove_file(dir.join(file));
        }
        println!("Configuración, datos y comando eliminados.");
        println!("Puedes borrar la carpeta {} si deseas quitar también el ejecutable.", dir.display());
        0
    }
    #[cfg(target_os = "linux")]
    {
        if !is_root() {
            eprintln!("Ejecuta con sudo: sudo nivela deactivate");
            return 1;
        }
        let _ = Command::new("systemctl").args(["disable", "--now", "nivela-mesh.service"]).status().await;
        let _ = fs::remove_file(LINUX_SERVICE_FILE);
        let _ = fs::remove_file(LINUX_ENV_FILE);
        let _ = fs::remove_dir_all("/var/lib/nivela-mesh");
        let _ = fs::remove_file("/usr/local/bin/nivela");
        let _ = fs::remove_file("/usr/local/bin/nivela-mesh");
        let _ = Command::new("systemctl").arg("daemon-reload").status().await;
        println!("Nivela Mesh desinstalado sin dejar rastro.");
        0
    }
    #[cfg(target_os = "macos")]
    {
        if !stop_daemon().await {
            eprintln!("No se pudo detener el nodo. No se borró nada.");
            return 1;
        }
        let _ = fs::remove_file(macos_plist_path());
        let _ = fs::remove_dir_all(macos_data_dir());
        if let Ok(dir) = exe_dir() {
            let _ = fs::remove_file(dir.join("nivela"));
            let _ = fs::remove_file(dir.join("nivela-mesh"));
        }
        println!("Nivela Mesh desinstalado sin dejar rastro.");
        0
    }
    #[cfg(not(any(windows, target_os = "linux", target_os = "macos")))]
    {
        1
    }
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

    #[test]
    fn the_shared_log_keeps_the_end_and_hides_the_home_folder() {
        let log = shareable_log("No se pudo escribir C:\\Users\\ana\\nodo.new\n", "C:\\Users\\ana");
        assert_eq!(log, "No se pudo escribir ~\\nodo.new");
        let long = format!("{}ñ final", "a".repeat(5_000));
        let log = shareable_log(&long, "");
        assert_eq!(log.chars().count(), TASK_LOG_CHARS);
        assert!(log.ends_with("ñ final"));
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn the_updater_output_survives_in_the_journal() {
        let dir = std::env::temp_dir().join(format!("nivela-journal-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let journal = UpdateJournal::new(&dir);
        assert_eq!(journal.take_interrupted(), None);

        let mut cmd = Command::new("sh");
        cmd.args(["-c", "echo Descargando; echo 'falló el disco' >&2; exit 1"]);
        let st = run_updater(cmd, Some(journal.begin("t1").unwrap())).await.unwrap();
        assert_eq!(st.code(), Some(1));

        // El nodo murió antes de contarlo: lo cuenta el siguiente, una sola vez
        let report = journal.take_interrupted().unwrap();
        assert_eq!((report.id.as_str(), report.status), ("t1", "failed"));
        assert_eq!(report.log, "Descargando\nfalló el disco");
        assert_eq!(journal.take_interrupted(), None);
        fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn sha256_matches_fips_test_vectors() {
        assert_eq!(
            sha256_hex(b""),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert_eq!(
            sha256_hex(b"abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
    }

    #[test]
    fn parses_sha256sums_lines() {
        let txt = "deadbeef  nivela-mesh-linux-x86_64\nABCDEF01 *nivela-mesh-windows-x86_64.exe\n";
        assert_eq!(
            find_sha256_for_asset(txt, "nivela-mesh-windows-x86_64.exe").as_deref(),
            Some("abcdef01")
        );
        assert_eq!(find_sha256_for_asset(txt, "other.exe"), None);
    }

    #[test]
    fn parses_env_config_file() {
        let env = concat!(
            "NIVELA_SERVER=https://nivela.example.com",
            "\nNIVELA_API_SECRET=niv_dev_abc",
            "\nNIVELA_NODE_ID=pi-sala",
            "\nNIVELA_NODE_NAME=Pi Sala",
            "\nNIVELA_WATCH_SENSORS=x1, x2\n",
        );
        let cfg = NodeConfig::from_env_text(env);
        assert_eq!(cfg.server, "https://nivela.example.com");
        assert_eq!(cfg.token, "niv_dev_abc");
        assert_eq!(cfg.node_id, "pi-sala");
        assert_eq!(cfg.name, "Pi Sala");
        assert_eq!(cfg.watch_sensors, vec!["x1", "x2"]);
    }

    /// Con un enlace `nivela` se actualiza el programa, y una copia suelta de la 0.2.2 vuelve a ser un enlace.
    #[cfg(unix)]
    #[test]
    fn updating_through_the_link_targets_the_node() {
        let dir = std::env::temp_dir().join(format!("nivela-link-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let dir = dir.canonicalize().unwrap();
        let (node, link) = (dir.join("nivela-mesh"), dir.join("nivela"));
        fs::write(&node, "nodo").unwrap();
        std::os::unix::fs::symlink(&node, &link).unwrap();
        assert_eq!(node_binary_for(&link.canonicalize().unwrap()), node);
        assert!(!cli_link_is_broken(&node));

        fs::remove_file(&link).unwrap();
        fs::write(&link, "copia suelta").unwrap();
        assert_eq!(node_binary_for(&link), node);
        assert!(cli_link_is_broken(&node));
        repair_cli_link(&node).unwrap();
        assert!(!cli_link_is_broken(&node));
        assert_eq!(fs::read_to_string(&link).unwrap(), "nodo");
        fs::remove_dir_all(&dir).unwrap();
    }

    #[tokio::test]
    async fn unknown_tasks_are_refused() {
        let r = run_task(MeshTask { id: "t".into(), kind: "shell".into() }, None).await;
        assert_eq!((r.status, r.detail), ("failed", "not_supported"));
    }
}
