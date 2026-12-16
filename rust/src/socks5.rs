//! SOCKS5 server (RFC 1928) with a TLS ClientHello desync pass-through.
//!
//! Supported: CONNECT (0x01) — TCP relay.
//! UDP ASSOCIATE (0x03) — not relayed; fails fast so apps fall back to TCP.
//! Authentication: none (this is a localhost-only proxy).

use crate::engine::Counters;
use crate::strategy::Strategy;
use crate::tls;
use std::io::{Read, Write};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, TcpStream, ToSocketAddrs};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

/// Parsed target from a CONNECT / UDP ASSOCIATE request.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Target {
    Ip(IpAddr, u16),
    Domain(String, u16),
}

impl Target {
    /// "host:port" for logging.
    pub fn display(&self) -> String {
        match self {
            Target::Ip(ip, port) => format!("{}:{}", ip, port),
            Target::Domain(d, port) => format!("{}:{}", d, port),
        }
    }
}

/// True when the address belongs to the mapdns synthetic range (100.64.0.0/10).
///
/// hev reverse-looks-up synthetic IPs via its mapdns cache; when that lookup
/// fails it forwards the raw synthetic IP to us, which is not routable.
fn is_synthetic_ipv4(v4: &Ipv4Addr) -> bool {
    let o = v4.octets();
    o[0] == 100 && (o[1] & 0xC0) == 0x40
}

fn is_synthetic_target(target: &Target) -> bool {
    match target {
        Target::Ip(IpAddr::V4(v4), _) => is_synthetic_ipv4(v4),
        _ => false,
    }
}

pub struct Socks5Error;

type IoResult<T> = Result<T, Socks5Error>;

// ---------------------------------------------------------------------------
// Public entry point
// ---------------------------------------------------------------------------

pub fn handle_connection(
    mut stream: TcpStream,
    _addr: std::net::SocketAddr,
    strategy: Strategy,
    counters: Arc<Counters>,
    stop: Arc<AtomicBool>,
) {
    let _ = handle_inner(&mut stream, strategy, &counters, &stop);
    let _ = stream.shutdown(std::net::Shutdown::Both);
}

fn handle_inner(
    stream: &mut TcpStream,
    strategy: Strategy,
    counters: &Arc<Counters>,
    stop: &Arc<AtomicBool>,
) -> IoResult<()> {
    // 1. Greeting
    let mut head = [0u8; 2];
    stream.read_exact(&mut head).map_err(|_| Socks5Error)?;
    if head[0] != 0x05 {
        return Err(Socks5Error);
    }
    let nmethods = head[1] as usize;
    if nmethods == 0 || nmethods > 16 {
        return Err(Socks5Error);
    }
    let mut methods = vec![0u8; nmethods];
    stream.read_exact(&mut methods).map_err(|_| Socks5Error)?;
    if !methods.contains(&0x00) {
        // No "no auth" method offered.
        let _ = stream.write_all(&[0x05, 0xff]);
        let _ = stream.flush();
        return Err(Socks5Error);
    }
    stream.write_all(&[0x05, 0x00]).map_err(|_| Socks5Error)?;
    stream.flush().map_err(|_| Socks5Error)?;

    // 2. Request
    let mut head = [0u8; 4];
    stream.read_exact(&mut head).map_err(|_| Socks5Error)?;
    if head[0] != 0x05 {
        return Err(Socks5Error);
    }
    let cmd = head[1];
    let atyp = head[3];
    let target = read_target(stream, atyp).map_err(|_| Socks5Error)?;

    match cmd {
        0x01 => {
            crate::engine::log_event(&format!("connect request: {}", target.display()));
            handle_connect(stream, target, strategy, counters, stop)
        }
        0x03 => {
            crate::engine::log_event(&format!("udp associate aborted (unsupported): {}", target.display()));
            handle_udp_associate(stream, stop)
        }
        _ => {
            let _ = reply_failed(stream, 0x07);
            Err(Socks5Error)
        }
    }
}

fn read_target(stream: &mut TcpStream, atyp: u8) -> std::io::Result<Target> {
    match atyp {
        0x01 => {
            let mut a = [0u8; 4];
            stream.read_exact(&mut a)?;
            let mut p = [0u8; 2];
            stream.read_exact(&mut p)?;
            let port = u16::from_be_bytes(p);
            Ok(Target::Ip(IpAddr::V4(Ipv4Addr::from(a)), port))
        }
        0x03 => {
            let mut len = [0u8; 1];
            stream.read_exact(&mut len)?;
            let mut domain = vec![0u8; len[0] as usize];
            stream.read_exact(&mut domain)?;
            let mut p = [0u8; 2];
            stream.read_exact(&mut p)?;
            let port = u16::from_be_bytes(p);
            let domain = String::from_utf8_lossy(&domain).to_string();
            Ok(Target::Domain(domain, port))
        }
        0x04 => {
            let mut a = [0u8; 16];
            stream.read_exact(&mut a)?;
            let mut p = [0u8; 2];
            stream.read_exact(&mut p)?;
            let port = u16::from_be_bytes(p);
            Ok(Target::Ip(IpAddr::V6(Ipv6Addr::from(a)), port))
        }
        _ => Err(std::io::Error::new(std::io::ErrorKind::InvalidData, "unsupported ATYP")),
    }
}

