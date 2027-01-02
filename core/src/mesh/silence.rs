//! Cuánto lleva un nodo sin oír por Bluetooth **ningún** aparato, y cuándo toca reiniciar.
//!
//! El ESP32 reinicia la placa entera. Una computadora o un teléfono, solo la escucha.
//!
//! No oír el sensor es normal si está lejos. No oír nada de nada, con teléfonos y audífonos alrededor, es que la escucha
//! se paró.

use std::time::{Duration, Instant};

/// Silencio tras el que se reinicia. Si no sirve, la espera se duplica hasta `last`: puede que no haya nada cerca.
#[derive(Debug, Clone, Copy)]
pub struct SilenceLimits {
    pub first: Duration,
    pub last: Duration,
}

impl SilenceLimits {
    pub const BOARD: Self = Self { first: Duration::from_secs(3 * 60), last: Duration::from_secs(60 * 60) };
    /// Cada anuncio de un AiDEX X repite los dos minutos anteriores: con 90 s no se pierde ninguna lectura.
    pub const SCAN: Self = Self { first: Duration::from_secs(90), last: Duration::from_secs(10 * 60) };
}

/// Lo que se guarda al reiniciar, para no empezar la cuenta de cero.
#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub struct SilenceMemory {
    pub silent_secs: u32,
    pub restarts: u32,
}

#[derive(Debug)]
pub struct SilenceWatch {
    limits: SilenceLimits,
    memory: SilenceMemory,
    heard_at: Instant,
    /// Desde cuándo se espera para el próximo reinicio.
    waiting_since: Instant,
}

impl SilenceWatch {
    /// Para la placa, con lo que guardó antes de reiniciarse.
    pub fn new(memory: SilenceMemory, now: Instant) -> Self {
        Self { limits: SilenceLimits::BOARD, memory, heard_at: now, waiting_since: now }
    }

    /// Para quien solo reinicia la escucha, sin salir del programa.
    pub fn for_scan(limits: SilenceLimits, now: Instant) -> Self {
        Self { limits, memory: SilenceMemory::default(), heard_at: now, waiting_since: now }
    }

    /// Llegó un anuncio, del aparato que sea.
    pub fn heard(&mut self, now: Instant) {
        *self = Self::for_scan(self.limits, now);
    }

    /// Segundos sin oír nada, contando los de antes de reiniciar.
    pub fn silent_secs(&self, now: Instant) -> u32 {
        let since = now.saturating_duration_since(self.heard_at).as_secs();
        self.memory.silent_secs.saturating_add(since.try_into().unwrap_or(u32::MAX))
    }

    /// Cuándo toca reiniciar si no se oye nada antes.
    pub fn restart_at(&self) -> Instant {
        self.waiting_since + (self.limits.first * 2u32.pow(self.memory.restarts.min(5))).min(self.limits.last)
    }

    /// Lo que hay que guardar antes de reiniciar, o `None` si todavía no toca. Cada vez espera el doble.
    pub fn restart_due(&self, now: Instant) -> Option<SilenceMemory> {
        (now >= self.restart_at())
            .then(|| SilenceMemory { silent_secs: self.silent_secs(now), restarts: self.memory.restarts.saturating_add(1) })
    }

    /// Empieza una escucha nueva: tiene su propio plazo para oír algo, pero el silencio se sigue contando.
    pub fn scan_started(&mut self, now: Instant) {
        self.waiting_since = now;
    }

    /// `true` si toca reiniciar la escucha, y lo apunta para esperar más la próxima vez.
    pub fn take_scan_restart(&mut self, now: Instant) -> bool {
        let due = self.restart_due(now).is_some();
        if due {
            self.memory.restarts += 1;
            self.waiting_since = now;
        }
        due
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

    #[test]
    fn restarting_only_the_scan_keeps_counting_the_silence() {
        let start = Instant::now();
        let mut watch = SilenceWatch::for_scan(SilenceLimits::SCAN, start);
        let restarts: Vec<u64> = (0..2000).filter(|s| watch.take_scan_restart(start + secs(*s))).collect();
        assert_eq!(restarts, [90, 270, 630, 1230, 1830]);
        assert_eq!(watch.silent_secs(start + secs(2000)), 2000);

        watch.heard(start + secs(2000));
        assert_eq!(watch.silent_secs(start + secs(2003)), 3);
        assert!(!watch.take_scan_restart(start + secs(2089)));
        assert!(watch.take_scan_restart(start + secs(2090)));
    }

    #[test]
    fn a_new_scan_gets_its_own_time_to_hear_something() {
        let start = Instant::now();
        let mut watch = SilenceWatch::for_scan(SilenceLimits::SCAN, start);
        // Bluetooth apagado una hora: al encenderlo no se reinicia enseguida
        watch.scan_started(start + secs(3600));
        assert!(!watch.take_scan_restart(start + secs(3689)));
        assert_eq!(watch.silent_secs(start + secs(3689)), 3689);
        assert!(watch.take_scan_restart(start + secs(3690)));
    }
}
