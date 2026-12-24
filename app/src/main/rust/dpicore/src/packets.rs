//! TLS ClientHello / HTTP isteği çözümleme ve değiştirme (byedpi `packets.c`).
//! Bütün erişimler sınır denetimlidir; bozuk paket yalnızca "bulunamadı" döner.

use std::ops::Range;

pub const MH_HMIX: u8 = 1;
pub const MH_SPACE: u8 = 2;
pub const MH_DMIX: u8 = 4;

pub const TLS_DATA: &[u8; 517] = include_bytes!("fake_tls.bin");
pub const HTTP_DATA: &[u8; 43] = b"GET / HTTP/1.1\r\nHost: www.wikipedia.org\r\n\r\n";
pub const UDP_DATA: [u8; 64] = [0; 64];

fn be16(d: &[u8], i: usize) -> Option<usize> {
    Some((*d.get(i)? as usize) << 8 | *d.get(i + 1)? as usize)
}

fn put16(d: &mut [u8], i: usize, v: usize) {
    d[i] = (v >> 8) as u8;
    d[i + 1] = v as u8;
}

fn is_space(c: u8) -> bool {
    matches!(c, b' ' | 0x09..=0x0d)
}

pub(crate) fn find(h: &[u8], c: u8) -> Option<usize> {
    h.iter().position(|&b| b == c)
}

fn find_nocase(h: &[u8], needle: &[u8]) -> Option<usize> {
    h.windows(needle.len()).position(|w| w.eq_ignore_ascii_case(needle))
}

fn find_tls_ext(kind: usize, data: &[u8], mut skip: usize) -> Option<usize> {
    let mut size = data.len();
    if size <= skip + 2 {
        return None;
    }
    let ext_len = be16(data, skip)?;
    skip += 2;
    size = size.min(ext_len + skip);
    while skip + 4 < size {
        if be16(data, skip)? == kind {
            return Some(skip);
        }
        skip += be16(data, skip + 2)? + 4;
    }
    None
}

fn chello_ext(kind: usize, data: &[u8]) -> Option<usize> {
    let sid = *data.get(43)? as usize;
    let cip = be16(data, 44 + sid)?;
    find_tls_ext(kind, data, 44 + sid + 2 + cip + 2)
}

/// Sahte ClientHello'nun alan adını değiştirir; toplam boy dolgu uzantısıyla korunur.
pub fn change_tls_sni(host: &[u8], buf: &mut [u8]) -> bool {
    let size = buf.len();
    let (Some(sni), Some(pad)) = (chello_ext(0x00, buf), chello_ext(0x15, buf)) else { return false };
    let (Some(old), Some(free)) = (be16(buf, sni + 2), be16(buf, pad + 2)) else { return false };
    let Some(old) = old.checked_sub(5) else { return false };
    let diff = host.len() as isize - old as isize;
    if free != size - pad - 4 || (free as isize) < diff || host.len() > 0xff00 {
        return false;
    }
    put16(buf, sni + 2, host.len() + 5);
    put16(buf, sni + 4, host.len() + 3);
    put16(buf, sni + 7, host.len());
    put16(buf, pad + 2, (free as isize - diff) as usize);

    let start = sni + 9;
    let mut out = Vec::with_capacity(size + host.len());
    out.extend_from_slice(&buf[..start]);
    out.extend_from_slice(host);
    out.extend_from_slice(&buf[start + old..]);
    out.resize(size, 0);
    buf.copy_from_slice(&out);
    true
}

pub fn is_tls_chello(b: &[u8]) -> bool {
    b.len() > 5 && b[0] == 0x16 && b[1] == 0x03 && b[5] == 0x01
}

pub fn is_tls_shello(b: &[u8]) -> bool {
    b.len() > 5 && b[0] == 0x16 && b[1] == 0x03 && b[5] == 0x02
}

/// ClientHello içindeki SNI'nin yeri.
pub fn parse_tls(b: &[u8]) -> Option<Range<usize>> {
    if !is_tls_chello(b) {
        return None;
    }
    let sni = chello_ext(0x00, b)?;
    if sni + 12 >= b.len() {
        return None;
    }
    let len = be16(b, sni + 7)?;
    let start = sni + 9;
    (len > 0 && start + len <= b.len()).then_some(start..start + len)
}

