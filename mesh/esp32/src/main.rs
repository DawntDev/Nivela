//! Nodo Mesh para ESP32. Aquí solo está lo propio de la placa: Bluetooth, Wi-Fi, puerto serie y actualización. Reconocer
//! el sensor, leer la glucosa, guardar la cola y armar los mensajes lo hace `nivela_core::mesh`, igual que en los demás.

mod config;
mod net;
mod update;

use std::ffi::CStr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{sync_channel, Receiver, RecvTimeoutError, SyncSender};
use std::sync::{Arc, Mutex, MutexGuard};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use esp32_nimble::{BLEDevice, BLEScan};
use esp_idf_svc::eventloop::EspSystemEventLoop;
use esp_idf_svc::fs::littlefs::Littlefs;
use esp_idf_svc::hal::cpu::Core;
use esp_idf_svc::hal::gpio::AnyIOPin;
use esp_idf_svc::hal::peripherals::Peripherals;
use esp_idf_svc::hal::task::block_on;
use esp_idf_svc::hal::task::thread::ThreadSpawnConfiguration;
use esp_idf_svc::hal::uart::{config::Config as UartConfig, UartDriver};
use esp_idf_svc::io::vfs::{BlockingStdIo, MountedLittlefs};
use esp_idf_svc::nvs::EspDefaultNvsPartition;
use esp_idf_svc::sntp::EspSntp;
use log::{error, info, warn};
use nivela_core::mesh::node::{MeshNode, MeshNodeConfig};
use nivela_core::mesh::silence::SilenceWatch;
use serde::Deserialize;

use config::{Config, Request, Store};
use net::{NetworkSearch, Server, Wifi};
use update::{Report, Task};

const DISK: &str = "/storage";
const UPDATE_JOURNAL: &str = "/storage/update-task";
const HEARTBEAT: Duration = Duration::from_secs(15);
const RETRY: Duration = Duration::from_secs(5);
const SILENCE_CHECK: Duration = Duration::from_secs(5);
const SETUP_LIMIT: Duration = Duration::from_secs(10 * 60);
/// 1 de enero de 2025. Antes de tener la hora de internet, el reloj de la placa empieza en 1970.
const CLOCK_IS_SET_MS: i64 = 1_735_689_600_000;

/// Mientras se instala una versión no se reinicia por falta de Bluetooth.
static UPDATING: AtomicBool = AtomicBool::new(false);

type Silence = Arc<Mutex<SilenceWatch>>;

fn lock(silence: &Silence) -> MutexGuard<'_, SilenceWatch> {
    silence.lock().unwrap_or_else(|e| e.into_inner())
}

struct Advertisement {
    mac: String,
    rssi: i32,
    record: Vec<u8>,
    seen_at_ms: i64,
}

fn main() {
    esp_idf_svc::sys::link_patches();
    esp_idf_svc::log::EspLogger::initialize_default();
    info!("Nivela Mesh ESP32 {}, {}", env!("CARGO_PKG_VERSION"), memory());
    if let Err(e) = start() {
        error!("could not start: {e:#}; {}", memory());
    }
    thread::sleep(RETRY);
    esp_idf_svc::hal::reset::restart();
}

