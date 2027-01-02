// SPDX-License-Identifier: GPL-3.0-or-later
//! Qué alarma de glucosa suena, cuándo se repite y cuándo calla, para la app, la página web y las notificaciones del servidor.
//! Cada uno pone el sonido, la notificación y los botones. La app guarda además un respaldo en Kotlin que suena solo por valor,
//! por si esta librería no carga.
//!
//! Sin reloj propio: recibe la hora, y lo que debe recordar va y viene en un [`AlarmMemory`].

use serde::{Deserialize, Serialize};

use crate::forecast::{trend, ForecastReading};
use crate::pace::{five_minute_change, pace, since, Pace, PaceLimits, Side};

const MINUTE: i64 = 60_000;

/// Cuánto historial conviene pasarle a [`AlarmMemory::check`]. Tras más tiempo sin mirar se empieza de nuevo.
pub const ALARM_HISTORY_MS: i64 = 3 * 60 * MINUTE;

/// Con una lectura más vieja no suena nada nuevo por su valor: es falta de señal.
const STALE_MS: i64 = 15 * MINUTE;
/// Con una más vieja que esta no hay ni velocidad ni proyección.
const FRESH_MS: i64 = 10 * MINUTE;
const TREND_MS: i64 = 30 * MINUTE;
/// Pasado este tiempo sin datos ya no es un corte: el sensor terminó o se quitó.
const LOST_GIVE_UP_MS: i64 = 6 * 60 * MINUTE;
const SEEN_MS: i64 = 10 * MINUTE;

/// La que ya sonó no termina hasta volver este tanto más allá de su límite: 69, 70, 69 es una sola baja.
const MARGIN: f64 = 5.0;
/// mg/dL por minuto.
const FAST: f64 = 3.0;
/// Bajando así o más rápido, una glucosa alta ya va de vuelta.
const COMING_DOWN: f64 = -1.0;
/// Cuánto debe subir la muy alta para avisar de nuevo sin esperar su tiempo.
const FURTHER_RISE: f64 = 50.0;

const MAX_RING_MS: i64 = 10 * MINUTE;
/// Lo que suena un aviso que se va a repetir según el ritmo.
const SHORT_RING_MS: i64 = MINUTE;
/// Silenciar significa que la persona ya atendió lo que pasa: descansa siempre lo mismo, sin importar el ritmo.
const SNOOZE_MS: i64 = 15 * MINUTE;
/// Nadie respondió y no hay lecturas para saber el ritmo.
const UNANSWERED_MS: i64 = 5 * MINUTE;
/// Las lecturas no llegan al segundo: sin este margen, una espera de 3 minutos sería de 4.
const EARLY_MS: i64 = 20_000;

/// De la más grave a la menos grave.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum Alarm {
    VeryLow,
    Low,
    /// «Baja en camino».
    Forecast,
    Falling,
    VeryHigh,
    High,
    Rising,
    /// Dejaron de llegar lecturas.
    Lost,
}

impl Alarm {
    /// Van y vienen con la tendencia: tras sonar una vez esperan [`SNOOZE_MS`] aunque nadie las silencie.
    fn fleeting(self) -> bool {
        matches!(self, Alarm::Falling | Alarm::Rising)
    }

    /// El lado que marca cada cuánto se repite; nada en las que tienen su propia espera.
    fn side(self, pace: &Pace) -> Option<Side> {
        match self {
            Alarm::VeryLow | Alarm::Low | Alarm::Forecast => Some(pace.down),
            Alarm::VeryHigh => Some(pace.up),
            _ => None,
        }
    }

    /// Cada cuánto se recuerda la que sigue ahí sin empeorar; nada si basta con haber avisado una vez.
    fn steady_ms(self) -> Option<i64> {
        match self {
            Alarm::VeryLow => Some(30 * MINUTE),
            Alarm::VeryHigh => Some(120 * MINUTE),
            _ => None,
        }
    }

    /// Cuánto debe seguir bajando la glucosa para que una silenciada vuelva antes de tiempo.
    fn further_drop(self) -> Option<f64> {
        match self {
            Alarm::VeryLow => Some(5.0),
            Alarm::Low => Some(10.0),
            _ => None,
        }
    }