pub fn is_http(b: &[u8]) -> bool {
    const METHODS: [&[u8]; 9] = [
        b"HEAD", b"GET", b"POST", b"PUT", b"DELETE", b"OPTIONS", b"CONNECT", b"TRACE", b"PATCH",
    ];
    b.len() >= 16 && METHODS.iter().any(|m| b.starts_with(m))
}

/// İstemcinin ilk iletisi (ClientHello ya da HTTP başlığı) henüz tamamlanmadı mı?
///
/// Chrome'un ClientHello'su (kuantum sonrası anahtar yüzünden ~1,8 KB) tek pakete
/// sığmaz ve iki parça gelir; yöntem yalnız ilk parçaya uygulanırsa alan adı ikinci
/// parçada açıkta kalabilir. `limit`e sığmayacak ileti beklenmez.
pub fn is_partial(b: &[u8], limit: usize) -> bool {
    if b.first() != Some(&0x16) {
        return is_http(b) && parse_http(b).is_none() && !b.windows(4).any(|w| w == b"\r\n\r\n");
    }
    if b.len() < 9 {
        return b.get(1).is_none_or(|&v| v == 3) && b.get(5).is_none_or(|&t| t == 1);
    }
    if !is_tls_chello(b) {
        return false;
    }
    // El sıkışma iletisi (ilk 4 baytı tür + uzunluk) birden çok TLS kaydına yayılabilir.
    let (mut at, mut body, mut head) = (0, 0, Vec::<u8>::with_capacity(4));
    loop {
        let Some(size) = be16(b, at + 3) else { return at + 5 <= limit };
        if b[at] != 0x16 {
            return false;
        }
        let start = at + 5;
        at = start + size;
        body += size;
        if at > b.len() {
            return at <= limit;
        }
        head.extend(b[start..at].iter().take(4 - head.len()));
        if let [_, x, y, z] = head[..] {
            if body >= 4 + ((x as usize) << 16 | (y as usize) << 8 | z as usize) {
                return false;
            }
        }
    }
}

/// HTTP isteğindeki Host değerinin (port hariç) yeri.
pub fn parse_http(b: &[u8]) -> Option<Range<usize>> {
    if !is_http(b) {
        return None;
    }
    let mut start = find_nocase(b, b"\nHost:")? + 6;
    while start < b.len() && matches!(b[start], b' ' | b'\t') {
        start += 1;
    }
    let mut end = start + find(&b[start..], b'\n')?;
    while end > start && is_space(b[end - 1]) {
        end -= 1;
    }
    if end > start && b[end - 1].is_ascii_digit() {
        if let Some(colon) = b[start..end].iter().rposition(|&c| c == b':') {
            end = start + colon;
        }
    }
    (end > start).then_some(start..end)
}

fn http_code(b: &[u8]) -> Option<u32> {
    if b.len() < 13 || !b.starts_with(b"HTTP/1.") {
        return None;
    }
    find(&b[13..], b'\n')?;
    let digits: Vec<u8> = b[9..].iter().copied().take_while(u8::is_ascii_digit).take(6).collect();
    if !is_space(*b.get(9 + digits.len())?) {
        return None;
    }
    let num: u32 = std::str::from_utf8(&digits).ok()?.parse().ok()?;
    (100..=511).contains(&num).then_some(num)
}

/// Yanıt, isteğin alan adından BAŞKA bir yere mi yönlendiriyor (engelleme sayfası)?
pub fn is_http_redirect(req: &[u8], resp: &[u8]) -> bool {
    let Some(h) = parse_http(req) else { return false };
    let host = &req[h];
    if resp.len() < 29 || !matches!(http_code(resp), Some(300..=308)) {
        return false;
    }
    let Some(at) = find_nocase(resp, b"\nLocation:") else { return false };
    let start = at + 11;
    if start + 8 >= resp.len() {
        return false;
    }
    let Some(nl) = find(&resp[start..], b'\n') else { return false };
    let mut loc = &resp[start..start + nl];
    while let [rest @ .., last] = loc {
        if !is_space(*last) {
            break;
        }
        loc = rest;
    }
    for scheme in [&b"http://"[..], b"https://"] {
        if let Some(rest) = loc.strip_prefix(scheme) {
            loc = rest;
            break;
        }
    }
    if let Some(slash) = find(loc, b'/') {
        loc = &loc[..slash];
    }
    // Uzun olanın öndeki etiketleri atılır; kalan ekler aynıysa aynı sitedir.
    let (mut a, mut b) = (host, loc);
    while a.len() != b.len() {
        let long = if a.len() > b.len() { &mut a } else { &mut b };
        match find(long, b'.') {
            Some(dot) => *long = &long[dot + 1..],
            None => return true,
        }
    }
    !a.eq_ignore_ascii_case(b)
}

