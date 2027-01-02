//! El nodo Mesh completo detrás de unas pocas llamadas, para Android (UniFFI).
//!
//! La app entrega los bytes de cada anuncio y manda por HTTP los mensajes que salen de aquí, sin mirar lo que llevan.

use std::collections::{HashMap, HashSet, VecDeque};
use std::path::Path;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Instant;

use serde::Deserialize;

use super::delivery::{Delivery, Reply};
use super::limits::{MAX_CAPTURES, MAX_PENDING, MAX_REMEMBERED_CAPTURES};
use super::silence::{SilenceLimits, SilenceWatch};
use super::spool::{EntrySpool, GlucoseEntry};
use super::{aidex_blocks, capture_line, AdvertisementReader, BleAdvertisement, MatchedSensor, NodeIdentity, SIGHTING_TTL_MS};

#[derive(Debug, Clone, uniffi::Record)]
pub struct MeshNodeConfig {
    pub node_id: String,
    pub name: String,
    pub room: String,
    pub platform: String,
    pub capabilities: String,
    pub version: String,
    /// Sensores que se vigilan aunque su nombre no diga lo que son: serial, parte de él o dirección.
    pub watch_list: Vec<String>,
}

/// Bloque `0x0059` oído, para la pantalla de diagnóstico.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct MeshCapture {
    pub seen_at_ms: i64,
    pub text: String,
}

struct Inner {
    identity: NodeIdentity,
    watch_list: Vec<String>,
    reader: AdvertisementReader,
    spool: EntrySpool,
    delivery: Delivery,
    sightings: HashMap<String, MatchedSensor>,
    /// Nombre por dirección: algunos anuncios llegan sin él, y de él sale el serial.
    names: HashMap<String, String>,
    captures: VecDeque<MeshCapture>,
    captured: HashSet<Vec<u8>>,
    silence: SilenceWatch,
    /// Llegan los anuncios de cualquier aparato, no solo los de sensores.
    hears_all: bool,
}

#[derive(uniffi::Object)]
pub struct MeshNode {
    inner: Mutex<Inner>,
}

impl Inner {
    fn configure(&mut self, config: MeshNodeConfig) {
        self.watch_list = config.watch_list;
        self.identity = NodeIdentity {
            node_id: config.node_id,
            name: config.name,
            room: config.room,
            platform: config.platform,
            capabilities: config.capabilities,
            version: config.version,
        };
    }

    fn message(&mut self, now_ms: i64, uptime_secs: i64, entries: Option<&[GlucoseEntry]>) -> serde_json::Value {
        self.sightings.retain(|_, s| now_ms - s.seen_at_ms <= SIGHTING_TTL_MS);
        let mut nearby: Vec<MatchedSensor> = self.sightings.values().cloned().collect();
        nearby.sort_by(|a, b| a.sensor_id.cmp(&b.sensor_id));
        self.identity.message(uptime_secs, &nearby, entries)
    }

    fn capture(&mut self, ad: &BleAdvertisement, record: &[u8]) {
        for payload in aidex_blocks(record) {
            if self.captured.len() >= MAX_REMEMBERED_CAPTURES {
                self.captured.clear();
            }
            if self.captured.insert(payload.to_vec()) {
                let text = capture_line(&ad.mac, &ad.name, ad.rssi, payload);
                self.captures.push_back(MeshCapture { seen_at_ms: ad.seen_at_ms, text });
                if self.captures.len() > MAX_CAPTURES {
                    self.captures.pop_front();
                }
            }
        }
    }
}

impl MeshNode {
    /// Un fallo en una llamada no deja inservible el nodo para las siguientes.
    fn lock(&self) -> MutexGuard<'_, Inner> {
        self.inner.lock().unwrap_or_else(|e| e.into_inner())
    }
}

