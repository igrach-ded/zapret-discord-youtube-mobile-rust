//! Minimal append-only file logger for the Rust engine.
//!
//! The Android app passes a log file path to the engine (via the JNI
//! `start` call) so each connection is recorded to a file that can be dumped
//! later with `run-as <pkg> cat <cacheDir>/engine.log`. A no-op when the path
//! is empty (CLI / tests / CI). Lines are timestamped with unix milliseconds
//! for stable ordering; the hev log next to it gives wall-clock context.

use std::fs::OpenOptions;
use std::io::Write;
use std::path::Path;

/// Append one timestamped line to `path`. Failures are intentionally ignored:
/// logging must never crash the engine (it runs inside a JNI daemon).
pub fn log_event(path: &str, line: &str) {
    if path.is_empty() {
        return;
    }
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0);
    if let Ok(mut f) = OpenOptions::new()
        .create(true)
        .append(true)
        .open(Path::new(path))
    {
        let _ = writeln!(f, "[{:013}] {}", now, line);
    }
}
