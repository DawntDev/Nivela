//! Lo que ya llegó a Clarity y el lote que está en camino. Cada lote se guarda antes de mandarlo y se repite tal cual
//! hasta que Dexcom lo confirma: así una red que se corta no pierde ni duplica nada.

use std::collections::{BTreeMap, BTreeSet};
use std::fs::{self, File, OpenOptions};
use std::io::{ErrorKind, Write};
use std::path::{Path, PathBuf};

use serde::{de::DeserializeOwned, Deserialize, Serialize};
use serde_json::Value;

use super::codec::{stable_uuid, uuid};
use super::protocol::{post, Batch};
use super::records::{self, event_content, event_record, glucose_record, session_records, EventContent, EventStatus, Offset, Source};
use super::{storage_error, ClarityError, ClarityEvent, ClaritySensor};

/// Máximo por lote de lecturas y, aparte, de registros.
const LIMIT: usize = 256;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
struct SavedEvent {
    id: String,
    content: EventContent,
    /// Cuántas veces se borró: si vuelve a aparecer, Clarity lo ve como uno nuevo.
    revision: u32,
    deleted: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct Pending {
    times: Vec<i64>,
    sessions: Vec<String>,
    events: BTreeMap<String, SavedEvent>,
    body: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct State {
    installation: String,
    sequence: i32,
    sources: Vec<Source>,
    sessions: BTreeSet<String>,
    events: BTreeMap<String, SavedEvent>,
    pending: Option<Pending>,
    last_upload: Option<i64>,
}

pub struct Outbox {
    folder: PathBuf,
    account: String,
    state: State,
    /// Horas de las lecturas que Clarity ya tiene. Van aparte, en un archivo que solo crece.
    sent: BTreeSet<i64>,
}

#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub struct Progress {
    pub sent: u32,
    pub last_reading: Option<i64>,
    pub pending: u32,
    pub last_upload: Option<i64>,
}

impl Outbox {
    pub fn open(root: &Path, account: &str) -> Result<Self, ClarityError> {
        let folder = root.join(account);
        fs::create_dir_all(&folder).map_err(storage_error)?;
        let state = match read_json(&folder.join("state.json"))? {
            Some(state) => state,
            None => {
                let state = State {
                    installation: uuid(), sequence: 0, sources: vec![], sessions: BTreeSet::new(),
                    events: BTreeMap::new(), pending: None, last_upload: None,
                };
                write_json(&folder.join("state.json"), &state)?;
                state
            }
        };
        let bytes = match fs::read(folder.join("sent.bin")) {
            Ok(bytes) => bytes,
            Err(e) if e.kind() == ErrorKind::NotFound => vec![],
            Err(e) => return Err(storage_error(e)),
        };
        let times = bytes.chunks_exact(8);
        if !times.remainder().is_empty() {
            // Se apagó a media escritura: ese lote sigue pendiente y se vuelve a apuntar entero
            let whole = (bytes.len() - times.remainder().len()) as u64;
            OpenOptions::new().write(true).open(folder.join("sent.bin")).and_then(|f| f.set_len(whole)).map_err(storage_error)?;
        }
        let sent = times.map(|b| i64::from_le_bytes(b.try_into().expect("8 bytes"))).collect();
        Ok(Self { folder, account: account.to_owned(), state, sent })
    }

    pub fn progress(&self) -> Progress {
        Progress {
            sent: self.sent.len() as u32,
            last_reading: self.sent.last().copied(),
            pending: self.state.pending.as_ref().map_or(0, |p| p.times.len() + p.events.len()) as u32,
            last_upload: self.state.last_upload,
        }
    }

    pub fn pending(&self) -> Option<&str> {
        self.state.pending.as_ref().map(|p| p.body.as_str())
    }

    /// Cambia el estado solo si se pudo guardar.
    fn save(&mut self, next: State) -> Result<(), ClarityError> {
        write_json(&self.folder.join("state.json"), &next)?;
        self.state = next;
        Ok(())
    }

