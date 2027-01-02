//! Un sensor de mentira, con claves inventadas, y la reproducción de un registro de verdad.

use super::*;

const SERIAL: &str = "x22000DEMO1";
const KEY: [u8; 16] = [7; 16];
const SESSION: [u8; 16] = [9; 16];
/// 2026-12-28 21:39:02 en UTC-6.
pub(crate) const START: i64 = 1_798_515_542;

fn iv() -> Vec<u8> {
    aidex_derive_iv("22000DEMO1".into())
}

fn sealed(plain: &[u8]) -> Vec<u8> {
    aidex_aes_cfb128_encrypt(aidex_append_crc16(plain.to_vec()), SESSION.to_vec(), iv()).unwrap()
}

/// La orden que va dentro, ya comprobada.
fn told(next: AidexNext) -> Vec<u8> {
    let AidexNext::Write { command } = next else { panic!("se esperaba una orden, no {next:?}") };
    let plain = aidex_aes_cfb128_decrypt(command, SESSION.to_vec(), iv()).unwrap();
    checked(&plain).expect("CRC").to_vec()
}

pub(crate) fn session_key() -> Vec<u8> {
    let mut plain = SESSION.to_vec();
    plain.push(aidex_crc8_maxim(SESSION.to_vec()));
    aidex_aes_cfb128_encrypt(plain, KEY.to_vec(), iv()).unwrap()
}

fn clock(now: i64) -> AidexClock {
    AidexClock { now, utc_offset: -6 * 3600, summer_time: false }
}

fn paired(count: i32) -> AidexSession {
    let s = AidexSession::new(AidexState {
        serial: SERIAL.into(), key: KEY.to_vec(), start: START, timed: true,
        received: count - 1, present: count - 1, count, ..Default::default()
    });
    assert!(s.connected(true));
    assert_eq!(told(s.on_session_key(session_key())), [0x35, 0x01]);
    s
}

pub(crate) fn latest(minute: u16, mgdl: u16) -> Vec<u8> {
    let [a, b] = minute.to_le_bytes();
    let [c, d] = mgdl.to_le_bytes();
    sealed(&[0x11, 0x01, a, b, 0, 0, 5, c, d, 100, 0, 0])
}

pub(crate) fn current(kind: u8, minute: u16, mgdl: u16) -> Vec<u8> {
    let [a, b] = minute.to_le_bytes();
    let [c, d] = mgdl.to_le_bytes();
    sealed(&[kind, 0, 0, 5, a, b, c, d, 2, 7, 0xC0, 0, 0xD8, 0xA0, 0])
}

pub(crate) fn history(first: u16, values: &[u16]) -> Vec<u8> {
    let mut plain = vec![0x23, 0x01];
    plain.extend(first.to_le_bytes());
    plain.extend(values.iter().flat_map(|v| v.to_le_bytes()));
    sealed(&plain)
}

fn minutes(step: &AidexStep) -> Vec<(i32, i32)> {
    step.points.iter().map(|p| (p.minute, p.mgdl)).collect()
}

#[test]
fn fixed_commands_match_the_original_bytes() {
    for (command, crc) in [(vec![0x10], [0xC1, 0xF3]), (vec![0x21], [0xB3, 0xD5]), (vec![0x22], [0xD0, 0xE5]), (vec![0x11], [0xE0, 0xE3]),
        (vec![0x35, 1], [0x4E, 0xF7]), (vec![0x34, 1], [0x7F, 0xC4]), (vec![0x31, 1], [0x8A, 0x3B]), (vec![0xF2], [0xAD, 0x2E]), (vec![0xF3], [0x8C, 0x3E])] {
        assert_eq!(aidex_append_crc16(command.clone())[command.len()..], crc, "{command:02x?}");
    }
}