    /// Las menos graves del mismo lado, que callan con ella: al subir de 53 a 56, una muy baja recién silenciada no debe
    /// volver como baja.
    fn lesser(self) -> &'static [Alarm] {
        match self {
            Alarm::VeryLow => &[Alarm::Low, Alarm::Forecast, Alarm::Falling],
            Alarm::Low => &[Alarm::Forecast, Alarm::Falling],
            Alarm::Forecast => &[Alarm::Falling],
            Alarm::VeryHigh | Alarm::High => &[Alarm::Rising],
            _ => &[],
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
pub struct AlarmLimit {
    pub on: bool,
    /// En mg/dL.
    pub limit: f64,
}

/// Lo que eligió la persona.
#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AlarmRules {
    pub very_low: AlarmLimit,
    pub low: AlarmLimit,
    pub high: AlarmLimit,
    pub very_high: AlarmLimit,
    /// Cada cuántos minutos vuelve «Alta» mientras siga alta.
    pub high_repeat: i64,
    pub forecast: bool,
    /// Subida o bajada rápida.
    pub rate: bool,
    /// Avisar si dejan de llegar lecturas. La web y el servidor tienen su propio aviso.
    #[serde(default)]
    pub lost: bool,
}

impl AlarmRules {
    fn allows(&self, alarm: Alarm) -> bool {
        match alarm {
            Alarm::VeryLow => self.very_low.on,
            Alarm::Low => self.low.on,
            Alarm::High => self.high.on,
            Alarm::VeryHigh => self.very_high.on,
            Alarm::Forecast => self.forecast,
            Alarm::Falling | Alarm::Rising => self.rate,
            Alarm::Lost => self.lost,
        }
    }

    fn pause_ms(&self, alarm: Alarm) -> i64 {
        if alarm == Alarm::High { self.high_repeat * MINUTE } else { SNOOZE_MS }
    }

    /// Ya se recuperó de ella: la próxima vez es otra.
    fn recovered(&self, alarm: Alarm, mgdl: f64) -> bool {
        match alarm {
            Alarm::VeryLow => mgdl >= self.very_low.limit + MARGIN,
            Alarm::Low => mgdl >= self.low.limit + MARGIN,
            Alarm::VeryHigh => mgdl <= self.very_high.limit - MARGIN,
            Alarm::High => mgdl <= self.high.limit - MARGIN,
            _ => false,
        }
    }

    /// Lo que está pasando ahora, de lo más grave a lo menos, aunque descanse. `held` es la que sonó y nadie ha silenciado.
    fn conditions(&self, mgdl: f64, outlook: &Outlook, held: Option<Alarm>) -> Vec<Alarm> {
        let margin = |alarm| if held == Some(alarm) { MARGIN } else { 0.0 };
        let below = |alarm, at: AlarmLimit| at.on && mgdl < at.limit + margin(alarm);
        let above = |alarm, at: AlarmLimit| at.on && mgdl > at.limit - margin(alarm);
        if below(Alarm::VeryLow, self.very_low) {
            return vec![Alarm::VeryLow];
        }
        if below(Alarm::Low, self.low) {
            return vec![Alarm::Low];
        }
        // La que ya sonó no termina porque una lectura afloje
        let still_coming = held == Some(Alarm::Forecast) && outlook.predicted.unwrap_or(mgdl) < self.low.limit;
        let coming = outlook.pace.is_some_and(|p| p.down.coming) || still_coming;
        [
            (Alarm::Forecast, self.forecast && mgdl >= self.low.limit && coming),
            (Alarm::Falling, self.rate && outlook.rate <= -FAST),
            (Alarm::VeryHigh, above(Alarm::VeryHigh, self.very_high)),
            // Si ya va bajando no empieza ni se repite; la que está sonando espera a que alguien la silencie
            (Alarm::High, above(Alarm::High, self.high) && (held == Some(Alarm::High) || outlook.rate > COMING_DOWN)),
            (Alarm::Rising, self.rate && outlook.rate >= FAST),
        ]
        .into_iter()
        .filter_map(|(alarm, happening)| happening.then_some(alarm))
        .collect()
    }
}

/// Hacia dónde va la glucosa, además de cuánto vale.
#[derive(Default)]
struct Outlook {
    rate: f64,
    /// Lo más bajo que se proyecta entre 25 y 30 minutos.
    predicted: Option<f64>,
    /// Nada si faltan lecturas: entonces se repiten como si nada cambiara.
    pace: Option<Pace>,
}

impl Outlook {
    fn of(readings: &[ForecastReading], last: &ForecastReading, rate: Option<f64>, rules: &AlarmRules, now_ms: i64) -> Self {
        if now_ms - last.time_ms > FRESH_MS {
            return Self::default();
        }
        let limits = PaceLimits { urgent: rules.very_low.limit, low: rules.low.limit, high: rules.very_high.limit };
        Self {
            // Con menos de cinco minutos de lecturas, un salto de ruido parecería un cambio rápido
            rate: rate
                .filter(|r| r.is_finite())
                .or_else(|| five_minute_change(readings).map(|(change, minutes)| change / minutes.max(5.0)))
                .unwrap_or(0.0),
            predicted: trend(since(readings, last.time_ms - TREND_MS)).iter().rev().take(2).map(|p| p.mgdl).reduce(f64::min),
            pace: pace(readings, &limits),
        }
    }

