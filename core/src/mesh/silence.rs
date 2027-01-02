//! Cuánto lleva un nodo sin oír por Bluetooth **ningún** aparato, y cuándo toca reiniciarlo.
//!
//! No oír el sensor es normal si está lejos. No oír nada de nada, con teléfonos y audífonos alrededor, es que la escucha
//! se paró.

use std::time::{Duration, Instant};

const FIRST_LIMIT: Duration = Duration::from_secs(3 * 60);
/// Donde de verdad no hay ningún aparato cerca, un reinicio por hora no estorba.
const LAST_LIMIT: Duration = Duration::from_secs(60 * 60);

/// Lo que se guarda al reiniciar, para no empezar la cuenta de cero.
#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub struct SilenceMemory {
    pub silent_secs: u32,
    pub restarts: u32,
}

pub struct SilenceWatch {
    memory: SilenceMemory,
    heard_at: Instant,
}

impl SilenceWatch {
    pub fn new(memory: SilenceMemory, now: Instant) -> Self {
        Self { memory, heard_at: now }
    }

    /// Llegó un anuncio, del aparato que sea.
    pub fn heard(&mut self, now: Instant) {
        *self = Self::new(SilenceMemory::default(), now);
    }

    /// Segundos sin oír nada, contando los de antes de reiniciar.
    pub fn silent_secs(&self, now: Instant) -> u32 {
        let since = now.saturating_duration_since(self.heard_at).as_secs();
        self.memory.silent_secs.saturating_add(since.try_into().unwrap_or(u32::MAX))
    }

    /// Lo que hay que guardar antes de reiniciar, o `None` si todavía no toca. Cada vez espera el doble.
    pub fn restart_due(&self, now: Instant) -> Option<SilenceMemory> {
        let limit = (FIRST_LIMIT * 2u32.pow(self.memory.restarts.min(5))).min(LAST_LIMIT);
        (now.saturating_duration_since(self.heard_at) >= limit)
            .then(|| SilenceMemory { silent_secs: self.silent_secs(now), restarts: self.memory.restarts.saturating_add(1) })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const fn secs(n: u64) -> Duration {
        Duration::from_secs(n)
    }

    #[test]
    fn any_device_resets_the_count() {
        let boot = Instant::now();
        let mut watch = SilenceWatch::new(SilenceMemory { silent_secs: 500, restarts: 3 }, boot);
        assert_eq!(watch.silent_secs(boot + secs(10)), 510);
        watch.heard(boot + secs(10));
        assert_eq!(watch.silent_secs(boot + secs(12)), 2);
        // Y el siguiente corte vuelve a esperar solo tres minutos
        assert_eq!(watch.restart_due(boot + secs(10 + 179)), None);
        assert_eq!(watch.restart_due(boot + secs(10 + 180)), Some(SilenceMemory { silent_secs: 180, restarts: 1 }));
    }

    #[test]
    fn waits_longer_after_each_useless_restart() {
        let mut memory = SilenceMemory::default();
        let mut waits = Vec::new();
        for _ in 0..8 {
            let boot = Instant::now();
            let watch = SilenceWatch::new(memory, boot);
            let wait = (0..).step_by(60).find(|s| watch.restart_due(boot + secs(*s)).is_some()).unwrap();
            memory = watch.restart_due(boot + secs(wait)).unwrap();
            waits.push(wait / 60);
        }
        assert_eq!(waits, [3, 6, 12, 24, 48, 60, 60, 60]);
        assert_eq!(memory, SilenceMemory { silent_secs: 273 * 60, restarts: 8 });
    }
}