#[test]
fn a_new_sensor_gives_its_key_and_its_start() {
    let s = AidexSession::new(AidexState { serial: SERIAL.into(), ..Default::default() });
    assert!(!s.connected(true), "aún no hay clave");
    assert!(!s.on_key(vec![1; 15]));
    assert!(s.on_key(KEY.to_vec()));
    assert_eq!(told(s.on_session_key(session_key())), [0x10]);
    assert_eq!(told(s.on_control(sealed(&[0x10, 0x01, 1, 0, 2, 1, 2, 0, 15, 0]), true, clock(START)).next), [0x21]);
    let started = sealed(&[0x21, 0x01, 0xEA, 0x07, 0x0C, 0x1C, 0x15, 0x27, 0x02, 0xE8, 0x00]);
    assert_eq!(s.on_control(started, true, clock(START)).next, AidexNext::Disconnect, "recién vinculado vuelve a entrar");
    let state = s.state();
    assert_eq!((state.start, state.timed), (START, true));
    assert!(s.connected(true));
    assert_eq!(told(s.on_session_key(session_key())), [0x35, 0x01]);
}

#[test]
fn an_unused_sensor_is_started_with_the_phone_time() {
    let s = AidexSession::new(AidexState { serial: SERIAL.into(), key: KEY.to_vec(), ..Default::default() });
    s.connected(true);
    assert_eq!(told(s.on_session_key(session_key())), [0x10]);
    let info = || sealed(&[0x10, 0x01, 1, 0, 2, 1, 2, 0, 15, 0]);
    assert_eq!(told(s.on_control(info(), true, clock(START)).next), [0x21]);
    assert_eq!(s.on_control(sealed(&[0x21, 0x01, 0, 0, 0, 0, 0, 0, 0, 0, 0]), true, clock(START)).next, AidexNext::Disconnect);
    s.connected(true);
    s.on_session_key(session_key());
    assert_eq!(told(s.on_control(info(), true, clock(START)).next), [0x31, 0x01]);
    let time = told(s.on_control(sealed(&[0x31, 0x01]), true, clock(START)).next);
    assert_eq!(time, [0x20, 0xEA, 0x07, 0x0C, 0x1C, 0x15, 0x27, 0x02, 0xE8, 0x00]);
    assert_eq!(told(s.on_control(sealed(&[0x20, 0x01]), true, clock(START)).next), [0x21]);
    let started = [&[0x21, 0x01], &time[1..]].concat();
    assert_eq!(told(s.on_control(sealed(&started), true, clock(START)).next), [0x35, 0x01]);
    assert_eq!(s.state().start, START);
}

#[test]
fn every_minute_brings_a_reading() {
    let s = paired(100);
    let step = s.on_current(current(1, 100, 148), START + 100 * 60 + 5);
    assert_eq!(step.points, [AidexPoint { minute: 100, time: START + 6000, mgdl: 148, rate: Some(0.5) }]);
    assert_eq!(step.next, AidexNext::Wait);
    assert_eq!((s.state().count, s.state().received), (101, 100));
    assert!(s.on_current(current(1, 101, 1023), START + 6060).points.is_empty(), "sin valor");
    assert!(s.on_current(current(1, 200, 120), START + 6060).points.is_empty(), "del futuro");
    assert_eq!(s.on_current(current(3, 101, 150), START + 6060).next, AidexNext::Disconnect, "el sensor terminó");
    let mut broken = current(1, 102, 150);
    broken[3] ^= 1;
    assert_eq!(s.on_current(broken, START + 6120), AidexStep { points: vec![], next: AidexNext::Disconnect });
}

