//! Sibionics GS1 / GS2 BLE RC4 transport & glucose packet codec ported directly
//! from Juggluco (`app/Common/src/main/cpp/sibionics/interpret_data.cpp`).

pub const SIBIONICS_RC4_KEY: [u8; 16] = [
    0x01, 0x38, 0x0b, 0x9a, 0x00, 0x5b, 0x02, 0x5d, 0xcd, 0x9e, 0xc3, 0x99, 0x09, 0x37, 0xaa, 0xe8,
];

pub const SIBIONICS_MAX_PACKET_LEN: usize = 250;

/// Single decoded Sibionics GS1/GS2 glucose record (`glucoseItem` + `itime`/`index`/`reindex`).
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SibionicsRecord {
    pub index: u16,
    pub remaining_index: u16,
    pub timestamp_secs: u32,
    pub temperature_raw: u16,
    pub dump_raw: u16,
    pub current_raw: u16,
    pub extra_raw: u16,
}

/// Decoded Sibionics GS1/GS2 BLE notification outcome.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum SibionicsPacket {
    GlucoseRecords { records: Vec<SibionicsRecord> },
    Ack { cmd_id: u8, status: u8, aux: u8 },
    Empty { cmd_id: u8 },
    DeviceConfig { sub_cmd: u8 },
    Invalid,
}

/// Pure-Rust RC4 stream XOR (`Rc4XorWithKey` in `sibionics/interpret_data.cpp`).
#[uniffi::export]
pub fn sibionics_rc4_xor(key: Vec<u8>, skip_count: u32, input: Vec<u8>) -> Vec<u8> {
    if key.is_empty() {
        return input;
    }
    let mut s = [0u8; 256];
    for (i, slot) in s.iter_mut().enumerate() {
        *slot = i as u8;
    }
    let mut j: usize = 0;
    for i in 0..256 {
        j = (j + usize::from(s[i]) + usize::from(key[i % key.len()])) & 0xFF;
        s.swap(i, j);
    }

    let mut si: usize = 0;
    let mut sj: usize = 0;
    for _ in 0..skip_count {
        si = (si + 1) & 0xFF;
        let a = s[si];
        sj = (sj + usize::from(a)) & 0xFF;
        s.swap(si, sj);
    }

    let mut out = vec![0u8; input.len()];
    for (k, &b_in) in input.iter().enumerate() {
        si = (si + 1) & 0xFF;
        let a = s[si];
        sj = (sj + usize::from(a)) & 0xFF;
        let b = s[sj];
        s[si] = b;
        s[sj] = a;
        let ks = s[(usize::from(a) + usize::from(b)) & 0xFF];
        out[k] = ks ^ b_in;
    }
    out
}

fn packet_checksum(bytes: &[u8]) -> u8 {
    let sum = bytes.iter().copied().fold(0u8, u8::wrapping_add);
    sum.wrapping_neg()
}

fn is_valid_var_packet(pkt: &[u8]) -> bool {
    if pkt.len() < 4 || pkt.len() > SIBIONICS_MAX_PACKET_LEN {
        return false;
    }
    let n = usize::from(pkt[0]);
    if n < 3 || n >= pkt.len() {
        return false;
    }
    pkt[n] == packet_checksum(&pkt[..n])
}

/// Build the 7-byte history/index request command (`v120_raw_data` / `askindexdata`).
#[uniffi::export]
pub fn sibionics_build_ask_index_cmd(index: u16, start0: u16, encrypt: bool) -> Vec<u8> {
    let idx = index.to_le_bytes();
    let st = start0.to_le_bytes();
    let mut plain = vec![0x06, 0x08, idx[0], idx[1], st[0], st[1], 0x00];
    plain[6] = packet_checksum(&plain[..6]);
    if encrypt {
        sibionics_rc4_xor(SIBIONICS_RC4_KEY.to_vec(), 0, plain)
    } else {
        plain
    }
}

/// Build the 7-byte timestamp sync command (`v120_isec_update`).
#[uniffi::export]
pub fn sibionics_build_time_update_cmd(timesec: u32, encrypt: bool) -> Vec<u8> {
    let tb = timesec.to_le_bytes();
    let mut plain = vec![0x06, 0x03, tb[0], tb[1], tb[2], tb[3], 0x00];
    plain[6] = packet_checksum(&plain[..6]);
    if encrypt {
        sibionics_rc4_xor(SIBIONICS_RC4_KEY.to_vec(), 0, plain)
    } else {
        plain
    }
}

