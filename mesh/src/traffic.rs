//! Apunta lo que el nodo intercambia con el servidor y su CPU y RAM, para mostrarlo en `nivela status`.
//!
//! Lo mide el propio nodo porque no hay una forma común a Linux, macOS y Windows de saber la red que usa un proceso.
//! Suma peticiones y respuestas HTTP; el cifrado y las cabeceras de red quedan fuera.

use std::collections::VecDeque;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};

use tracing::debug;

use crate::usage;

const WINDOW: Duration = Duration::from_secs(60);

#[derive(Debug, Default)]
pub struct Traffic {
    up: AtomicU64,
    down: AtomicU64,
}

impl Traffic {
    pub fn add(&self, up: usize, down: usize) {
        self.up.fetch_add(up as u64, Ordering::Relaxed);
        self.down.fetch_add(down as u64, Ordering::Relaxed);
    }

    fn totals(&self) -> (u64, u64) {
        (self.up.load(Ordering::Relaxed), self.down.load(Ordering::Relaxed))
    }
}

/// Guarda los totales y la media del último minuto en un archivo `clave=valor` que lee la CLI.
pub struct TrafficLog {
    path: Option<PathBuf>,
    samples: VecDeque<(Instant, u64, u64)>,
    cpu: (Instant, f64),
}

impl TrafficLog {
    pub fn new(path: Option<PathBuf>, now: Instant) -> Self {
        Self { path, samples: VecDeque::from([(now, 0, 0)]), cpu: (now, usage::read().map_or(0.0, |u| u.0)) }
    }

    pub fn save(&mut self, traffic: &Traffic, now: Instant) {
        let Some(path) = self.path.clone() else { return };
        let text = self.usage(now) + &self.sample(traffic, now);
        let next = path.with_extension("new");
        if let Err(e) = std::fs::write(&next, text).and_then(|()| std::fs::rename(&next, &path)) {
            debug!(error = %e, "could not save network usage");
        }
    }

    /// CPU desde la vez anterior, en % de un núcleo, y RAM en bytes.
    fn usage(&mut self, now: Instant) -> String {
        let Some((spent, ram)) = usage::read() else { return String::new() };
        let (since, before) = std::mem::replace(&mut self.cpu, (now, spent));
        let percent = (spent - before).max(0.0) * 100.0 / (now - since).as_secs_f64().max(1.0);
        format!("cpu={percent:.1}\nram={ram}\n")
    }

    fn sample(&mut self, traffic: &Traffic, now: Instant) -> String {
        let (up, down) = traffic.totals();
        self.samples.push_back((now, up, down));
        // Se conserva una muestra de hace al menos un minuto, para que la media cubra la ventana completa
        while self.samples.len() > 2 && now - self.samples[1].0 >= WINDOW {
            self.samples.pop_front();
        }
        let (since, up0, down0) = self.samples[0];
        let secs = (now - since).as_secs_f64().max(1.0);
        let rate = |total: u64, before: u64| ((total - before) as f64 / secs).round();
        format!(
            "pid={}\nup={up}\ndown={down}\nup_rate={}\ndown_rate={}\n",
            std::process::id(),
            rate(up, up0),
            rate(down, down0)
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rate_covers_the_last_minute_and_totals_everything() {
        let t0 = Instant::now();
        let traffic = Traffic::default();
        let mut log = TrafficLog::new(None, t0);
        traffic.add(6000, 60_000);
        assert!(log.sample(&traffic, t0 + Duration::from_secs(60)).ends_with("up_rate=100\ndown_rate=1000\n"));
        for i in 2..=11 {
            traffic.add(120, 0);
            log.sample(&traffic, t0 + Duration::from_secs(48 + i * 12));
        }
        let text = log.sample(&traffic, t0 + Duration::from_secs(192));
        assert!(text.contains("up=7200\ndown=60000\n") && text.contains("down_rate=0\n"), "{text}");
    }
}
