//! Integration test: the SOCKS5 engine relays a real TLS-like handshake
//! through a localhost echo target and counts desyncs.

use std::io::{Read, Write};
use std::net::{Ipv4Addr, TcpListener, TcpStream};
use std::time::Duration;

/// Build a synthetic (valid enough) TLS 1.2 ClientHello record.
fn sample_hello(sni: &str) -> Vec<u8> {
    let mut msg = Vec::new();
    msg.extend_from_slice(&[0x03, 0x03]); // client_version
    msg.extend_from_slice(&[0u8; 32]); // random
    msg.push(0u8); // session_id_len
    msg.extend_from_slice(&[0x00, 0x04]); // cipher suites len = 4
    msg.extend_from_slice(&[0x13, 0x01, 0x13, 0x02]);
    msg.push(0x01); // compression len
    msg.push(0x00);
    // extensions
    let mut name = Vec::new();
    name.push(0x00u8);
    name.extend_from_slice(&(sni.len() as u16).to_be_bytes());
    name.extend_from_slice(sni.as_bytes());
    let mut sni_body = Vec::new();
    sni_body.extend_from_slice(&(name.len() as u16).to_be_bytes());
    sni_body.extend_from_slice(&name);
    let mut ext = Vec::new();
    ext.extend_from_slice(&[0x00, 0x00]); // ext_type = server_name
    ext.extend_from_slice(&(sni_body.len() as u16).to_be_bytes());
    ext.extend_from_slice(&sni_body);
    msg.extend_from_slice(&(ext.len() as u16).to_be_bytes());
    msg.extend_from_slice(&ext);
    // handshake
    let mut rec_body = Vec::new();
    rec_body.push(0x01u8);
    rec_body.extend_from_slice(&[(msg.len() >> 16) as u8, (msg.len() >> 8) as u8, msg.len() as u8]);
    rec_body.extend_from_slice(&msg);
    // record
    let mut rec = Vec::new();
    rec.push(0x16u8);
    rec.extend_from_slice(&[0x03, 0x03]);
    rec.extend_from_slice(&(rec_body.len() as u16).to_be_bytes());
    rec.extend_from_slice(&rec_body);
    rec
}

/// Spawn a localhost echo target and return its address.
fn spawn_echo() -> std::net::SocketAddr {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    std::thread::spawn(move || loop {
        let (mut s, _) = match listener.accept() {
            Ok(v) => v,
            Err(_) => return,
        };
        std::thread::spawn(move || {
            let mut buf = [0u8; 8192];
            loop {
                match s.read(&mut buf) {
                    Ok(0) => break,
                    Ok(n) => {
                        if s.write_all(&buf[..n]).is_err() {
                            return;
                        }
                    }
                    Err(_) => return,
                }
            }
        });
    });
    addr
}

fn reserve_port() -> u16 {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    listener.local_addr().unwrap().port()
}

#[test]
fn relays_and_desyncs_hello() {
    let target = spawn_echo();
    let port = reserve_port();
    assert_eq!(zapret_core::engine::start(port, 0, ""), 0);

    let mut client = TcpStream::connect(("127.0.0.1", port)).unwrap();
    client
        .set_read_timeout(Some(Duration::from_secs(10)))
        .unwrap();
    client
        .set_write_timeout(Some(Duration::from_secs(5)))
        .unwrap();

    // Greeting: version 5, no auth
    client.write_all(&[0x05, 0x01, 0x00]).unwrap();
    let mut ok = [0u8; 2];
    client.read_exact(&mut ok).unwrap();
    assert_eq!(ok, [0x05, 0x00]);

    // CONNECT to the echo target (127.0.0.1:<port>)
    let mut request = vec![0x05, 0x01, 0x00, 0x01];
    request.extend_from_slice(&Ipv4Addr::new(127, 0, 0, 1).octets());
    request.extend_from_slice(&target.port().to_be_bytes());
    client.write_all(&request).unwrap();

    // Successful reply: ver(1) rep(0) rsv(1) atyp(1) addr(4) port(2)
    let mut reply = [0u8; 10];
    client.read_exact(&mut reply).unwrap();
    assert_eq!(reply[0], 0x05);
    assert_eq!(reply[1], 0x00, "expected success, got rep={}", reply[1]);

    // Send a synthetic ClientHello
    let hello = sample_hello("echo.test");
    client.write_all(&hello).unwrap();

    // Expect echo to come back through the relay.
    let mut buf = vec![0u8; 8192];
    let mut got = 0usize;
    let deadline = std::time::Instant::now() + Duration::from_secs(20);
    while std::time::Instant::now() < deadline {
        match client.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                got += n;
                if got >= hello.len() {
                    break;
                }
            }
            Err(_) => break,
        }
    }
    assert!(got >= hello.len(), "expected at least {} echo bytes, got {}", hello.len(), got);

    // Desync must have been counted.
    let mut desynced = 0;
    for _ in 0..200 {
        if let Some(s) = zapret_core::engine::snapshot() {
            if s.desynced >= 1 {
                desynced = 1;
                break;
            }
        }
        std::thread::sleep(Duration::from_millis(100));
    }
    assert_eq!(desynced, 1, "expected the hello to be desynced");

    let _ = client.shutdown(std::net::Shutdown::Both);
    assert_eq!(zapret_core::engine::stop(), 0);
}