    fn side(&self, alarm: Alarm) -> Option<Side> {
        self.pace.as_ref().and_then(|p| alarm.side(p))
    }

    /// Cuánto descansa tras sonar sin respuesta; nada si no vuelve mientras no cambie la tendencia.
    fn rest_ms(&self, alarm: Alarm) -> Option<i64> {
        match self.side(alarm) {
            None => Some(UNANSWERED_MS),
            Some(side) if side.turned => None,
            Some(side) => side.wait.map(|minutes| (minutes * MINUTE as f64) as i64).or(alarm.steady_ms()),
        }
    }
}

/// La última vez que sonó una alarma: calla hasta `until_ms`, y desde `rang_ms` se cuenta cuándo repetirla.
#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
struct Rest {
    alarm: Alarm,
    until_ms: i64,
    rang_ms: i64,
    mgdl: f64,
}

#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
struct Ring {
    since_ms: i64,
    until_ms: i64,
    /// Se repite según el ritmo: no hace falta que suene todo su tiempo.
    short: bool,
}

/// La que sonó, sigue pasando y nadie ha silenciado, suene todavía o no.
#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
struct Open {
    alarm: Alarm,
    mgdl: f64,
    /// La última lectura con la que se decidió que siguiera sonando.
    reading_ms: i64,
    ring: Option<Ring>,
}

/// Lo que hay que recordar entre una lectura y la siguiente. Quien la usa solo la guarda.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct AlarmMemory {
    seen_ms: i64,
    open: Option<Open>,
    rests: Vec<Rest>,
}

/// Cómo se avisa.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AlarmOutput {
    /// Suena sin parar hasta que alguien la silencia, con un tope.
    Sound,
    /// Una notificación suena una vez: las repeticiones se cuentan desde que se manda.
    Notification,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Serialize)]
pub struct AlarmCheck {
    /// La que empieza a sonar ahora.
    pub fire: Option<Alarm>,
    /// Cuántos segundos debe sonar.
    pub seconds: i64,
    /// La que sonó y nadie ha silenciado, mientras siga pasando.
    pub open: Option<Alarm>,
    /// Si esa todavía debe estar sonando.
    pub sounding: bool,
    /// Acaba de cumplir su tiempo sin respuesta: a qué hora vuelve si nada cambia. Nada si no vuelve.
    pub again_ms: Option<i64>,
    /// A dónde se proyecta en media hora, en mg/dL.
    pub predicted: Option<f64>,
}

impl AlarmMemory {
    pub fn open(&self) -> Option<Alarm> {
        self.open.map(|o| o.alarm)
    }

    /// Mira la última lectura. Vienen en orden y de una sola persona: unas [`ALARM_HISTORY_MS`]. `rate` es el cambio por
    /// minuto que da el propio sensor, si lo da.
    pub fn check(&mut self, readings: &[ForecastReading], rate: Option<f64>, rules: &AlarmRules, output: AlarmOutput, now_ms: i64) -> AlarmCheck {
        // Lo que pasó mientras nadie miraba no se sabe: la siguiente alarma es otra
        if now_ms - self.seen_ms > ALARM_HISTORY_MS {
            self.open = None;
            self.rests.retain(|r| r.until_ms > now_ms);
        }
        // No hace falta al minuto, y así quien la guarda no escribe con cada lectura
        if (now_ms - self.seen_ms).abs() > SEEN_MS {
            self.seen_ms = now_ms;
        }

        let last = readings.last();
        let outlook = last.map(|r| Outlook::of(readings, r, rate, rules, now_ms)).unwrap_or_default();
        let ended = self.end_ring(&outlook, rules, now_ms);
        // Con la misma lectura no hay nada nuevo que avisar: al callar una no empieza otra menos grave
        let decided = |r: &&ForecastReading| ended && now_ms - r.time_ms <= STALE_MS && self.open.is_some_and(|o| r.time_ms <= o.reading_ms);
        let fire = last.filter(|r| !decided(r)).and_then(|last| self.decide(readings, last, &outlook, rules, output, now_ms));
        let ring = self.open.and_then(|o| o.ring);
        let check = AlarmCheck {
            fire,
            seconds: ring.filter(|_| fire.is_some()).map_or(0, |r| (r.until_ms - r.since_ms) / 1000),
            open: self.open(),
            sounding: ring.is_some(),
            again_ms: self.open.filter(|o| ended && o.ring.is_none()).and_then(|o| self.again_ms(o.alarm, &outlook)),
            predicted: outlook.predicted,
        };
        self.end_ring(&outlook, rules, now_ms);
        check
    }