fn reply_failed(stream: &mut TcpStream, rep: u8) -> std::io::Result<()> {
    let bytes = [0x05, rep, 0x00, 0x01, 0, 0, 0, 0, 0, 0];
    stream.write_all(&bytes)?;
    let _ = stream.flush();
    Ok(())
}

// ---------------------------------------------------------------------------
// CONNECT
// ---------------------------------------------------------------------------

fn handle_connect(
    stream: &mut TcpStream,
    target: Target,
    strategy: Strategy,
    counters: &Arc<Counters>,
    stop: &Arc<AtomicBool>,
) -> IoResult<()> {
    if is_synthetic_target(&target) {
        // The mapdns reverse lookup failed in hev, so this is not routable.
        // Fail fast instead of stalling for 10 s on a bogus connect.
        crate::engine::log_event(&format!("connect aborted (synthetic IP): {}", target.display()));
        let _ = reply_failed(stream, 0x05);
        return Err(Socks5Error);
    }
    crate::engine::log_event(&format!("connect attempt: {}", target.display()));
    let mut origin = match connect_target(&target) {
        Ok(s) => s,
        Err(e) => {
            crate::engine::log_event(&format!(
                "connect FAILED: {} ({}: {})",
                target.display(),
                e.kind(),
                e
            ));
            let _ = reply_failed(stream, 0x05); // host unreachable
            return Err(Socks5Error);
        }
    };
    crate::engine::log_event(&format!("connect ok: {}", target.display()));
    let _ = origin.set_nodelay(true);

    // Successful reply
    let ok = [0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0];
    stream.write_all(&ok).map_err(|_| Socks5Error)?;
    stream.flush().map_err(|_| Socks5Error)?;

    // 2. Desync phase: read the first TLS record from the client
    if let Some(hello) = read_hello(stream) {
        let parsed = tls::parse_clienthello(&hello);
        if parsed.is_some() {
            counters.desynced.fetch_add(1, Ordering::Relaxed);
            write_split_hello(&mut origin, &hello, strategy);
        } else {
            let _ = origin.write_all(&hello);
            let _ = origin.flush();
        }
    }

    // 3. Relay both directions until the client closes.
    relay(stream, origin, counters, stop);
    Ok(())
}

/// Read the first TLS handshake record from the SOCKS5 client.
/// Returns the bytes read (usually exactly one record) with a 60 ms budget.
fn read_hello(stream: &mut TcpStream) -> Option<Vec<u8>> {
    stream.set_read_timeout(Some(Duration::from_millis(50))).ok()?;
    let mut buf = Vec::new();
    let mut tmp = [0u8; 16384];
    let start = Instant::now();
    loop {
        if Instant::now() - start >= Duration::from_millis(500) {
            break;
        }
        match stream.read(&mut tmp) {
            Ok(0) => break, // client closed right after CONNECT
            Ok(n) => {
                buf.extend_from_slice(&tmp[..n]);
                if complete_hello(&buf) {
                    break;
                }
                if buf.len() >= 65536 {
                    break; // too large to be a client hello we can handle
                }
            }
            Err(e) => {
                if e.kind() == std::io::ErrorKind::WouldBlock {
                    continue; // poll again with the timeout
                }
                break; // real error: give up on the hello
            }
        }
    }
    if buf.is_empty() {
        None
    } else {
        Some(buf)
    }
}

fn complete_hello(buf: &[u8]) -> bool {
    if buf.len() < 5 {
        return false;
    }
    if buf[0] != 0x16 {
        return false;
    }
    let rec_len = u16::from_be_bytes([buf[3], buf[4]]) as usize;
    buf.len() >= 5 + rec_len
}

/// Write the split ClientHello to the origin.
fn write_split_hello(origin: &mut TcpStream, hello: &[u8], strategy: Strategy) {
    let pieces = tls::split_clienthello(hello, strategy.records);
    for (i, piece) in pieces.iter().enumerate() {
        if i > 0 && strategy.delay_max_ms > strategy.delay_min_ms {
            let d = rand_jitter(strategy.delay_min_ms, strategy.delay_max_ms);
            std::thread::sleep(Duration::from_millis(d));
        }
        let _ = origin.write_all(piece);
        let _ = origin.flush();
    }
}

