// SPDX-License-Identifier: GPL-3.0-or-later
//! La proyección aprendida del historial de una persona.

use super::engine::{between, mean, point, recent_run, ForecastPoint, ForecastReading, DAY, MINUTE};
use std::f64::consts::PI;

/// La línea llega a una hora. Después solo se enseña el margen, hasta dos: más allá no acierta más que el promedio.
const LINE_MINUTES: i32 = 60;
const MINUTES: i32 = 120;

/// De cuántos días aprende.
pub const DAYS: i64 = 30;

/// Entre dos lecturas más separadas que esto no se supone ningún valor.
const BRIDGE_MS: i64 = 20 * MINUTE;

/// Cada cuánto se toma un momento del historial para aprender.
const STRIDE_MS: i64 = 14 * MINUTE;

/// Un momento enseña algo cuando ya se vio cómo terminó, dos horas después, y llegó la lectura siguiente.
const SETTLED_MS: i64 = (MINUTES as i64 + 15) * MINUTE;
const ALIKE: usize = 40;
const PATTERN_DAYS: i64 = 14;

/// Cuántos momentos propios pesan tanto como lo aprendido de otras personas.
const PRIOR: f64 = 2000.0;
const CHECK_MS: i64 = 3 * DAY;

/// Minutos hacia atrás en los que se mira el cambio.
const LAGS: [i64; 9] = [5, 10, 15, 20, 30, 45, 60, 90, 120];

/// De [`LAGS`], los que dicen si dos momentos se parecen.
const SHAPE: [usize; 5] = [2, 4, 6, 7, 8];

/// Los cambios de [`LAGS`], la distancia al promedio de 24 h, el patrón de esta hora, los momentos parecidos y un
/// término fijo.
const INPUTS: usize = LAGS.len() + 4;
const STEPS: usize = 6;
type Inputs = [f64; INPUTS];

/// Punto de partida a `minutes` minutos, ajustado con 152 839 momentos de 39 personas con diabetes tipo 1 (T1D-UOM y
/// HUPA-UCM, CC BY 4.0).
struct Horizon {
    minutes: i64,
    /// Lo que falla dos de cada tres veces
    margin: f64,
    weights: Inputs,
    /// Promedio del cuadrado de cada entrada: cuánto cuesta apartarse de su peso
    power: Inputs,
}

static HORIZONS: [Horizon; STEPS] = [
    Horizon {
        minutes: 15,
        margin: 8.4,
        weights: [-0.7139, -0.05253, -0.4191, 0.1231, 0.05006, 0.01197, -0.001158, 0.004859, -0.00477, 0.02969, 0.1081, 0.442, -0.05258],
        power: [27.41, 98.91, 208.2, 321.3, 644.6, 1170.0, 1715.0, 2757.0, 3673.0, 3410.0, 34.14, 26.78, 1.001],
    },
    Horizon {
        minutes: 30,
        margin: 16.3,
        weights: [-0.936, -0.05135, -0.6226, 0.1715, 0.1017, 0.0009746, 0.00771, 0.008847, -0.0133, 0.06977, 0.1457, 0.5643, -0.179],
        power: [27.4, 98.92, 208.3, 321.3, 644.9, 1170.0, 1715.0, 2757.0, 3673.0, 3411.0, 126.6, 82.12, 1.001],
    },
    Horizon {
        minutes: 45,
        margin: 22.8,
        weights: [-0.9708, -0.06966, -0.6558, 0.1824, 0.1052, 0.001925, 0.01105, 0.01069, -0.02186, 0.1129, 0.1672, 0.6192, -0.3447],
        power: [27.41, 98.95, 208.4, 321.4, 644.9, 1170.0, 1715.0, 2755.0, 3672.0, 3411.0, 256.1, 160.5, 1.001],
    },
    Horizon {
        minutes: 60,
        margin: 28.2,
        weights: [-0.9382, -0.06142, -0.6578, 0.1708, 0.1098, -0.003958, 0.01546, 0.009541, -0.02926, 0.1574, 0.1803, 0.6338, -0.5085],
        power: [27.41, 98.94, 208.3, 321.3, 644.6, 1169.0, 1713.0, 2754.0, 3671.0, 3411.0, 401.9, 261.2, 1.001],
    },
    Horizon {
        minutes: 90,
        margin: 35.9,
        weights: [-0.8057, -0.01428, -0.6407, 0.1598, 0.09633, -0.004765, 0.003954, 0.02176, -0.05186, 0.2494, 0.1907, 0.6122, -0.7594],
        power: [27.39, 98.85, 208.1, 320.9, 643.5, 1167.0, 1712.0, 2754.0, 3674.0, 3414.0, 701.3, 511.1, 1.001],
    },
    Horizon {
        minutes: 120,
        margin: 41.0,
        weights: [-0.6666, -0.01006, -0.57, 0.1598, 0.06541, -0.0116, 0.01041, 0.01884, -0.06725, 0.3372, 0.1902, 0.5796, -0.9346],
        power: [27.36, 98.7, 207.8, 320.6, 643.5, 1168.0, 1713.0, 2757.0, 3677.0, 3416.0, 982.8, 793.2, 1.001],
    },
];

