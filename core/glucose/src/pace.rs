// SPDX-License-Identifier: GPL-3.0-or-later
//! Cada cuánto conviene repetir una alarma de glucosa que nadie ha atendido. Solo mira las lecturas: qué alarmas están
//! encendidas, cuáles están silenciadas y cuándo sonó la última lo sabe la app.
//!
//! Hacia abajo, la espera se acorta conforme te acercas a «Muy baja». Hacia arriba solo se repite «Muy alta», y despacio: la
//! insulina tarda, y avisar muy seguido empujaría a corregir de más.

use crate::forecast::{arrow_rates, trend, ForecastReading};

const MINUTE: i64 = 60_000;

/// Cuánto se repasa hacia atrás para saber si la bajada sigue o ya cambió.
const REPLAY_MS: i64 = 45 * MINUTE;
/// Lo que mira [`trend`] antes de cada lectura.
const TREND_MS: i64 = 30 * MINUTE;
/// Con un hueco mayor no se sabe qué pasó en medio y se empieza de nuevo.
const GAP_MS: i64 = 16 * MINUTE;

/// mg/dL por minuto. Con [`FAST`] empieza; con menos de [`HOLD`] ya se frenó; con [`TURNED`] hacia el otro lado, cambió.
const FAST: f64 = 1.0;
const SLOW: f64 = 0.5;
const HOLD: f64 = 0.4;
const TURNED: f64 = 0.5;

/// Lo mínimo que debe moverse la proyección para no confundir con ruido estar junto al límite.
const MIN_CHANGE: f64 = 5.0;
/// Lecturas seguidas que deben estar de acuerdo antes del primer aviso.
const AGREE: u32 = 2;

/// Se repite a cada tercio de lo que falta para llegar al límite.
const SHARE: f64 = 3.0;
const DOWN_MINUTES: (f64, f64) = (3.0, 15.0);
/// Ya por encima de «Muy alta» y subiendo.
const ABOVE_MINUTES: f64 = 60.0;

/// Dónde empieza cada alarma, en mg/dL.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct PaceLimits {
    pub urgent: f64,
    pub low: f64,
    pub high: f64,
}

/// Lo que pasa hacia un lado.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Side {
    /// Todavía no llega al límite, pero va hacia él: «Baja en camino». Solo hacia abajo.
    pub coming: bool,
    /// Se está alejando del rango. Hacia arriba, solo pasado el límite.
    pub moving: bool,
    /// Ya va de vuelta.
    pub turned: bool,
    /// Minutos entre un aviso y el siguiente mientras [`Side::moving`].
    pub wait: Option<f64>,
}

#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Pace {
    pub down: Side,
    pub up: Side,
}

/// Nada si no hay diez minutos seguidos de lecturas. Vienen en orden.
pub fn pace(readings: &[ForecastReading], limits: &PaceLimits) -> Option<Pace> {
    let last = readings.last()?;
    let recent = since(readings, last.time_ms - REPLAY_MS - TREND_MS);
    let first = recent.len() - since(recent, last.time_ms - REPLAY_MS).len();
    let rates = arrow_rates(recent);
    rates.last().copied().flatten()?;

    let (mut down, mut up) = (Track::new(-1.0), Track::new(1.0));
    for i in first..recent.len() {
        if i > 0 && recent[i].time_ms - recent[i - 1].time_ms > GAP_MS {
            (down, up) = (Track::new(-1.0), Track::new(1.0));
        }
        let Some(arrow) = rates[i] else { continue };
        let now = recent[i].mgdl;
        let past = &recent[..=i];
        let ahead = trend(since(past, recent[i].time_ms - TREND_MS));
        let ahead = ahead.iter().rev().take(2).map(|p| p.mgdl);
        let rate = five_minute_rate(past).unwrap_or(arrow);
        let (lowest, highest) = ahead.fold((now, now), |(a, b), v| (a.min(v), b.max(v)));
        down.step(now, rate, arrow, lowest, limits.low);
        up.step(now, rate, arrow, highest, limits.high);
    }
    let now = last.mgdl;
    Some(Pace {
        down: down.side(|speed| {
            // Por debajo de «Muy baja» ya no hay a dónde acercarse: solo cuenta la prisa con que baja
            let slowly = DOWN_MINUTES.0 * (1.0 + 6.0 * (1.0 - speed.clamp(SLOW, FAST)));
            ((now - limits.urgent) / speed / SHARE).max(slowly).clamp(DOWN_MINUTES.0, DOWN_MINUTES.1)
        }),
        up: if now > limits.high {
            Side { coming: false, ..up.side(|_| ABOVE_MINUTES) }
        } else {
            Side { turned: up.turned, ..Side::default() }
        },
    })
}

