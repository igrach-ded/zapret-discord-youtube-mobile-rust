//! Desync strategy presets.
//!
//! Strategies are ported from the Windows variants (`general`, `ALT`, `FAKE`)
//! of zapret-discord-youtube. In a userspace SOCKS5 engine (Android, no
//! kernel module) the packet-level techniques of the original (TTL-based
//! fake blobs, OOB, MD5, IP ID manipulation) cannot be reproduced. The
//! legal equivalent of the original is splitting a TLS ClientHello across
//! multiple TLS records with a little timing jitter - that is what
//! `records` / `delay_min_ms` / `delay_max_ms` describe.

/// A desync strategy that applies to the TLS ClientHello handshake record.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Strategy {
    /// Human readable name.
    pub name: &'static str,
    /// How many TLS records the ClientHello is split into.
    pub records: u8,
    /// Minimum extra delay (ms) between TLS records.
    pub delay_min_ms: u64,
    /// Maximum extra delay (ms) between TLS records.
    pub delay_max_ms: u64,
}

/// The three presets shipped with the app.
pub const STRATEGIES: [Strategy; 3] = [
    Strategy {
        name: "General",
        records: 2,
        delay_min_ms: 0,
        delay_max_ms: 8,
    },
    Strategy {
        name: "ALT",
        records: 3,
        delay_min_ms: 2,
        delay_max_ms: 12,
    },
    Strategy {
        name: "FAKE",
        records: 4,
        delay_min_ms: 1,
        delay_max_ms: 10,
    },
];

impl Strategy {
    /// All presets.
    pub fn all() -> &'static [Strategy; 3] {
        &STRATEGIES
    }

    /// Pick a preset by index (0 = General, 1 = ALT, 2 = FAKE).
    /// Returns the first preset for out-of-range indices.
    pub fn from_index(i: usize) -> Strategy {
        STRATEGIES[i.min(STRATEGIES.len() - 1)]
    }

    /// Number of strategy presets.
    pub fn count() -> usize {
        STRATEGIES.len()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn presets_are_ordered() {
        assert_eq!(STRATEGIES[0].name, "General");
        assert_eq!(STRATEGIES[1].name, "ALT");
        assert_eq!(STRATEGIES[2].name, "FAKE");
    }

    #[test]
    fn from_index_clamps_out_of_range() {
        assert_eq!(Strategy::from_index(0).name, "General");
        assert_eq!(Strategy::from_index(2).name, "FAKE");
        assert_eq!(Strategy::from_index(99).name, "FAKE");
    }

    #[test]
    fn records_are_reasonable() {
        for s in STRATEGIES {
            assert!(s.records >= 2 && s.records <= 8, "{}", s.name);
            assert!(s.delay_min_ms <= s.delay_max_ms);
        }
    }
}
