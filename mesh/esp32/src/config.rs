//! Lo que la placa necesita saber: la red, el servidor y quién es. Llega por USB y se queda guardado.

use std::io::{stdin, BufRead};

use anyhow::{bail, ensure, Context};
use esp_idf_svc::nvs::{EspDefaultNvsPartition, EspNvs, NvsDefault};
use nivela_core::mesh::silence::SilenceMemory;
use serde::{Deserialize, Serialize};

#[derive(Default, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct Config {
    pub ssid: String,
    pub password: String,
    pub server: String,
    /// Código de Mesh por canjear. Se borra al obtener el token.
    pub code: String,
    pub token: String,
    /// El nombre y la habitación se ponen en el panel y llegan al canjear el código.
    pub name: String,
    pub room: String,
}

pub struct Store(EspNvs<NvsDefault>);

impl Store {
    pub fn open(partition: EspDefaultNvsPartition) -> anyhow::Result<Self> {
        Ok(Self(EspNvs::new(partition, "nivela", true)?))
    }

    pub fn load(&self) -> Option<Config> {
        let mut buffer = vec![0; self.0.str_len("config").ok()??];
        let text = self.0.get_str("config", &mut buffer).ok()??;
        serde_json::from_str(text).ok()
    }

    pub fn save(&self, config: &Config) -> anyhow::Result<()> {
        Ok(self.0.set_str("config", &serde_json::to_string(config)?)?)
    }

    /// Guarda lo que llegó por USB. Sin código nuevo y con el mismo servidor sigue siendo el mismo nodo: solo cambió de red.
    pub fn replace(&self, mut config: Config) -> anyhow::Result<()> {
        if let Some(old) = self.load().filter(|old| config.code.is_empty() && old.server == config.server) {
            config.token = old.token;
            config.name = old.name;
            config.room = old.room;
        }
        self.save(&config)
    }

    /// Deja pedido que el siguiente arranque, y solo ese, sea para configurar. Lo que ya había guardado no se pierde.
    pub fn ask_setup(&self) -> anyhow::Result<()> {
        Ok(self.0.set_u8("setup", 1)?)
    }

    pub fn take_setup(&self) -> bool {
        self.0.remove("setup").unwrap_or(false)
    }

    /// Para el siguiente arranque, y solo ese: cuánto llevaba la placa sin oír nada por Bluetooth.
    pub fn save_silence(&self, silence: SilenceMemory) -> anyhow::Result<()> {
        Ok(self.0.set_u64("silence", u64::from(silence.restarts) << 32 | u64::from(silence.silent_secs))?)
    }

    pub fn take_silence(&self) -> SilenceMemory {
        let saved = self.0.get_u64("silence").ok().flatten().unwrap_or(0);
        if saved != 0 {
            let _ = self.0.remove("silence");
        }
        SilenceMemory { silent_secs: saved as u32, restarts: (saved >> 32) as u32 }
    }
}

pub enum Request {
    /// Reiniciar para buscar redes y esperar la configuración.
    Setup,
    Save(Config),
}

/// Espera `NIVELA-SETUP` o una línea `NIVELA <crc32> <json>`. El puerto serie pierde bytes, y sin la suma se guardaría
/// una clave a medias.
pub fn receive() -> anyhow::Result<Request> {
    let mut line = Vec::new();
    stdin().lock().read_until(b'\n', &mut line)?;
    let line = String::from_utf8_lossy(&line);
    if line.contains("NIVELA-SETUP") {
        return Ok(Request::Setup);
    }
    let Some((_, message)) = line.trim().split_once("NIVELA ") else { bail!("not a configuration") };
    let (sum, json) = message.split_once(' ').context("incomplete line")?;
    ensure!(u32::from_str_radix(sum, 16) == Ok(crc32(json)), "damaged line");
    let config: Config = serde_json::from_str(json)?;
    ensure!(!config.ssid.is_empty() && config.server.starts_with("http"), "missing data");
    Ok(Request::Save(Config { server: config.server.trim_end_matches('/').into(), ..config }))
}

pub fn crc32(text: &str) -> u32 {
    unsafe { esp_idf_svc::sys::esp_rom_crc32_le(0, text.as_ptr(), text.len() as u32) }
}
