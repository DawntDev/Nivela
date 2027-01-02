use super::*;

const MIN: i64 = 60_000;
const DAY: i64 = 1440 * MIN;

/// Una medianoche UTC.
const START: i64 = 1_766_966_400_000;

/// `count` lecturas cada `step` minutos, la última en [`START`]; `value` recibe los minutos, 0 en la última.
fn series(count: i64, step: i64, value: impl Fn(f64) -> f64) -> Vec<ForecastReading> {
    (0..count).rev().map(|i| ForecastReading { time_ms: START - i * step * MIN, mgdl: value((-i * step) as f64) }).collect()
}

/// 110 todo el día, salvo un desayuno: de 8:00 a 9:00 sube 90 y a las 11:00 ya volvió.
fn breakfasts(until: i64) -> Vec<ForecastReading> {
    (0..=until / 5)
        .map(|i| {
            let day = (i * 5 % 1440) as f64;
            let rise = match day {
                480.0..=540.0 => (day - 480.0) * 1.5,
                540.0..=660.0 => (660.0 - day) * 0.75,
                _ => 0.0,
            };
            ForecastReading { time_ms: START + i * 5 * MIN, mgdl: 110.0 + rise + ((i * 5) as f64 / 17.0).sin() }
        })
        .collect()
}

fn last_day(readings: &[ForecastReading]) -> Vec<ForecastReading> {
    let end = readings[readings.len() - 1].time_ms;
    readings.iter().copied().filter(|r| r.time_ms >= end - DAY).collect()
}

fn personal(history: &[ForecastReading], offset_ms: i64) -> Vec<ForecastPoint> {
    Personal::learn(history, |_| offset_ms).unwrap().forecast(&last_day(history), offset_ms).unwrap()
}

#[test]
fn the_curve_continues_from_the_last_reading() {
    let points = forecast(&series(7, 5, |m| 120.0 + m));
    assert_eq!(points.iter().map(|p| (p.time_ms - START) / MIN).collect::<Vec<_>>(), [0, 5, 10, 15, 20, 25, 30]);
    assert_eq!(points[0].mgdl, 120.0);
    assert!(points.windows(2).all(|p| p[1].mgdl > p[0].mgdl && p[1].high - p[1].low > p[0].high - p[0].low));
    assert!(points.iter().all(|p| p.line));
}

#[test]
fn the_alarm_trend_falls_further_than_the_curve() {
    let falling = series(7, 5, |m| 120.0 - 2.0 * m);
    let (curve, trend) = (forecast(&falling), trend(&falling));
    // 2 mg/dL por minuto, amortiguados: 120 - 2 · 40 · (1 - e^(-30/40))
    assert!((trend[6].mgdl - (120.0 - 80.0 * (1.0 - (-0.75f64).exp()))).abs() < 1e-9);
    assert!(curve[6].mgdl > trend[6].mgdl + 10.0);
}

#[test]
fn the_curve_sees_a_change_speeding_up_or_slowing_down() {
    // Las tres subieron 20 en media hora y están en 150: seguido, todo al final o todo al principio
    let ends = |value: fn(f64) -> f64| forecast(&series(7, 5, value))[6].mgdl - 150.0;
    let steady = ends(|m| 150.0 + m * 20.0 / 30.0);
    let speeding = ends(|m| 150.0 + m.max(-10.0) * 2.0);
    let slowing = ends(|m| 150.0 + (m + 20.0).min(0.0) * 2.0);
    assert!(speeding > steady + 5.0 && steady > slowing + 5.0, "{speeding} {steady} {slowing}");
}

#[test]
fn a_fall_slows_near_a_low_but_the_curve_never_rises_while_falling() {
    let falling = |from: f64| forecast(&series(7, 5, |m| from - 2.0 * m));
    let drop = |from: f64| from - falling(from)[6].mgdl;
    assert!(drop(200.0) > drop(100.0) && drop(100.0) > drop(75.0), "{} {} {}", drop(200.0), drop(100.0), drop(75.0));
    for from in [41.0, 50.0, 60.0, 75.0] {
        for rate in [0.6, 1.5, 3.0] {
            let points = forecast(&series(7, 5, |m| from - rate * m));
            assert!(points.windows(2).all(|p| p[1].mgdl <= p[0].mgdl), "{from} a {rate}: {points:?}");
        }
    }
    let still = forecast(&series(7, 5, |_| 60.0));
    assert!(still[6].mgdl > 61.0, "quieta y baja, suele recuperarse: {still:?}");
}

#[test]
fn the_margin_widens_when_the_glucose_moves() {
    let wide = |value: fn(f64) -> f64| forecast(&series(7, 5, value)).last().map(|p| p.high - p.low).unwrap();
    assert!(wide(|m| 150.0 + 2.0 * m) > wide(|_| 150.0) + 20.0);
    assert!(wide(|_| 250.0) > wide(|_| 100.0));
}

#[test]
fn silence_without_a_trend() {
    assert!(forecast(&[]).is_empty());
    assert!(forecast(&series(2, 5, |_| 100.0)).is_empty());
    assert!(forecast(&series(3, 1, |_| 100.0)).is_empty(), "tres lecturas en dos minutos");
    assert!(forecast(&series(3, 20, |_| 100.0)).is_empty(), "con cortes");
    assert!(Personal::learn(&[], |_| 0).is_none());
}

#[test]
fn stays_within_what_a_sensor_measures() {
    assert!(forecast(&series(7, 5, |m| 45.0 - 4.0 * m)).iter().all(|p| p.low >= 40.0));
    assert!(forecast(&series(7, 5, |m| 395.0 + 4.0 * m)).iter().all(|p| p.high <= 400.0));
    assert_eq!(trend(&series(7, 5, |_| 35.0))[6].mgdl, 35.0, "no contradice a la última lectura");
}

