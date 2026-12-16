//! zapret-core — the Rust anti-DPI engine used by the Android app.
//!
//! Components:
//! - `socks5` — SOCKS5 CONNECT/UDP ASSOCIATE server
//! - `tls` — TLS ClientHello parse + record splitting (desync)
//! - `cidr` — host lists / IPSet matching (embedded presets)
//! - `strategy` — strategy presets ported from the Windows .bat files
//! - `engine` — orchestration, stats, lifecycle
//! - `native` — JNI glue for the Android app

pub mod cidr;
pub mod engine;
pub mod log;
pub mod native;
pub mod socks5;
pub mod strategy;
pub mod tls;

pub use engine::{running, start, stats, stop};
