// SPDX-License-Identifier: GPL-3.0-or-later
//! Glutec MQ RGMS-30 / V3 Nordic UART protocol & CRC16-Modbus parser (ported from Glucy/JugglucoNG).
//!
//! Frame layout: `[0x5A, 0xA5, CMD, LEN, payload..., CRC_HI, CRC_LO]`.
//! Supports both Protocol01 (vanilla CRC16-Modbus `0xA001`) and Protocol02 (`xor 0x0100`).

use serde::{Deserialize, Serialize};

pub const MQ_NUS_SERVICE_UUID: &str = "6e400001-b5a3-f393-e0a9-e50e24dcca9e";
pub const MQ_NUS_TX_NOTIFY_UUID: &str = "6e400003-b5a3-f393-e0a9-e50e24dcca9e";
pub const MQ_NUS_RX_WRITE_UUID: &str = "6e400002-b5a3-f393-e0a9-e50e24dcca9e";

pub const HEADER0: u8 = 0x5A;
pub const HEADER1: u8 = 0xA5;
pub const CMD_NOTIFY_WORKING: u8 = 0x01;
pub const CMD_WRITE_BG_DATA_CONFIRM: u8 = 0x02;
pub const CMD_WRITE_CONFIRM_WITHOUT_INIT: u8 = 0x03;
pub const CMD_NOTIFY_BG_DATA: u8 = 0x04;
pub const CMD_NOTIFY_BG_COMPLETE: u8 = 0x05;
pub const CMD_NOTIFY_BEGIN_WORK: u8 = 0x06;
pub const CMD_WRITE_CONFIRM_WITH_INIT: u8 = 0x08;
pub const CMD_WRITE_CONFIRM_RESET: u8 = 0x11;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct MqFrame {
    pub cmd: u8,
    pub payload: Vec<u8>,
    pub crc_valid: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, uniffi::Record)]
pub struct MqBgRecord {
    pub index_in_packet: u32,
    pub marker: u8,
    pub packet_index: u16,
    pub sample_current: u16,
    pub battery_raw: u8,
}

/// CRC16-Modbus (poly 0xA001, init 0xFFFF).
#[uniffi::export]
pub fn mq_crc16_modbus(data: Vec<u8>) -> u16 {
    let mut crc: u16 = 0xFFFF;
    for b in data {
        crc ^= b as u16;
        for _ in 0..8 {
            if crc & 1 != 0 {
                crc = (crc >> 1) ^ 0xA001;
            } else {
                crc >>= 1;
            }
        }
    }
    crc
}

/// Parse a `[0x5A, 0xA5, CMD, LEN, payload..., CRC_HI, CRC_LO]` BLE notification.
#[uniffi::export]
pub fn mq_parse_frame(buffer: Vec<u8>) -> Option<MqFrame> {
    if buffer.len() < 6 || buffer[0] != HEADER0 || buffer[1] != HEADER1 {
        return None;
    }
    let len = buffer[3] as usize;
    let expected = 6 + len;
    if buffer.len() < expected {
        return None;
    }
    let frame = &buffer[..expected];
    let computed = mq_crc16_modbus(frame[..expected - 2].to_vec());
    let observed = u16::from_be_bytes([frame[expected - 2], frame[expected - 1]]);
    let crc_valid = observed == computed || observed == (computed ^ 0x0100);
    Some(MqFrame {
        cmd: frame[2],
        payload: frame[4..4 + len].to_vec(),
        crc_valid,
    })
}

/// Extract 6-byte BG records out of a `0x04` (`CMD_NOTIFY_BG_DATA`) payload.
#[uniffi::export]
pub fn mq_parse_bg_records(payload: Vec<u8>) -> Vec<MqBgRecord> {
    payload
        .chunks_exact(6)
        .enumerate()
        .map(|(i, c)| MqBgRecord {
            index_in_packet: i as u32,
            marker: c[0],
            packet_index: u16::from_le_bytes([c[1], c[2]]),
            sample_current: u16::from_le_bytes([c[3], c[4]]),
            battery_raw: c[5],
        })
        .collect()
}

/// Build a 7-byte confirm frame (`crc_xor_out = 0x0000` for Protocol01, `0x0100` for Protocol02).
#[uniffi::export]
pub fn mq_build_confirm(cmd: u8, crc_xor_out: u16) -> Vec<u8> {
    let mut frame = vec![HEADER0, HEADER1, cmd, 0x01, 0x00, 0x00, 0x00];
    let crc = mq_crc16_modbus(frame[..5].to_vec()) ^ crc_xor_out;
    let be = crc.to_be_bytes();
    frame[5] = be[0];
    frame[6] = be[1];
    frame
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mq_crc_confirm_and_bg_records() {
        let p1 = mq_build_confirm(CMD_WRITE_BG_DATA_CONFIRM, 0x0000);
        let parsed1 = mq_parse_frame(p1).unwrap();
        assert_eq!(parsed1.cmd, CMD_WRITE_BG_DATA_CONFIRM);
        assert!(parsed1.crc_valid);

        let p2 = mq_build_confirm(CMD_NOTIFY_BEGIN_WORK, 0x0100);
        let parsed2 = mq_parse_frame(p2).unwrap();
        assert!(parsed2.crc_valid);

        let mut payload = vec![0x40, 0x0A, 0x00, 0x34, 0x12, 0x55];
        payload.extend_from_slice(&[0x40, 0x0B, 0x00, 0x40, 0x12, 0x54]);
        let recs = mq_parse_bg_records(payload);
        assert_eq!(recs.len(), 2);
        assert_eq!(recs[0].marker, 0x40);
        assert_eq!(recs[0].packet_index, 10);
        assert_eq!(recs[0].sample_current, 0x1234);
        assert_eq!(recs[1].packet_index, 11);
    }
}