/// Un momento del historial: qué forma traía la curva y cuánto cambió después, NaN si no se sabe.
struct Moment {
    time_ms: i64,
    lags: [f64; LAGS.len()],
    to_mean: f64,
    shape: [f32; SHAPE.len() + 3],
    after: [f64; STEPS],
}

/// NV-G120. La proyección aprendida de una persona. Parte de lo que se cumple en otras y lo ajusta con tres cosas de su
/// historial: qué suele pasar a esta hora, cómo siguieron los momentos parecidos y cuánto duran sus tendencias.
///
/// No sirve para decidir una alarma: ver [`super::engine::trend`].
pub struct Personal {
    past: Vec<ForecastReading>,
    moments: Vec<Moment>,
    weights: [Inputs; STEPS],
    margins: [f64; STEPS],
}

impl Personal {
    /// Tarda: un mes son miles de momentos. `offset_ms` dice cuánto se aparta el reloj local de UTC a cada hora.
    /// Nada sin lecturas.
    pub fn learn(history: &[ForecastReading], offset_ms: impl Fn(usize) -> i64) -> Option<Self> {
        let end = history.last()?.time_ms;
        let past = between(history, end - DAYS * DAY, end);
        let skipped = history.len() - past.len();
        let moments = moments_of(past, |i| offset_ms(i + skipped));
        let inputs: Vec<[Inputs; STEPS]> = moments.iter().map(|m| inputs_of(m, past, &moments)).collect();

        let mut margins = [0.0; STEPS];
        let mut weights = [[0.0; INPUTS]; STEPS];
        for (k, start) in HORIZONS.iter().enumerate() {
            let seen: Vec<usize> = (0..moments.len())
                .filter(|&i| moments[i].time_ms + (start.minutes + 15) * MINUTE <= end && moments[i].after[k].is_finite())
                .collect();
            let miss = |w: &Inputs, i: usize| dot(w, &inputs[i][k]) - moments[i].after[k];
            margins[k] = if seen.len() < 200 {
                start.margin
            } else {
                let mut misses: Vec<f64> = seen.iter().map(|&i| miss(&start.weights, i).abs()).collect();
                misses.sort_by(f64::total_cmp);
                misses[(seen.len() as f64 * 0.68) as usize]
            };

            // Lo propio solo se usa si en los últimos días habría fallado menos que el punto de partida
            let recent: Vec<usize> = seen.iter().copied().filter(|&i| moments[i].time_ms >= end - CHECK_MS).collect();
            let before: Vec<usize> =
                seen.iter().copied().filter(|&i| moments[i].time_ms + start.minutes * MINUTE < end - CHECK_MS).collect();
            let fit = |of: &[usize]| fit(start, of.iter().map(|&i| (&inputs[i][k], moments[i].after[k])));
            let error = |w: &Inputs| recent.iter().map(|&i| miss(w, i).powi(2)).sum::<f64>();
            let worse = recent.len() >= 100 && before.len() >= 300 && error(&fit(&before)) > error(&start.weights);
            weights[k] = if worse { start.weights } else { fit(&seen) };
        }
        Some(Self { past: past.to_vec(), moments, weights, margins })
    }

    /// Nada si no hay de dónde sacar una tendencia. `readings` debe traer el último día.
    pub fn forecast(&self, readings: &[ForecastReading], offset_ms: i64) -> Option<Vec<ForecastPoint>> {
        recent_run(readings)?;
        let last = *readings.last()?;
        let day = between(readings, last.time_ms - DAY, last.time_ms);
        let now = moment_of(last, day, mean(day), offset_ms);
        let inputs = inputs_of(&now, &self.past, &self.moments);
        let changes = std::array::from_fn(|k| dot(&self.weights[k], &inputs[k]));
        Some(
            (0..=MINUTES)
                .step_by(5)
                .map(|m| point(last, m, last.mgdl + curve(m, &changes), curve(m, &self.margins), m <= LINE_MINUTES))
                .collect(),
        )
    }
}

