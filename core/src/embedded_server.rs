//! Pure-Rust embedded HTTP/1.1 LAN server inside `nivela-core` (exposed to Android/Kotlin
//! and iOS/Swift via UniFFI) so Nivela works standalone on any phone when no homelab is present.
//!
//! Zero external HTTP crate dependencies (uses `std::net::TcpListener` + `serde_json`),
//! keeping the native mobile `.so` / `.a` binary tiny and rock-solid.

use std::io::{BufRead, BufReader, Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use chrono::{DateTime, Utc};
use serde_json::json;

use crate::model::{
    compute_agp_24h, compute_clinical_stats, mgdl_to_mmol, GlucoseReading,
};

const MAX_READINGS: usize = 25_000;

/// Live status of the embedded Rust HTTP server.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct EmbeddedServerStatus {
    pub running: bool,
    pub bind_addr: String,
    pub port: u16,
    pub stored_readings: u32,
    pub requests_served: u64,
    pub last_error: Option<String>,
}

struct SharedServerData {
    readings: Mutex<Vec<GlucoseReading>>,
    api_secret: Mutex<String>,
    low_limit: Mutex<i32>,
    high_limit: Mutex<i32>,
    tz_offset_secs: Mutex<i32>,
    requests_served: AtomicU64,
}

impl SharedServerData {
    fn new() -> Self {
        Self {
            readings: Mutex::new(Vec::new()),
            api_secret: Mutex::new(String::new()),
            low_limit: Mutex::new(70),
            high_limit: Mutex::new(180),
            tz_offset_secs: Mutex::new(-6 * 3600),
            requests_served: AtomicU64::new(0),
        }
    }
}

struct ServerHandle {
    stop_flag: Arc<AtomicBool>,
    bind_addr: String,
    port: u16,
    thread: Option<JoinHandle<()>>,
}

struct GlobalServer {
    data: Arc<SharedServerData>,
    handle: Mutex<Option<ServerHandle>>,
    last_error: Mutex<Option<String>>,
}

fn global_server() -> &'static GlobalServer {
    static INSTANCE: OnceLock<GlobalServer> = OnceLock::new();
    INSTANCE.get_or_init(|| GlobalServer {
        data: Arc::new(SharedServerData::new()),
        handle: Mutex::new(None),
        last_error: Mutex::new(None),
    })
}

/// Start the embedded Rust HTTP server (e.g. `bind_addr = "0.0.0.0:17580"` or `"127.0.0.1:0"`).
#[uniffi::export]
pub fn embedded_server_start(
    bind_addr: String,
    api_secret: String,
    low_limit: i32,
    high_limit: i32,
    tz_offset_secs: i32,
) -> EmbeddedServerStatus {
    let gs = global_server();
    // Stop any previous instance cleanly first
    embedded_server_stop();

    *gs.data.api_secret.lock().unwrap() = api_secret.trim().to_string();
    *gs.data.low_limit.lock().unwrap() = if low_limit > 0 { low_limit } else { 70 };
    *gs.data.high_limit.lock().unwrap() = if high_limit > low_limit { high_limit } else { 180 };
    *gs.data.tz_offset_secs.lock().unwrap() = tz_offset_secs;

    let addr_to_bind = if bind_addr.trim().is_empty() {
        "0.0.0.0:17580".to_string()
    } else {
        bind_addr.trim().to_string()
    };

    let listener = match TcpListener::bind(&addr_to_bind) {
        Ok(l) => l,
        Err(e) => {
            let msg = format!("failed to bind {addr_to_bind}: {e}");
            *gs.last_error.lock().unwrap() = Some(msg.clone());
            return embedded_server_status();
        }
    };
    let local_addr: SocketAddr = match listener.local_addr() {
        Ok(a) => a,
        Err(e) => {
            *gs.last_error.lock().unwrap() = Some(format!("local_addr error: {e}"));
            return embedded_server_status();
        }
    };
    let _ = listener.set_nonblocking(true);

    let stop_flag = Arc::new(AtomicBool::new(false));
    let stop_clone = stop_flag.clone();
    let data_clone = gs.data.clone();

    let join = thread::Builder::new()
        .name("nivela-embedded-http".into())
        .spawn(move || {
            serve_loop(listener, stop_clone, data_clone);
        });

    match join {
        Ok(th) => {
            *gs.last_error.lock().unwrap() = None;
            *gs.handle.lock().unwrap() = Some(ServerHandle {
                stop_flag,
                bind_addr: local_addr.to_string(),
                port: local_addr.port(),
                thread: Some(th),
            });
        }
        Err(e) => {
            *gs.last_error.lock().unwrap() = Some(format!("thread spawn failed: {e}"));
        }
    }

    embedded_server_status()
}

