//! CIDR matching for the embedded IPSets (`lists/ipset-*.txt`,
//! `lists/ipset-exclude.txt`). IPv4 and IPv6.

use std::net::IpAddr;

/// Parsed CIDR (used for "exclude" style filters, which are ranges).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Cidr {
    pub addr: IpAddr,
    pub prefix: u8, // bits, 0..=32 (v4) or 0..=128 (v6)
}

impl Cidr {
    /// Parse a CIDR literal, e.g. "192.168.0.0/16" or "::1/128".
    /// A bare address is valid and means /32 (v4) or /128 (v6).
    pub fn parse(text: &str) -> Option<Cidr> {
        let text = text.trim();
        if text.is_empty() {
            return None;
        }
        let (addr_text, prefix_text) = match text.split_once('/') {
            Some((a, p)) => (a.trim(), p.trim()),
            None => (text, ""),
        };
        let addr: IpAddr = addr_text.parse().ok()?;
        let (prefix, max) = match addr {
            IpAddr::V4(_) => (32u8, 32u8),
            IpAddr::V6(_) => (128u8, 128u8),
        };
        let prefix = if prefix_text.is_empty() {
            prefix
        } else {
            let p: u8 = prefix_text.parse().ok()?;
            if p > max {
                return None;
            }
            p
        };
        Some(Cidr { addr, prefix })
    }

    /// True if `ip` falls in the range.
    pub fn contains(&self, ip: IpAddr) -> bool {
        match (self.addr, ip) {
            (IpAddr::V4(net), IpAddr::V4(host)) => {
                let prefix = self.prefix;
                let mask: u32 = if prefix == 0 {
                    0
                } else if prefix == 32 {
                    u32::MAX
                } else {
                    !0u32 << (32u32 - prefix as u32)
                };
                (u32::from(net) & mask) == (u32::from(host) & mask)
            }
            (IpAddr::V6(net), IpAddr::V6(host)) => {
                let prefix = self.prefix;
                if prefix == 128 {
                    return net == host;
                }
                let mask: u128 = if prefix == 0 {
                    0
                } else {
                    !0u128 << (128u32 - prefix as u32)
                };
                (u128::from(net) & mask) == (u128::from(host) & mask)
            }
            _ => false,
        }
    }
}

/// Parse several CIDR literals separated by whitespace/newlines.
pub fn parse_list(text: &str) -> Vec<Cidr> {
    text.lines()
        .flat_map(|l| l.split_whitespace())
        .filter(|s| !s.starts_with('#') && !s.trim().is_empty())
        .filter_map(Cidr::parse)
        .collect()
}

/// True if the IP (or a CIDR-like address) matches a list of CIDRs.
pub fn ip_in_set(ip: &IpAddr, set: &[Cidr]) -> bool {
    set.iter().any(|c| c.contains(*ip))
}

/// Hostname-style matcher (same semantics as `lists/list-general.txt` etc):
/// - line starting with `^` is a regex-ish "from start of domain" rule,
///   implemented here as a suffix match on the domain part (e.g.
///   `^dns.google` matches `dns.google` and `www.dns.google`).
/// - any other line is a plain suffix of the domain.
/// - a line ending with `.` is treated as a strict suffix match.
pub fn host_matches(host: &str, rules: &[String]) -> bool {
    let host = host.trim().trim_end_matches('.').to_ascii_lowercase();
    if host.is_empty() {
        return false;
    }
    for rule in rules {
        let rule = rule.trim().trim_end_matches('.').to_ascii_lowercase();
        if rule.is_empty() || rule.starts_with('#') {
            continue;
        }
        if let Some(prefix) = rule.strip_prefix('^') {
            // "^core" means: host or host.<suffix>.core? The original lists
            // treat ^ as "prefix of the whole domain" (e.g. ^dns.google
            // matches dns.google, www.dns.google).
            if host == prefix || host.ends_with(&format!(".{}", prefix)) {
                return true;
            }
            continue;
        }
        if host == rule || host.ends_with(&format!(".{}", rule)) {
            return true;
        }
    }
    false
}

/// Parse a host-list. The Windows lists contain regexes; we intentionally
/// restrict them to simple suffix/^-prefix rules (see `host_matches`).
pub fn parse_host_list(text: &str) -> Vec<String> {
    text.lines()
        .map(|l| l.trim().to_string())
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{Ipv4Addr, Ipv6Addr};

    #[test]
    fn parses_ipv4_cidr() {
        let c = Cidr::parse("192.168.0.0/16").unwrap();
        assert!(c.contains(IpAddr::V4(Ipv4Addr::new(192, 168, 10, 1))));
        assert!(!c.contains(IpAddr::V4(Ipv4Addr::new(10, 0, 0, 1))));
    }

    #[test]
    fn parses_and_matches_bare_address() {
        let c = Cidr::parse("10.0.0.5").unwrap();
        assert!(c.contains(IpAddr::V4(Ipv4Addr::new(10, 0, 0, 5))));
        assert!(!c.contains(IpAddr::V4(Ipv4Addr::new(10, 0, 0, 6))));
    }

    #[test]
    fn parses_ipv6_cidr() {
        let c = Cidr::parse("::1/128").unwrap();
        assert!(c.contains(IpAddr::V6(Ipv6Addr::new(0, 0, 0, 0, 0, 0, 0, 1))));
        let c = Cidr::parse("2001:db8::/32").unwrap();
        assert!(c.contains(IpAddr::V6(Ipv6Addr::new(0x2001, 0x0db8, 0, 0, 0, 0, 0, 1))));
        assert!(!c.contains(IpAddr::V6(Ipv6Addr::new(0x2001, 0x0db9, 0, 0, 0, 0, 0, 1))));
    }

    #[test]
    fn host_list_matcher() {
        let rules = parse_host_list("^dns.google\nyoutube.com\n");
        assert!(host_matches("dns.google", &rules));
        assert!(host_matches("www.dns.google", &rules));
        assert!(host_matches("www.youtube.com", &rules));
        assert!(!host_matches("example.org", &rules));
        assert!(!host_matches("pirateyoutube.com", &rules));
    }
}