/// Lo que se recuerda de una lectura a la siguiente, hacia un lado.
struct Track {
    /// -1 hacia abajo, 1 hacia arriba.
    way: f64,
    agree: u32,
    going: bool,
    turned: bool,
    fast: bool,
    moving: bool,
    arrow: f64,
}

impl Track {
    fn new(way: f64) -> Self {
        Self { way, agree: 0, going: false, turned: false, fast: false, moving: false, arrow: 0.0 }
    }

    fn step(&mut self, now: f64, rate: f64, arrow: f64, ahead: f64, limit: f64) {
        let (rate, arrow) = (rate * self.way, arrow * self.way);
        let past = |value: f64| (value - limit) * self.way > 0.0;
        if arrow <= -TURNED {
            self.turned = true;
        }
        if arrow >= 0.0 || rate >= FAST {
            self.turned = false;
        }
        self.fast = !self.turned && rate >= FAST && past(ahead) && (past(now) || (ahead - now).abs() >= MIN_CHANGE);
        self.agree = if self.fast { self.agree + 1 } else { 0 };
        // Que una lectura afloje no la termina: sigue hasta que la flecha llega casi a cero
        if self.fast || (past(now) && arrow >= SLOW) {
            self.going = true;
        }
        if self.turned || (arrow < HOLD && !self.fast) {
            self.going = false;
        }
        self.moving = self.fast || (self.going && past(now) && past(ahead));
        self.arrow = arrow;
    }

    fn side(&self, wait: impl Fn(f64) -> f64) -> Side {
        let speed = self.arrow.max(if self.fast { FAST } else { SLOW });
        Side {
            coming: self.agree >= AGREE,
            moving: self.moving,
            turned: self.turned,
            wait: self.moving.then(|| wait(speed)),
        }
    }
}

pub(crate) fn since(readings: &[ForecastReading], from: i64) -> &[ForecastReading] {
    &readings[readings.partition_point(|r| r.time_ms < from)..]
}

/// Lo que cambió por minuto frente a la lectura de hace unos cinco: nota una bajada antes que la flecha.
fn five_minute_rate(readings: &[ForecastReading]) -> Option<f64> {
    five_minute_change(readings).map(|(change, minutes)| change / minutes)
}

/// Lo que cambió frente a la lectura de hace unos cinco minutos, y cuántos pasaron en realidad.
pub(crate) fn five_minute_change(readings: &[ForecastReading]) -> Option<(f64, f64)> {
    let last = readings.last()?;
    let age = |r: &ForecastReading| last.time_ms - r.time_ms;
    let before = readings.iter().rev().skip(1).take_while(|r| age(r) <= 10 * MINUTE).filter(|r| age(r) >= 3 * MINUTE);
    let before = before.min_by_key(|r| (age(r) - 5 * MINUTE).abs())?;
    Some((last.mgdl - before.mgdl, age(before) as f64 / MINUTE as f64))
}

#[cfg(test)]
mod tests {
    use super::*;

    const LIMITS: PaceLimits = PaceLimits { urgent: 60.0, low: 80.0, high: 250.0 };

