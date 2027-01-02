//! La conversación con un sensor AiDEX X, LinX o Lumi por Bluetooth: qué contestarle y qué lecturas trae cada mensaje.
//!
//! Hace lo mismo que `app/phone/src/main/cpp/aidexx/java.cpp` del motor de Juggluco, pero sin Bluetooth, sin reloj y sin
//! archivos: quien la usa le pasa lo que llegó y guarda [`AidexState`]. Las características son:
//! - `f001`: la clave del sensor, solo al emparejar.
//! - `f002`: la clave de la conexión (al leerla), órdenes y respuestas.
//! - `f003`: la glucosa de cada minuto.

use std::collections::BTreeSet;
use std::sync::{Mutex, MutexGuard};

use chrono::{DateTime, Datelike, NaiveDate, Timelike};

use super::aidex_x::{
    aidex_aes_cfb128_decrypt, aidex_aes_cfb128_encrypt, aidex_append_crc16, aidex_crc16_ccitt_false, aidex_crc8_maxim,
    aidex_derive_ask_key, aidex_derive_iv, aidex_passive_points, aidex_trend_to_rate, AIDEX_X_MAX_MGDL, AIDEX_X_MIN_MGDL,
};

/// El sensor manda 1023 cuando no pudo medir.
const NO_VALUE: i32 = 1023;
/// Una lectura puede ir adelantada al reloj del teléfono hasta aquí; más, es de otro momento.
const AHEAD_SECS: i64 = 30;
/// Veces que se insiste en desvincular o borrar antes de dejarlo.
const TRIES: u8 = 5;

const ASK_INFO: u8 = 0x10;
const ASK_LATEST: u8 = 0x11;
const SET_START: u8 = 0x20;
const ASK_START: u8 = 0x21;
const ASK_RANGE: u8 = 0x22;
const ASK_HISTORY: u8 = 0x23;
const UNPAIR: u8 = 0xF2;
const CLEAR: u8 = 0xF3;

/// Lo que hay que recordar de un sensor entre una conexión y otra.
///
/// Los minutos se cuentan desde la primera vez que se puso. Si el sensor se reinicia vuelve a contar desde cero, y
/// `offset` es lo que hay que sumarle para seguir la misma cuenta.
#[derive(Debug, Clone, Default, PartialEq, serde::Serialize, serde::Deserialize, uniffi::Record)]
pub struct AidexState {
    pub serial: String,
    /// La que da el sensor al emparejar; vacía si aún no la dio.
    pub key: Vec<u8>,
    /// Cuándo se puso, en segundos; 0 si no se sabe.
    pub start: i64,
    pub offset: i32,
    /// Segundos que no caben en los minutos de `offset`.
    pub shift: i32,
    /// La hora de inicio sigue valiendo: no hay que volver a preguntarla.
    pub timed: bool,
    /// Hasta este minuto no falta ninguna lectura.
    pub received: i32,
    /// El último minuto que el sensor dice tener.
    pub present: i32,
    /// Uno más que el último minuto guardado.
    pub count: i32,
    /// Minutos entre `received` y `count` de los que no llegó nada.
    pub missing: Vec<i32>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct AidexPoint {
    pub minute: i32,
    /// En segundos.
    pub time: i64,
    pub mgdl: i32,
    /// mg/dL por minuto. Solo la traen las lecturas del momento, no las del historial.
    pub rate: Option<f32>,
}

/// Qué hacer después de un mensaje del sensor.
#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum AidexNext {
    Wait,
    /// Escribirlo en `f002`, ya cifrado.
    Write { command: Vec<u8> },
    Disconnect,
    Unpaired,
    UnpairFailed,
    Cleared,
    ClearFailed,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct AidexStep {
    pub points: Vec<AidexPoint>,
    pub next: AidexNext,
}

/// La hora del teléfono, que se le da al sensor al activarlo.
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct AidexClock {
    pub now: i64,
    /// Segundos respecto a UTC, con el horario de verano incluido.
    pub utc_offset: i32,
    pub summer_time: bool,
}

/// Qué dijo el sensor de su hora de inicio en esta conexión.
#[derive(Clone, Copy, PartialEq)]
enum Start {
    Unasked,
    /// Está sin activar: hay que darle la hora.
    Empty,
    JustSet,
}

#[derive(Clone, Copy, PartialEq)]
enum Wish {
    Nothing,
    Unpair(u8),
    Clear(u8),
}

struct Inner {
    state: AidexState,
    iv: Vec<u8>,
    session_key: Option<Vec<u8>>,
    /// La conexión empezó con la clave de una anterior.
    resumed: bool,
    start: Start,
    wish: Wish,
    missing: BTreeSet<i32>,
    /// Minutos desde `count` que ya se trataron, aunque el sensor no tuviera valor.
    settled: BTreeSet<i32>,
}

#[derive(uniffi::Object)]
pub struct AidexSession(Mutex<Inner>);

#[uniffi::export]
impl AidexSession {
    #[uniffi::constructor]
    pub fn new(state: AidexState) -> Self {
        let iv = aidex_derive_iv(bare_serial(&state.serial).to_owned());
        let missing = state.missing.iter().copied().collect();
        Self(Mutex::new(Inner {
            state,
            iv,
            session_key: None,
            resumed: false,
            start: Start::Unasked,
            wish: Wish::Nothing,
            missing,
            settled: BTreeSet::new(),
        }))
    }