/// Sunucu, istemcinin oturum kimliğini geri yansıtmadı mı (araya giren DPI)?
pub fn neq_tls_sid(req: &[u8], resp: &[u8]) -> bool {
    if req.len() < 75 || resp.len() < 75 || !is_tls_chello(req) || resp[0] != 0x16 || resp[1] != 0x03 {
        return false;
    }
    let sid = req[43] as usize;
    if find_tls_ext(0x2b, resp, 44 + sid + 3).is_none() {
        return false;
    }
    req[43] != resp[43] || req.get(44..44 + sid) != resp.get(44..44 + sid)
}

/// Host başlığını `--mod-http` seçeneklerine göre değiştirir (boy değişmez).
pub fn mod_http(b: &mut [u8], mode: u8) -> bool {
    let Some(h) = parse_http(b) else { return false };
    let Some(colon) = b[..h.start].iter().rposition(|&c| c == b':') else { return false };
    let name = colon - 4;
    if mode & MH_HMIX != 0 {
        b[name] = b[name].to_ascii_lowercase();
        b[name + 1] = b[name + 1].to_ascii_uppercase();
        b[name + 3] = b[name + 3].to_ascii_uppercase();
    }
    if mode & MH_DMIX != 0 {
        b[h.clone()].iter_mut().step_by(2).for_each(|c| *c = c.to_ascii_uppercase());
    }
    if mode & MH_SPACE != 0 {
        let mut end = h.end;
        while end < b.len() && !is_space(b[end]) {
            end += 1;
        }
        let gap = h.start - (colon + 1);
        b.copy_within(h.start..end, colon + 1);
        b[end - gap..end].fill(b'\t');
    }
    true
}