/// Stop the embedded Rust HTTP server cleanly.
#[uniffi::export]
pub fn embedded_server_stop() -> EmbeddedServerStatus {
    let gs = global_server();
    let taken = gs.handle.lock().unwrap().take();
    if let Some(mut h) = taken {
        h.stop_flag.store(true, Ordering::SeqCst);
        if let Some(th) = h.thread.take() {
            let _ = th.join();
        }
    }
    embedded_server_status()
}

/// Query current status of the embedded Rust HTTP server.
#[uniffi::export]
pub fn embedded_server_status() -> EmbeddedServerStatus {
    let gs = global_server();
    let guard = gs.handle.lock().unwrap();
    let (running, bind_addr, port) = match guard.as_ref() {
        Some(h) => (true, h.bind_addr.clone(), h.port),
        None => (false, String::new(), 0),
    };
    let stored = gs.data.readings.lock().unwrap().len() as u32;
    let served = gs.data.requests_served.load(Ordering::Relaxed);
    let last_error = gs.last_error.lock().unwrap().clone();

    EmbeddedServerStatus {
        running,
        bind_addr,
        port,
        stored_readings: stored,
        requests_served: served,
        last_error,
    }
}

/// Upsert new glucose readings into the embedded server's deduplicated in-memory ring buffer.
#[uniffi::export]
pub fn embedded_server_upsert_readings(incoming: Vec<GlucoseReading>) -> u32 {
    let gs = global_server();
    let mut store = gs.data.readings.lock().unwrap();
    for r in incoming {
        if !(18..=800).contains(&r.sgv_mgdl) {
            continue;
        }
        let bucket = r.timestamp_ms / 15_000;
        if let Some(pos) = store
            .iter()
            .position(|x| x.sensor_id == r.sensor_id && (x.timestamp_ms / 15_000) == bucket)
        {
            store[pos] = r;
        } else {
            store.push(r);
        }
    }
    store.sort_by_key(|r| r.timestamp_ms);
    if store.len() > MAX_READINGS {
        let drop_n = store.len() - MAX_READINGS;
        store.drain(0..drop_n);
    }
    store.len() as u32
}

/// Clear all readings stored in the embedded server buffer.
#[uniffi::export]
pub fn embedded_server_clear_readings() {
    global_server().data.readings.lock().unwrap().clear();
}

fn serve_loop(listener: TcpListener, stop: Arc<AtomicBool>, data: Arc<SharedServerData>) {
    while !stop.load(Ordering::Relaxed) {
        match listener.accept() {
            Ok((stream, _peer)) => {
                let d = data.clone();
                let _ = stream.set_nonblocking(false);
                let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
                let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));
                handle_connection(stream, &d);
            }
            Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                thread::sleep(Duration::from_millis(35));
            }
            Err(_) => {
                thread::sleep(Duration::from_millis(100));
            }
        }
    }
}

