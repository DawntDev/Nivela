//! Reparto de la cola: qué lote mandar y qué hacer con cada respuesta. Quien la usa solo hace la petición HTTP.

use tracing::warn;

use super::limits::BATCH;
use super::spool::{EntrySpool, GlucoseEntry};

/// Rechazos (enviada sola) a partir de los cuales una lectura se aparta, si el servidor sí acepta otras.
const REJECTIONS_BEFORE_ASIDE: u32 = 3;

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Reply {
    Accepted,
    /// El servidor contestó que este contenido no le vale: insistir con lo mismo no sirve.
    Rejected,
    /// Sin conexión, sin permiso o servidor ocupado: el lote está bien y hay que esperar.
    Unavailable,
}

impl Reply {
    /// `None` si no hubo respuesta.
    pub fn from_status(status: Option<u16>) -> Self {
        match status {
            Some(200..=299) => Reply::Accepted,
            Some(400 | 413 | 422 | 500) => Reply::Rejected,
            _ => Reply::Unavailable,
        }
    }
}

/// Si el servidor rechaza un lote, lo parte por la mitad hasta aislar la lectura que falla, para que una sola no
/// retenga a las demás.
#[derive(Debug, Default)]
pub struct Delivery {
    waiting: Vec<Vec<GlucoseEntry>>,
    sent: Vec<GlucoseEntry>,
    accepted_any: bool,
    rejected: Vec<(GlucoseEntry, u32)>,
}

impl Delivery {
    pub fn start(spool: &EntrySpool) -> Self {
        Self { waiting: vec![spool.peek_batch(BATCH)], ..Self::default() }
    }

    /// Siguiente lote por mandar. Al terminar aparta las lecturas que el servidor no acepta nunca.
    pub fn next(&mut self, spool: &mut EntrySpool) -> Option<Vec<GlucoseEntry>> {
        if let Some(batch) = self.waiting.pop().filter(|b| !b.is_empty()) {
            self.sent.clone_from(&batch);
            return Some(batch);
        }
        for (entry, times) in std::mem::take(&mut self.rejected) {
            if self.accepted_any && times >= REJECTIONS_BEFORE_ASIDE {
                warn!(id = %entry.id, "setting aside a reading the server keeps rejecting");
                spool.set_aside(&entry);
            }
        }
        None
    }

    /// Respuesta al último lote que dio [`Self::next`].
    pub fn reply(&mut self, reply: Reply, spool: &mut EntrySpool) {
        let mut sent = std::mem::take(&mut self.sent);
        match reply {
            Reply::Accepted => {
                self.accepted_any = true;
                spool.ack_entries(&sent);
            }
            Reply::Unavailable => self.waiting.clear(),
            Reply::Rejected if sent.len() > 1 => {
                let newer = sent.split_off(sent.len() / 2);
                self.waiting.push(newer);
                self.waiting.push(sent);
            }
            Reply::Rejected => {
                let Some(entry) = sent.pop() else { return };
                let times = spool.note_rejection(&entry);
                warn!(id = %entry.id, times, "server rejected a reading");
                self.rejected.push((entry, times));
                // Si no acepta ninguna, el problema es del servidor: no se insiste ni se descarta nada
                if !self.accepted_any && self.rejected.len() >= 3 {
                    self.waiting.clear();
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn reading(minute: i64) -> GlucoseEntry {
        let json = serde_json::json!({"_id": format!("x1#{minute}"), "sgv": 100, "date": 1_800_000_000_000 + minute * 60_000, "sensorId": "x1"});
        serde_json::from_value(json).unwrap()
    }

    fn deliver(spool: &mut EntrySpool, mut server: impl FnMut(&[GlucoseEntry]) -> Option<u16>) {
        let mut delivery = Delivery::start(spool);
        while let Some(batch) = delivery.next(spool) {
            delivery.reply(Reply::from_status(server(&batch)), spool);
        }
    }

    #[test]
    fn one_bad_reading_does_not_hold_back_the_rest() {
        let mut spool = EntrySpool::open(None, 100);
        spool.push_entries((1..=8).map(reading).collect());

        deliver(&mut spool, |_| None);
        for _ in 0..4 {
            deliver(&mut spool, |_| Some(500));
        }
        assert_eq!(spool.len(), 8, "sin red o con el servidor roto no se pierde nada");

        let mut got = Vec::new();
        for extra in 9..=12 {
            deliver(&mut spool, |batch| {
                if batch.iter().any(|e| e.id == "x1#3") {
                    return Some(500);
                }
                got.extend(batch.iter().map(|e| e.id.clone()));
                Some(200)
            });
            spool.push_entries(vec![reading(extra)]);
        }
        got.sort();
        let mut expected: Vec<String> = [1, 2, 4, 5, 6, 7, 8, 9, 10, 11].map(|m| format!("x1#{m}")).to_vec();
        expected.sort();
        assert_eq!(got, expected);
        assert_eq!(spool.peek_batch(10).iter().map(|e| e.id.as_str()).collect::<Vec<_>>(), ["x1#12"]);
    }
}