    fn decide(&mut self, readings: &[ForecastReading], last: &ForecastReading, outlook: &Outlook, rules: &AlarmRules, output: AlarmOutput, now_ms: i64) -> Option<Alarm> {
        self.rests.retain(|rest| {
            // De vuelta en rango, la próxima vez que pase de «Alta» es otra subida: no espera el intervalo de la anterior
            let from = if rest.alarm == Alarm::High { last.time_ms } else { rest.until_ms };
            !since(readings, from).iter().any(|r| r.time_ms <= now_ms && rules.recovered(rest.alarm, r.mgdl))
        });
        let held = self.open();
        let ringing = self.open.and_then(|o| o.ring.map(|ring| (o.alarm, ring)));
        let age = now_ms - last.time_ms;
        let happening = match age {
            ..=STALE_MS => rules.conditions(last.mgdl, outlook, held),
            ..=LOST_GIVE_UP_MS if rules.lost => vec![Alarm::Lost],
            _ => vec![],
        };
        let due = happening.iter().copied().find(|&alarm| self.is_due(alarm, ringing.map(|r| r.0), last.mgdl, outlook, now_ms));

        let Some(due) = due else {
            let over = happening.is_empty();
            let mgdl = self.open.map_or(last.mgdl, |o| o.mgdl);
            if let Some((alarm, ring)) = ringing {
                if alarm.fleeting() {
                    // Sin esta espera, una tendencia que roza el límite sonaría y callaría cada minuto
                    self.rest(alarm, mgdl, now_ms + SNOOZE_MS, now_ms + SNOOZE_MS);
                } else if alarm == Alarm::Forecast || (!over && outlook.side(alarm).is_some()) {
                    // Calló porque ya va de vuelta: si cambia otra vez, sigue contando desde que sonó
                    self.rest(alarm, mgdl, now_ms, ring.since_ms);
                }
            }
            self.open = self.open.filter(|o| !over && rules.allows(o.alarm)).map(|o| Open { ring: None, ..o });
            return None;
        };
        // La misma sigue sonando
        if let Some(open) = self.open.as_mut().filter(|o| o.alarm == due && o.ring.is_some()) {
            open.mgdl = last.mgdl;
            open.reading_ms = last.time_ms;
            return None;
        }

        // La muy baja insiste siempre: puede que nadie la oiga en el primer minuto
        let again = due == Alarm::Forecast || self.resting(due).is_some();
        let short = outlook.side(due).is_some() && due != Alarm::VeryLow && again;
        let length = match output {
            AlarmOutput::Notification => 0,
            AlarmOutput::Sound if short => SHORT_RING_MS,
            AlarmOutput::Sound => MAX_RING_MS,
        };
        if due == Alarm::VeryHigh {
            // Ya avisó que está por las nubes: al bajar de ahí, «Alta» no tiene nada nuevo que decir hasta su intervalo
            let until = now_ms + rules.pause_ms(Alarm::High);
            self.set(Rest { alarm: Alarm::High, until_ms: until, rang_ms: until, mgdl: last.mgdl });
        }
        self.open = Some(Open { alarm: due, mgdl: last.mgdl, reading_ms: last.time_ms, ring: Some(Ring { since_ms: now_ms, until_ms: now_ms + length, short }) });
        Some(due)
    }

    fn is_due(&self, alarm: Alarm, ringing: Option<Alarm>, mgdl: f64, outlook: &Outlook, now_ms: i64) -> bool {
        let before = self.resting(alarm);
        let side = outlook.side(alarm);
        // De vuelta ya no hay nada que avisar. Solo la muy baja: se oye al menos una vez, y la que suena no se corta sola
        let turned = side.is_some_and(|s| s.turned) && (alarm != Alarm::VeryLow || before.is_some());
        if ringing == Some(alarm) {
            return !turned || alarm == Alarm::VeryLow;
        }
        if turned {
            return false;
        }
        let Some(before) = before else { return true };
        if alarm.further_drop().is_some_and(|drop| mgdl <= before.mgdl - drop) {
            return true;
        }
        if now_ms < before.until_ms {
            return false;
        }
        if side.is_none() || (alarm == Alarm::VeryHigh && mgdl >= before.mgdl + FURTHER_RISE) {
            return true;
        }
        outlook.rest_ms(alarm).is_some_and(|rest| now_ms - before.rang_ms >= rest - EARLY_MS)
    }

    fn again_ms(&self, alarm: Alarm, outlook: &Outlook) -> Option<i64> {
        let rest = self.resting(alarm)?;
        if outlook.side(alarm).is_none() {
            return Some(rest.until_ms);
        }
        outlook.rest_ms(alarm).map(|ms| rest.until_ms.max(rest.rang_ms + ms))
    }