    /// Para guardarlo. Vale en cualquier momento.
    pub fn state(&self) -> AidexState {
        let inner = self.lock();
        AidexState { missing: inner.missing.iter().copied().collect(), ..inner.state.clone() }
    }

    /// Se abrió la conexión. Cierto si vale la clave que ya había; si no, hay que pedirla con [`ask_key`](Self::ask_key).
    pub fn connected(&self, bonded: bool) -> bool {
        let mut inner = self.lock();
        inner.session_key = None;
        inner.resumed = bonded && !inner.state.key.is_empty();
        inner.resumed
    }

    /// Lo que se escribe en `f001` para que el sensor mande su clave.
    pub fn ask_key(&self) -> Vec<u8> {
        aidex_derive_ask_key(bare_serial(&self.lock().state.serial).to_owned())
    }

    /// Lo que llegó por `f001`. Falso si no es una clave.
    pub fn on_key(&self, value: Vec<u8>) -> bool {
        let good = value.len() == 16;
        if good {
            self.lock().state.key = value;
        }
        good
    }

    /// Lo que se leyó de `f002`: la clave de esta conexión, cifrada con la del sensor.
    pub fn on_session_key(&self, value: Vec<u8>) -> AidexNext {
        self.lock().session(value)
    }

    /// Lo que llegó por `f002`. `bonded`: el teléfono ya está vinculado en este momento.
    pub fn on_control(&self, value: Vec<u8>, bonded: bool, clock: AidexClock) -> AidexStep {
        let mut points = Vec::new();
        let next = self.lock().control(&value, bonded, clock, &mut points);
        AidexStep { points, next }
    }

    /// Lo que llegó por `f003`.
    pub fn on_current(&self, value: Vec<u8>, now: i64) -> AidexStep {
        let mut points = Vec::new();
        let next = self.lock().current(&value, now, &mut points);
        AidexStep { points, next }
    }

    /// Un anuncio completo, de 62 bytes, oído sin conectarse.
    pub fn on_advert(&self, value: Vec<u8>, now: i64) -> Vec<AidexPoint> {
        let mut points = Vec::new();
        self.lock().advert(&value, now, &mut points);
        points
    }

    /// Al volver a conectar, en vez de seguir, se desvincula.
    pub fn request_unpair(&self) {
        self.lock().wish = Wish::Unpair(1);
    }

    /// Al volver a conectar se borra el sensor, que queda sin activar.
    pub fn request_clear(&self) {
        self.lock().wish = Wish::Clear(1);
    }
}

impl AidexSession {
    fn lock(&self) -> MutexGuard<'_, Inner> {
        self.0.lock().unwrap_or_else(|e| e.into_inner())
    }
}

/// Juggluco antepone una letra según la marca (`x`, `L`, `i`); la clave sale de los diez últimos.
fn bare_serial(serial: &str) -> &str {
    let s = serial.trim();
    s.len().checked_sub(10).and_then(|at| s.get(at..)).unwrap_or(s)
}