#[test]
fn what_was_lost_is_asked_for_until_nothing_is_missing() {
    let s = paired(100);
    let now = START + 110 * 60;
    assert_eq!(told(s.on_control(sealed(&[0x35, 1]), true, clock(now)).next), [0x34, 0x01]);
    assert_eq!(told(s.on_control(sealed(&[0x34, 1]), true, clock(now)).next), [0x11]);
    let step = s.on_control(latest(109, 130), true, clock(now));
    assert_eq!(minutes(&step), [(109, 130)]);
    assert_eq!(told(step.next), [0x23, 100, 0]);
    assert_eq!(s.state().missing, (100..109).collect::<Vec<_>>());
    let step = s.on_control(history(100, &[110, 111, 1023, 113]), true, clock(now));
    assert_eq!(minutes(&step), [(100, 110), (101, 111), (103, 113)]);
    assert_eq!(told(step.next), [0x23, 104, 0]);
    let step = s.on_control(history(104, &[114, 115, 116, 117, 118, 130]), true, clock(now));
    assert_eq!(step.next, AidexNext::Wait);
    s.on_current(current(1, 110, 131), now);
    assert_eq!((s.state().received, s.state().missing), (110, vec![]));
}

#[test]
fn a_restarted_sensor_keeps_counting() {
    let s = paired(100);
    let again = START + 200 * 60 + 7;
    assert_eq!(told(s.on_control(latest(3, 120), true, clock(again + 180)).next), [0x21], "va por detrás: se pregunta la hora");
    let local = DateTime::from_timestamp(again - 6 * 3600, 0).unwrap();
    let started = [0x21, 0x01, 0xEA, 0x07, local.month() as u8, local.day() as u8, local.hour() as u8, local.minute() as u8, local.second() as u8, 0xE8, 0];
    assert_eq!(told(s.on_control(sealed(&started), true, clock(again + 180)).next), [0x35, 0x01]);
    assert_eq!((s.state().offset, s.state().shift), (200, 7));
    let step = s.on_control(latest(3, 120), true, clock(again + 180));
    assert_eq!(step.points[0], AidexPoint { minute: 203, time: again + 180, mgdl: 120, rate: Some(0.5) });
}

#[test]
fn an_advert_fills_in_while_disconnected() {
    let s = paired(1262);
    let mut advert = vec![0; 62];
    // Captura real de un sensor 3.0V: minutos 1264, 1263 y 1262
    advert[11..31].copy_from_slice(&[0xf0, 0x04, 0, 0, 4, 0x4b, 1, 0x64, 0x4a, 1, 0x64, 0x49, 1, 0x64, 0, 0, 0x74, 0x91, 0x6d, 0xa7]);
    let points = s.on_advert(advert.clone(), START + 1264 * 60);
    assert_eq!(points.iter().map(|p| (p.minute, p.mgdl)).collect::<Vec<_>>(), [(1263, 330), (1262, 329), (1264, 331)]);
    assert!(s.on_advert(advert.clone(), START + 1264 * 60).is_empty(), "ya estaba");
    advert[16] ^= 1;
    assert!(paired(10).on_advert(advert, START + 1264 * 60).is_empty(), "suma mala");
}

#[test]
fn a_wrong_key_is_forgotten() {
    let s = AidexSession::new(AidexState { serial: SERIAL.into(), key: vec![1; 16], timed: true, ..Default::default() });
    assert!(s.connected(true));
    assert_eq!(s.on_session_key(session_key()), AidexNext::Disconnect);
    assert!(s.state().key.is_empty() && !s.connected(true));
}

#[test]
fn unpair_and_clear_take_the_place_of_reading() {
    let s = paired(100);
    s.request_unpair();
    s.connected(true);
    assert_eq!(told(s.on_session_key(session_key())), [0xF2]);
    assert_eq!(s.on_control(sealed(&[0xF2, 0]), true, clock(START)).next, AidexNext::UnpairFailed);
    s.connected(true);
    assert_eq!(told(s.on_session_key(session_key())), [0xF2], "se insiste");
    assert_eq!(s.on_control(sealed(&[0xF2, 1]), true, clock(START)).next, AidexNext::Unpaired);
    s.request_clear();
    s.connected(true);
    assert_eq!(told(s.on_session_key(session_key())), [0xF3]);
    assert_eq!(s.on_control(sealed(&[0xF3, 1]), true, clock(START)).next, AidexNext::Cleared);
    assert!(s.state().key.is_empty());
}