    /// Cuándo hay que volver a mirar aunque no llegue ninguna lectura: al cumplirse el tiempo sin señal o al acabar el descanso
    /// de ese aviso. `last_ms` es la hora de la última lectura.
    pub fn next_check_ms(&self, last_ms: i64, rules: &AlarmRules, now_ms: i64) -> Option<i64> {
        let lost_at = last_ms + STALE_MS + 1000;
        if !rules.lost || now_ms - last_ms > LOST_GIVE_UP_MS {
            None
        } else if lost_at > now_ms {
            Some(lost_at)
        } else {
            self.resting(Alarm::Lost).map(|r| r.until_ms).filter(|until| *until > now_ms)
        }
    }

    /// Si sonó todo su tiempo sin respuesta, descansa y vuelve según vaya la glucosa.
    fn end_ring(&mut self, outlook: &Outlook, rules: &AlarmRules, now_ms: i64) -> bool {
        let Some(open) = self.open.as_mut() else { return false };
        // Si alguien atrasó el reloj, tampoco debe sonar hasta que la hora alcance la de antes
        let Some(ring) = open.ring.filter(|r| now_ms >= r.until_ms || now_ms < r.since_ms - MINUTE) else { return false };
        let (alarm, mgdl) = (open.alarm, open.mgdl);
        open.ring = None;
        if alarm == Alarm::High || alarm.fleeting() {
            // Cuentan desde que empezaron a sonar; el intervalo de «Alta» lo eligió la persona
            let until = ring.since_ms + rules.pause_ms(alarm);
            self.rest(alarm, mgdl, until, until);
            return true;
        }
        // El ritmo cuenta desde que empezó un aviso corto, pero una que sonó diez minutos merece su descanso completo
        let from = if ring.short { ring.since_ms } else { ring.until_ms };
        let paced = outlook.side(alarm).is_some();
        self.rest(alarm, mgdl, if paced { ring.until_ms } else { from + UNANSWERED_MS }, from);
        true
    }

    /// La persona la atendió, suene o no. Si lo que la causó sigue, vuelve tras su pausa. Con `attended` se dice cuál y con
    /// cuánta glucosa; si no, es la que sonó aquí. Con `minutes` descansa eso en vez de lo suyo. Devuelve hasta cuándo.
    pub fn silence(&mut self, rules: &AlarmRules, attended: Option<(Alarm, f64)>, minutes: Option<i64>, now_ms: i64) -> Option<i64> {
        let (alarm, mgdl) = attended.or(self.open.map(|o| (o.alarm, o.mgdl)))?;
        let until = now_ms + minutes.map_or(rules.pause_ms(alarm), |m| m * MINUTE);
        self.rest(alarm, mgdl, until, now_ms);
        self.open = None;
        Some(until)
    }

    /// Lo que sonaba se cortó sin que nadie lo atendiera, por ejemplo al recargar la página: suena de nuevo.
    pub fn interrupted(&mut self) {
        if let Some(open) = &mut self.open {
            open.ring = None;
        }
    }

    fn resting(&self, alarm: Alarm) -> Option<&Rest> {
        self.rests.iter().find(|r| r.alarm == alarm)
    }

    /// Nunca calla una más grave: tras silenciar una baja en camino, la baja de verdad vuelve a sonar.
    fn rest(&mut self, alarm: Alarm, mgdl: f64, until_ms: i64, rang_ms: i64) {
        for &each in std::iter::once(&alarm).chain(alarm.lesser()) {
            self.set(Rest { alarm: each, until_ms, rang_ms, mgdl });
        }
    }

