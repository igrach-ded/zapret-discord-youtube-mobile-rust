//! Engine orchestration.
//!
//! `start()` spawns the accept loop + connection handler threads.
//! `stop()` asks the loop to exit and waits for the accept thread.

use crate::strategy::Strategy;
use std::net::TcpListener;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

/// Global engine instance.
static STATE: Mutex<Option<Box<EngineState>>> = Mutex::new(None);

/// Path of the engine log file, set at start. None when logging disabled.
static LOG_FILE: Mutex<Option<String>> = Mutex::new(None);

/// Append one line to the engine log (no-op when no path is set).
/// Never crashes: logging is a debug aid, not a control-flow input.
pub fn log_event(line: &str) {
    let path = LOG_FILE.lock().unwrap().clone();
    if let Some(p) = path {
        crate::log::log_event(&p, line);
    }
}

pub struct Counters {
    pub connections: AtomicU64,
    pub desynced: AtomicU64,
    pub bytes_in: AtomicU64,
    pub bytes_out: AtomicU64,
    pub udp_datagrams: AtomicU64,
}

impl Default for Counters {
    fn default() -> Self {
        Counters {
            connections: AtomicU64::new(0),
            desynced: AtomicU64::new(0),
            bytes_in: AtomicU64::new(0),
            bytes_out: AtomicU64::new(0),
            udp_datagrams: AtomicU64::new(0),
        }
    }
}

impl Counters {
    fn snapshot(&self) -> Snapshot {
        Snapshot {
            connections: self.connections.load(Ordering::Relaxed),
            desynced: self.desynced.load(Ordering::Relaxed),
            bytes_in: self.bytes_in.load(Ordering::Relaxed),
            bytes_out: self.bytes_out.load(Ordering::Relaxed),
            udp_datagrams: self.udp_datagrams.load(Ordering::Relaxed),
        }
    }
}

#[derive(Debug, Default, Clone, Copy)]
pub struct Snapshot {
    pub connections: u64,
    pub desynced: u64,
    pub bytes_in: u64,
    pub bytes_out: u64,
    pub udp_datagrams: u64,
}

/// Internal runtime state.
pub struct EngineState {
    pub strategy: Strategy,
    pub port: u16,
    pub stop: Arc<AtomicBool>,
    pub counters: Arc<Counters>,
    pub accept_handle: Option<thread::JoinHandle<()>>,
}

impl EngineState {
    pub fn counters(&self) -> Arc<Counters> {
        self.counters.clone()
    }
}

/// Spawn the SOCKS5 engine. Returns 0 on success, -1 on failure.
/// `log_file` is an absolute path to an append-only log file; an empty
/// string disables logging.
pub fn start(port: u16, strategy: usize, log_file: &str) -> i32 {
    let strategy = Strategy::from_index(strategy);
    let mut guard = STATE.lock().unwrap();
    if guard.is_some() {
        return -1;
    }
    let mut log = LOG_FILE.lock().unwrap();
    *log = if log_file.is_empty() { None } else { Some(log_file.to_string()) };
    drop(log);
    let listener = match TcpListener::bind(("127.0.0.1", port)) {
        Ok(l) => l,
        Err(_) => return -1,
    };
    if listener.set_nonblocking(true).is_err() {
        return -1;
    }
    let counters = Arc::new(Counters::default());
    let stop = Arc::new(AtomicBool::new(false));
    let stop_clone = stop.clone();
    let counters_clone = counters.clone();

    let accept = thread::spawn(move || accept_loop(listener, stop_clone, counters_clone, strategy));

    *guard = Some(Box::new(EngineState {
        strategy,
        port,
        stop,
        counters,
        accept_handle: Some(accept),
    }));
    0
}

/// Stop the engine. Returns 0 on success (or when not running).
pub fn stop() -> i32 {
    let mut guard = STATE.lock().unwrap();
    if let Some(mut state) = guard.take() {
        state.stop.store(true, Ordering::SeqCst);
        if let Some(handle) = state.accept_handle.take() {
            let _ = handle.join();
        }
        // Connection handler threads exit on their own within ~500 ms.
        return 0;
    }
    0
}

/// True when the engine is running.
pub fn running() -> bool {
    let guard = STATE.lock().unwrap();
    guard.is_some()
}

/// A human-readable stats line (Russian).
pub fn stats() -> String {
    let guard = STATE.lock().unwrap();
    let Some(state) = guard.as_ref() else {
        return "Остановлено".to_string();
    };
    let s = state.counters.snapshot();
    format!(
        "Соединения: {} | Desync: {} | Вход: {} Б | Выход: {} Б | UDP: {}",
        s.connections,
        s.desynced,
        s.bytes_in,
        s.bytes_out,
        s.udp_datagrams
    )
}

/// Snapshot of the counters (for tests and diagnostics).
pub fn snapshot() -> Option<Snapshot> {
    let guard = STATE.lock().unwrap();
    guard.as_ref().map(|s| s.counters.snapshot())
}

fn accept_loop(
    listener: TcpListener,
    stop: Arc<AtomicBool>,
    counters: Arc<Counters>,
    strategy: Strategy,
) {
    while !stop.load(Ordering::SeqCst) {
        match listener.accept() {
            Ok((stream, addr)) => {
                counters.connections.fetch_add(1, Ordering::Relaxed);
                let stop = stop.clone();
                let counters = counters.clone();
                thread::spawn(move || {
                    let _ = stream.set_nodelay(true);
                    let _ = stream.set_read_timeout(Some(Duration::from_millis(500)));
                    let _ = stream.set_write_timeout(Some(Duration::from_secs(10)));
                    crate::socks5::handle_connection(stream, addr, strategy, counters, stop);
                });
            }
            Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                thread::sleep(Duration::from_millis(20))
            }
            Err(_) => break,
        }
    }
}
