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