/// Cuánto había a cualquier hora; NaN donde no hay lecturas cerca.
fn at(line: &[ForecastReading], time: i64) -> f64 {
    let next = line.partition_point(|r| r.time_ms < time);
    match line.get(next) {
        Some(r) if r.time_ms == time => r.mgdl,
        Some(b) if next > 0 && b.time_ms - line[next - 1].time_ms <= BRIDGE_MS => {
            let a = line[next - 1];
            a.mgdl + (b.mgdl - a.mgdl) * (time - a.time_ms) as f64 / (b.time_ms - a.time_ms) as f64
        }
        _ => f64::NAN,
    }
}

fn moments_of(readings: &[ForecastReading], offset_ms: impl Fn(usize) -> i64) -> Vec<Moment> {
    let mut moments: Vec<Moment> = Vec::new();
    let (mut from, mut sum) = (0, 0.0);
    for (i, reading) in readings.iter().enumerate() {
        sum += reading.mgdl;
        while readings[from].time_ms < reading.time_ms - DAY {
            sum -= readings[from].mgdl;
            from += 1;
        }
        let soon = moments.last().is_some_and(|m| reading.time_ms - m.time_ms < STRIDE_MS);
        if soon || recent_run(&readings[..=i]).is_none() {
            continue;
        }
        moments.push(moment_of(*reading, readings, sum / (i + 1 - from) as f64, offset_ms(i)));
    }
    moments
}

fn moment_of(reading: ForecastReading, line: &[ForecastReading], mean: f64, offset_ms: i64) -> Moment {
    let raw = LAGS.map(|lag| at(line, reading.time_ms - lag * MINUTE) - reading.mgdl);
    // Donde falta una lectura vale la del momento anterior que sí se conoce
    let mut lags = raw;
    let mut known = 0.0;
    for lag in &mut lags {
        if lag.is_nan() {
            *lag = known;
        }
        known = *lag;
    }
    let turn = 2.0 * PI * (reading.time_ms + offset_ms).rem_euclid(DAY) as f64 / DAY as f64;
    let mut shape = [0f32; SHAPE.len() + 3];
    for (s, &lag) in shape.iter_mut().zip(&SHAPE) {
        *s = if raw[lag].is_nan() { 0.0 } else { (raw[lag] / 15.0) as f32 };
    }
    shape[SHAPE.len()] = (reading.mgdl / 25.0) as f32;
    shape[SHAPE.len() + 1] = (turn.sin() * 1.5) as f32;
    shape[SHAPE.len() + 2] = (turn.cos() * 1.5) as f32;
    let after = std::array::from_fn(|k| at(line, reading.time_ms + HORIZONS[k].minutes * MINUTE) - reading.mgdl);
    Moment { time_ms: reading.time_ms, lags, to_mean: mean - reading.mgdl, shape, after }
}

/// Lo que entra en la cuenta de cada horizonte. De `moments` solo cuentan los que ya habían terminado entonces.
fn inputs_of(now: &Moment, past: &[ForecastReading], moments: &[Moment]) -> [Inputs; STEPS] {
    let usual = usual_change(now.time_ms, past);
    let alike = alike(now, moments);
    std::array::from_fn(|k| {
        let (mut sum, mut count) = (0.0, 0);
        for end in alike.iter().map(|m| m.after[k]).filter(|v| v.is_finite()) {
            sum += end;
            count += 1;
        }
        let mut inputs = [1.0; INPUTS];
        inputs[..LAGS.len()].copy_from_slice(&now.lags);
        inputs[LAGS.len()] = now.to_mean;
        inputs[LAGS.len() + 1] = usual[k];
        inputs[LAGS.len() + 2] = if count < ALIKE / 2 { 0.0 } else { sum / count as f64 };
        inputs
    })
}