fn word(data: &[u8], at: usize) -> Option<u16> {
    Some(u16::from_le_bytes(data.get(at..at + 2)?.try_into().ok()?))
}

fn glucose(word: u16) -> i32 {
    i32::from(word & 0x03FF)
}

fn plausible(mgdl: i32) -> bool {
    (AIDEX_X_MIN_MGDL..=AIDEX_X_MAX_MGDL).contains(&mgdl)
}

/// Un mensaje descifrado sin su CRC, o `None` si no cuadra.
fn checked(plain: &[u8]) -> Option<&[u8]> {
    let (data, crc) = plain.split_at(plain.len().checked_sub(2)?);
    (aidex_crc16_ccitt_false(data.to_vec()).to_le_bytes() == crc).then_some(data)
}

/// Año, mes, día, hora, minuto y segundo locales, y la zona en cuartos de hora. `None` si está sin poner.
fn local_time(data: &[u8]) -> Option<i64> {
    let year = word(data, 0).filter(|y| *y >= 2010)?;
    let zone = i64::from(data[7] as i8) + i64::from(data[8]);
    let date = NaiveDate::from_ymd_opt(year.into(), data[2].into(), data[3].into())?;
    let time = date.and_hms_opt(data[4].into(), data[5].into(), data[6].into())?;
    Some(time.and_utc().timestamp() - zone * 900)
}

fn set_start(clock: AidexClock) -> Vec<u8> {
    let local = DateTime::from_timestamp(clock.now + i64::from(clock.utc_offset), 0).unwrap_or_default();
    let summer = if clock.summer_time { 4 } else { 0 };
    let mut command = vec![SET_START];
    command.extend((local.year() as u16).to_le_bytes());
    command.extend([local.month(), local.day(), local.hour(), local.minute(), local.second()].map(|n| n as u8));
    command.push((clock.utc_offset / 900 - summer) as i8 as u8);
    command.push(summer as u8);
    command
}

impl Inner {
    fn session(&mut self, value: Vec<u8>) -> AidexNext {
        let opened = (value.len() == 17)
            .then(|| aidex_aes_cfb128_decrypt(value, self.state.key.clone(), self.iv.clone()))
            .flatten()
            .filter(|plain| aidex_crc8_maxim(plain[..16].to_vec()) == plain[16]);
        let Some(mut key) = opened else {
            // Con esta clave ya no se entiende al sensor: la próxima vez se pide otra
            self.state.key.clear();
            return AidexNext::Disconnect;
        };
        key.truncate(16);
        self.session_key = Some(key);
        match self.wish {
            Wish::Clear(_) => self.send(&[CLEAR]),
            Wish::Unpair(_) => self.send(&[UNPAIR]),
            Wish::Nothing if self.resumed && self.state.timed => self.send(&[0x35, 0x01]),
            Wish::Nothing => self.send(&[ASK_INFO]),
        }
    }

    fn send(&self, command: &[u8]) -> AidexNext {
        self.session_key
            .clone()
            .and_then(|key| aidex_aes_cfb128_encrypt(aidex_append_crc16(command.to_vec()), key, self.iv.clone()))
            .map_or(AidexNext::Disconnect, |command| AidexNext::Write { command })
    }

    fn open(&self, value: &[u8]) -> Option<Vec<u8>> {
        let plain = aidex_aes_cfb128_decrypt(value.to_vec(), self.session_key.clone()?, self.iv.clone())?;
        Some(checked(&plain)?.to_vec())
    }

