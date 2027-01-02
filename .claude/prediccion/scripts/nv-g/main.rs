use nivela_glucose::forecast::{forecast, ForecastPoint, ForecastReading, Personal};
use std::{fs, io::Write, sync::atomic::{AtomicUsize, Ordering}, sync::Mutex};
const MIN: i64 = 60_000;
const H: [i64; 8] = [5, 10, 15, 30, 45, 60, 90, 120];
// real: la lectura mas cercana a esa hora, a 2,5 min como mucho; nunca interpolada
fn truth(r: &[ForecastReading], t: i64) -> f64 {
    let n = r.partition_point(|x| x.time_ms < t);
    [n.wrapping_sub(1), n].iter().filter_map(|&i| r.get(i)).filter(|x| (x.time_ms - t).abs() <= 150_000)
        .min_by_key(|x| (x.time_ms - t).abs()).map_or(f64::NAN, |x| x.mgdl)
}
fn get(c: &[ForecastPoint], t: i64) -> [f64; 3] {
    c.iter().find(|p| p.time_ms == t).map_or([f64::NAN; 3], |p| [p.mgdl, p.low, p.high])
}
fn person(r: &[ForecastReading]) -> (Vec<f64>, u32, u32, u32) {
    let (mut out, mut learned, mut at, mut next) = (Vec::new(), None::<Personal>, i64::MIN, 0);
    let (mut asked, mut none, mut learns) = (0, 0, 0);
    for i in 0..r.len() {
        let now = r[i].time_ms;
        if now < next { continue; }
        next = now + 14 * MIN + 30_000;
        if at == i64::MIN || now - at >= 360 * MIN {
            learned = Personal::learn(&r[..=i], |_| 0);
            at = now; learns += 1;
        }
        asked += 1;
        let from = r.partition_point(|x| x.time_ms < now - 1440 * MIN);
        let line = &r[from..=i];
        let a = forecast(line);
        let b = learned.as_ref().and_then(|p| p.forecast(line, 0)).unwrap_or_default();
        if a.is_empty() || b.is_empty() { assert_eq!(a.is_empty(), b.is_empty()); none += 1; continue; }
        out.extend([now as f64, r[i].mgdl, (now - r[0].time_ms) as f64 / 864e5, truth(r, now - 15 * MIN)]);
        for h in H { let t = now + h * MIN; out.push(truth(r, t)); out.extend(get(&a, t)); out.extend(get(&b, t)); }
    }
    (out, asked, none, learns)
}
fn main() {
    let a: Vec<String> = std::env::args().collect();
    let mut f: Vec<_> = fs::read_dir(&a[1]).unwrap().map(|e| e.unwrap().path()).collect();
    f.sort_by_key(|p| std::cmp::Reverse(fs::metadata(p).unwrap().len()));
    let (n, lock) = (AtomicUsize::new(0), Mutex::new(()));
    std::thread::scope(|s| for _ in 0..18 { s.spawn(|| while let Some(p) = f.get(n.fetch_add(1, Ordering::Relaxed)) {
        let r: Vec<_> = fs::read_to_string(p).unwrap().lines().map(|l| { let (t, g) = l.split_once(',').unwrap();
            ForecastReading { time_ms: t.parse().unwrap(), mgdl: g.parse().unwrap() } }).collect();
        let (o, asked, none, learns) = person(&r);
        let id = p.file_stem().unwrap().to_str().unwrap();
        let b: Vec<u8> = o.iter().flat_map(|v| v.to_le_bytes()).collect();
        fs::File::create(format!("{}/{id}.f64", a[2])).unwrap().write_all(&b).unwrap();
        let _g = lock.lock(); println!("{id} pedidos={asked} sin_curva={none} aprendizajes={learns}");
    }); });
}