#[test]
fn learns_what_happens_every_day_at_the_same_hour() {
    let morning = breakfasts(20 * 1440 + 475);
    assert!(personal(&morning, 0)[12].mgdl > 150.0, "a las 7:55 ya espera el desayuno");
    assert!(forecast(&last_day(&morning))[6].mgdl < 115.0, "la de siempre no lo sabe");
    assert!((personal(&breakfasts(20 * 1440 + 960), 0)[12].mgdl - 110.0).abs() < 8.0, "a media tarde no pasa nada");
}

#[test]
fn the_line_reaches_one_hour_and_the_margin_two() {
    let points = personal(&breakfasts(10 * 1440), -6 * 3_600_000);
    assert_eq!(points.len(), 25);
    assert!(points.iter().enumerate().all(|(i, p)| p.line == (i <= 12)));
    assert!(points.iter().all(|p| p.low <= p.mgdl && p.mgdl <= p.high && p.low >= 40.0 && p.high <= 400.0));
}

#[test]
fn gaps_and_short_histories_never_invent_values() {
    let mut cut = breakfasts(12 * 1440);
    cut.retain(|r| !(200..=420).contains(&((r.time_ms - START) / MIN % 1440)));
    for history in [cut, breakfasts(180)] {
        assert!(personal(&history, 0).iter().all(|p| p.mgdl.is_finite() && p.low.is_finite() && p.high.is_finite()));
    }
}

#[test]
fn only_a_fresh_reading_is_projected() {
    let now = series(7, 5, |m| 120.0 + m);
    assert_eq!(current(&now, START + 10 * MIN, None, 0), forecast(&now));
    assert!(current(&now, START + 11 * MIN, None, 0).is_empty());
    let history = breakfasts(10 * 1440);
    let learned = Personal::learn(&history, |_| 0).unwrap();
    assert_eq!(current(&last_day(&history), START + 10 * DAY, Some(&learned), 0).len(), 25);
}

#[test]
fn a_new_sensor_continues_the_previous_one_but_not_someone_elses() {
    let line = |from: i64, to: i64, mgdl: f64| (from..=to).map(move |h| ForecastReading { time_ms: START + h * 60 * MIN, mgdl });
    let mine = line(0, 110, 100.0).map(|r| ("old", r)).chain(line(100, 200, 101.0).map(|r| ("new", r)));
    let all: Vec<_> = mine.chain(line(0, 199, 300.0).map(|r| ("sister", r))).collect();
    let merged = one_person(all.into_iter());
    assert_eq!(merged.len(), 201);
    assert!(merged.windows(2).all(|w| w[0].time_ms < w[1].time_ms) && merged.iter().all(|r| r.mgdl < 102.0));
    assert_eq!(merged[100].mgdl, 101.0, "desde que empezó manda el nuevo");
    assert!(one_person(std::iter::empty()).is_empty());
}

#[test]
fn the_arrow_follows_the_trend_and_ignores_a_bump() {
    let last = |readings: &[ForecastReading]| arrow_rates(readings).pop().flatten().unwrap();
    for step in [1, 5] {
        assert!((last(&series(31, step, |m| 150.0 - 2.5 * m)) + 2.5).abs() < 1e-9, "una recta da su propia pendiente");
    }
    // De verdad: bajaba despacio, subió 20 en cuatro minutos y siguió bajando. Comparando con 5 minutos antes daba ⇈
    let bump = [
        258.0, 258.0, 258.0, 258.0, 257.0, 257.0, 255.0, 252.0, 246.0, 244.0, 246.0, 256.0, 262.0, 264.0, 264.0, 264.0, 264.0,
        262.0, 259.0, 257.0, 257.0, 256.0, 255.0,
    ];
    let rates = arrow_rates(&series(23, 1, |m| bump[(m + 22.0) as usize]));
    assert!(rates[..10].iter().all(Option::is_none), "hasta los diez minutos no hay flecha");
    assert!(rates[10..].iter().flatten().all(|r| r.abs() < 2.0), "{rates:?}");
}

#[test]
fn the_arrow_sees_a_real_fall_within_minutes_and_sooner_near_a_low() {
    let fall = |from: f64| series(41, 1, |m| if m < -10.0 { from } else { from - 2.5 * (m + 10.0) });
    let high: Vec<_> = arrow_rates(&fall(180.0)).into_iter().flatten().collect();
    let low: Vec<_> = arrow_rates(&fall(100.0)).into_iter().flatten().collect();
    // Las diez primeras no tienen flecha: el número 20 es la última lectura antes de caer
    assert!(high[20].abs() < 1e-9 && low[20].abs() < 1e-9);
    assert!(high[24] > -1.0 && high[25] <= -1.0, "{high:?}");
    assert!(low[24] <= -1.0, "por debajo de 100 gira antes: {low:?}");
    let rise: Vec<_> = arrow_rates(&series(41, 1, |m| if m < -10.0 { 60.0 } else { 60.0 + 2.5 * (m + 10.0) })).into_iter().flatten().collect();
    assert!((rise[25] + high[25]).abs() < 1e-9, "una subida no se adelanta: {rise:?}");
}

#[test]
fn the_arrow_starts_over_after_a_gap() {
    let mut cut = series(41, 1, |m| 150.0 - m);
    cut.retain(|r| !(START - 30 * MIN..START - 5 * MIN).contains(&r.time_ms));
    assert_eq!(arrow_rates(&cut).pop(), Some(None));
}