    fn set(&mut self, rest: Rest) {
        self.rests.retain(|r| r.alarm != rest.alarm);
        self.rests.push(rest);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const START: i64 = 1_767_024_000_000;

    fn rules() -> AlarmRules {
        let at = |limit| AlarmLimit { on: true, limit };
        AlarmRules { very_low: at(60.0), low: at(80.0), high: AlarmLimit { on: false, limit: 180.0 }, very_high: at(250.0), high_repeat: 60, forecast: true, rate: false, lost: false }
    }

    /// Una lectura por minuto, con la glucosa que hay en cada minuto de la lista.
    fn line(turns: &[(i64, f64)]) -> Vec<ForecastReading> {
        let mut out = vec![];
        for pair in turns.windows(2) {
            let ((a, from), (b, to)) = (pair[0], pair[1]);
            out.extend((a..b).map(|m| ForecastReading { time_ms: START + m * MINUTE, mgdl: from + (to - from) * (m - a) as f64 / (b - a) as f64 }));
        }
        out
    }

    struct Day {
        memory: AlarmMemory,
        rang: Vec<(i64, Alarm)>,
    }

    /// Mira cada 15 segundos, como la página. `silence` son los minutos en que alguien la silencia.
    fn live(readings: &[ForecastReading], rules: &AlarmRules, output: AlarmOutput, silence: &[i64]) -> Day {
        let mut day = Day { memory: AlarmMemory::default(), rang: vec![] };
        let end = readings.last().unwrap().time_ms;
        for now in (START..=end).step_by(15_000) {
            let seen = &readings[..readings.partition_point(|r| r.time_ms <= now)];
            if let Some(alarm) = day.memory.check(seen, None, rules, output, now).fire {
                day.rang.push(((now - START) / MINUTE, alarm));
            }
            if (now - START) % MINUTE == 0 && silence.contains(&((now - START) / MINUTE)) {
                day.memory.silence(rules, None, None, now);
            }
            // Lo guardado debe bastar para seguir
            day.memory = serde_json::from_str(&serde_json::to_string(&day.memory).unwrap()).unwrap();
        }
        day
    }

    fn minutes(day: &Day, alarm: Alarm) -> Vec<i64> {
        day.rang.iter().filter(|(_, a)| *a == alarm).map(|(m, _)| *m).collect()
    }

    #[test]
    fn a_fall_repeats_sooner_as_it_approaches_very_low() {
        let readings = line(&[(0, 140.0), (30, 140.0), (110, 52.0)]);
        let day = live(&readings, &rules(), AlarmOutput::Notification, &[]);
        let all: Vec<i64> = day.rang.iter().map(|(m, _)| *m).collect();
        assert_eq!(day.rang[0].1, Alarm::Forecast);
        let gaps: Vec<i64> = all.windows(2).map(|w| w[1] - w[0]).collect();
        assert!(gaps.first() > gaps.last() && *gaps.last().unwrap() <= 4, "{:?}", day.rang);
        assert!(!minutes(&day, Alarm::Low).is_empty() && !minutes(&day, Alarm::VeryLow).is_empty());
    }

    #[test]
    fn steady_lows_barely_repeat() {
        let low = live(&line(&[(0, 72.0), (170, 72.0)]), &rules(), AlarmOutput::Notification, &[]);
        assert_eq!(minutes(&low, Alarm::Low), vec![0, 5], "only again while there are not ten minutes of readings");
        let settled = line(&[(0, 100.0), (30, 72.0), (200, 72.0)]);
        let low = live(&settled, &AlarmRules { forecast: false, ..rules() }, AlarmOutput::Sound, &[]);
        assert!(minutes(&low, Alarm::Low).iter().all(|m| *m < 45), "{:?}", low.rang);
        let very = live(&line(&[(0, 100.0), (40, 55.0), (200, 55.0)]), &rules(), AlarmOutput::Notification, &[]);
        let late: Vec<i64> = minutes(&very, Alarm::VeryLow).into_iter().filter(|m| *m > 50).collect();
        assert!(late.len() >= 3 && late.windows(2).all(|w| (29..=31).contains(&(w[1] - w[0]))), "{:?}", very.rang);
    }

    #[test]
    fn coming_back_stays_quiet() {
        let readings = line(&[(0, 100.0), (40, 54.0), (60, 54.0), (100, 110.0)]);
        let day = live(&readings, &rules(), AlarmOutput::Notification, &[]);
        assert!(day.rang.iter().all(|(m, _)| *m < 70), "{:?}", day.rang);
        assert_eq!(day.memory.open(), None);
    }

    #[test]
    fn very_high_every_hour_rising_and_two_hours_steady() {
        let steady = live(&line(&[(0, 200.0), (60, 270.0), (420, 270.0)]), &rules(), AlarmOutput::Notification, &[]);
        let rang = minutes(&steady, Alarm::VeryHigh);
        assert!(rang.windows(2).all(|w| (119..=121).contains(&(w[1] - w[0]))) && rang.len() == 4, "{rang:?}");
        let rising = live(&line(&[(0, 240.0), (180, 339.0)]), &AlarmRules { forecast: false, ..rules() }, AlarmOutput::Notification, &[]);
        let rang = minutes(&rising, Alarm::VeryHigh);
        assert!(rang.windows(2).all(|w| (59..=61).contains(&(w[1] - w[0]))) && rang.len() >= 2, "{rang:?}");
        let falling = live(&line(&[(0, 240.0), (20, 262.0), (40, 290.0), (200, 200.0)]), &rules(), AlarmOutput::Notification, &[]);
        assert_eq!(minutes(&falling, Alarm::VeryHigh).len(), 1, "{:?}", falling.rang);
    }

    #[test]
    fn silencing_rests_fifteen_minutes_but_not_something_worse() {
        let readings = line(&[(0, 120.0), (20, 120.0), (100, 40.0)]);
        let first = live(&readings, &rules(), AlarmOutput::Sound, &[]).rang[0];
        assert_eq!(first.1, Alarm::Forecast);
        let day = live(&readings, &rules(), AlarmOutput::Sound, &[first.0]);
        assert_eq!(minutes(&day, Alarm::Forecast), vec![first.0, first.0 + 15], "{:?}", day.rang);
        let low = minutes(&day, Alarm::Low)[0];
        let quiet = live(&readings, &rules(), AlarmOutput::Sound, &[first.0, low - 1]);
        assert_eq!(minutes(&quiet, Alarm::Low)[0], low, "silencing «coming» does not hide the low: {:?}", quiet.rang);
    }

    #[test]
    fn sounds_up_to_ten_minutes_and_repeats_are_short() {
        let readings = line(&[(0, 120.0), (20, 120.0), (100, 40.0)]);
        let mut memory = AlarmMemory::default();
        let mut lengths = vec![];
        for (i, r) in readings.iter().enumerate() {
            let check = memory.check(&readings[..=i], None, &rules(), AlarmOutput::Sound, r.time_ms);
            if let Some(alarm) = check.fire {
                assert!(check.sounding && check.open == Some(alarm));
                lengths.push((alarm, check.seconds));
            }
        }
        assert!(lengths.contains(&(Alarm::Forecast, 60)) && lengths.contains(&(Alarm::Low, 600)) && lengths.contains(&(Alarm::VeryLow, 600)), "{lengths:?}");
    }

    #[test]
    fn high_keeps_its_own_interval() {
        let rules = AlarmRules { high: AlarmLimit { on: true, limit: 180.0 }, ..rules() };
        let day = live(&line(&[(0, 150.0), (40, 200.0), (240, 200.0)]), &rules, AlarmOutput::Sound, &[]);
        let rang = minutes(&day, Alarm::High);
        assert!(rang.len() >= 3 && rang.windows(2).all(|w| w[1] - w[0] == 60), "{rang:?}");
    }

    #[test]
    fn fast_changes_warn_once_every_fifteen_minutes() {
        let rules = AlarmRules { rate: true, forecast: false, ..rules() };
        let day = live(&line(&[(0, 100.0), (15, 100.0), (55, 236.0)]), &rules, AlarmOutput::Notification, &[]);
        let rang = minutes(&day, Alarm::Rising);
        assert!(rang.len() == 3 && rang.windows(2).all(|w| w[1] - w[0] == 15), "{rang:?}");
        assert!(live(&line(&[(0, 116.0), (3, 106.0), (20, 100.0)]), &rules, AlarmOutput::Notification, &[]).rang.is_empty(), "three minutes are not enough");
        assert!(live(&line(&[(0, 100.0), (15, 100.0), (55, 236.0)]), &self::rules(), AlarmOutput::Notification, &[]).rang.is_empty());
    }

    #[test]
    fn old_readings_never_ring_and_a_long_absence_starts_over() {
        let low = line(&[(0, 72.0), (40, 72.0)]);
        let mut memory = AlarmMemory::default();
        let end = low.last().unwrap().time_ms;
        assert_eq!(memory.check(&low, None, &rules(), AlarmOutput::Sound, end + 16 * MINUTE).fire, None);
        assert_eq!(memory.check(&[], None, &rules(), AlarmOutput::Sound, end).fire, None);
        assert_eq!(memory.check(&low, None, &rules(), AlarmOutput::Notification, end).fire, Some(Alarm::Low));
        let day_after: Vec<_> = low.iter().map(|r| ForecastReading { time_ms: r.time_ms + 1440 * MINUTE, ..*r }).collect();
        assert_eq!(memory.check(&day_after, None, &rules(), AlarmOutput::Notification, end + 1440 * MINUTE).fire, Some(Alarm::Low));
    }

    #[test]
    fn a_lost_signal_rings_for_six_hours_and_says_when_to_look_again() {
        let rules = AlarmRules { lost: true, ..rules() };
        let readings = line(&[(0, 120.0), (40, 120.0)]);
        let last = readings.last().unwrap().time_ms;
        let mut memory = AlarmMemory::default();
        assert_eq!(memory.next_check_ms(last, &rules, last), Some(last + 15 * MINUTE + 1000));
        assert_eq!(memory.check(&readings, None, &rules, AlarmOutput::Sound, last + 15 * MINUTE).fire, None);
        let lost = last + 15 * MINUTE + 1000;
        assert_eq!(memory.check(&readings, None, &rules, AlarmOutput::Sound, lost).fire, Some(Alarm::Lost));
        assert_eq!(memory.silence(&rules, None, None, lost), Some(lost + 15 * MINUTE));
        assert_eq!(memory.next_check_ms(last, &rules, lost), Some(lost + 15 * MINUTE));
        assert_eq!(memory.check(&readings, None, &rules, AlarmOutput::Sound, lost + 15 * MINUTE).fire, Some(Alarm::Lost));
        assert_eq!(memory.check(&readings, None, &rules, AlarmOutput::Sound, last + LOST_GIVE_UP_MS + 1).open, None);
        assert_eq!(memory.next_check_ms(last, &rules, last + LOST_GIVE_UP_MS + 1), None);
    }

    #[test]
    fn says_when_an_unanswered_alarm_comes_back() {
        let low = line(&[(0, 72.0), (2, 72.0)]);
        let end = low.last().unwrap().time_ms;
        let mut memory = AlarmMemory::default();
        memory.check(&low, None, &rules(), AlarmOutput::Sound, end);
        let check = memory.check(&low, None, &rules(), AlarmOutput::Sound, end + 10 * MINUTE);
        assert_eq!((check.sounding, check.open, check.again_ms), (false, Some(Alarm::Low), Some(end + 15 * MINUTE)));
        let steady = line(&[(0, 72.0), (60, 72.0)]);
        let end = steady.last().unwrap().time_ms;
        let mut memory = AlarmMemory::default();
        memory.check(&steady, None, &rules(), AlarmOutput::Notification, end);
        assert_eq!(memory.check(&steady, None, &rules(), AlarmOutput::Notification, end + 1000).again_ms, None, "steady: it does not come back");
    }

    #[test]
    fn when_one_ends_a_lesser_one_waits_for_a_new_reading() {
        let rules = AlarmRules { rate: true, ..rules() };
        let falling = line(&[(0, 150.0), (20, 150.0), (34, 99.0)]);
        let end = falling.last().unwrap().time_ms;
        let mut memory = AlarmMemory::default();
        assert_eq!(memory.check(&falling, None, &rules, AlarmOutput::Sound, end).fire, Some(Alarm::Forecast));
        let check = memory.check(&falling, None, &rules, AlarmOutput::Sound, end + MINUTE);
        assert_eq!((check.fire, check.sounding, check.open), (None, false, Some(Alarm::Forecast)));
        assert!(check.again_ms.is_some());
    }

    #[test]
    fn without_signal_a_ringing_alarm_ends() {
        let low = line(&[(0, 72.0), (2, 72.0)]);
        let end = low.last().unwrap().time_ms;
        let mut memory = AlarmMemory::default();
        assert_eq!(memory.check(&low, None, &rules(), AlarmOutput::Sound, end + 8 * MINUTE).fire, Some(Alarm::Low));
        assert_eq!(memory.check(&low, None, &rules(), AlarmOutput::Sound, end + 15 * MINUTE).open, Some(Alarm::Low));
        let check = memory.check(&low, None, &rules(), AlarmOutput::Sound, end + 15 * MINUTE + 1000);
        assert_eq!((check.fire, check.sounding, check.open, check.again_ms), (None, false, None, None));
    }

    #[test]
    fn the_rate_of_the_sensor_comes_first() {
        let rules = AlarmRules { rate: true, ..rules() };
        let flat = line(&[(0, 120.0), (40, 120.0)]);
        let end = flat.last().unwrap().time_ms;
        assert_eq!(AlarmMemory::default().check(&flat, Some(-3.0), &rules, AlarmOutput::Sound, end).fire, Some(Alarm::Falling));
        assert_eq!(AlarmMemory::default().check(&flat, Some(f64::NAN), &rules, AlarmOutput::Sound, end).fire, None);
        assert_eq!(AlarmMemory::default().check(&flat, None, &rules, AlarmOutput::Sound, end).fire, None);
    }

    #[test]
    fn a_reload_while_it_rings_rings_again() {
        let low = line(&[(0, 50.0), (40, 50.0)]);
        let end = low.last().unwrap().time_ms;
        let mut memory = AlarmMemory::default();
        assert_eq!(memory.check(&low, None, &rules(), AlarmOutput::Sound, end).fire, Some(Alarm::VeryLow));
        assert_eq!(memory.check(&low, None, &rules(), AlarmOutput::Sound, end + 1000).fire, None);
        memory.interrupted();
        assert_eq!(memory.check(&low, None, &rules(), AlarmOutput::Sound, end + 2000).fire, Some(Alarm::VeryLow));
    }

    #[test]
    fn a_switched_off_alarm_stops() {
        let low = line(&[(0, 72.0), (40, 72.0)]);
        let end = low.last().unwrap().time_ms;
        let mut memory = AlarmMemory::default();
        memory.check(&low, None, &rules(), AlarmOutput::Sound, end);
        let off = AlarmRules { low: AlarmLimit { on: false, limit: 80.0 }, ..rules() };
        let check = memory.check(&low, None, &off, AlarmOutput::Sound, end + 1000);
        assert_eq!((check.open, check.sounding), (None, false));
    }
}