#[test]
fn noise_never_breaks_it() {
    let s = paired(100);
    for len in 0..40 {
        for plain in [vec![0; len], vec![0xFF; len], (0..len as u8).collect::<Vec<_>>()] {
            for head in [0x10, 0x11, 0x20, 0x21, 0x22, 0x23, 0x24, 0x31, 0x34, 0x35] {
                s.on_control(sealed(&[&[head, 1], plain.as_slice()].concat()), true, clock(START));
            }
            s.on_control(plain.clone(), true, clock(START));
            s.on_current(sealed(&plain), START);
            s.on_current(plain.clone(), START);
            s.on_advert(plain.clone(), START);
        }
    }
}

/// Reproduce el `trace.log` de un teléfono y compara con el motor de Juggluco cada respuesta y cada lectura guardada.
///
/// `NIVELA_AIDEX_TRACE=carpeta cargo test --release --lib real_trace -- --ignored --nocapture`, con `trace.log` y
/// `polls.dat` del sensor dentro. Son datos médicos y claves de una persona: nunca van al repositorio.
#[test]
#[ignore]
fn real_trace_matches_the_original_engine() {
    let folder = std::path::PathBuf::from(std::env::var("NIVELA_AIDEX_TRACE").expect("NIVELA_AIDEX_TRACE"));
    let trace = String::from_utf8_lossy(&std::fs::read(folder.join("trace.log")).unwrap()).into_owned();
    let polls = std::fs::read(folder.join("polls.dat")).unwrap();
    let report = replay(&trace);
    let stored: Vec<(i32, i64, i32, f32)> = polls.chunks_exact(20).enumerate().filter_map(|(i, p)| {
        let n = |at: usize| u32::from_le_bytes(p[at..at + 4].try_into().unwrap());
        (n(0) > 0 && (1..552).contains(&n(8)) && n(4) == i as u32).then(|| (i as i32, n(0).into(), n(8) as i32, f32::from_bits(n(16))))
    }).collect();
    let (mut same, mut different, mut absent) = (0, 0, 0);
    for (minute, time, mgdl, rate) in &stored {
        match report.points.get(minute) {
            Some(p) if p.mgdl == *mgdl && (p.time - time).abs() <= 1 && p.rate.is_none_or(|r| rate.is_nan() || (r - rate).abs() < 0.01) => same += 1,
            Some(p) => {
                different += 1;
                println!("distinta: minuto {minute}, {} s, {} mg/dL, ritmo {:?} / motor {rate}", p.time - time, p.mgdl - mgdl, p.rate);
            }
            None => absent += 1,
        }
    }
    let extra = report.points.keys().filter(|m| !stored.iter().any(|s| s.0 == **m)).count();
    println!("conexiones {}, respuestas iguales {}, distintas {}", report.sessions, report.same, report.different.len());
    println!("lecturas del motor {}: iguales {same}, distintas {different}, sin llegar {absent}, de más {extra}", stored.len());
    report.different.iter().take(20).for_each(|d| println!("{d}"));
    assert!(report.same > 0 && same > 0);
    assert_eq!((report.different.len(), different, extra), (0, 0, 0));
}

#[derive(Default)]
struct Replay {
    sessions: usize,
    same: usize,
    different: Vec<String>,
    points: std::collections::BTreeMap<i32, AidexPoint>,
}