/// Decrypt (if needed) and parse a Sibionics GS1/GS2 BLE packet (`interpret_data`).
#[uniffi::export]
pub fn sibionics_parse_packet(raw: Vec<u8>, do_decrypt: bool) -> SibionicsPacket {
    if raw.is_empty() || raw.len() > SIBIONICS_MAX_PACKET_LEN {
        return SibionicsPacket::Invalid;
    }
    let magic_bypass = raw.len() == 5 && raw == [0x04, 0x00, 0x00, 0x00, 0xFC];
    let pkt = if do_decrypt && !magic_bypass {
        sibionics_rc4_xor(SIBIONICS_RC4_KEY.to_vec(), 0, raw)
    } else {
        raw
    };
    if pkt.len() < 5 {
        return SibionicsPacket::Invalid;
    }
    let len_field = usize::from(pkt[0]);
    let cmd_id = pkt[1];
    let extended = matches!(cmd_id, 0xE3 | 0xF0 | 0xF2);
    if cmd_id > 0x66 && !extended {
        return SibionicsPacket::Invalid;
    }

    if len_field == 4 {
        let expected = packet_checksum(&pkt[..4]);
        if pkt[4] != expected {
            return SibionicsPacket::Invalid;
        }
        return SibionicsPacket::Ack {
            cmd_id,
            status: pkt[2],
            aux: pkt[3],
        };
    }

    if !is_valid_var_packet(&pkt) {
        return SibionicsPacket::Invalid;
    }

    match cmd_id {
        0x08 => {
            let count = usize::from(pkt[2]);
            if count == 0 {
                return SibionicsPacket::Empty { cmd_id };
            }
            let decoded_size = len_field.saturating_sub(3);
            let required = 6 + count * 8 + 2;
            if required > decoded_size {
                return SibionicsPacket::Invalid;
            }
            let body = &pkt[3..len_field];
            let start_index = u16::from_le_bytes([body[0], body[1]]);
            let mut itime = u32::from_le_bytes([body[2], body[3], body[4], body[5]]);
            let end_off = 6 + count * 8;
            let tail_reindex = u16::from_le_bytes([body[end_off], body[end_off + 1]]);
            let mut reindex = tail_reindex.saturating_add((count - 1) as u16);

            let mut records = Vec::with_capacity(count);
            for i in 0..count {
                let off = 6 + i * 8;
                records.push(SibionicsRecord {
                    index: start_index.wrapping_add(i as u16),
                    remaining_index: reindex,
                    timestamp_secs: itime,
                    temperature_raw: u16::from_le_bytes([body[off], body[off + 1]]),
                    dump_raw: u16::from_le_bytes([body[off + 2], body[off + 3]]),
                    current_raw: u16::from_le_bytes([body[off + 4], body[off + 5]]),
                    extra_raw: u16::from_le_bytes([body[off + 6], body[off + 7]]),
                });
                reindex = reindex.saturating_sub(1);
                itime = itime.wrapping_add(60);
            }
            SibionicsPacket::GlucoseRecords { records }
        }
        0xF0 => SibionicsPacket::DeviceConfig { sub_cmd: pkt[2] },
        _ => SibionicsPacket::Empty { cmd_id },
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn golden_sibionics_rc4_commands_and_glucose_packet() {
        // Ask index command RC4 round-trip + checksum match
        let enc_cmd = sibionics_build_ask_index_cmd(100, 0, true);
        assert_eq!(enc_cmd.len(), 7);
        let plain_cmd = sibionics_rc4_xor(SIBIONICS_RC4_KEY.to_vec(), 0, enc_cmd);
        assert_eq!(plain_cmd[..6], [0x06, 0x08, 100, 0, 0, 0]);
        assert_eq!(plain_cmd.iter().copied().fold(0u8, u8::wrapping_add), 0);

        // Time update command round-trip
        let enc_time = sibionics_build_time_update_cmd(1_760_000_000, true);
        let plain_time = sibionics_rc4_xor(SIBIONICS_RC4_KEY.to_vec(), 0, enc_time);
        assert_eq!(plain_time[0..2], [0x06, 0x03]);
        assert_eq!(plain_time.iter().copied().fold(0u8, u8::wrapping_add), 0);

        // Construct a 2-record cmd 0x08 glucose packet, encrypt with RC4, and decode
        // len = 3 + 6 + 2*8 + 2 = 27 -> total 28 bytes (checksum at [27])
        let mut pkt = vec![0u8; 28];
        pkt[0] = 27;
        pkt[1] = 0x08;
        pkt[2] = 2; // 2 records
        pkt[3..5].copy_from_slice(&50u16.to_le_bytes()); // start index
        pkt[5..9].copy_from_slice(&1_760_000_000u32.to_le_bytes()); // start time
        // Record 0: temp=3100, dump=10, current=1150 (115.0), extra=0
        pkt[9..11].copy_from_slice(&3100u16.to_le_bytes());
        pkt[11..13].copy_from_slice(&10u16.to_le_bytes());
        pkt[13..15].copy_from_slice(&1150u16.to_le_bytes());
        // Record 1: temp=3105, dump=11, current=1180 (118.0), extra=0
        pkt[17..19].copy_from_slice(&3105u16.to_le_bytes());
        pkt[19..21].copy_from_slice(&11u16.to_le_bytes());
        pkt[21..23].copy_from_slice(&1180u16.to_le_bytes());
        // tail reindex = 5
        pkt[25..27].copy_from_slice(&5u16.to_le_bytes());
        pkt[27] = packet_checksum(&pkt[..27]);

        let enc = sibionics_rc4_xor(SIBIONICS_RC4_KEY.to_vec(), 0, pkt);
        match sibionics_parse_packet(enc, true) {
            SibionicsPacket::GlucoseRecords { records } => {
                assert_eq!(records.len(), 2);
                assert_eq!(records[0].index, 50);
                assert_eq!(records[0].remaining_index, 6);
                assert_eq!(records[0].current_raw, 1150);
                assert_eq!(records[1].index, 51);
                assert_eq!(records[1].remaining_index, 5);
                assert_eq!(records[1].timestamp_secs, 1_760_000_060);
                assert_eq!(records[1].current_raw, 1180);
            }
            other => panic!("unexpected packet: {other:?}"),
        }

        // Magic bypass packet (unencrypted ACK 04 00 00 00 FC)
        assert_eq!(
            sibionics_parse_packet(vec![0x04, 0x00, 0x00, 0x00, 0xFC], true),
            SibionicsPacket::Ack {
                cmd_id: 0,
                status: 0,
                aux: 0
            }
        );
    }
}
