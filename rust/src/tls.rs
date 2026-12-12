//! TLS ClientHello parsing and splitting (the userspace equivalent of
//! `multisplit` / `tlsrec` used by the Windows zapret-discord-youtube).
//!
//! The app relays the TLS handshake through a SOCKS5-like side-channel;
//! splitting the handshake bytes across several TLS records is legal and
//! defeats DPI heuristics that look for a single-record ClientHello.

/// Result of parsing a client handshake record.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedHello {
    /// Server Name Indication host (no trailing dot), if found.
    pub sni: Option<String>,
    /// Bytes of the original TLS handshake record that were parsed
    /// (5 header bytes + body). `headers` is included.
    pub record_len: usize,
}

/// Scan the given buffer for a TLS record header + ClientHello and extract
/// the SNI host. Returns `None` when the bytes do not look like a ClientHello.
pub fn parse_clienthello(buf: &[u8]) -> Option<ParsedHello> {
    if buf.len() < 5 {
        return None;
    }
    // Record header: content_type(1) | legacy_version(2) | length(2)
    if buf[0] != 0x16 {
        return None; // not a handshake record
    }
    let rec_len = u16::from_be_bytes([buf[3], buf[4]]) as usize;
    if rec_len < 4 || buf.len() < 5 + rec_len {
        // Not enough bytes to hold a complete record.
        return None;
    }
    let body = &buf[5..5 + rec_len];
    // Handshake header: type(1) | length(3)
    if body.len() < 4 || body[0] != 0x01 {
        return None; // not a ClientHello
    }
    let msg_len = u32::from_be_bytes([0, body[1], body[2], body[3]]) as usize;
    if body.len() < 4 + msg_len {
        return None;
    }
    let msg = &body[4..4 + msg_len];

    // ClientHello body parsing:
    //   client_version(2) | random(32) | session_id_len(1) | session_id
    //   | cipher_suites_len(2) | cipher_suites
    //   | compression_methods_len(1) | compression_methods
    //   | extensions_len(2) | extensions
    if msg.len() < 4 + 32 {
        return None;
    }
    let mut i = 2 + 32; // skip version + random
    if i >= msg.len() {
        return None;
    }
    let sid_len = msg[i] as usize;
    i += 1;
    if i + sid_len > msg.len() {
        return None;
    }
    i += sid_len;
    if i + 2 > msg.len() {
        return None;
    }
    let cipher_len = u16::from_be_bytes([msg[i], msg[i + 1]]) as usize;
    i += 2;
    if i + cipher_len > msg.len() {
        return None;
    }
    i += cipher_len;
    if i >= msg.len() {
        return None;
    }
    let comp_len = msg[i] as usize;
    i += 1;
    if i + comp_len > msg.len() {
        return None;
    }
    i += comp_len;

    let sni = if i + 2 <= msg.len() {
        let ext_len = u16::from_be_bytes([msg[i], msg[i + 1]]) as usize;
        i += 2;
        let ext_end = i + ext_len;
        if ext_end > msg.len() {
            return None; // sanity check failed
        }
        parse_sni(&msg[i..ext_end])
    } else {
        None
    };

    Some(ParsedHello {
        sni,
        record_len: 5 + rec_len,
    })
}

/// Parse the SNI extension (ext_type 0) inside an extensions blob.
fn parse_sni(ext: &[u8]) -> Option<String> {
    let mut i = 0;
    while i + 4 <= ext.len() {
        let ext_type = u16::from_be_bytes([ext[i], ext[i + 1]]);
        let ext_len = u16::from_be_bytes([ext[i + 2], ext[i + 3]]) as usize;
        i += 4;
        if ext_type == 0 && i + ext_len <= ext.len() {
            // server_name extension body
            //   server_name_list_len(2)
            //   (type(1) | name_len(2) | name)*
            if ext_len >= 2 {
                let list_len = u16::from_be_bytes([ext[i], ext[i + 1]]) as usize;
                let list_end = i + 2 + list_len;
                if list_end <= i + ext_len {
                    let mut j = i + 2;
                    while j + 3 <= list_end {
                        let ntype = ext[j];
                        let nname_len = u16::from_be_bytes([ext[j + 1], ext[j + 2]]) as usize;
                        let start = j + 3;
                        if start + nname_len > list_end {
                            break;
                        }
                        let name = &ext[start..start + nname_len];
                        if ntype == 0 {
                            // host_name
                            return Some(String::from_utf8_lossy(name).to_string());
                        }
                        j = start + nname_len;
                    }
                }
            }
            // no host_name found: fall through to the next extension
        }
        i += ext_len;
    }
    None
}

