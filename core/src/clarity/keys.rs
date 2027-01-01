//! Claves con las que la app G7 de Dexcom firma y cifra lo que manda.
//!
//! No vienen con Nivela ni están en su repositorio: la persona elige un archivo `clarity.mat` y se queda en su
//! teléfono. Es el mismo formato de JugglucoNG (`JGCLMAT` versión 1, solo claves): una cabecera de 40 bytes y 32
//! registros de 104 con nombre, tamaño y valor.

use std::collections::BTreeMap;

use super::codec::{cbc_decrypt, cbc_encrypt, random, same, signature};
use super::{protocol_error, ClarityError};

pub const SOFTWARE_ID: &str = "0300wAECCzACDwAA0000";
/// Así se llaman en las cabeceras las claves que reparte el servidor para cada envío.
pub const SESSION: &str = "PRIVATE";

const MAGIC: &[u8; 8] = b"JGCLMAT\0";
const HEADER: usize = 40;
const RECORD: usize = 104;
const DEVICE_KEY: &str = "WBCloakedSigKey";
const WRAP_KEY: &str = "SessionWrapKey";

pub struct KeyTable(BTreeMap<String, Vec<u8>>);

impl KeyTable {
    pub fn parse(file: &[u8]) -> Result<Self, ClarityError> {
        Self::read(file).ok_or(ClarityError::InvalidKeys)
    }

    fn read(file: &[u8]) -> Option<Self> {
        let u32_at = |at: usize| Some(u32::from_le_bytes(file.get(at..at + 4)?.try_into().ok()?));
        let u64_at = |at: usize| Some(u64::from_le_bytes(file.get(at..at + 8)?.try_into().ok()?));
        let count = u64_at(32)?;
        // blockSize y decodeSize valen 0 en los archivos que solo llevan claves
        if !file.starts_with(MAGIC) || u32_at(8)? != 1 || u32_at(12)? as usize != HEADER || u64_at(16)? != 0 || u64_at(24)? != 0 || count != 32 {
            return None;
        }
        let records = &file[HEADER..];
        if records.len() != 32 * RECORD {
            return None;
        }
        let mut keys = BTreeMap::new();
        for record in records.chunks_exact(RECORD) {
            let end = record[..32].iter().position(|b| *b == 0)?;
            let name = std::str::from_utf8(&record[..end]).ok()?.to_owned();
            let size = u64::from_le_bytes(record[32..40].try_into().ok()?);
            let expected = match name.as_str() {
                DEVICE_KEY => 64,
                WRAP_KEY => 32,
                n if n.starts_with("HSK_") => 64,
                n if n.starts_with("QEK_") || n.starts_with("REK_") => 32,
                _ => return None,
            };
            if size != expected {
                return None;
            }
            keys.insert(name, record[40..40 + expected as usize].to_vec());
        }
        let complete = ["QEK_", "REK_", "HSK_"].iter().all(|p| keys.keys().filter(|k| k.starts_with(p)).count() == 10);
        (complete && keys.contains_key(DEVICE_KEY) && keys.contains_key(WRAP_KEY)).then_some(Self(keys))
    }

    /// Una de las diez claves de [prefix], al azar, como hace la app de Dexcom.
    fn pick(&self, prefix: &str) -> String {
        let [byte] = loop {
            let byte = random::<1>();
            if byte[0] < 250 {
                break byte;
            }
        };
        self.0.keys().filter(|k| k.starts_with(prefix)).nth(usize::from(byte % 10)).cloned().unwrap_or_default()
    }

    fn named(&self, id: &str, allowed: &[&str]) -> Result<&[u8], ClarityError> {
        if !allowed.iter().any(|p| id.starts_with(p)) {
            return Err(protocol_error("unexpected key name"));
        }
        self.0.get(id).map(Vec::as_slice).ok_or_else(|| protocol_error("unknown key name"))
    }

    fn named32(&self, id: &str, allowed: &[&str]) -> Result<[u8; 32], ClarityError> {
        self.named(id, allowed)?.try_into().map_err(|_| protocol_error("unexpected key size"))
    }
}

/// Las claves fijas y, tras abrir sesión, las de ese envío.
pub struct Provider<'a> {
    table: &'a KeyTable,
    session: Option<([u8; 32], [u8; 32])>,
}

impl<'a> Provider<'a> {
    pub fn new(table: &'a KeyTable) -> Self {
        Self { table, session: None }
    }

    pub fn encryption_id(&self, session: bool) -> String {
        if session { SESSION.into() } else { self.table.pick("QEK_") }
    }

    pub fn signing_id(&self, session: bool) -> String {
        if session { SESSION.into() } else { self.table.pick("HSK_") }
    }