// ---------------------------------------------------------------------------
// Relay
// ---------------------------------------------------------------------------

fn relay(stream: &mut TcpStream, mut origin: TcpStream, counters: &Arc<Counters>, stop: &Arc<AtomicBool>) {
    // Both sockets are owned by this function; each direction writes the
    // duplicated fd of the other.
    let mut client_write = match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let mut origin_read = match origin.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let _ = origin_read.set_read_timeout(Some(Duration::from_millis(250)));
    let _ = origin_read.set_nodelay(true);

    let counters_down = counters.clone();
    let stop_clone = stop.clone();
    let helper = std::thread::spawn(move || {
        // target → client (bounded lifetime)
        let _ = copy_bytes(&mut origin_read, &mut client_write, &counters_down, &stop_clone, true);
        let _ = client_write.shutdown(std::net::Shutdown::Both);
    });

    // client → target (main thread)
    let _ = copy_bytes(stream, &mut origin, counters, stop, false);

    let _ = origin.shutdown(std::net::Shutdown::Both);
    let _ = stream.shutdown(std::net::Shutdown::Both);
    let _ = helper.join();
}

fn copy_bytes(
    src: &mut TcpStream,
    dst: &mut TcpStream,
    counters: &Arc<Counters>,
    stop: &Arc<AtomicBool>,
    from_target: bool,
) -> std::io::Result<()> {
    let mut buf = [0u8; 16384];
    loop {
        if stop.load(Ordering::SeqCst) {
            return Ok(());
        }
        match src.read(&mut buf) {
            Ok(0) => return Ok(()),
            Ok(n) => {
                dst.write_all(&buf[..n])?;
                let _ = dst.flush();
                if from_target {
                    counters.bytes_in.fetch_add(n as u64, Ordering::Relaxed);
                } else {
                    counters.bytes_out.fetch_add(n as u64, Ordering::Relaxed);
                }
            }
            Err(e) => {
                if e.kind() == std::io::ErrorKind::WouldBlock {
                    std::thread::sleep(Duration::from_millis(2));
                    continue;
                }
                return Ok(());
            }
        }
    }
}

// ---------------------------------------------------------------------------
// UDP ASSOCIATE — intentionally not relayed
// ---------------------------------------------------------------------------

fn handle_udp_associate(stream: &mut TcpStream, _stop: &Arc<AtomicBool>) -> IoResult<()> {
    // The engine relays TCP over SOCKS5 CONNECT only. UDP is not relayed
    // through the SOCKS5 server: the tun's DNS resolver is served by hev
    // itself (mapdns), and other UDP flows (QUIC, video) are not supported
    // either. A success reply would keep hev waiting for datagrams that
    // will never arrive; fail fast instead so the flow ends immediately
    // and apps fall back to TCP.
    let _ = reply_failed(stream, 0x05); // host unreachable
    Err(Socks5Error)
}

// ---------------------------------------------------------------------------
// Connect + helpers
// ---------------------------------------------------------------------------

fn connect_target(target: &Target) -> std::io::Result<TcpStream> {
    match target {
        Target::Ip(ip, port) => {
            let addr = SocketAddr::new(*ip, *port);
            TcpStream::connect_timeout(&addr, Duration::from_secs(10))
        }
        Target::Domain(domain, port) => {
            let host = domain.clone();
            // Preserve the real resolution error instead of swallowing it
            // with unwrap_or_default() — the log line downstream would
            // otherwise say "could not resolve" for any resolver failure
            // (NXDOMAIN, timeout, refused) and leave the cause undiagnosable.
            let addrs = (host.as_str(), *port).to_socket_addrs()?;
            let mut last_err = None;
            for addr in addrs {
                match TcpStream::connect_timeout(&addr, Duration::from_secs(10)) {
                    Ok(s) => return Ok(s),
                    Err(e) => last_err = Some(e),
                }
            }
            match last_err {
                Some(e) => Err(e),
                None => {
                    let msg = format!("could not resolve {} (no addresses)", host);
                    crate::engine::log_event(&msg);
                    Err(std::io::Error::new(std::io::ErrorKind::NotFound, msg))
                }
            }
        }
    }
}

// Tiny fast xorshift PRNG. Not cryptographic — timing noise only.
fn rand_jitter(min: u64, max: u64) -> u64 {
    static STATE: std::sync::Mutex<u64> = std::sync::Mutex::new(0);
    let mut s = STATE.lock().unwrap();
    if *s == 0 {
        let ns = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos() as u64;
        *s = if ns == 0 { 0x9e3779b97f4a7c15 } else { ns };
    }
    let mut x = *s;
    x ^= x << 13;
    x ^= x >> 7;
    x ^= x << 17;
    *s = x;
    if max <= min {
        return min;
    }
    min + (x % (max - min))
}