fn start() -> anyhow::Result<()> {
    let board = Peripherals::take()?;
    let nvs = EspDefaultNvsPartition::take()?;
    let store = Arc::new(Store::open(nvs.clone())?);
    let serial = UartDriver::new(
        board.uart0,
        board.pins.gpio1,
        board.pins.gpio3,
        None::<AnyIOPin>,
        None::<AnyIOPin>,
        &UartConfig::default().rx_fifo_size(2048),
    )?;
    let setup_store = store.clone();
    spawn_on(Core::Core1, c"usb", 5 * 1024, move || listen_usb(serial, &setup_store))?;

    let wants_setup = store.take_setup();
    let config = match store.load() {
        Some(config) if !wants_setup => config,
        saved => return wait_for_setup(NetworkSearch::start(board.modem, EspSystemEventLoop::take()?, nvs)?, saved.is_some()),
    };
    let _disk = mount_disk()?;
    info!("before Wi-Fi: {}", memory());
    let wifi = Wifi::start(board.modem, EspSystemEventLoop::take()?, nvs, &config)?;
    info!("after Wi-Fi: {}", memory());
    let node = MeshNode::new(identity(&config), DISK.into());

    // Un núcleo lee y el otro manda: un envío lento no hace perder anuncios
    let (heard, advertisements) = sync_channel(32);
    let (wake, new_readings) = sync_channel(1);
    let silence = Arc::new(Mutex::new(SilenceWatch::new(store.take_silence(), Instant::now())));
    let reader = Reader { node: node.clone(), silence: silence.clone(), store: store.clone(), wake };
    spawn_on(Core::Core0, c"read", 6 * 1024, move || reader.run(advertisements))?;
    spawn_on(Core::Core1, c"send", 12 * 1024, move || Sender { node, config, store, wifi, silence }.run(new_readings))?;
    block_on(scan(heard))
}

/// Dice por USB qué redes oye hasta que llegue la configuración, que reinicia la placa desde [`listen_usb`]. Si ya tenía
/// una y nadie la cambia, vuelve a trabajar con ella.
fn wait_for_setup(mut wifi: NetworkSearch, can_go_back: bool) -> anyhow::Result<()> {
    let started = Instant::now();
    while !can_go_back || started.elapsed() < SETUP_LIMIT {
        match wifi.search().and_then(|networks| Ok(serde_json::to_string(&networks)?)) {
            Ok(networks) => info!("NIVELA-NETWORKS {:08x} {networks}", config::crc32(&networks)),
            Err(e) => warn!("could not search for networks: {e:#}"),
        }
        thread::sleep(RETRY);
    }
    Ok(())
}

fn identity(config: &Config) -> MeshNodeConfig {
    let mut mac = [0u8; 6];
    unsafe { esp_idf_svc::sys::esp_read_mac(mac.as_mut_ptr(), esp_idf_svc::sys::esp_mac_type_t_ESP_MAC_WIFI_STA) };
    let node_id = format!("esp32-{}", nivela_core::mesh::hex(&mac[3..]));
    MeshNodeConfig {
        name: if config.name.is_empty() { node_id.clone() } else { config.name.clone() },
        node_id,
        room: config.room.clone(),
        platform: "esp32-nimble".into(),
        capabilities: "passive,passive-cgm,update".into(),
        version: env!("CARGO_PKG_VERSION").into(),
        watch_list: Vec::new(),
    }
}

/// La primera vez no tiene formato.
fn mount_disk() -> anyhow::Result<MountedLittlefs<Littlefs<()>>> {
    // SAFETY: nadie más usa esta partición
    let open = || unsafe { Littlefs::<()>::new_partition("storage") };
    if let Ok(disk) = MountedLittlefs::mount(open()?, DISK) {
        return Ok(disk);
    }
    warn!("preparing storage");
    open()?.format()?;
    Ok(MountedLittlefs::mount(open()?, DISK)?)
}

fn spawn_on(core: Core, name: &'static CStr, stack_size: usize, task: impl FnOnce() + Send + 'static) -> anyhow::Result<()> {
    ThreadSpawnConfiguration { name: Some(name), stack_size, pin_to_core: Some(core), ..Default::default() }.set()?;
    thread::Builder::new().stack_size(stack_size).spawn(task)?;
    ThreadSpawnConfiguration::default().set()?;
    Ok(())
}

fn listen_usb(serial: UartDriver<'static>, store: &Store) {
    let _blocking = BlockingStdIo::uart(serial);
    loop {
        let done = config::receive().and_then(|request| match request {
            Request::Setup => store.ask_setup(),
            Request::Save(config) => store.replace(config).inspect(|()| info!("NIVELA-SAVED")),
        });
        match done {
            Ok(()) => {
                thread::sleep(Duration::from_millis(300));
                esp_idf_svc::hal::reset::restart();
            }
            Err(e) => warn!("NIVELA-REJECTED {e}"),
        }
    }
}