fn replay(trace: &str) -> Replay {
    let hex = |text: &str| -> Vec<u8> {
        let digits: Vec<u8> = text.bytes().filter(u8::is_ascii_hexdigit).collect();
        digits.chunks_exact(2).map(|b| u8::from_str_radix(std::str::from_utf8(b).unwrap(), 16).unwrap()).collect()
    };
    let mut out = Replay::default();
    let mut session: Option<AidexSession> = None;
    let mut bonded = false;
    let mut sealed_key = Vec::new();
    // Lo que contestó Rust, a la espera de ver qué contestó el motor
    let mut waiting: Option<(String, AidexNext)> = None;
    fn settle(out: &mut Replay, waiting: &mut Option<(String, AidexNext)>, engine: AidexNext) {
        let Some((what, mine)) = waiting.take() else { return };
        // Lo que pasa después de «desconectar» o «esperar» se ve igual en el registro: no se escribe nada
        let write = |n: &AidexNext| if let AidexNext::Write { command } = n { Some(command.clone()) } else { None };
        if write(&mine) == write(&engine) { out.same += 1 } else { out.different.push(format!("{what}: Rust {mine:?}, motor {engine:?}")) }
    }
    for line in trace.lines() {
        let mut parts = line.splitn(3, ' ');
        let (Some(at), Some(_), Some(text)) = (parts.next(), parts.next(), parts.next()) else { continue };
        let Ok(at) = at.parse::<f64>() else { continue };
        let clock = AidexClock { now: at as i64, utc_offset: -6 * 3600, summer_time: false };
        if let Some(state) = text.split("bondstate=").nth(1) {
            bonded = state.trim() == "12";
        }
        if let Some(rest) = text.split("onConnectionStateChange, status:").nth(1) {
            settle(&mut out, &mut waiting, AidexNext::Disconnect);
            if rest.contains("state: CONNECTED") {
                let serial = text.split("AidexXGattCallback ").nth(1).and_then(|t| t.split(' ').next()).unwrap();
                let s = session.get_or_insert_with(|| AidexSession::new(AidexState { serial: serial.into(), ..Default::default() }));
                bonded = rest.contains("BOND_BONDED");
                s.connected(bonded);
                out.sessions += 1;
            }
            continue;
        }
        let Some(s) = &session else { continue };
        if let Some(rest) = text.strip_prefix("aidexXSaveKey ").and_then(|t| t.strip_suffix(" success")) {
            assert!(s.on_key(hex(rest)));
        } else if let Some(rest) = text.split("onCharacteristicRead 0000f002-0000-1000-8000-00805f9b34fb ").nth(1) {
            sealed_key = hex(rest);
        } else if text.starts_with("aidexXstartCommand ") {
            waiting = Some((format!("{at} clave"), s.on_session_key(std::mem::take(&mut sealed_key))));
        } else if let Some(rest) = text.split("onCharacteristicChanged UUID: 0000f002-0000-1000-8000-00805f9b34fb ").nth(1) {
            settle(&mut out, &mut waiting, AidexNext::Wait);
            let step = s.on_control(hex(rest), bonded, clock);
            step.points.into_iter().for_each(|p| keep(&mut out, p));
            waiting = Some((format!("{at} orden"), step.next));
        } else if let Some(rest) = text.split("onCharacteristicChanged UUID: 0000f003-0000-1000-8000-00805f9b34fb ").nth(1) {
            settle(&mut out, &mut waiting, AidexNext::Wait);
            s.on_current(hex(rest), clock.now).points.into_iter().for_each(|p| keep(&mut out, p));
        } else if let Some(rest) = text.strip_prefix("aidexXscanBytes ").map(hex).filter(|b| b.len() == 62) {
            s.on_advert(rest, clock.now).into_iter().for_each(|p| keep(&mut out, p));
        } else if let Some(rest) = text.strip_prefix("encrypt ").and_then(|t| t.split("=> ").nth(1)) {
            settle(&mut out, &mut waiting, AidexNext::Write { command: hex(rest) });
        }
    }
    settle(&mut out, &mut waiting, AidexNext::Wait);
    out
}

/// Como en la base de datos: el historial no pisa una lectura del momento.
fn keep(out: &mut Replay, p: AidexPoint) {
    if p.rate.is_some() || out.points.get(&p.minute).is_none_or(|old| old.rate.is_none()) {
        out.points.insert(p.minute, p);
    }
}