    /// Una lectura por minuto.
    fn line(values: impl IntoIterator<Item = f64>) -> Vec<ForecastReading> {
        values.into_iter().enumerate().map(|(i, mgdl)| ForecastReading { time_ms: 1_767_024_000_000 + i as i64 * MINUTE, mgdl }).collect()
    }

    fn slope(from: f64, per_minute: f64, minutes: i32) -> Vec<f64> {
        (0..=minutes).map(|m| from + per_minute * f64::from(m)).collect()
    }

    fn now(values: Vec<f64>) -> Pace {
        pace(&line(values), &LIMITS).unwrap()
    }

    #[test]
    fn repeats_more_often_the_closer_it_gets() {
        let wait = |to: f64| now(slope(to + 30.0, -1.0, 30)).down.wait.unwrap();
        assert!((wait(96.0) - 12.0).abs() < 0.5, "{}", wait(96.0));
        assert!((wait(78.0) - 6.0).abs() < 0.5, "{}", wait(78.0));
        assert!((wait(66.0) - 3.0).abs() < 0.2, "{}", wait(66.0));
        assert!((wait(50.0) - 3.0).abs() < 0.2, "{}", wait(50.0));
    }

    #[test]
    fn a_slow_fall_waits_longer_instead_of_counting_as_steady() {
        let side = now(slope(73.0, -0.6, 30)).down;
        assert!(side.moving && !side.coming);
        let wait = side.wait.unwrap();
        assert!((9.0..=11.0).contains(&wait), "{wait}");
    }

    #[test]
    fn steady_says_nothing() {
        for level in [52.0, 70.0, 300.0] {
            let p = now(slope(level, 0.0, 40));
            assert!(!p.down.moving && !p.up.moving && !p.down.turned && !p.up.turned, "{level}");
        }
    }

    #[test]
    fn coming_back_is_noticed_and_forgotten_if_it_falls_again() {
        let mut values = slope(80.0, -1.0, 25);
        values.extend(slope(56.0, 1.0, 12));
        let back = now(values.clone()).down;
        assert!(back.turned && !back.moving);
        values.extend(slope(67.0, -1.5, 8));
        let again = now(values).down;
        assert!(!again.turned && again.moving);
    }

    #[test]
    fn warns_before_the_limit_only_if_it_is_heading_there() {
        assert!(now(slope(125.0, -1.0, 30)).down.coming);
        assert!(!now(slope(190.0, -1.0, 30)).down.coming, "too far");
        assert!(!now(slope(110.0, -0.6, 30)).down.coming, "too slow");
        assert_eq!(now(slope(205.0, 1.0, 30)).up, Side::default(), "nothing before the very high limit");
    }

    #[test]
    fn very_high_repeats_every_hour_while_it_rises() {
        assert_eq!(now(slope(250.0, 1.0, 30)).up.wait, Some(60.0));
        assert!(now(slope(310.0, -1.0, 30)).up.turned);
    }

    #[test]
    fn needs_ten_minutes_in_a_row() {
        assert_eq!(pace(&line(slope(90.0, -1.0, 8)), &LIMITS), None);
        assert_eq!(pace(&[], &LIMITS), None);
        let mut readings = line(slope(110.0, -1.0, 30));
        let end = readings.last().unwrap().time_ms;
        readings.push(ForecastReading { time_ms: end + 80 * MINUTE, mgdl: 44.0 });
        assert_eq!(pace(&readings, &LIMITS), None, "after a gap it starts again");
    }

    #[test]
    fn works_with_a_reading_every_five_minutes() {
        let readings: Vec<_> = (0..9).map(|i| ForecastReading { time_ms: i * 5 * MINUTE, mgdl: 130.0 - 7.0 * i as f64 }).collect();
        assert!(pace(&readings, &LIMITS).unwrap().down.moving);
    }
}