/// Cuánto suele cambiar la glucosa desde esta hora: los 14 días anteriores, también un cuarto de hora antes y después.
fn usual_change(time_ms: i64, past: &[ForecastReading]) -> [f64; STEPS] {
    let mut sum = [0.0; STEPS];
    let mut count = [0u32; STEPS];
    for day in 1..=PATTERN_DAYS {
        for shift in [-15, 0, 15] {
            let then = time_ms - day * DAY + shift * MINUTE;
            let start = at(past, then);
            if start.is_nan() {
                continue;
            }
            for (k, horizon) in HORIZONS.iter().enumerate() {
                let end = at(past, then + horizon.minutes * MINUTE);
                if !end.is_nan() {
                    sum[k] += end - start;
                    count[k] += 1;
                }
            }
        }
    }
    std::array::from_fn(|k| if count[k] == 0 { 0.0 } else { sum[k] / f64::from(count[k]) })
}

/// Los momentos anteriores que más se parecen a este.
fn alike<'a>(now: &Moment, moments: &'a [Moment]) -> Vec<&'a Moment> {
    let mut best: Vec<(f32, &Moment)> = Vec::with_capacity(ALIKE + 1);
    for moment in moments.iter().take_while(|m| m.time_ms + SETTLED_MS <= now.time_ms) {
        let distance: f32 = now.shape.iter().zip(&moment.shape).map(|(a, b)| (a - b) * (a - b)).sum();
        if best.len() == ALIKE && distance >= best[ALIKE - 1].0 {
            continue;
        }
        best.truncate(ALIKE - 1);
        best.insert(best.partition_point(|(d, _)| *d <= distance), (distance, moment));
    }
    best.into_iter().map(|(_, moment)| moment).collect()
}

/// Mínimos cuadrados que tiran hacia el punto de partida: con pocos días casi no se mueve de él.
fn fit<'a>(start: &Horizon, rows: impl Iterator<Item = (&'a Inputs, f64)>) -> Inputs {
    let mut a = [[0.0; INPUTS]; INPUTS];
    let mut w = [0.0; INPUTS];
    for i in 0..INPUTS {
        a[i][i] = PRIOR * start.power[i];
        w[i] = PRIOR * start.power[i] * start.weights[i];
    }
    for (x, change) in rows {
        for i in 0..INPUTS {
            for j in 0..=i {
                a[i][j] += x[i] * x[j];
            }
            w[i] += x[i] * change;
        }
    }
    // Cholesky: la matriz siempre es definida positiva, porque el punto de partida suma en su diagonal
    for i in 0..INPUTS {
        for j in 0..=i {
            let s = a[i][j] - (0..j).map(|k| a[i][k] * a[j][k]).sum::<f64>();
            a[i][j] = if i == j { s.sqrt() } else { s / a[j][j] };
        }
    }
    for i in 0..INPUTS {
        w[i] = (w[i] - (0..i).map(|k| a[i][k] * w[k]).sum::<f64>()) / a[i][i];
    }
    for i in (0..INPUTS).rev() {
        w[i] = (w[i] - (i + 1..INPUTS).map(|k| a[k][i] * w[k]).sum::<f64>()) / a[i][i];
    }
    w
}

fn dot(a: &Inputs, b: &Inputs) -> f64 {
    a.iter().zip(b).map(|(x, y)| x * y).sum()
}

/// El valor a los `minute` minutos, con una curva suave que pasa por los horizontes calculados; 0 al empezar. Es una
/// cúbica monótona: no inventa picos ni valles.
fn curve(minute: i32, values: &[f64; STEPS]) -> f64 {
    let x = |i: usize| if i == 0 { 0.0 } else { HORIZONS[i - 1].minutes as f64 };
    let y = |i: usize| if i == 0 { 0.0 } else { values[i - 1] };
    let rise = |i: usize| (y(i + 1) - y(i)) / (x(i + 1) - x(i));
    let slope = |i: usize| match i {
        0 => rise(0),
        STEPS => rise(STEPS - 1),
        _ if rise(i - 1) * rise(i) <= 0.0 => 0.0,
        _ => 2.0 * rise(i - 1) * rise(i) / (rise(i - 1) + rise(i)),
    };
    let minute = f64::from(minute);
    let k = (1..STEPS).find(|&i| x(i) >= minute).unwrap_or(STEPS);
    let width = x(k) - x(k - 1);
    let t = (minute - x(k - 1)) / width;
    y(k - 1) * (1.0 + 2.0 * t) * (1.0 - t) * (1.0 - t)
        + slope(k - 1) * width * t * (1.0 - t) * (1.0 - t)
        + y(k) * t * t * (3.0 - 2.0 * t)
        - slope(k) * width * t * t * (1.0 - t)
}
