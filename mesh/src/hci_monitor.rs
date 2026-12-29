//! Lectura directa de los anuncios BLE que recibe el adaptador, igual que hace `btmon`.
//!
//! Hace falta porque los AiDEX X mandan dos bloques de fabricante con el mismo código (`0x0059`): la glucosa en el
//! anuncio y otro más corto en la respuesta al escaneo. BlueZ guarda uno por código, y el corto pisa al bueno.
//! Este canal solo escucha: no cambia nada en el adaptador. Necesita `CAP_NET_RAW` (el servicio corre como root).

use std::io;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};

use tokio::io::unix::AsyncFd;
use tokio::sync::mpsc;

use crate::aidex_passive::{decode_aidex_mfg_payload, AIDEX_MFG_COMPANY_ID};

const BTPROTO_HCI: libc::c_int = 1;
const HCI_DEV_NONE: u16 = 0xFFFF;
const HCI_CHANNEL_MONITOR: u16 = 2;
const MONITOR_EVENT_PKT: u16 = 3;
const EVT_LE_META: u8 = 0x3E;
const LE_ADV_REPORT: u8 = 0x02;
const LE_EXT_ADV_REPORT: u8 = 0x0D;
const AD_MANUFACTURER: u8 = 0xFF;

/// Bloque de glucosa AiDEX visto en un anuncio.
#[derive(Debug, Clone, PartialEq)]
pub struct GlucoseFrame {
    pub mac: String,
    pub rssi: i32,
    pub payload: Vec<u8>,
}

#[repr(C)]
struct SockaddrHci {
    family: libc::sa_family_t,
    dev: u16,
    channel: u16,
}

fn open_socket() -> io::Result<OwnedFd> {
    // SAFETY: llamadas al sistema con argumentos válidos; el descriptor pasa a OwnedFd nada más crearse
    unsafe {
        let fd = libc::socket(libc::AF_BLUETOOTH, libc::SOCK_RAW | libc::SOCK_CLOEXEC | libc::SOCK_NONBLOCK, BTPROTO_HCI);
        if fd < 0 {
            return Err(io::Error::last_os_error());
        }
        let fd = OwnedFd::from_raw_fd(fd);
        let addr = SockaddrHci { family: libc::AF_BLUETOOTH as libc::sa_family_t, dev: HCI_DEV_NONE, channel: HCI_CHANNEL_MONITOR };
        let len = std::mem::size_of::<SockaddrHci>() as libc::socklen_t;
        if libc::bind(fd.as_raw_fd(), std::ptr::from_ref(&addr).cast(), len) < 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(fd)
    }
}

/// Empieza a escuchar y manda por `tx` cada bloque de glucosa del adaptador `hci_index`.
/// Falla enseguida si no hay permiso; después corre hasta que se cierra el receptor.
pub fn spawn(hci_index: u16, tx: mpsc::Sender<GlucoseFrame>) -> io::Result<()> {
    // SAFETY: OwnedFd mantiene abierto el mismo descriptor hasta que se suelta el AsyncFd
    let socket = unsafe { AsyncFd::register(open_socket()?)? };
    tokio::spawn(async move {
        let mut buf = [0u8; 2048];
        while !tx.is_closed() {
            let Ok(mut ready) = socket.readable().await else { return };
            let read = ready.try_io(|fd| {
                // SAFETY: `buf` es válido y `len` es su tamaño
                let n = unsafe { libc::recv(fd.as_raw_fd(), buf.as_mut_ptr().cast(), buf.len(), 0) };
                if n < 0 { Err(io::Error::last_os_error()) } else { Ok(n as usize) }
            });
            match read {
                Ok(Ok(n)) => {
                    for frame in glucose_frames(&buf[..n], hci_index) {
                        let _ = tx.try_send(frame);
                    }
                }
                Ok(Err(e)) if e.kind() == io::ErrorKind::Interrupted => {}
                Ok(Err(e)) => {
                    tracing::warn!(error = %e, "direct BLE listener stopped; using BlueZ only");
                    return;
                }
                Err(_would_block) => {}
            }
        }
    });
    Ok(())
}

