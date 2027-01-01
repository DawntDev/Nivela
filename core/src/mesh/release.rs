//! Qué versión publicada le toca a un nodo que se actualiza solo. Quien la usa hace las descargas.

use std::io::Read;

use serde::Deserialize;

/// La versión más reciente de la Mesh en la lista de GitHub, sin el prefijo `mesh-v`. Lee la respuesta a medida que
/// llega: entera no cabe en la memoria de un ESP32.
pub fn latest_version(releases: impl Read) -> Result<Option<String>, serde_json::Error> {
    #[derive(Deserialize)]
    struct Release {
        tag_name: String,
        #[serde(default)]
        draft: bool,
        #[serde(default)]
        prerelease: bool,
    }
    let releases: Vec<Release> = serde_json::from_reader(releases)?;
    Ok(releases.iter().filter(|r| !r.draft && !r.prerelease).find_map(|r| r.tag_name.strip_prefix("mesh-v")).map(String::from))
}

pub fn is_newer(candidate: &str, current: &str) -> bool {
    let parse = |v: &str| -> Option<Vec<u32>> { v.split('.').map(|p| p.parse().ok()).collect() };
    matches!((parse(candidate), parse(current)), (Some(a), Some(b)) if a > b)
}

/// La suma de `asset` en `SHA256SUMS.txt`.
pub fn sha256_for(sums: &str, asset: &str) -> Option<String> {
    sums.lines().find_map(|line| {
        let (hash, name) = line.split_once(char::is_whitespace)?;
        let valid = hash.len() == 64 && hash.bytes().all(|b| b.is_ascii_hexdigit());
        (valid && name.trim_start().trim_start_matches('*') == asset).then(|| hash.to_ascii_lowercase())
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn picks_the_newest_published_mesh_version() {
        let list = r#"[
            {"tag_name":"mesh-v0.4.0","draft":true,"assets":[{"name":"x","size":1}]},
            {"tag_name":"mesh-v0.3.9","prerelease":true},
            {"tag_name":"v1.0.0"},
            {"tag_name":"mesh-v0.3.0","body":"notas","author":{"login":"a"}},
            {"tag_name":"mesh-v0.2.5"}
        ]"#;
        assert_eq!(latest_version(list.as_bytes()).unwrap().as_deref(), Some("0.3.0"));
        assert_eq!(latest_version("[]".as_bytes()).unwrap(), None);
        assert!(latest_version(&list.as_bytes()[..80]).is_err());
    }

    #[test]
    fn compares_versions_as_numbers() {
        assert!(is_newer("0.2.10", "0.2.9"));
        assert!(!is_newer("0.2.9", "0.2.9"));
        assert!(!is_newer("0.2.8", "0.2.9"));
        assert!(!is_newer("otra", "0.2.9"));
    }

    #[test]
    fn finds_the_checksum_of_the_exact_file() {
        let hash = "AB".repeat(32);
        let sums = format!("{}  nivela-mesh-esp32-full.bin\n{hash} *nivela-mesh-esp32.bin\ncorta  otro.bin\n", "0".repeat(64));
        assert_eq!(sha256_for(&sums, "nivela-mesh-esp32.bin"), Some(hash.to_lowercase()));
        assert_eq!(sha256_for(&sums, "otro.bin"), None);
        assert_eq!(sha256_for(&sums, "falta.bin"), None);
    }
}