#[uniffi::export]
impl MeshNode {
    /// `data_dir` es la carpeta privada de la app: ahí se guardan las lecturas por entregar.
    #[uniffi::constructor]
    pub fn new(config: MeshNodeConfig, data_dir: String) -> Arc<Self> {
        let dir = Path::new(&data_dir);
        let mut inner = Inner {
            identity: NodeIdentity::default(),
            watch_list: Vec::new(),
            reader: AdvertisementReader::default(),
            spool: EntrySpool::open(Some(dir.join("spool.jsonl")), MAX_PENDING),
            delivery: Delivery::default(),
            sightings: HashMap::new(),
            names: HashMap::new(),
            captures: VecDeque::new(),
            captured: HashSet::new(),
            silence: SilenceWatch::for_scan(SilenceLimits::SCAN, Instant::now()),
            hears_all: false,
        };
        inner.configure(config);
        import_old_queue(&dir.join("readings.jsonl"), &inner.identity, &mut inner.spool);
        Arc::new(Self { inner: Mutex::new(inner) })
    }

    pub fn configure(&self, config: MeshNodeConfig) {
        self.lock().configure(config);
    }

    /// Procesa un anuncio. `known_name` es el nombre que recuerda el sistema, por si este anuncio no lo trae.
    /// Devuelve `true` si dejó lecturas nuevas por entregar.
    pub fn on_advertisement(&self, mac: String, known_name: Option<String>, rssi: i32, record: Vec<u8>, seen_at_ms: i64) -> bool {
        let mut guard = self.lock();
        let node = &mut *guard;
        node.silence.heard(Instant::now());
        let mut ad = BleAdvertisement::from_record(&mac, rssi, &record, seen_at_ms);
        if ad.name.is_empty() {
            ad.name = node.names.get(&mac).cloned().or(known_name).unwrap_or_default();
        }
        let Some((sensor, entries)) = node.reader.read(&ad, &node.watch_list, &node.identity) else {
            return false;
        };
        if !ad.name.is_empty() {
            // Antes de saber su nombre se apuntó con la dirección: es el mismo sensor
            if sensor.sensor_id != mac {
                node.sightings.remove(&mac);
            }
            node.names.insert(mac, ad.name.clone());
        }
        node.sightings.insert(sensor.sensor_id.clone(), sensor);
        node.capture(&ad, &record);
        node.spool.push_entries(entries) > 0
    }

    /// Cuerpo del pulso para `/api/nivela/mesh/heartbeat`.
    pub fn heartbeat(&self, now_ms: i64, uptime_secs: i64) -> String {
        let mut node = self.lock();
        let silent = node.hears_all.then(|| node.silence.silent_secs(Instant::now()));
        let mut body = node.message(now_ms, uptime_secs, None);
        if let Some(silent) = silent {
            body["bluetoothSilentSecs"] = silent.into();
        }
        body.to_string()
    }

    /// Android con la pantalla apagada solo entrega anuncios de sensores. Entonces no oír nada es normal y no se manda
    /// cuánto lleva en silencio; al encenderla, la cuenta empieza de cero.
    pub fn set_hears_all(&self, hears_all: bool) {
        let mut node = self.lock();
        if hears_all && !node.hears_all {
            node.silence = SilenceWatch::for_scan(SilenceLimits::SCAN, Instant::now());
        }
        node.hears_all = hears_all;
    }

    pub fn scan_started(&self) {
        self.lock().silence.scan_started(Instant::now());
    }

    /// `true` si la escucha lleva demasiado sin oír nada y hay que reiniciarla.
    pub fn take_scan_restart(&self) -> bool {
        self.lock().silence.take_scan_restart(Instant::now())
    }

    /// Sensores oídos hasta el último pulso.
    pub fn nearby_sensors(&self) -> u32 {
        self.lock().sightings.len() as u32
    }

    pub fn start_delivery(&self) {
        let mut node = self.lock();
        node.delivery = Delivery::start(&node.spool);
    }

    /// Siguiente cuerpo para `/api/nivela/mesh/ingest`, o `None` al terminar la entrega.
    pub fn next_delivery(&self, now_ms: i64, uptime_secs: i64) -> Option<String> {
        let mut guard = self.lock();
        let node = &mut *guard;
        let batch = node.delivery.next(&mut node.spool)?;
        Some(node.message(now_ms, uptime_secs, Some(&batch)).to_string())
    }