/// Split a complete ClientHello record into `records` TLS records.
///
/// The record header (5 bytes) is kept for each piece so each piece is a
/// well-formed TLS handshake record. The original record version is kept.
/// Pieces that would be empty are skipped. Splitting is cheap and
/// semantics are preserved (TLS reassembly is legal).
pub fn split_clienthello(record: &[u8], records: u8) -> Vec<Vec<u8>> {
    if record.len() < 5 {
        return vec![record.to_vec()];
    }
    if records <= 1 {
        return vec![record.to_vec()];
    }
    let header = &record[..5];
    let body = &record[5..];
    if body.len() < 32 {
        return vec![record.to_vec()];
    }
    let n = records as usize;
    let total = body.len();
    let mut pieces = Vec::new();
    for i in 0..n {
        let start = total * i / n;
        let end = total * (i + 1) / n;
        if end <= start {
            continue;
        }
        let chunk = &body[start..end];
        let mut piece = Vec::with_capacity(5 + chunk.len());
        piece.push(0x16u8); // handshake
        piece.extend_from_slice(&header[1..3]); // original legacy version
        piece.extend_from_slice(&(chunk.len() as u16).to_be_bytes());
        piece.extend_from_slice(chunk);
        pieces.push(piece);
    }
    pieces
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Build a synthetic but valid TLS 1.2 ClientHello record for tests.
    pub fn sample_hello(sni: &str) -> Vec<u8> {
        // Build ClientHello message body.
        let mut msg = Vec::new();
        msg.extend_from_slice(&[0x03, 0x03]); // client_version (TLS 1.2)
        msg.extend_from_slice(&[0u8; 32]); // random
        msg.push(0u8); // session_id_len = 0
        msg.extend_from_slice(&[0x00, 0x04]); // cipher_suites length = 4
        msg.extend_from_slice(&[0x13, 0x01, 0x13, 0x02]); // 2 suites
        msg.push(0x01); // compression method len = 1
        msg.push(0x00); // compression = null
        // extensions
        let mut ext = Vec::new();
        let mut name = Vec::new();
        name.push(0x00u8); // host_name
        name.extend_from_slice(&(sni.len() as u16).to_be_bytes());
        name.extend_from_slice(sni.as_bytes());
        let mut sni_body = Vec::new();
        sni_body.extend_from_slice(&((name.len() as u16)).to_be_bytes());
        sni_body.extend_from_slice(&name);
        ext.extend_from_slice(&[0x00, 0x00]); // ext_type = server_name
        ext.extend_from_slice(&(sni_body.len() as u16).to_be_bytes());
        ext.extend_from_slice(&sni_body);
        msg.extend_from_slice(&(ext.len() as u16).to_be_bytes());
        msg.extend_from_slice(&ext);
        // Build handshake (type 1 = CLIENT_HELLO, len 3 bytes)
        let mut record_body = Vec::new();
        record_body.push(0x01u8);
        record_body.extend_from_slice(&[(msg.len() >> 16) as u8, (msg.len() >> 8) as u8, msg.len() as u8]);
        record_body.extend_from_slice(&msg);
        // Build TLS record
        let mut record = Vec::new();
        record.push(0x16u8); // handshake
        record.extend_from_slice(&[0x03, 0x03]); // legacy version
        record.extend_from_slice(&(record_body.len() as u16).to_be_bytes());
        record.extend_from_slice(&record_body);
        record
    }

    #[test]
    fn parses_sni_from_synthetic_hello() {
        let rec = sample_hello("www.google.com");
        let parsed = parse_clienthello(&rec).expect("should parse");
        assert_eq!(parsed.sni.as_deref(), Some("www.google.com"));
        assert_eq!(parsed.record_len, rec.len());
    }

    #[test]
    fn refuses_non_handshake() {
        assert!(parse_clienthello(&[0x17, 0x03, 0x03, 0x00, 0x04, 1, 2, 3, 4]).is_none());
        assert!(parse_clienthello(&[0x16, 0x03]).is_none());
    }

    #[test]
    fn split_produces_valid_records() {
        let rec = sample_hello("discord.com");
        let pieces = split_clienthello(&rec, 3);
        assert_eq!(pieces.len(), 3);
        let mut total = 0usize;
        for p in &pieces {
            assert_eq!(p[0], 0x16);
            let len = u16::from_be_bytes([p[3], p[4]]) as usize;
            assert_eq!(5 + len, p.len());
            total += len;
        }
        assert_eq!(total, rec.len() - 5);
        // All pieces together should contain the original body bytes.
        let mut recomposed = Vec::new();
        for p in &pieces {
            recomposed.extend_from_slice(&p[5..]);
        }
        assert_eq!(recomposed, &rec[5..]);
    }

    #[test]
    fn split_single_piece_for_tiny_body() {
        let tiny = sample_hello("a.b");
        // craft a record with a tiny body
        let mut tiny = tiny;
        let body = &tiny[5..];
        let mut tiny2 = Vec::new();
        tiny2.push(0x16u8);
        tiny2.extend_from_slice(&[0x03, 0x03]);
        tiny2.extend_from_slice(&(body.len() as u16).to_be_bytes());
        tiny2.extend_from_slice(&body[..10]);
        let pieces = split_clienthello(&tiny2, 4);
        assert_eq!(pieces.len(), 1);
    }

    #[test]
    fn split_pieces_cover_original_body() {
        let rec = sample_hello("discord.com");
        let pieces = split_clienthello(&rec, 4);
        let mut recomposed = Vec::new();
        for p in &pieces {
            recomposed.extend_from_slice(&p[5..]);
        }
        assert_eq!(recomposed, &rec[5..]);
    }
}
