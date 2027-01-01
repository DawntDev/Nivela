//! Wi-Fi y peticiones HTTPS. Es el único archivo que abre conexiones.

use std::io::{self, Read};
use std::time::Duration;

use anyhow::{anyhow, bail, ensure};
use esp_idf_svc::eventloop::EspSystemEventLoop;
use esp_idf_svc::hal::modem::Modem;
use esp_idf_svc::http::client::{Configuration as HttpConfiguration, EspHttpConnection};
use esp_idf_svc::http::Method;
use esp_idf_svc::nvs::EspDefaultNvsPartition;
use esp_idf_svc::wifi::{AuthMethod, BlockingWifi, ClientConfiguration, Configuration, EspWifi, ScanMethod, ScanSortMethod};
use log::info;
use serde::Deserialize;

use crate::config::Config;

const MAX_REPLY: u64 = 16 * 1024;
const USER_AGENT: &str = concat!("nivela-mesh/", env!("CARGO_PKG_VERSION"));

/// Redes que oye la placa: nombre, señal y si pide clave. La más fuerte primero y cada nombre una vez.
pub type Networks = Vec<(String, i8, bool)>;

pub struct NetworkSearch(BlockingWifi<EspWifi<'static>>);

impl NetworkSearch {
    pub fn start(modem: Modem<'static>, events: EspSystemEventLoop, nvs: EspDefaultNvsPartition) -> anyhow::Result<Self> {
        let mut wifi = BlockingWifi::wrap(EspWifi::new(modem, events.clone(), Some(nvs))?, events)?;
        wifi.set_configuration(&Configuration::Client(ClientConfiguration::default()))?;
        wifi.start()?;
        Ok(Self(wifi))
    }

    pub fn search(&mut self) -> anyhow::Result<Networks> {
        let mut found = self.0.scan()?;
        found.sort_by_key(|n| -n.signal_strength);
        let mut networks = Networks::new();
        for n in found {
            if !n.ssid.is_empty() && !networks.iter().any(|(name, ..)| *name == n.ssid.as_str()) {
                networks.push((n.ssid.as_str().into(), n.signal_strength, n.auth_method != Some(AuthMethod::None)));
            }
        }
        networks.truncate(20);
        Ok(networks)
    }
}

pub struct Wifi(BlockingWifi<EspWifi<'static>>);

impl Wifi {
    pub fn start(modem: Modem<'static>, events: EspSystemEventLoop, nvs: EspDefaultNvsPartition, config: &Config) -> anyhow::Result<Self> {
        let mut wifi = BlockingWifi::wrap(EspWifi::new(modem, events.clone(), Some(nvs))?, events)?;
        wifi.set_configuration(&Configuration::Client(ClientConfiguration {
            ssid: config.ssid.as_str().try_into().map_err(|_| anyhow!("the network name is too long"))?,
            password: config.password.as_str().try_into().map_err(|_| anyhow!("the network password is too long"))?,
            auth_method: if config.password.is_empty() { AuthMethod::None } else { AuthMethod::WPA2Personal },
            // Con varios repetidores del mismo nombre, el que mejor se oye
            scan_method: ScanMethod::CompleteScan(ScanSortMethod::Signal),
            ..Default::default()
        }))?;
        wifi.start()?;
        Ok(Self(wifi))
    }

    /// Conecta si hace falta. Vuelve con error si no lo logra, para que quien la usa espere y lo repita.
    pub fn ensure_connected(&mut self) -> anyhow::Result<()> {
        if self.0.is_connected()? && self.0.is_up()? {
            return Ok(());
        }
        let _ = self.0.disconnect();
        self.0.connect()?;
        self.0.wait_netif_up()?;
        info!("Wi-Fi connected: {}", self.0.wifi().sta_netif().get_ip_info()?.ip);
        Ok(())
    }
}

fn connection(buffer: usize) -> anyhow::Result<EspHttpConnection> {
    Ok(EspHttpConnection::new(&HttpConfiguration {
        timeout: Some(Duration::from_secs(15)),
        buffer_size: Some(buffer),
        buffer_size_tx: Some(buffer),
        crt_bundle_attach: Some(esp_idf_svc::sys::esp_crt_bundle_attach),
        keep_alive_enable: true,
        ..Default::default()
    })?)
}

/// El servidor de Nivela. Mantiene la conexión abierta entre un pulso y otro: negociar HTTPS es lo que más cuesta.
pub struct Server {
    url: String,
    token: String,
    open: Option<EspHttpConnection>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Redeemed {
    pub device_token: String,
    pub role: String,
    #[serde(default)]
    pub label: String,
    #[serde(default)]
    pub room: String,
}

impl Server {
    pub fn new(config: &Config) -> Self {
        Self { url: config.server.clone(), token: config.token.clone(), open: None }
    }

    /// Libera la memoria de la conexión.
    pub fn close(&mut self) {
        self.open = None;
    }

    /// Código HTTP y contenido de la respuesta. Una conexión que llevaba rato abierta pudo cerrarse: se repite con otra.
    pub fn post(&mut self, path: &str, body: &str) -> anyhow::Result<(u16, Vec<u8>)> {
        let reused = self.open.is_some();
        match self.try_post(path, body) {
            Err(_) if reused => self.try_post(path, body),
            result => result,
        }
    }

    fn try_post(&mut self, path: &str, body: &str) -> anyhow::Result<(u16, Vec<u8>)> {
        // Si algo falla no vuelve a su sitio, y la siguiente petición abre otra
        let mut http = match self.open.take() {
            Some(http) => http,
            None => connection(1024)?,
        };
        let length = body.len().to_string();
        let mut headers = vec![("Content-Type", "application/json"), ("Content-Length", &length), ("User-Agent", USER_AGENT)];
        if !self.token.is_empty() {
            headers.push(("api-secret", &self.token));
        }
        http.initiate_request(Method::Post, &format!("{}{path}", self.url), &headers)?;
        http.write_all(body.as_bytes())?;
        http.initiate_response()?;
        let status = http.status();
        let mut reply = Vec::new();
        let read = Body(&mut http).take(MAX_REPLY).read_to_end(&mut reply)?;
        if (read as u64) < MAX_REPLY {
            self.open = Some(http);
        }
        Ok((status, reply))
    }

    /// Canjea el código de Mesh por el token de este nodo. `None` si el código no vale: insistir con él no sirve.
    pub fn redeem(&mut self, config: &Config) -> anyhow::Result<Option<Redeemed>> {
        let code: String = config.code.chars().filter(char::is_ascii_alphanumeric).collect::<String>().to_ascii_uppercase();
        let body = serde_json::json!({ "code": code });
        let (status, reply) = self.post("/api/nivela/devices/redeem", &body.to_string())?;
        if status == 401 {
            return Ok(None);
        }
        ensure!(status == 200, "the server replied {status}");
        let redeemed: Redeemed = serde_json::from_slice(&reply)?;
        ensure!(redeemed.role == "mesh-node", "this is not a Mesh node code");
        self.token.clone_from(&redeemed.device_token);
        Ok(Some(redeemed))
    }
}

struct Body<'a>(&'a mut EspHttpConnection);

impl Read for Body<'_> {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        self.0.read(buffer).map_err(io::Error::other)
    }
}

/// Descarga `url` y se la da a `use_body` a medida que llega.
pub fn download<T>(url: &str, use_body: impl FnOnce(&mut dyn Read) -> anyhow::Result<T>) -> anyhow::Result<T> {
    // GitHub redirige a direcciones de más de 1 KB
    let mut http = connection(4096)?;
    http.initiate_request(Method::Get, url, &[("User-Agent", USER_AGENT)])?;
    http.initiate_response()?;
    match http.status() {
        200 => use_body(&mut Body(&mut http)),
        status => bail!("{url} replied {status}"),
    }
}