/// Escucha sin parar y sin conectarse a nada. Es un escaneo activo porque el sensor solo dice su nombre, de donde sale
/// el serial, cuando se le pregunta.
async fn scan(heard: SyncSender<Advertisement>) -> anyhow::Result<()> {
    let device = BLEDevice::take();
    let mut scan = BLEScan::new();
    // Ventana a la mitad: el Wi-Fi usa la misma antena
    scan.active_scan(true).filter_duplicates(false).interval(100).window(50);
    loop {
        let result = scan
            .start(device, 30_000, |found, data| {
                let _ = heard.try_send(Advertisement {
                    mac: found.addr().to_string().to_ascii_uppercase(),
                    rssi: found.rssi().into(),
                    record: data.payload().to_vec(),
                    seen_at_ms: now_ms(),
                });
                None::<()>
            })
            .await;
        if let Err(e) = result {
            warn!("Bluetooth scan failed: {e:?}");
            thread::sleep(Duration::from_secs(1));
        }
    }
}

struct Reader {
    node: Arc<MeshNode>,
    silence: Silence,
    store: Arc<Store>,
    wake: SyncSender<()>,
}

impl Reader {
    fn run(self, advertisements: Receiver<Advertisement>) {
        loop {
            match advertisements.recv_timeout(SILENCE_CHECK) {
                Ok(ad) => {
                    lock(&self.silence).heard(Instant::now());
                    self.read(ad);
                }
                Err(RecvTimeoutError::Timeout) => self.restart_if_mute(),
                Err(RecvTimeoutError::Disconnected) => return,
            }
        }
    }

    fn read(&self, ad: Advertisement) {
        // Sin la hora no se sabe de cuándo es una lectura
        if ad.seen_at_ms < CLOCK_IS_SET_MS {
            return;
        }
        if self.node.on_advertisement(ad.mac, None, ad.rssi, ad.record, ad.seen_at_ms) {
            info!("new reading: {}", self.node.captures().last().map_or("", |c| &c.text));
            let _ = self.wake.try_send(());
        }
    }

    /// Reinicia la placa entera: el escaneo ya vuelve a empezar cada 30 s, así que si no oye nada es que eso no basta.
    /// Las lecturas por entregar están en el disco.
    fn restart_if_mute(&self) {
        let Some(memory) = lock(&self.silence).restart_due(Instant::now()) else { return };
        if UPDATING.load(Ordering::Acquire) {
            return;
        }
        warn!("NIVELA-NO-BLUETOOTH nothing heard for {} s: restarting the board", memory.silent_secs);
        if let Err(e) = self.store.save_silence(memory) {
            warn!("could not save how long it has been silent: {e:#}");
        }
        esp_idf_svc::hal::reset::restart();
    }
}

struct Sender {
    node: Arc<MeshNode>,
    config: Config,
    store: Arc<Store>,
    wifi: Wifi,
    silence: Silence,
}

impl Sender {
    fn run(mut self, new_readings: Receiver<()>) {
        let started = Instant::now();
        let mut server = Server::new(&self.config);
        let mut clock = None;
        let mut report = update::take_failed(UPDATE_JOURNAL);
        let mut on_trial = update::on_trial();
        let mut next_heartbeat = Instant::now();
        loop {
            if on_trial && started.elapsed() > update::TRIAL {
                update::go_back();
            }
            if let Err(e) = self.wifi.ensure_connected() {
                warn!("NIVELA-NO-WIFI {e:#}");
                server.close();
                thread::sleep(RETRY);
                continue;
            }
            clock = clock.or_else(|| EspSntp::new_default().ok());
            if self.config.token.is_empty() && !self.activate(&mut server) {
                thread::sleep(RETRY);
                continue;
            }
            let uptime = started.elapsed().as_secs() as i64;
            if Instant::now() >= next_heartbeat {
                next_heartbeat = Instant::now() + HEARTBEAT;
                match self.heartbeat(&mut server, uptime, report.as_ref()) {
                    Ok(task) => {
                        report = None;
                        if std::mem::take(&mut on_trial) {
                            update::accept(UPDATE_JOURNAL);
                        }
                        if let Some(task) = task {
                            // Dos conexiones HTTPS a la vez no caben en memoria
                            server.close();
                            UPDATING.store(true, Ordering::Release);
                            report = Some(update::run(task, UPDATE_JOURNAL));
                            UPDATING.store(false, Ordering::Release);
                            next_heartbeat = Instant::now();
                        }
                    }
                    Err(e) => warn!("heartbeat failed: {e:#}"),
                }
            }
            if self.node.pending_readings() > 0 {
                self.deliver(&mut server, uptime);
            }
            let wait = next_heartbeat.saturating_duration_since(Instant::now()).max(Duration::from_millis(100));
            if let Err(RecvTimeoutError::Disconnected) = new_readings.recv_timeout(wait) {
                error!("the reader thread ended: restarting");
                esp_idf_svc::hal::reset::restart();
            }
        }
    }