    fn control(&mut self, value: &[u8], bonded: bool, clock: AidexClock, points: &mut Vec<AidexPoint>) -> AidexNext {
        let Some(data) = self.open(value) else { return AidexNext::Disconnect };
        let &[command, result, ref rest @ ..] = data.as_slice() else { return AidexNext::Wait };
        match (command, result) {
            (ASK_INFO, 1) => match self.start {
                Start::Empty => self.send(&[0x31, 0x01]),
                Start::Unasked if self.state.timed && self.resumed => self.send(&[0x35, 0x01]),
                _ => self.send(&[ASK_START]),
            },
            (ASK_LATEST, 1) => self.latest(rest, clock.now, points),
            (SET_START, 0 | 1) => {
                self.start = Start::JustSet;
                self.send(&[ASK_START])
            }
            (ASK_START, 1) => self.started(rest, bonded),
            (ASK_RANGE, 1) => self.range(rest),
            (ASK_HISTORY, 1) => self.history(rest, points),
            (0x31, 1) => self.send(&set_start(clock)),
            (0x34, 1) => self.send(&[ASK_LATEST]),
            (0x35, 1) => self.send(&[0x34, 0x01]),
            (UNPAIR, 1) => {
                self.wish = Wish::Nothing;
                AidexNext::Unpaired
            }
            (UNPAIR, 0) => {
                self.wish = match self.wish {
                    Wish::Unpair(n) if n < TRIES => Wish::Unpair(n + 1),
                    _ => Wish::Nothing,
                };
                AidexNext::UnpairFailed
            }
            (CLEAR, 1) => {
                self.wish = Wish::Nothing;
                self.state.key.clear();
                self.state.timed = false;
                AidexNext::Cleared
            }
            (CLEAR, 0) => {
                self.wish = match self.wish {
                    Wish::Clear(n) if n < TRIES => Wish::Clear(n + 1),
                    _ => Wish::Nothing,
                };
                AidexNext::ClearFailed
            }
            _ => AidexNext::Wait,
        }
    }

    fn started(&mut self, data: &[u8], bonded: bool) -> AidexNext {
        if data.len() < 9 {
            return AidexNext::Disconnect;
        }
        let Some(start) = local_time(data) else {
            self.start = Start::Empty;
            return AidexNext::Disconnect;
        };
        self.start = Start::Unasked;
        let known = self.time(self.state.offset);
        let fresh = self.state.start == 0 || self.state.count == 0;
        if start != known {
            if fresh {
                self.state.start = start;
            } else if start > known {
                // Se reinició: sus minutos vuelven a empezar y aquí siguen la cuenta
                let gap = start - self.state.start;
                self.state.offset = (gap / 60) as i32;
                self.state.shift = (gap % 60) as i32;
            } else {
                return AidexNext::Disconnect;
            }
        }
        self.state.timed = true;
        if !self.resumed && bonded {
            // Recién vinculado: se entra otra vez, ya con la clave
            AidexNext::Disconnect
        } else if start != known {
            self.send(&[0x35, 0x01])
        } else {
            self.send(&[ASK_RANGE])
        }
    }

    fn latest(&mut self, data: &[u8], now: i64, points: &mut Vec<AidexPoint>) -> AidexNext {
        let (Some(raw), Some(value), Some(&trend)) = (word(data, 0), word(data, 5), data.get(4)) else {
            return AidexNext::Disconnect;
        };
        let minute = i32::from(raw) + self.state.offset;
        if minute >= self.state.count {
            self.live(minute, glucose(value), trend as i8, now, points);
            self.state.present = minute;
        } else if minute < self.state.count - 1 {
            // Va por detrás de lo que ya se guardó: se reinició
            self.state.timed = false;
        } else {
            self.state.present = minute;
        }
        if !self.state.timed {
            return self.send(&[ASK_START]);
        }
        if raw == 0 {
            return AidexNext::Disconnect;
        }
        self.catch_up()
    }

    fn range(&mut self, data: &[u8]) -> AidexNext {
        if data.len() < 6 || data[..4] != [1, 0, 1, 0] {
            return AidexNext::Wait;
        }
        let Some(last) = word(data, data.len() - 2) else { return AidexNext::Wait };
        self.state.present = i32::from(last) + self.state.offset;
        self.catch_up()
    }

    /// Pide lo que falte; si no falta nada, a esperar.
    fn catch_up(&self) -> AidexNext {
        let next = self.state.received + 1;
        if next < self.state.present { self.ask_history(next) } else { AidexNext::Wait }
    }

    fn ask_history(&self, minute: i32) -> AidexNext {
        let [low, high] = ((minute - self.state.offset).max(1) as u16).to_le_bytes();
        self.send(&[ASK_HISTORY, low, high])
    }