    /// Código HTTP que contestó el servidor al último cuerpo; `None` si no hubo conexión.
    pub fn delivery_result(&self, http_status: Option<u16>) {
        let mut guard = self.lock();
        let node = &mut *guard;
        node.delivery.reply(Reply::from_status(http_status), &mut node.spool);
    }

    pub fn pending_readings(&self) -> u32 {
        self.lock().spool.len() as u32
    }

    pub fn captures(&self) -> Vec<MeshCapture> {
        self.lock().captures.iter().cloned().collect()
    }

    pub fn clear_captures(&self) {
        let mut node = self.lock();
        node.captures.clear();
        node.captured.clear();
    }
}

/// Lecturas que dejó sin entregar la versión 0.2.3 o anterior, que tenía su propio formato.
fn import_old_queue(path: &Path, node: &NodeIdentity, spool: &mut EntrySpool) {
    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct Old {
        sensor_id: String,
        minute: u32,
        mgdl: i32,
        time_ms: i64,
        direction: String,
        rssi: i32,
    }
    let Ok(text) = std::fs::read_to_string(path) else { return };
    let entries = text.lines().filter_map(|line| serde_json::from_str::<Old>(line).ok()).map(|old| {
        GlucoseEntry::from_mesh(&old.sensor_id, old.minute, old.mgdl, old.time_ms, old.direction, old.rssi, &node.node_id, &node.name)
    });
    spool.push_entries(entries.collect());
    let _ = std::fs::remove_file(path);
}

#[cfg(test)]
mod tests {
    use super::super::tests::REAL;
    use super::*;
    use serde_json::Value;

    fn config() -> MeshNodeConfig {
        MeshNodeConfig {
            node_id: "tablet".into(),
            name: "Tablet".into(),
            room: "Sala".into(),
            platform: "android-ble".into(),
            capabilities: "passive".into(),
            version: "1".into(),
            watch_list: vec![],
        }
    }