    fn activate(&mut self, server: &mut Server) -> bool {
        if self.config.code.is_empty() {
            warn!("NIVELA-NOT-ACTIVATED a Mesh code is needed");
            return false;
        }
        match server.redeem(&self.config) {
            Ok(Some(redeemed)) => {
                self.config.code.clear();
                self.config.token = redeemed.device_token;
                self.config.name = redeemed.label;
                self.config.room = redeemed.room;
                if let Err(e) = self.store.save(&self.config) {
                    error!("could not save the token: {e:#}");
                }
                self.node.configure(identity(&self.config));
                info!("NIVELA-ACTIVATED");
                true
            }
            Ok(None) => {
                self.config.code.clear();
                warn!("NIVELA-NOT-ACTIVATED the code is wrong, used or expired");
                false
            }
            Err(e) => {
                warn!("NIVELA-NOT-ACTIVATED {e:#}");
                false
            }
        }
    }

    fn heartbeat(&self, server: &mut Server, uptime: i64, report: Option<&Report>) -> anyhow::Result<Option<Task>> {
        #[derive(Deserialize)]
        struct Reply {
            #[serde(default)]
            tasks: Vec<Task>,
        }
        let silent = lock(&self.silence).silent_secs(Instant::now());
        let mut message: serde_json::Value = serde_json::from_str(&self.node.heartbeat(now_ms(), uptime))?;
        message["bluetoothSilentSecs"] = silent.into();
        if let Some(report) = report {
            message["task"] = serde_json::to_value(report)?;
        }
        let (status, reply) = server.post("/api/nivela/mesh/heartbeat", &message.to_string())?;
        anyhow::ensure!(status == 200, "the server replied {status}");
        let reply: Reply = serde_json::from_slice(&reply)?;
        info!("NIVELA-HEARTBEAT {} sensors nearby, last Bluetooth signal {silent} s ago, {} readings to deliver, {}", self.node.nearby_sensors(), self.node.pending_readings(), memory());
        Ok(reply.tasks.into_iter().next())
    }

    fn deliver(&self, server: &mut Server, uptime: i64) {
        self.node.start_delivery();
        while let Some(body) = self.node.next_delivery(now_ms(), uptime) {
            let status = server.post("/api/nivela/mesh/ingest", &body).map(|(status, _)| status);
            match &status {
                Ok(status) => info!("readings sent: the server replied {status}"),
                Err(e) => warn!("readings not sent, keeping them: {e:#}"),
            }
            self.node.delivery_result(status.ok());
        }
    }
}

fn now_ms() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map_or(0, |t| t.as_millis() as i64)
}

fn memory() -> String {
    use esp_idf_svc::sys::{
        esp_get_free_heap_size, esp_get_minimum_free_heap_size, heap_caps_get_largest_free_block, MALLOC_CAP_8BIT, MALLOC_CAP_INTERNAL,
    };
    let (free, minimum) = unsafe { (esp_get_free_heap_size(), esp_get_minimum_free_heap_size()) };
    let largest = unsafe { heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT) };
    format!("memory {} KB (lowest {}, block {})", free / 1024, minimum / 1024, largest / 1024)
}
