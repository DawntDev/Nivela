//! `nivela-back health`: the Docker health check. The image has no shell or curl, so the server checks itself.

use std::io::{Read, Result, Write};
use std::net::TcpStream;
use std::time::Duration;

const TIMEOUT: Duration = Duration::from_secs(4);

/// True when the server in this container answers 200 to `/health`.
pub fn is_healthy() -> bool {
    status_line().is_ok_and(|line| line.starts_with(b"HTTP/1.") && line.ends_with(b" 200"))
}

/// `HTTP/1.x NNN`
fn status_line() -> Result<[u8; 12]> {
    let mut stream = TcpStream::connect_timeout(&([127, 0, 0, 1], 8080).into(), TIMEOUT)?;
    stream.set_read_timeout(Some(TIMEOUT))?;
    stream.set_write_timeout(Some(TIMEOUT))?;
    stream.write_all(b"GET /health HTTP/1.0\r\nHost: localhost\r\n\r\n")?;
    let mut line = [0; 12];
    stream.read_exact(&mut line)?;
    Ok(line)
}