fn handle_connection(mut stream: TcpStream, data: &SharedServerData) {
    let mut reader = BufReader::new(match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    });

    let mut request_line = String::new();
    if reader.read_line(&mut request_line).unwrap_or(0) == 0 {
        return;
    }
    let parts: Vec<&str> = request_line.split_whitespace().collect();
    if parts.len() < 2 {
        write_response(&mut stream, 400, "application/json", r#"{"error":"bad request"}"#);
        return;
    }
    let method = parts[0];
    let target = parts[1];

    // Parse headers
    let mut api_secret_hdr = String::new();
    let mut content_len: usize = 0;
    loop {
        let mut line = String::new();
        if reader.read_line(&mut line).unwrap_or(0) == 0 {
            break;
        }
        let trimmed = line.trim();
        if trimmed.is_empty() {
            break;
        }
        if let Some((k, v)) = trimmed.split_once(':') {
            let key = k.trim().to_ascii_lowercase();
            let val = v.trim();
            if key == "api-secret" || key == "x-api-secret" {
                api_secret_hdr = val.to_string();
            } else if key == "authorization" && api_secret_hdr.is_empty() {
                api_secret_hdr = val.strip_prefix("Bearer ").unwrap_or(val).to_string();
            } else if key == "content-length" {
                content_len = val.parse::<usize>().unwrap_or(0).min(1024 * 1024);
            }
        }
    }
    if content_len > 0 {
        let mut discard = vec![0u8; content_len];
        let _ = reader.read_exact(&mut discard);
    }

    data.requests_served.fetch_add(1, Ordering::Relaxed);

    if method == "OPTIONS" {
        write_response(&mut stream, 204, "text/plain", "");
        return;
    }
    if method != "GET" && method != "HEAD" {
        write_response(&mut stream, 405, "application/json", r#"{"error":"method not allowed"}"#);
        return;
    }

    let (path, query) = target.split_once('?').unwrap_or((target, ""));
    let q_secret = query_param(query, "secret").unwrap_or_default();

    // Check optional secret on API endpoints; /health and / (HTML shell without data) stay reachable in browsers
    if path != "/health" && path != "/" && !check_secret(data, &api_secret_hdr, &q_secret) {
        write_response(&mut stream, 401, "application/json", r#"{"error":"unauthorized"}"#);
        return;
    }

    match path {
        "/health" => {
            let count = data.readings.lock().unwrap().len();
            let body = json!({
                "ok": true,
                "service": "nivela-embedded",
                "version": env!("CARGO_PKG_VERSION"),
                "readings": count,
                "time": Utc::now().to_rfc3339()
            })
            .to_string();
            write_response(&mut stream, 200, "application/json; charset=utf-8", &body);
        }
        "/api/nivela/overview" => {
            let hours = query_param(query, "hours")
                .and_then(|s| s.parse::<i64>().ok())
                .unwrap_or(24)
                .clamp(1, 336);
            let now_ms = Utc::now().timestamp_millis();
            let since_ms = now_ms - hours * 3_600_000;
            let agp_since = now_ms - 7 * 86_400_000;
            let low = *data.low_limit.lock().unwrap();
            let high = *data.high_limit.lock().unwrap();
            let tz = *data.tz_offset_secs.lock().unwrap();

            let all = data.readings.lock().unwrap().clone();
            let entries: Vec<GlucoseReading> = all
                .iter()
                .filter(|r| r.timestamp_ms >= since_ms)
                .cloned()
                .collect();
            let agp_entries: Vec<GlucoseReading> = all
                .iter()
                .filter(|r| r.timestamp_ms >= agp_since)
                .cloned()
                .collect();
            let latest = all.last().cloned();
            let age_seconds = latest
                .as_ref()
                .map(|l| ((now_ms - l.timestamp_ms) / 1000).max(0))
                .unwrap_or(0);

            let stats = compute_clinical_stats(entries.clone(), low, high);
            let agp = compute_agp_24h(agp_entries, tz);

            let entries_json: Vec<_> = entries.iter().map(reading_to_api_json).collect();
            let latest_json = latest.as_ref().map(reading_to_api_json);
            let body = json!({
                "serverTime": now_ms,
                "readOnly": true,
                "shareLabel": "Servidor embebido",
                "latest": latest_json,
                "ageSeconds": age_seconds,
                "windowHours": hours,
                "entries": entries_json,
                "treatments": [],
                "stats": {
                    "count": stats.count,
                    "averageMgdl": stats.average_mgdl,
                    "stdDevMgdl": stats.std_dev_mgdl,
                    "cvPercent": stats.cv_percent,
                    "gmiPercent": stats.gmi_percent,
                    "veryLowPct": stats.very_low_pct,
                    "lowPct": stats.low_pct,
                    "inRangePct": stats.in_range_pct,
                    "highPct": stats.high_pct,
                    "veryHighPct": stats.very_high_pct,
                    "minMgdl": stats.min_mgdl,
                    "maxMgdl": stats.max_mgdl,
                },
                "agp": agp,
                "activeSensors": collect_sensors(&all),
                "meshNodes": []
            })
            .to_string();
            write_response(&mut stream, 200, "application/json; charset=utf-8", &body);
        }
        "/api/nivela/entries" => {
            let hours = query_param(query, "hours")
                .and_then(|s| s.parse::<i64>().ok())
                .unwrap_or(24)
                .clamp(1, 336);
            let now_ms = Utc::now().timestamp_millis();
            let since_ms = now_ms - hours * 3_600_000;
            let entries: Vec<_> = data
                .readings
                .lock()
                .unwrap()
                .iter()
                .filter(|r| r.timestamp_ms >= since_ms)
                .map(reading_to_api_json)
                .collect();
            let body = json!({
                "fromMs": since_ms,
                "toMs": now_ms,
                "count": entries.len(),
                "entries": entries
            })
            .to_string();
            write_response(&mut stream, 200, "application/json; charset=utf-8", &body);
        }
        "/api/nivela/export.csv" => {
            let all = data.readings.lock().unwrap().clone();
            let mut csv = String::from("timestamp_ms,date_iso,sgv_mgdl,sgv_mmol,delta_mgdl,direction,sensor_id,sensor_type\n");
            for r in &all {
                let iso = DateTime::from_timestamp_millis(r.timestamp_ms)
                    .map(|d| d.to_rfc3339())
                    .unwrap_or_default();
                csv.push_str(&format!(
                    "{},{},{},{:.1},{:.1},{},{},{}\n",
                    r.timestamp_ms,
                    iso,
                    r.sgv_mgdl,
                    mgdl_to_mmol(r.sgv_mgdl),
                    r.delta_mgdl,
                    r.direction,
                    r.sensor_id,
                    r.sensor_type
                ));
            }
            write_response(&mut stream, 200, "text/csv; charset=utf-8", &csv);
        }
        "/sgv.json" | "/api/v1/entries/sgv.json" | "/api/v1/entries.json" => {
            let count = query_param(query, "count")
                .and_then(|s| s.parse::<usize>().ok())
                .unwrap_or(288)
                .clamp(1, 5000);
            let all = data.readings.lock().unwrap();
            let items: Vec<_> = all
                .iter()
                .rev()
                .take(count)
                .map(reading_to_api_json)
                .collect();
            let body = serde_json::to_string(&items).unwrap_or_else(|_| "[]".into());
            write_response(&mut stream, 200, "application/json; charset=utf-8", &body);
        }
        "/api/v1/status.json" => {
            let body = json!({
                "status": "ok",
                "name": "Nivela Embedded",
                "version": env!("CARGO_PKG_VERSION"),
                "serverTime": Utc::now().to_rfc3339(),
                "apiEnabled": true,
                "settings": { "units": "mg/dl" }
            })
            .to_string();
            write_response(&mut stream, 200, "application/json; charset=utf-8", &body);
        }
        "/" => {
            let needs_key = !data.api_secret.lock().unwrap().is_empty();
            let html = render_dashboard_html(needs_key);
            write_response(&mut stream, 200, "text/html; charset=utf-8", &html);
        }
        _ => {
            write_response(&mut stream, 404, "application/json", r#"{"error":"not found"}"#);
        }
    }
}

fn check_secret(data: &SharedServerData, header_val: &str, query_val: &str) -> bool {
    let expected = data.api_secret.lock().unwrap().clone();
    if expected.is_empty() {
        return true;
    }
    let candidate = if !header_val.is_empty() {
        header_val
    } else {
        query_val
    };
    candidate == expected
}

fn query_param(query: &str, key: &str) -> Option<String> {
    query.split('&').find_map(|pair| {
        let (k, v) = pair.split_once('=')?;
        if k == key {
            Some(v.to_string())
        } else {
            None
        }
    })
}

fn reading_to_api_json(r: &GlucoseReading) -> serde_json::Value {
    let iso = DateTime::from_timestamp_millis(r.timestamp_ms)
        .map(|d| d.to_rfc3339())
        .unwrap_or_default();
    json!({
        "_id": r.id,
        "type": "sgv",
        "sgv": r.sgv_mgdl,
        "date": r.timestamp_ms,
        "dateString": iso,
        "direction": r.direction,
        "delta": r.delta_mgdl,
        "device": if r.sensor_id.is_empty() { "Nivela" } else { &r.sensor_id },
        "sensorId": r.sensor_id,
        "sensorType": r.sensor_type,
        "nodeId": if r.node_id.is_empty() { "embedded" } else { &r.node_id },
        "rssi": r.rssi,
        "source": "embedded"
    })
}

fn collect_sensors(all: &[GlucoseReading]) -> Vec<String> {
    let mut out = Vec::new();
    for r in all {
        if !r.sensor_id.is_empty() && !out.contains(&r.sensor_id) {
            out.push(r.sensor_id.clone());
        }
    }
    out
}

fn render_dashboard_html(needs_key: bool) -> String {
    let needs = if needs_key { "true" } else { "false" };
    format!(
        r##"<!doctype html>
<html lang="es"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Nivela</title>
<style>
:root{{color-scheme:dark;--bg:#070d26;--card:#0e1740;--bd:#1f2e6e;--ink:#f4f7ff;--mut:#8fa0d4;--ac:#4c7bff;--ok:#22c55e;--hi:#f59e0b;--lo:#ef4444}}
*{{box-sizing:border-box}}body{{margin:0;min-height:100vh;background:var(--bg);color:var(--ink);font-family:system-ui,-apple-system,sans-serif;display:flex;justify-content:center;padding:20px}}
main{{width:100%;max-width:560px;display:flex;flex-direction:column;gap:14px}}
.card{{background:var(--card);border:1px solid var(--bd);border-radius:22px;padding:20px}}
.top{{display:flex;justify-content:space-between;align-items:center;font-size:13px;color:var(--mut)}}
.dot{{width:9px;height:9px;border-radius:50%;background:var(--ok);display:inline-block;margin-right:7px}}
.dot.stale{{background:var(--hi)}}
.hero{{display:flex;align-items:baseline;gap:14px;margin:10px 0 4px}}
.val{{font-size:68px;font-weight:800;line-height:1;font-variant-numeric:tabular-nums;letter-spacing:-2px}}
.meta{{display:flex;flex-direction:column;gap:4px}}
.dir{{font-size:28px;line-height:1}}
.sub{{color:var(--mut);font-size:14px}}
svg{{width:100%;height:170px;display:block;margin-top:8px}}
.stats{{display:grid;grid-template-columns:repeat(3,1fr);gap:10px;text-align:center}}
.stat b{{display:block;font-size:22px;font-variant-numeric:tabular-nums}}.stat span{{font-size:12px;color:var(--mut)}}
form{{display:flex;gap:8px;margin-top:10px}}
input{{flex:1;background:var(--bg);border:1px solid var(--bd);color:var(--ink);border-radius:12px;padding:11px 14px;font-size:15px}}
button{{background:var(--ac);color:#fff;border:0;border-radius:12px;padding:11px 18px;font-weight:600;font-size:15px;cursor:pointer}}
.err{{color:#fca5a5;font-size:13px;margin-top:8px}}
.hide{{display:none}}
</style></head><body><main>
<section id="auth" class="card hide">
  <h2 style="margin:0 0 6px;font-size:20px">Nivela</h2>
  <p class="sub" style="margin:0">Escribe la clave que muestra tu teléfono para ver las lecturas en vivo.</p>
  <form id="f"><input id="k" type="password" placeholder="Clave" autocomplete="off"><button>Entrar</button></form>
  <div id="e" class="err"></div>
</section>
<section id="app" class="card hide">
  <div class="top"><span><i id="dot" class="dot"></i><span id="age">Conectando…</span></span><span id="sen"></span></div>
  <div class="hero"><div id="val" class="val">--</div><div class="meta"><div id="dir" class="dir"></div><div id="del" class="sub"></div></div></div>
  <svg id="chart" viewBox="0 0 500 170" preserveAspectRatio="none"></svg>
</section>
<section id="sbox" class="card stats hide">
  <div class="stat"><b id="tir">--</b><span>En rango</span></div>
  <div class="stat"><b id="avg">--</b><span>Promedio</span></div>
  <div class="stat"><b id="cnt">--</b><span>Lecturas 6 h</span></div>
</section>
</main><script>
const NEEDS={needs};
const ARROWS={{DoubleUp:'⇈',SingleUp:'↑',FortyFiveUp:'↗',Flat:'→',FortyFiveDown:'↘',SingleDown:'↓',DoubleDown:'⇊'}};
const qs=new URLSearchParams(location.search);
if(qs.get('secret')){{localStorage.setItem('nivela_emb_key',qs.get('secret'));history.replaceState(null,'','/');}}
const $=id=>document.getElementById(id);
let key=localStorage.getItem('nivela_emb_key')||'';
$('f').onsubmit=ev=>{{ev.preventDefault();key=$('k').value.trim();localStorage.setItem('nivela_emb_key',key);$('e').textContent='';load();}};
function showAuth(msg){{$('auth').classList.remove('hide');$('app').classList.add('hide');$('sbox').classList.add('hide');if(msg)$('e').textContent=msg;}}
function draw(entries){{
  const svg=$('chart'); if(!entries||entries.length<2){{svg.innerHTML='';return;}}
  const now=Date.now(),from=now-6*3600e3;
  const pts=entries.filter(p=>p.date>=from);
  if(pts.length<2){{svg.innerHTML='';return;}}
  const ys=pts.map(p=>p.sgv),lo=Math.min(55,...ys),hi=Math.max(210,...ys);
  const X=t=>((t-from)/(now-from))*490+5, Y=v=>160-((v-lo)/(hi-lo||1))*148;
  const y70=Y(70),y180=Y(180);
  const d=pts.map((p,i)=>(i?'L':'M')+X(p.date).toFixed(1)+','+Y(p.sgv).toFixed(1)).join(' ');
  const last=pts[pts.length-1];
  svg.innerHTML=`<rect x="0" y="${{y180.toFixed(1)}}" width="500" height="${{Math.max(0,y70-y180).toFixed(1)}}" fill="#22c55e18"/>`+
    `<line x1="0" y1="${{y70.toFixed(1)}}" x2="500" y2="${{y70.toFixed(1)}}" stroke="#22c55e55" stroke-dasharray="4 4"/>`+
    `<line x1="0" y1="${{y180.toFixed(1)}}" x2="500" y2="${{y180.toFixed(1)}}" stroke="#f59e0b55" stroke-dasharray="4 4"/>`+
    `<path d="${{d}}" fill="none" stroke="#60a5fa" stroke-width="3" stroke-linecap="round" stroke-linejoin="round"/>`+
    `<circle cx="${{X(last.date).toFixed(1)}}" cy="${{Y(last.sgv).toFixed(1)}}" r="5" fill="#fff"/>`;
}}
async function load(){{
  if(NEEDS&&!key){{showAuth('');return;}}
  try{{
    const r=await fetch('/api/nivela/overview?hours=6',{{headers:key?{{'api-secret':key}}:{{}}}});
    if(r.status===401){{localStorage.removeItem('nivela_emb_key');key='';showAuth('Clave incorrecta.');return;}}
    const j=await r.json();
    $('auth').classList.add('hide');$('app').classList.remove('hide');$('sbox').classList.remove('hide');
    const l=j.latest;
    if(l){{
      $('val').textContent=l.sgv;
      $('dir').textContent=ARROWS[l.direction]||'';
      const d=Math.round(l.delta||0);
      $('del').textContent=(d>0?'+':'')+d+' mg/dL';
      const m=Math.floor((j.ageSeconds||0)/60);
      $('age').textContent=m<1?'Ahora mismo':`Hace ${{m}} min`;
      $('dot').className='dot'+(m>=15?' stale':'');
      $('sen').textContent=l.sensorId||'';
    }}else{{$('val').textContent='--';$('age').textContent='Sin lecturas aún';}}
    const st=j.stats||{{}};
    $('tir').textContent=st.count?Math.round(st.inRangePct||0)+'%':'--';
    $('avg').textContent=st.count?Math.round(st.averageMgdl||0):'--';
    $('cnt').textContent=st.count||0;
    draw(j.entries);
  }}catch(_){{$('age').textContent='Sin conexión con el teléfono';}}
}}
load();setInterval(load,15000);
</script></body></html>"##
    )
}

fn write_response(stream: &mut TcpStream, status: u16, content_type: &str, body: &str) {
    let reason = match status {
        200 => "OK",
        204 => "No Content",
        400 => "Bad Request",
        401 => "Unauthorized",
        404 => "Not Found",
        405 => "Method Not Allowed",
        _ => "OK",
    };
    let resp = format!(
        "HTTP/1.1 {status} {reason}\r\n\
         Content-Type: {content_type}\r\n\
         Content-Length: {}\r\n\
         Access-Control-Allow-Origin: *\r\n\
         Access-Control-Allow-Headers: *\r\n\
         Connection: close\r\n\r\n{}",
        body.len(),
        body
    );
    let _ = stream.write_all(resp.as_bytes());
    let _ = stream.flush();
}

#[cfg(test)]
mod tests {
    use super::*;

    fn http_get(port: u16, path: &str, secret: Option<&str>) -> String {
        let mut s = TcpStream::connect(("127.0.0.1", port)).unwrap();
        let auth = secret
            .map(|k| format!("api-secret: {k}\r\n"))
            .unwrap_or_default();
        let req = format!("GET {path} HTTP/1.1\r\nHost: localhost\r\n{auth}Connection: close\r\n\r\n");
        s.write_all(req.as_bytes()).unwrap();
        let mut out = String::new();
        s.read_to_string(&mut out).unwrap();
        out
    }

    #[test]
    fn embedded_rust_server_serves_overview_csv_and_enforces_secret() {
        embedded_server_clear_readings();
        let now = Utc::now().timestamp_millis();
        let stored = embedded_server_upsert_readings(vec![
            GlucoseReading {
                id: "r1".into(),
                sgv_mgdl: 112,
                timestamp_ms: now - 120_000,
                direction: "Flat".into(),
                delta_mgdl: 0.0,
                sensor_id: "x22222PKYVE".into(),
                sensor_type: "aidex-x".into(),
                node_id: "phone".into(),
                rssi: None,
            },
            GlucoseReading {
                id: "r2".into(),
                sgv_mgdl: 118,
                timestamp_ms: now - 60_000,
                direction: "FortyFiveUp".into(),
                delta_mgdl: 6.0,
                sensor_id: "x22222PKYVE".into(),
                sensor_type: "aidex-x".into(),
                node_id: "phone".into(),
                rssi: None,
            },
        ]);
        assert_eq!(stored, 2);

        let st = embedded_server_start("127.0.0.1:0".into(), "mi-clave".into(), 70, 180, -6 * 3600);
        assert!(st.running);
        assert!(st.port > 0);

        // /health is always accessible
        let h = http_get(st.port, "/health", None);
        assert!(h.starts_with("HTTP/1.1 200 OK"));
        assert!(h.contains("nivela-embedded"));

        // /api/nivela/overview rejects missing secret
        let unauth = http_get(st.port, "/api/nivela/overview", None);
        assert!(unauth.starts_with("HTTP/1.1 401 Unauthorized"));

        // /api/nivela/overview succeeds with api-secret
        let ov = http_get(st.port, "/api/nivela/overview?hours=6", Some("mi-clave"));
        assert!(ov.starts_with("HTTP/1.1 200 OK"));
        assert!(ov.contains("\"sgv\":118"));
        assert!(ov.contains("\"inRangePct\":100.0"));

        // /sgv.json compatibility + CSV export
        let sgv = http_get(st.port, "/sgv.json?count=2", Some("mi-clave"));
        assert!(sgv.starts_with("HTTP/1.1 200 OK"));
        assert!(sgv.contains("x22222PKYVE"));

        let csv = http_get(st.port, "/api/nivela/export.csv", Some("mi-clave"));
        assert!(csv.starts_with("HTTP/1.1 200 OK"));
        assert!(csv.contains("118,6.5"));

        let stopped = embedded_server_stop();
        assert!(!stopped.running);
    }
}