    fn history(&mut self, data: &[u8], points: &mut Vec<AidexPoint>) -> AidexNext {
        let Some(first) = word(data, 0) else { return AidexNext::Wait };
        let mut minute = i32::from(first) + self.state.offset;
        if minute <= self.state.received {
            if first != 0 {
                return AidexNext::Wait;
            }
            self.state.timed = false;
            return AidexNext::Disconnect;
        }
        for value in data[2..].chunks_exact(2) {
            self.past(minute, glucose(u16::from_le_bytes([value[0], value[1]])), points);
            minute += 1;
        }
        self.state.received = minute - 1;
        self.forget_old();
        if minute < self.state.present { self.ask_history(minute) } else { AidexNext::Wait }
    }

    fn current(&mut self, value: &[u8], now: i64, points: &mut Vec<AidexPoint>) -> AidexNext {
        let Some(data) = self.open(value) else { return AidexNext::Disconnect };
        // 1: glucosa. 3: la última, el sensor terminó
        if data.len() != 15 || !matches!(data[0], 1 | 3) {
            return AidexNext::Wait;
        }
        let minute = i32::from(u16::from_le_bytes([data[4], data[5]])) + self.state.offset;
        self.live(minute, glucose(u16::from_le_bytes([data[6], data[7]])), data[3] as i8, now, points);
        if data[0] == 3 || !self.state.timed { AidexNext::Disconnect } else { AidexNext::Wait }
    }

    fn advert(&mut self, value: &[u8], now: i64, points: &mut Vec<AidexPoint>) {
        if value.len() != 62 || !self.state.timed {
            return;
        }
        if aidex_passive_points(&value[11..31]).is_none() {
            return;
        }
        let minute = i32::from(u16::from_le_bytes([value[11], value[12]])) + self.state.offset;
        if minute < self.state.count {
            return;
        }
        // Los dos minutos de antes vienen aunque el de ahora no tenga valor
        for (back, at) in [(1, 19), (2, 22)] {
            if minute >= back {
                self.past(minute - back, glucose(u16::from_le_bytes([value[at], value[at + 1]])), points);
            }
        }
        self.state.present = minute;
        let mgdl = glucose(u16::from_le_bytes([value[16], value[17]]));
        self.live(minute, mgdl, value[15] as i8, now, points);
    }

    fn time(&self, minute: i32) -> i64 {
        self.state.start + i64::from(self.state.shift) + i64::from(minute) * 60
    }

    /// Los minutos entre lo último guardado y este quedan pendientes.
    fn reach(&mut self, minute: i32) {
        for m in self.state.count..minute {
            if !self.settled.contains(&m) {
                self.missing.insert(m);
            }
        }
        self.settled.insert(minute);
        self.missing.remove(&minute);
    }

    fn past(&mut self, minute: i32, mgdl: i32, points: &mut Vec<AidexPoint>) {
        if !plausible(mgdl) {
            return;
        }
        self.reach(minute);
        points.push(AidexPoint { minute, time: self.time(minute), mgdl, rate: None });
    }

    fn live(&mut self, minute: i32, mgdl: i32, trend: i8, now: i64, points: &mut Vec<AidexPoint>) {
        let time = self.time(minute);
        if !self.state.timed || time > now + AHEAD_SECS {
            return;
        }
        self.reach(minute);
        if mgdl >= NO_VALUE {
            return;
        }
        self.state.count = self.state.count.max(minute + 1);
        if mgdl == 0 {
            // Sin valor todavía: se vuelve a pedir con el historial
            self.missing.insert(minute);
        }
        let hole = self.missing.range(self.state.received + 1..self.state.count).next();
        let complete = hole.map_or(self.state.count - 1, |m| m - 1);
        if hole.is_some() || complete > 0 {
            self.state.received = complete;
        }
        self.forget_old();
        if plausible(mgdl) {
            points.push(AidexPoint { minute, time: time.min(now), mgdl, rate: Some(aidex_trend_to_rate(trend)) });
        }
    }

    fn forget_old(&mut self) {
        let (received, count) = (self.state.received, self.state.count);
        self.missing.retain(|m| *m > received);
        self.settled.retain(|m| *m >= count);
    }
}

#[cfg(test)]
#[path = "aidex_session_tests.rs"]
pub(crate) mod tests;