/// `at` konumundaki TLS kaydını, kayıt gövdesinin `pos` baytından ikiye böler.
pub fn split_tls_record(b: &mut Vec<u8>, at: usize, pos: usize) -> bool {
    let n = b.len() - at;
    if n < 5 || pos + 5 > n {
        return false;
    }
    let Some(size) = be16(b, at + 3) else { return false };
    if size < pos {
        return false;
    }
    let cut = at + 5 + pos;
    let rest = size - pos;
    let header = [b[at], b[at + 1], b[at + 2], (rest >> 8) as u8, rest as u8];
    b.splice(cut..cut, header);
    put16(b, at + 3, pos);
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_sni_of_the_builtin_hello() {
        let r = parse_tls(TLS_DATA).unwrap();
        assert_eq!(&TLS_DATA[r], b"www.wikipedia.org");
    }

    #[test]
    fn changes_sni_and_keeps_length() {
        for host in [&b"a.co"[..], b"cok-uzun-bir-alan-adi.ornek.example.com"] {
            let mut d = TLS_DATA.to_vec();
            assert!(change_tls_sni(host, &mut d));
            assert_eq!(d.len(), 517);
            assert_eq!(&d[parse_tls(&d).unwrap()], host);
        }
        assert!(!change_tls_sni(&[b'a'; 400], &mut TLS_DATA.to_vec()));
    }

    #[test]
    fn http_host_variants() {
        let host = |s: &str| parse_http(s.as_bytes()).map(|r| s[r].to_string());
        assert_eq!(host("GET / HTTP/1.1\r\nHost: a.com:8080\r\n\r\n").as_deref(), Some("a.com"));
        assert_eq!(host("GET / HTTP/1.1\r\nhost:\t 1.2.3.4\r\n\r\n").as_deref(), Some("1.2.3.4"));
        assert_eq!(host("GET / HTTP/1.1\r\nHost: \r\n\r\n"), None);
        assert_eq!(host("GET / HTTP/1.1\r\nHost: a.com"), None);
    }

    #[test]
    fn modifies_host_header() {
        let mut b = b"GET / HTTP/1.1\r\nHost: abcd.com\r\n\r\n".to_vec();
        assert!(mod_http(&mut b, MH_HMIX | MH_DMIX));
        assert_eq!(&b[16..30], b"hOsT: AbCd.cOm");
        let mut b = b"GET / HTTP/1.1\r\nHost: abcd.com\r\n\r\n".to_vec();
        assert!(mod_http(&mut b, MH_SPACE));
        assert_eq!(&b[16..32], b"Host:abcd.com\t\r\n");
    }

    #[test]
    fn splits_record() {
        let mut b = vec![0x16, 3, 1, 0, 4, 1, 2, 3, 4];
        assert!(split_tls_record(&mut b, 0, 1));
        assert_eq!(b, [0x16, 3, 1, 0, 1, 1, 0x16, 3, 1, 0, 3, 2, 3, 4]);
        assert!(!split_tls_record(&mut b, 0, 2));
    }

    #[test]
    fn waits_for_the_whole_first_message() {
        let full = TLS_DATA.len();
        for n in 1..full {
            assert!(is_partial(&TLS_DATA[..n], 16_384), "{n}");
        }
        assert!(!is_partial(TLS_DATA, 16_384));
        assert!(!is_partial(&TLS_DATA[..100], 200), "sığmayacak ileti beklenmez");
        // Aynı ClientHello üç kayda bölünmüş.
        let mut b = TLS_DATA.to_vec();
        assert!(split_tls_record(&mut b, 0, 2) && split_tls_record(&mut b, 7, 200));
        for n in 1..b.len() {
            assert!(is_partial(&b[..n], 16_384), "{n}");
        }
        assert!(!is_partial(&b, 16_384));
        // Beklenmeyecekler: başka protokoller, uygulama verisi, tamamlanmış HTTP.
        for other in [&b"SSH-2.0-OpenSSH_9.6\r\n"[..], &[0x17, 3, 3, 0, 9], &[0x16, 9], b"GET / HTTP/1.0\r\nA: b\r\n\r\n"] {
            assert!(!is_partial(other, 16_384), "{other:?}");
        }
        let http = b"GET /uzun HTTP/1.1\r\nCookie: x\r\nHost: a.com\r\n";
        assert!(is_partial(&http[..30], 16_384) && !is_partial(http, 16_384));
    }

    #[test]
    fn redirect_detection() {
        let req = b"GET / HTTP/1.1\r\nHost: www.example.com\r\n\r\n";
        let resp = |loc: &str| format!("HTTP/1.1 302 Found\r\nLocation: {loc}\r\n\r\n").into_bytes();
        assert!(is_http_redirect(req, &resp("http://engel.gov.tr/x")));
        assert!(is_http_redirect(req, &resp("http://195.175.254.2/")));
        assert!(!is_http_redirect(req, &resp("https://www.example.com/")));
        assert!(!is_http_redirect(req, &resp("https://example.com/yeni")));
        assert!(!is_http_redirect(req, b"HTTP/1.1 200 OK\r\nLocation: http://engel.gov.tr/x\r\n\r\n"));
    }

    /// Kesik ve bozulmuş girdiler hiçbir çözümleyiciyi çökertmemeli.
    #[test]
    fn survives_garbage() {
        let http = b"GET / HTTP/1.1\r\nHost: www.example.com:80\r\nLocation: http://a.b/\r\n\r\n";
        let mut seed = 0x9e3779b97f4a7c15u64;
        let mut rnd = || {
            seed ^= seed << 13;
            seed ^= seed >> 7;
            seed ^= seed << 17;
            seed as usize
        };
        for i in 0..60_000 {
            let src: &[u8] = if i % 2 == 0 { TLS_DATA } else { http };
            let mut b = src[..rnd() % (src.len() + 1)].to_vec();
            for _ in 0..rnd() % 6 {
                if !b.is_empty() {
                    let at = rnd() % b.len();
                    b[at] = rnd() as u8;
                }
            }
            parse_tls(&b);
            is_partial(&b, 16_384);
            is_http_redirect(&b, http);
            is_http_redirect(http, &b);
            neq_tls_sid(TLS_DATA, &b);
            neq_tls_sid(&b, TLS_DATA);
            mod_http(&mut b.clone(), 7);
            change_tls_sni(b"x.example.org", &mut b.clone());
            let at = rnd() % (b.len() + 1);
            split_tls_record(&mut b, at, rnd() % 600);
        }
    }
}