    /// Dexcom identifica al teléfono con la firma de su propio número, escrito en base64.
    pub fn device_id(&self, hardware_id: &str) -> Result<String, ClarityError> {
        let key = self.table.named(DEVICE_KEY, &[DEVICE_KEY])?;
        Ok(super::codec::base64url(&signature(key, format!("{SOFTWARE_ID}{hardware_id}").as_bytes())))
    }

    pub fn open_session(&mut self, encryption: &[u8], signing: &[u8], iv: [u8; 16]) -> Result<(), ClarityError> {
        let wrap = self.table.named32(WRAP_KEY, &[WRAP_KEY])?;
        let unwrap = |wrapped: &[u8]| -> Result<[u8; 32], ClarityError> {
            let mut key: [u8; 32] = wrapped.try_into().map_err(|_| protocol_error("invalid session key"))?;
            cbc_decrypt(&wrap, iv, &mut key)?;
            Ok(key)
        };
        self.session = Some((unwrap(encryption)?, unwrap(signing)?));
        Ok(())
    }

    fn session(&self) -> Result<&([u8; 32], [u8; 32]), ClarityError> {
        self.session.as_ref().ok_or_else(|| protocol_error("no session keys"))
    }

    pub fn encrypt(&self, id: &str, iv: [u8; 16], data: &mut [u8]) -> Result<(), ClarityError> {
        let key = if is_session(id) { self.session()?.0 } else { self.table.named32(id, &["QEK_"])? };
        cbc_encrypt(&key, iv, data)
    }

    pub fn decrypt(&self, id: &str, iv: [u8; 16], data: &mut [u8]) -> Result<(), ClarityError> {
        let key = if is_session(id) { self.session()?.0 } else { self.table.named32(id, &["REK_"])? };
        cbc_decrypt(&key, iv, data)
    }

    pub fn sign(&self, id: &str, data: &[u8]) -> Result<[u8; 16], ClarityError> {
        if is_session(id) {
            return Ok(signature(&self.session()?.1, data));
        }
        Ok(signature(self.table.named(id, &["HSK_", DEVICE_KEY])?, data))
    }

    pub fn verify(&self, id: &str, data: &[u8], expected: &[u8]) -> Result<bool, ClarityError> {
        Ok(same(&self.sign(id, data)?, expected))
    }
}

/// Las peticiones dicen `PRIVATE` y las respuestas, `Private`.
fn is_session(id: &str) -> bool {
    id.eq_ignore_ascii_case(SESSION)
}

#[cfg(test)]
pub mod testing {
    use super::*;

    /// Claves inventadas: con ellas el servidor de mentira y el cliente se entienden.
    pub fn material() -> Vec<u8> {
        let mut file = Vec::new();
        file.extend(MAGIC);
        file.extend(1u32.to_le_bytes());
        file.extend((HEADER as u32).to_le_bytes());
        for n in [0u64, 0, 32] {
            file.extend(n.to_le_bytes());
        }
        let names = ["HSK_", "QEK_", "REK_"].iter().flat_map(|p| (0..10).map(move |i| format!("{p}{i:04}")));
        for (i, name) in names.chain([DEVICE_KEY.to_owned(), WRAP_KEY.to_owned()]).enumerate() {
            let size = if name.starts_with("HSK_") || name == DEVICE_KEY { 64 } else { 32 };
            let mut record = name.clone().into_bytes();
            record.resize(32, 0);
            record.extend((size as u64).to_le_bytes());
            record.extend((0..size).map(|j| (i * 7 + j * 3 + 1) as u8));
            record.resize(RECORD, 0);
            file.extend(record);
        }
        file
    }

    impl KeyTable {
        pub fn raw(&self, name: &str) -> &[u8] {
            &self.0[name]
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_only_complete_key_files() {
        let good = testing::material();
        assert_eq!(good.len(), 3368);
        assert!(KeyTable::parse(&good).is_ok());
        assert!(KeyTable::parse(&[]).is_err());
        assert!(KeyTable::parse(&good[..good.len() - 1]).is_err());
        let mut other = good.clone();
        other[8] = 2;
        assert!(KeyTable::parse(&other).is_err(), "otra versión");
        let mut repeated = good.clone();
        repeated.copy_within(HEADER..HEADER + RECORD, HEADER + RECORD);
        assert!(KeyTable::parse(&repeated).is_err(), "falta una clave");
    }

    #[test]
    fn keys_only_serve_their_purpose() {
        let table = KeyTable::parse(&testing::material()).unwrap();
        let p = Provider::new(&table);
        let mut block = [0; 16];
        assert!(p.encrypt("REK_0000", [0; 16], &mut block).is_err());
        assert!(p.decrypt("QEK_0000", [0; 16], &mut block).is_err());
        assert!(p.sign("QEK_0000", b"x").is_err());
        assert!(p.encrypt(SESSION, [0; 16], &mut block).is_err(), "sin sesión abierta");
    }
}
