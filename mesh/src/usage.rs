//! CPU y RAM de este mismo proceso. El nodo se mide a sí mismo: así `nivela status` no tiene que abrir otros procesos
//! ni lanzar programas para averiguarlo.

/// Segundos de CPU gastados desde el arranque y memoria residente en bytes.
#[cfg(unix)]
pub fn read() -> Option<(f64, u64)> {
    // SAFETY: rusage es un struct de enteros, y getrusage solo escribe en él
    let mut ru: libc::rusage = unsafe { std::mem::zeroed() };
    if unsafe { libc::getrusage(libc::RUSAGE_SELF, &mut ru) } != 0 {
        return None;
    }
    let secs = |t: libc::timeval| t.tv_sec as f64 + t.tv_usec as f64 / 1e6;
    Some((secs(ru.ru_utime) + secs(ru.ru_stime), resident_bytes()?))
}

#[cfg(target_os = "linux")]
fn resident_bytes() -> Option<u64> {
    let statm = std::fs::read_to_string("/proc/self/statm").ok()?;
    let pages: u64 = statm.split_whitespace().nth(1)?.parse().ok()?;
    // SAFETY: sysconf solo consulta un valor del sistema
    let page = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
    Some(pages * u64::try_from(page).ok()?)
}

#[cfg(target_os = "macos")]
fn resident_bytes() -> Option<u64> {
    // SAFETY: se pasa un struct propio con su tamaño exacto, y solo se usa si se llenó entero
    unsafe {
        let mut info: libc::proc_taskinfo = std::mem::zeroed();
        let size = std::mem::size_of::<libc::proc_taskinfo>() as libc::c_int;
        let got = libc::proc_pidinfo(libc::getpid(), libc::PROC_PIDTASKINFO, 0, (&raw mut info).cast(), size);
        (got == size).then_some(info.pti_resident_size)
    }
}

#[cfg(windows)]
pub fn read() -> Option<(f64, u64)> {
    use std::ffi::c_void;

    #[repr(C)]
    #[derive(Default)]
    struct FileTime {
        low: u32,
        high: u32,
    }
    #[repr(C)]
    #[derive(Default)]
    struct MemoryCounters {
        size: u32,
        page_faults: u32,
        peak_working_set: usize,
        working_set: usize,
        other: [usize; 6],
    }
    #[link(name = "kernel32")]
    extern "system" {
        fn GetCurrentProcess() -> *mut c_void;
        fn GetProcessTimes(
            process: *mut c_void,
            created: *mut FileTime,
            exited: *mut FileTime,
            kernel: *mut FileTime,
            user: *mut FileTime,
        ) -> i32;
        fn K32GetProcessMemoryInfo(process: *mut c_void, counters: *mut MemoryCounters, size: u32) -> i32;
    }

    let (mut created, mut exited, mut kernel, mut user) = Default::default();
    let size = std::mem::size_of::<MemoryCounters>() as u32;
    let mut mem = MemoryCounters { size, ..Default::default() };
    // SAFETY: los punteros son a variables locales con el formato que documenta Windows, y el proceso es este mismo
    let ok = unsafe {
        let me = GetCurrentProcess();
        GetProcessTimes(me, &mut created, &mut exited, &mut kernel, &mut user) != 0
            && K32GetProcessMemoryInfo(me, &mut mem, size) != 0
    };
    // Windows cuenta en bloques de 100 nanosegundos
    let secs = |t: FileTime| ((u64::from(t.high) << 32) | u64::from(t.low)) as f64 / 1e7;
    ok.then(|| (secs(kernel) + secs(user), mem.working_set as u64))
}

#[cfg(not(any(unix, windows)))]
pub fn read() -> Option<(f64, u64)> {
    None
}

#[cfg(test)]
mod tests {
    use std::time::{Duration, Instant};

    #[test]
    fn measures_this_process() {
        let (before, ram) = super::read().unwrap();
        assert!((500_000..2_000_000_000).contains(&ram), "{ram}");
        let t0 = Instant::now();
        while t0.elapsed() < Duration::from_millis(300) {
            std::hint::black_box(t0);
        }
        let spent = super::read().unwrap().0 - before;
        assert!(spent > 0.05 && spent < 30.0, "{spent}");
    }
}
