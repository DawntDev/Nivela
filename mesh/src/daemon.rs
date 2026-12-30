//! Distingue el nodo en segundo plano de una consola con `nivela log -f` o `nivela capture`, que usan el mismo programa.
//!
//! Mientras corre, el nodo mantiene bloqueado `node.lock` y deja su PID en `node.pid`. El sistema suelta el bloqueo
//! cuando el proceso muere, así que un PID viejo nunca pasa por un nodo activo. En Linux esto lo lleva systemd.
#![cfg_attr(target_os = "linux", allow(dead_code))]

use std::fs::{self, File, OpenOptions, TryLockError};
use std::io;
use std::path::Path;
use std::thread::sleep;
use std::time::Duration;

const LOCK_FILE: &str = "node.lock";
const PID_FILE: &str = "node.pid";

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum DaemonState {
    /// Nunca ha arrancado aquí una versión que use el bloqueo (0.2.2 o anterior).
    Untracked,
    Stopped,
    Running(u32),
}

/// El nodo la conserva hasta que termina.
#[derive(Debug)]
pub struct DaemonLock {
    _file: File,
}

/// `None` si otro nodo ya está corriendo. Espera un poco por si el anterior se está cerrando.
pub fn acquire(dir: &Path) -> io::Result<Option<DaemonLock>> {
    let file = OpenOptions::new().read(true).write(true).create(true).truncate(false).open(dir.join(LOCK_FILE))?;
    for attempt in 0..20 {
        match file.try_lock() {
            Ok(()) => {
                fs::write(dir.join(PID_FILE), std::process::id().to_string())?;
                return Ok(Some(DaemonLock { _file: file }));
            }
            Err(TryLockError::WouldBlock) if attempt < 19 => sleep(Duration::from_millis(250)),
            Err(TryLockError::WouldBlock) => {}
            Err(TryLockError::Error(e)) => return Err(e),
        }
    }
    Ok(None)
}

pub fn state(dir: &Path) -> DaemonState {
    let Ok(file) = OpenOptions::new().read(true).write(true).open(dir.join(LOCK_FILE)) else {
        return DaemonState::Untracked;
    };
    // Compartido: dos consultas a la vez no se confunden entre sí con el nodo
    for _ in 0..10 {
        match file.try_lock_shared() {
            Ok(()) => return DaemonState::Stopped,
            Err(_) => {
                if let Some(pid) = fs::read_to_string(dir.join(PID_FILE)).ok().and_then(|s| s.trim().parse().ok()) {
                    return DaemonState::Running(pid);
                }
                // Recién arrancado: ya tiene el bloqueo, pero aún no escribió su PID
                sleep(Duration::from_millis(50));
            }
        }
    }
    DaemonState::Untracked
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_live_node_counts_as_running() {
        let dir = std::env::temp_dir().join(format!("nivela-lock-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        assert_eq!(state(&dir), DaemonState::Untracked);

        let node = acquire(&dir).unwrap().expect("nadie más lo tiene");
        assert_eq!(state(&dir), DaemonState::Running(std::process::id()));
        assert!(acquire(&dir).unwrap().is_none(), "no puede haber dos nodos");

        // El PID sigue escrito, pero ya no hay nodo
        drop(node);
        assert!(dir.join(PID_FILE).is_file());
        assert_eq!(state(&dir), DaemonState::Stopped);

        // Una consulta en curso no parece un nodo
        let probe = File::open(dir.join(LOCK_FILE)).unwrap();
        probe.try_lock_shared().unwrap();
        assert_eq!(state(&dir), DaemonState::Stopped);
        drop(probe);
        fs::remove_dir_all(&dir).unwrap();
    }
}