    fn temp_dir(name: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!("nivela-node-{name}-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    /// El mismo anuncio real, adelantado `minutes` minutos y con su suma recalculada.
    fn record(minutes: u16) -> Vec<u8> {
        let mut r = REAL.to_vec();
        let minute = (21600 + minutes).to_le_bytes();
        r[11..13].copy_from_slice(&minute);
        let sum = r[11..27].chunks_exact(4).fold(0u32, |a, w| a.wrapping_add(u32::from_le_bytes(w.try_into().unwrap())));
        let crc = crate::drivers::aidex_x::aidex_crc32_normal(r[11..27].to_vec(), sum % 0x007F_A777);
        r[27..31].copy_from_slice(&crc.to_le_bytes());
        r
    }

    #[test]
    fn from_raw_bytes_to_the_message_for_the_server() {
        let dir = temp_dir("flujo");
        let node = MeshNode::new(config(), dir.to_string_lossy().into_owned());
        let t0 = 1_800_000_000_000;
        let mac = || "AA:11:22:33:44:55".to_string();
        assert!(!node.on_advertisement("22:33:44:55:66:77".into(), Some("Bocina".into()), -50, vec![2, 1, 6], t0));
        // El primer minuto espera al segundo. El nombre lo recuerda el sistema, y después el nodo
        assert!(!node.on_advertisement(mac(), Some("AiDEX X-22000DEMO1".into()), -60, record(0), t0));
        assert!(!node.on_advertisement(mac(), None, -60, record(0), t0 + 5_000));
        assert!(node.on_advertisement(mac(), None, -61, record(1), t0 + 60_000));

        let beat: Value = serde_json::from_str(&node.heartbeat(t0 + 61_000, 61)).unwrap();
        assert_eq!((beat["nodeId"].as_str(), beat["uptimeSecs"].as_i64()), (Some("tablet"), Some(61)));
        assert_eq!(beat["sightings"][0]["sensorId"], "x22000DEMO1");
        assert_eq!(beat["sightings"][0]["connected"], false);
        assert!(beat.get("entries").is_none());
        assert_eq!(node.nearby_sensors(), 1);

        node.start_delivery();
        let body: Value = serde_json::from_str(&node.next_delivery(t0 + 61_000, 61).unwrap()).unwrap();
        let sent = body["entries"].as_array().unwrap();
        assert_eq!(sent.iter().map(|e| e["_id"].as_str().unwrap()).collect::<Vec<_>>(), [
            "x22000DEMO1#21598", "x22000DEMO1#21599", "x22000DEMO1#21600", "x22000DEMO1#21601",
        ]);
        assert_eq!((&sent[3]["sgv"], &sent[3]["nodeId"], &sent[3]["device"]), (&92.into(), &"tablet".into(), &"Nivela Mesh (Tablet)".into()));
        node.delivery_result(None);
        assert!(node.next_delivery(t0, 0).is_none());
        assert_eq!(node.pending_readings(), 4);

        // Tras reiniciar siguen ahí
        drop(node);
        let node = MeshNode::new(config(), dir.to_string_lossy().into_owned());
        node.start_delivery();
        assert!(node.next_delivery(t0, 0).is_some());
        node.delivery_result(Some(200));
        assert!(node.next_delivery(t0, 0).is_none());
        assert_eq!(node.pending_readings(), 0);
        // Pasados dos minutos, un sensor que ya no se oye deja de estar cerca
        node.heartbeat(t0 + 500_000, 0);
        assert_eq!(node.nearby_sensors(), 0);
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn a_sensor_heard_before_its_name_is_listed_once() {
        let dir = temp_dir("nombre");
        let node = MeshNode::new(config(), dir.to_string_lossy().into_owned());
        let hear = |name: Option<&str>| node.on_advertisement("AA:11:22:33:44:55".into(), name.map(Into::into), -60, REAL.to_vec(), 1);
        let ids = || {
            let beat: Value = serde_json::from_str(&node.heartbeat(2, 0)).unwrap();
            beat["sightings"].as_array().unwrap().iter().map(|s| s["sensorId"].as_str().unwrap().to_string()).collect::<Vec<_>>()
        };
        hear(None);
        assert_eq!(ids(), ["AA:11:22:33:44:55"]);
        hear(Some("AiDEX X-22000DEMO1"));
        hear(None);
        assert_eq!(ids(), ["x22000DEMO1"]);
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn captures_each_block_once() {
        let dir = temp_dir("captura");
        let node = MeshNode::new(config(), dir.to_string_lossy().into_owned());
        for _ in 0..3 {
            node.on_advertisement("AA:11:22:33:44:55".into(), Some("AiDEX X-22000DEMO1".into()), -70, REAL.to_vec(), 7);
        }
        let seen = node.captures();
        assert_eq!(seen.len(), 2);
        assert!(seen[0].text.contains("rssi=-70 name=AiDEX X-22000DEMO1 0x0059(20B)=6054"), "{}", seen[0].text);
        assert!(seen[0].text.contains("CRC_OK min=21600 st=1 mgdl=92 valid=true bit15=1 q=62"));
        assert!(seen[1].text.contains("corto(5B)"));
        node.clear_captures();
        assert!(node.captures().is_empty());
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn keeps_readings_queued_by_older_versions() {
        let dir = temp_dir("vieja");
        let old = dir.join("readings.jsonl");
        std::fs::write(&old, concat!(
            r#"{"sensorId":"x22000DEMO1","minute":100,"mgdl":118,"timeMs":1800000000000,"direction":"Flat","rssi":-60}"#, "\n",
            r#"{"sensorId":"x22000DEMO1","minute":101,"mgdl":120,"timeMs":1800000060000,"direction":"NONE","rssi":-61}"#, "\ncortada",
        )).unwrap();
        let node = MeshNode::new(config(), dir.to_string_lossy().into_owned());
        assert_eq!(node.pending_readings(), 2);
        assert!(!old.exists());
        node.start_delivery();
        let body: Value = serde_json::from_str(&node.next_delivery(0, 0).unwrap()).unwrap();
        assert_eq!((&body["entries"][0]["_id"], &body["entries"][0]["sgv"]), (&"x22000DEMO1#100".into(), &118.into()));
        assert_eq!(body["entries"][0]["dateString"], "2027-01-15T08:00:00+00:00");
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