/// Paquete del canal monitor: `código u16, adaptador u16, longitud u16` y el evento HCI.
fn glucose_frames(packet: &[u8], hci_index: u16) -> Vec<GlucoseFrame> {
    let mut out = Vec::new();
    let Some((head, event)) = packet.split_at_checked(6) else { return out };
    let word = |i: usize| u16::from_le_bytes([head[i], head[i + 1]]);
    if word(0) != MONITOR_EVENT_PKT || word(2) != hci_index {
        return out;
    }
    // Evento HCI: código, longitud, subevento LE y número de informes
    let [EVT_LE_META, _, subevent, _, reports @ ..] = event else { return out };
    // Por informe: tamaño de la cabecera y dónde están dirección, longitud y RSSI (`None` = tras los datos)
    let (header, addr_at, rssi_at) = match *subevent {
        LE_ADV_REPORT => (9, 2, None),
        LE_EXT_ADV_REPORT => (24, 3, Some(13)),
        _ => return out,
    };
    let trailing = usize::from(rssi_at.is_none());
    let mut rest = reports;
    while rest.len() >= header {
        let data_len = usize::from(rest[header - 1]);
        let Some(report) = rest.get(..header + data_len + trailing) else { break };
        let data = &report[header..header + data_len];
        if let Some(payload) = glucose_payload(data) {
            let mac: Vec<String> = report[addr_at..addr_at + 6].iter().rev().map(|b| format!("{b:02X}")).collect();
            out.push(GlucoseFrame {
                mac: mac.join(":"),
                rssi: i32::from(report[rssi_at.unwrap_or(header + data_len)] as i8),
                payload: payload.to_vec(),
            });
        }
        rest = &rest[report.len()..];
    }
    out
}

fn glucose_payload(mut data: &[u8]) -> Option<&[u8]> {
    while let [len, tail @ ..] = data {
        let len = usize::from(*len);
        if len == 0 {
            return None;
        }
        let field = tail.get(..len)?;
        if let [AD_MANUFACTURER, lo, hi, payload @ ..] = field {
            if u16::from_le_bytes([*lo, *hi]) == AIDEX_MFG_COMPANY_ID && decode_aidex_mfg_payload(payload).is_some() {
                return Some(payload);
            }
        }
        data = &tail[len..];
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    // Anuncio y respuesta reales de un AiDEX X (`aidexx/crc.cpp` de Juggluco), con el nombre cambiado
    const ADV: [u8; 31] = [
        0x02, 0x01, 0x06, 0x03, 0x02, 0x1F, 0x18, 0x17, 0xFF, 0x59, 0x00, 0x60, 0x54, 0x01, 0x00, 0x1F, 0x5C, 0x80, 0x3E,
        0x54, 0x80, 0x3A, 0x4E, 0x80, 0x36, 0x00, 0x00, 0x7E, 0xAE, 0xDD, 0x01,
    ];
    const SCAN_RSP: [u8; 9] = [0x08, 0xFF, 0x59, 0x00, 0x00, 0xF4, 0x05, 0x8A, 0x36];
    const ADDR: [u8; 6] = [0x33, 0x22, 0x11, 0xCC, 0xBB, 0xAA];

    fn packet(subevent: u8, reports: &[u8]) -> Vec<u8> {
        let mut event = vec![EVT_LE_META, reports.len() as u8 + 2, subevent, 1];
        event.extend(reports);
        let mut p = vec![3, 0, 0, 0, event.len() as u8, 0];
        p.extend(event);
        p
    }

    fn legacy(data: &[u8]) -> Vec<u8> {
        [&[0, 1][..], &ADDR, &[data.len() as u8], data, &[0xC4]].concat()
    }

    #[test]
    fn finds_the_glucose_block_in_both_report_formats() {
        let expected = [GlucoseFrame { mac: "AA:BB:CC:11:22:33".into(), rssi: -60, payload: ADV[11..].to_vec() }];
        assert_eq!(glucose_frames(&packet(LE_ADV_REPORT, &legacy(&ADV)), 0), expected);

        let ext = [&[0x13, 0, 1][..], &ADDR, &[1, 0, 0xFF, 0x7F, 0xC4, 0, 0, 0], &[0; 6], &[ADV.len() as u8], &ADV].concat();
        assert_eq!(glucose_frames(&packet(LE_EXT_ADV_REPORT, &ext), 0), expected);
    }

    #[test]
    fn ignores_the_short_block_other_adapters_and_garbage() {
        assert!(glucose_frames(&packet(LE_ADV_REPORT, &legacy(&SCAN_RSP)), 0).is_empty());
        assert!(glucose_frames(&packet(LE_ADV_REPORT, &legacy(&ADV)), 1).is_empty());
        let good = packet(LE_ADV_REPORT, &legacy(&ADV));
        for cut in 0..good.len() {
            let _ = glucose_frames(&good[..cut], 0);
        }
        assert!(glucose_payload(&[0xFF, 0xFF, 0x59]).is_none());
    }
}