    /// Prepara el siguiente lote, o deja el que ya esperaba. Falso si no hay nada que mandar.
    pub fn prepare(&mut self, sensors: &[ClaritySensor], diary: Option<&Diary>, since: i64, now: i64, offset: Offset) -> Result<bool, ClarityError> {
        let mut next = self.state.clone();
        let remembered = records::remember(&mut next.sources, sensors, now);
        if next.pending.is_some() {
            if remembered {
                self.save(next)?;
            }
            return Ok(true);
        }
        let (mut started, mut readings, mut changes): (Vec<Value>, Vec<Value>, Vec<Value>) = Default::default();
        let mut pending = Pending { times: vec![], sessions: vec![], events: BTreeMap::new(), body: String::new() };
        let mut transmitter = String::new();
        for r in records::select(sensors, &next.sources, &self.sent, since, now, LIMIT) {
            transmitter = records::transmitter_id(&next.installation, &r.sensor.name);
            if !next.sessions.contains(&r.sensor.name) && !pending.sessions.contains(&r.sensor.name) {
                started.extend(session_records(&r, &transmitter, offset));
                pending.sessions.push(r.sensor.name.clone());
            }
            readings.push(glucose_record(&r, &transmitter, offset));
            pending.times.push(r.time);
        }
        for (key, event, status) in diary.map(|d| self.changes(d, since, now)).unwrap_or_default() {
            changes.push(event_record(&event.content, &event.id, status, now, offset));
            pending.events.insert(key, event);
        }
        if readings.is_empty() && changes.is_empty() {
            if remembered {
                self.save(next)?;
            }
            return Ok(false);
        }
        next.sequence = next.sequence.wrapping_add(1);
        pending.body = post(&Batch {
            account: &self.account,
            installation: &next.installation,
            sequence: next.sequence,
            transmitter: &transmitter,
            groups: &[("SensorSessionRecord", started), ("GlucoseRecord", readings), ("UserEventRecord", changes)],
        })?;
        next.pending = Some(pending);
        self.save(next)?;
        Ok(true)
    }

    fn changes(&self, diary: &Diary, since: i64, now: i64) -> Vec<(String, SavedEvent, EventStatus)> {
        let current: BTreeMap<&str, EventContent> = diary.events.iter().filter_map(|e| Some((e.id.as_str(), event_content(e)?))).collect();
        let mut out = Vec::new();
        for (key, saved) in &self.state.events {
            // Un diario a medio leer no demuestra que algo se borró
            if diary.complete && !saved.deleted && !current.contains_key(key.as_str()) {
                out.push((key.clone(), SavedEvent { deleted: true, revision: saved.revision + 1, ..saved.clone() }, EventStatus::Deleted));
            }
        }
        for (key, content) in current {
            if content.time < since || content.time > now {
                continue;
            }
            let saved = self.state.events.get(key);
            let active = saved.filter(|s| !s.deleted);
            if active.is_some_and(|s| s.content == content) {
                continue;
            }
            let revision = saved.map_or(0, |s| s.revision);
            let id = active.map_or_else(|| stable_uuid(&format!("{}/event/{key}/{revision}", self.state.installation)), |s| s.id.clone());
            let status = if active.is_some() { EventStatus::Updated } else { EventStatus::New };
            out.push((key.to_owned(), SavedEvent { id, content, revision, deleted: false }, status));
        }
        out.truncate(LIMIT);
        out
    }

    /// Dexcom confirmó el lote. Las horas se apuntan antes de soltarlo: si se apaga en medio, se repite y Dexcom
    /// responde que ya lo tenía.
    pub fn acknowledge(&mut self, now: i64) -> Result<(u32, u32), ClarityError> {
        let mut next = self.state.clone();
        let Some(pending) = next.pending.take() else { return Ok((0, 0)) };
        if !pending.times.is_empty() {
            let bytes: Vec<u8> = pending.times.iter().flat_map(|t| t.to_le_bytes()).collect();
            let mut file = private().append(true).create(true).open(self.folder.join("sent.bin")).map_err(storage_error)?;
            file.write_all(&bytes).and_then(|()| file.sync_all()).map_err(storage_error)?;
        }
        let done = (pending.times.len() as u32, pending.events.len() as u32);
        next.sessions.extend(pending.sessions);
        next.events.extend(pending.events);
        next.last_upload = Some(now);
        self.save(next)?;
        self.sent.extend(pending.times);
        Ok(done)
    }
}

/// Lo que la persona registró. [complete] es falso si no se pudo leer entero.
pub struct Diary<'a> {
    pub events: &'a [ClarityEvent],
    pub complete: bool,
}

fn private() -> OpenOptions {
    let mut options = OpenOptions::new();
    #[cfg(unix)]
    std::os::unix::fs::OpenOptionsExt::mode(&mut options, 0o600);
    options
}

/// Escribe al lado y cambia el nombre: nunca queda un archivo a medias.
pub fn write_private(path: &Path, bytes: &[u8]) -> Result<(), ClarityError> {
    let temporary = path.with_extension("tmp");
    let write = || {
        let mut file = private().write(true).create(true).truncate(true).open(&temporary)?;
        file.write_all(bytes)?;
        file.sync_all()?;
        fs::rename(&temporary, path)?;
        path.parent().map_or(Ok(()), |folder| File::open(folder)?.sync_all())
    };
    write().map_err(storage_error)
}

pub fn write_json<T: Serialize>(path: &Path, value: &T) -> Result<(), ClarityError> {
    write_private(path, &serde_json::to_vec(value).map_err(storage_error)?)
}

pub fn read_json<T: DeserializeOwned>(path: &Path) -> Result<Option<T>, ClarityError> {
    match fs::read(path) {
        Ok(bytes) => serde_json::from_slice(&bytes).map(Some).map_err(storage_error),
        Err(e) if e.kind() == ErrorKind::NotFound => Ok(None),
        Err(e) => Err(storage_error(e)),
    }
}
