//! ciadpi komut satırı (byedpi `main.c` / `utils.c`). Hazır stratejiler ve
//! "Gelişmiş" alanındaki serbest metin aynı yoldan geçer; getopt_long kuralları
//! (bitişik değer, `--ad=değer`, kısaltılmış uzun ad) korunur.

use crate::{packets, sys};
use std::collections::HashSet;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};

pub const IS_TCP: u8 = 1;
pub const IS_UDP: u8 = 2;
pub const IS_HTTP: u8 = 4;
pub const IS_HTTPS: u8 = 8;

pub const DETECT_HTTP_LOCAT: u8 = 1;
pub const DETECT_TLS_ERR: u8 = 2;
pub const DETECT_TORST: u8 = 8;

pub const DEFAULT_MAX_OPEN: usize = 512;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Mode {
    Split,
    Disorder,
    Oob,
    DisOob,
    Fake,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub enum Anchor {
    #[default]
    Start,
    Sni,
    Host,
    End,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct Part {
    pub mode: Mode,
    pub anchor: Anchor,
    pub pos: i64,
}

/// Tek bir desync grubu; `--auto` ile ayrılan her blok bir gruptur.
#[derive(Clone, Debug, Default)]
pub struct Group {
    pub ttl: i32,
    pub ip_options: Option<Vec<u8>>,
    pub md5sig: bool,
    pub fake_data: Option<Vec<u8>>,
    pub udp_fake_count: i32,
    pub fake_offset: usize,
    pub drop_sack: bool,
    pub oob_char: Option<u8>,
    pub parts: Vec<Part>,
    pub mod_http: u8,
    pub tlsrec: Vec<Part>,
    pub proto: u8,
    pub detect: u8,
    pub hosts: Option<HashSet<Vec<u8>>>,
    pub ports: Option<(u16, u16)>,
}

impl Group {
    /// `--fake-data` / `--fake-offset` uygulanmış sahte yük.
    pub fn fake<'a>(&'a self, builtin: &'a [u8]) -> &'a [u8] {
        self.fake_data.as_deref().unwrap_or(builtin).get(self.fake_offset..).unwrap_or(&[])
    }
}

#[derive(Clone, Debug)]
pub struct Params {
    pub groups: Vec<Group>,
    pub delay_ms: u64,
    pub wait_send: bool,
    pub def_ttl: i32,
    pub custom_ttl: bool,
    pub tfo: bool,
    pub timeout_ms: u32,
    pub cache_ttl: u64,
    pub ipv6: bool,
    pub resolve: bool,
    pub udp: bool,
    pub max_open: usize,
    pub bfsize: usize,
    pub bind: IpAddr,
    pub listen: SocketAddr,
    pub protect_path: Option<String>,
    /// Büyük aktarımlar sıra oluşturmasın (bkz. `pace`). byedpi'da yoktur.
    pub low_latency: bool,
    /// QUIC (UDP 443) düşer; uygulamalar TCP'ye geçer. Öteki UDP etkilenmez. byedpi'da yoktur.
    pub no_quic: bool,
    pub fake_tls: Vec<u8>,
}

impl Default for Params {
    fn default() -> Self {
        Params {
            groups: vec![Group::default()],
            delay_ms: 3,
            wait_send: true,
            def_ttl: 0,
            custom_ttl: false,
            tfo: false,
            timeout_ms: 0,
            cache_ttl: 100_800,
            ipv6: true,
            resolve: true,
            udp: true,
            max_open: DEFAULT_MAX_OPEN,
            bfsize: 16_384,
            bind: IpAddr::V6(Ipv6Addr::UNSPECIFIED),
            listen: SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), 1080),
            protect_path: None,
            low_latency: false,
            no_quic: false,
            fake_tls: packets::TLS_DATA.to_vec(),
        }
    }
}

#[derive(Clone, Copy, PartialEq)]
enum Arg {
    No,
    Required,
    Optional,
}

#[rustfmt::skip]
const OPTIONS: &[(&str, Arg, u8)] = &[
    ("no-domain", Arg::No, b'N'),      ("no-ipv6", Arg::No, b'X'),
    ("no-udp", Arg::No, b'U'),         ("ip", Arg::Required, b'i'),
    ("port", Arg::Required, b'p'),     ("conn-ip", Arg::Required, b'I'),
    ("buf-size", Arg::Required, b'b'), ("max-conn", Arg::Required, b'c'),
    ("debug", Arg::Required, b'x'),    ("tfo", Arg::No, b'F'),
    ("auto", Arg::Required, b'A'),     ("cache-ttl", Arg::Required, b'u'),
    ("timeout", Arg::Required, b'T'),  ("proto", Arg::Required, b'K'),
    ("hosts", Arg::Required, b'H'),    ("pf", Arg::Required, b'V'),
    ("split", Arg::Required, b's'),    ("disorder", Arg::Required, b'd'),
    ("oob", Arg::Required, b'o'),      ("disoob", Arg::Required, b'q'),
    ("fake", Arg::Required, b'f'),     ("ttl", Arg::Required, b't'),
    ("ip-opt", Arg::Optional, b'k'),   ("md5sig", Arg::No, b'S'),
    ("fake-data", Arg::Required, b'l'),("tls-sni", Arg::Required, b'n'),
    ("fake-offset", Arg::Required, b'O'),("oob-data", Arg::Required, b'e'),
    ("mod-http", Arg::Required, b'M'), ("tlsrec", Arg::Required, b'r'),
    ("udp-fake", Arg::Required, b'a'), ("def-ttl", Arg::Required, b'g'),
    ("delay", Arg::Required, b'w'),    ("not-wait-send", Arg::No, b'W'),
    ("drop-sack", Arg::No, b'Y'),      ("protect-path", Arg::Required, b'P'),
    ("low-latency", Arg::No, b'L'),    ("no-quic", Arg::No, b'Q'),
];

/// getopt_long: argümanları (seçenek, değer) çiftlerine çevirir.
fn getopt(args: &[String]) -> Result<Vec<(u8, Option<String>)>, String> {
    let mut out = Vec::new();
    let mut it = args.iter();
    while let Some(arg) = it.next() {
        if arg == "--" {
            break;
        }
        if let Some(long) = arg.strip_prefix("--") {
            let (name, inline) = match long.split_once('=') {
                Some((n, v)) => (n, Some(v.to_string())),
                None => (long, None),
            };
            let exact = OPTIONS.iter().find(|o| o.0 == name);
            let mut similar = OPTIONS.iter().filter(|o| o.0.starts_with(name));
            let opt = exact.or_else(|| similar.next().filter(|_| similar.next().is_none()));
            let &(_, kind, short) = opt.ok_or_else(|| format!("bilinmeyen seçenek: {arg}"))?;
            let value = match kind {
                Arg::No if inline.is_some() => return Err(format!("{arg}: değer almaz")),
                Arg::Required if inline.is_none() => {
                    Some(it.next().ok_or_else(|| format!("{arg}: değer eksik"))?.clone())
                }
                _ => inline,
            };
            out.push((short, value));
        } else if arg.len() > 1 && arg.starts_with('-') {
            let mut rest = &arg[1..];
            while let Some(c) = rest.chars().next() {
                rest = &rest[c.len_utf8()..];
                let &(_, kind, short) = OPTIONS
                    .iter()
                    .find(|o| o.2 as char == c)
                    .ok_or_else(|| format!("bilinmeyen seçenek: -{c}"))?;
                if kind == Arg::No {
                    out.push((short, None));
                    continue;
                }
                let value = if !rest.is_empty() {
                    Some(rest.to_string())
                } else if kind == Arg::Required {
                    Some(it.next().ok_or_else(|| format!("-{c}: değer eksik"))?.clone())
                } else {
                    None
                };
                out.push((short, value));
                break;
            }
        }
    }
    Ok(out)
}

/// `strtol(s, &end, 0)`: sayı ve kalan metin. Sayı yoksa (0, s).
fn strtol(s: &str) -> (i64, &str) {
    let t = s.trim_start_matches(|c: char| c.is_ascii_whitespace() || c == '\x0b');
    let (neg, t) = match t.strip_prefix('-') {
        Some(r) => (true, r),
        None => (false, t.strip_prefix('+').unwrap_or(t)),
    };
    let hex = t.strip_prefix("0x").or_else(|| t.strip_prefix("0X"));
    let (radix, digits) = match hex {
        Some(r) if r.starts_with(|c: char| c.is_ascii_hexdigit()) => (16, r),
        _ if t.starts_with('0') => (8, t),
        _ => (10, t),
    };
    let len = digits.find(|c: char| !c.is_digit(radix)).unwrap_or(digits.len());
    if len == 0 {
        return (0, s);
    }
    let v = i64::from_str_radix(&digits[..len], radix).unwrap_or(i64::MAX);
    (if neg { -v } else { v }, &digits[len..])
}

fn number(s: &str, min: i64, max: i64) -> Option<i64> {
    let (v, rest) = strtol(s);
    (rest.is_empty() && !s.is_empty() && (min..=max).contains(&v)).then_some(v)
}

fn parse_part(mode: Mode, s: &str) -> Option<Part> {
    let (pos, rest) = strtol(s);
    let anchor = match rest.as_bytes() {
        [] => Anchor::Start,
        [b'+', b's', ..] => Anchor::Sni,
        [b'+', b'h', ..] => Anchor::Host,
        [b'+', b'e', ..] => Anchor::End,
        _ => return None,
    };
    Some(Part { mode, anchor, pos })
}

/// `\n`, `\x41`, `\101` gibi kaçışları çözer.
fn unescape(s: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(s.len());
    let mut i = 0;
    while i < s.len() {
        if s[i] != b'\\' || i + 1 == s.len() {
            out.push(s[i]);
            i += 1;
            continue;
        }
        i += 1;
        let simple = match s[i] {
            b'r' => Some(b'\r'),
            b'n' => Some(b'\n'),
            b't' => Some(b'\t'),
            b'\\' => Some(b'\\'),
            b'f' => Some(0x0c),
            b'b' => Some(0x08),
            b'v' => Some(0x0b),
            b'a' => Some(0x07),
            _ => None,
        };
        if let Some(c) = simple {
            out.push(c);
            i += 1;
            continue;
        }
        let (radix, from, max) = if s[i] == b'x' { (16, i + 1, 2) } else { (8, i, 3) };
        let digits = s[from..].iter().take(max).take_while(|c| (**c as char).is_digit(radix)).count();
        if digits == 0 {
            out.push(s[i]);
            i += 1;
        } else {
            let v = s[from..from + digits]
                .iter()
                .fold(0u32, |v, c| v * radix + (*c as char).to_digit(radix).unwrap_or(0));
            out.push(v as u8);
            i = from + digits;
        }
    }
    out
}

/// `:metin` ya da dosya yolu.
fn data_arg(s: &str) -> Option<Vec<u8>> {
    let data = match s.strip_prefix(':') {
        Some(text) => unescape(text.as_bytes()),
        None => std::fs::read(s).ok()?,
    };
    (!data.is_empty()).then_some(data)
}

/// Virgülle ayrılmış listede her öğenin yalnızca ilk harfi anlamlıdır (`torst` = `t`).
fn flags(s: &str, map: &[(u8, u8)]) -> Option<u8> {
    s.split(',').try_fold(0, |acc, item| {
        let first = item.bytes().next()?;
        map.iter().find(|(c, _)| *c == first).map(|(_, bit)| acc | bit)
    })
}

/// `args[0]` program adıdır.
pub fn parse(args: &[String]) -> Result<Params, String> {
    let mut p = Params::default();
    for (opt, value) in getopt(args.get(1..).unwrap_or(&[]))? {
        apply(&mut p, opt, value.as_deref())
            .ok_or_else(|| format!("geçersiz değer: -{} {}", opt as char, value.unwrap_or_default()))?;
    }
    let last = p.groups.last().unwrap();
    if last.hosts.is_some() || last.proto != 0 || last.ports.is_some() {
        // Süzgece uymayan trafik değiştirilmeden geçer.
        p.groups.push(Group::default());
    }
    if p.bind.is_ipv4() {
        p.ipv6 = false;
    }
    if p.def_ttl == 0 {
        p.def_ttl = sys::default_ttl().map_err(|e| format!("TTL okunamadı: {e}"))?;
    }
    Ok(p)
}

fn apply(p: &mut Params, opt: u8, value: Option<&str>) -> Option<()> {
    let v = value.unwrap_or("");
    if opt == b'A' {
        let detect = flags(v, &[(b't', DETECT_TORST), (b'r', DETECT_HTTP_LOCAT), (b'a', DETECT_TLS_ERR), (b's', DETECT_TLS_ERR), (b'n', 0)])?;
        p.groups.push(Group { detect, ..Group::default() });
        return Some(());
    }
    let g = p.groups.last_mut()?;
    match opt {
        b'N' => p.resolve = false,
        b'X' => p.ipv6 = false,
        b'U' => p.udp = false,
        b'i' => p.listen.set_ip(v.parse().ok()?),
        b'p' => p.listen.set_port(number(v, 1, 0xffff)? as u16),
        b'I' => p.bind = v.parse().ok()?,
        b'b' => p.bfsize = number(v, 1, (i32::MAX / 4) as i64)? as usize,
        b'c' => p.max_open = number(v, 1, 0xffff / 2 - 1)? as usize,
        b'x' => {
            strtol(v);
        }
        b'F' => p.tfo = true,
        b'u' => p.cache_ttl = number(v, 1, i64::MAX)? as u64,
        b'T' => {
            let ms = (v.trim_start().parse::<f32>().ok()? * 1000.0) as i64;
            p.timeout_ms = u32::try_from(ms).ok().filter(|ms| *ms > 0)?;
        }
        b'K' => g.proto |= flags(v, &[(b't', IS_HTTPS), (b'h', IS_HTTP), (b'u', IS_UDP)])?,
        b'H' if g.hosts.is_none() => {
            let hosts = data_arg(v)?.to_ascii_lowercase();
            g.hosts = Some(hosts.split(|c| matches!(c, b' ' | b'\n' | b'\r')).filter(|h| !h.is_empty()).map(<[u8]>::to_vec).collect());
        }
        b's' => g.parts.push(parse_part(Mode::Split, v)?),
        b'd' => g.parts.push(parse_part(Mode::Disorder, v)?),
        b'o' => g.parts.push(parse_part(Mode::Oob, v)?),
        b'q' => g.parts.push(parse_part(Mode::DisOob, v)?),
        b'f' => g.parts.push(parse_part(Mode::Fake, v)?),
        b't' => g.ttl = number(v, 1, 255)? as i32,
        b'k' if g.ip_options.is_none() => {
            g.ip_options = Some(match value {
                Some(v) => data_arg(v)?,
                None => vec![0],
            })
        }
        b'S' => g.md5sig = true,
        b'O' => g.fake_offset = number(v, 1, i32::MAX as i64)? as usize,
        b'n' => packets::change_tls_sni(v.as_bytes(), &mut p.fake_tls).then_some(())?,
        b'l' if g.fake_data.is_none() => g.fake_data = Some(data_arg(v)?),
        b'e' => g.oob_char = Some(*unescape(v.as_bytes()).first()?),
        b'M' => g.mod_http |= flags(v, &[(b'r', packets::MH_SPACE), (b'h', packets::MH_HMIX), (b'd', packets::MH_DMIX)])?,
        b'r' => g.tlsrec.push(parse_part(Mode::Split, v).filter(|part| part.pos <= 0xffff)?),
        b'a' => g.udp_fake_count = number(v, 0, i32::MAX as i64)? as i32,
        b'V' => {
            let (from, to) = v.split_once('-').unwrap_or((v, v));
            g.ports = Some((number(from, 1, 0xffff)? as u16, number(to, 1, 0xffff)? as u16));
        }
        b'g' => {
            p.def_ttl = number(v, 1, 255)? as i32;
            p.custom_ttl = true;
        }
        b'Y' => g.drop_sack = true,
        b'w' => p.delay_ms = number(v, 0, 999)? as u64,
        b'W' => p.wait_send = false,
        b'L' => p.low_latency = true,
        b'Q' => p.no_quic = true,
        b'P' => p.protect_path = Some(v.to_string()),
        // Aynı grupta yinelenen -H / -k / -l: ilki geçerlidir.
        _ => {}
    }
    Some(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn p(line: &str) -> Result<Params, String> {
        parse(&format!("ciadpi {line}").split(' ').map(String::from).collect::<Vec<_>>())
    }

    #[test]
    fn builtin_strategies() {
        let a = p("-i 127.0.0.1 -p 1080 --split 1 --disorder 3+s --mod-http=h,d --auto=torst --tlsrec 1+s").unwrap();
        assert_eq!(a.listen.to_string(), "127.0.0.1:1080");
        assert_eq!(a.groups.len(), 2);
        assert_eq!(a.groups[0].parts[1], Part { mode: Mode::Disorder, anchor: Anchor::Sni, pos: 3 });
        assert_eq!(a.groups[0].mod_http, packets::MH_HMIX | packets::MH_DMIX);
        assert_eq!(a.groups[1].detect, DETECT_TORST);

        let b = p("--split 2 --disorder 3 --fake -1 --ttl 6 --auto=torst --timeout 3").unwrap();
        assert_eq!(b.groups[0].parts[2], Part { mode: Mode::Fake, anchor: Anchor::Start, pos: -1 });
        assert_eq!((b.groups[0].ttl, b.timeout_ms), (6, 3000));

        let c = p("-s1 -o1 -Ar -o1 -At -f-1 -r1+s -As").unwrap();
        let detect: Vec<u8> = c.groups.iter().map(|g| g.detect).collect();
        assert_eq!(detect, [0, DETECT_HTTP_LOCAT, DETECT_TORST, DETECT_TLS_ERR]);
        assert_eq!(c.groups[2].tlsrec[0].anchor, Anchor::Sni);
    }

    #[test]
    fn rejects_bad_input() {
        for bad in ["--split", "--split x", "--split 1+z", "-t 0", "-t 256", "-p 0", "--nope", "-Z", "--def 5 --de 5",
                    "-K x", "-A q", "-g 300", "-V 0", "-H /yok/boyle/dosya", "-n", "-T 0", "--udp-fake -1", "--md5sig=1"] {
            assert!(p(bad).is_err(), "{bad}");
        }
    }

    #[test]
    fn filters_get_a_passthrough_group() {
        let a = p("-Kt,h -V443-8443 -H :Discord.com\\nx.org -s1").unwrap();
        assert_eq!(a.groups.len(), 2);
        assert_eq!(a.groups[0].ports, Some((443, 8443)));
        let hosts = a.groups[0].hosts.as_ref().unwrap();
        assert!(hosts.contains(&b"discord.com"[..]) && hosts.contains(&b"x.org"[..]));
        assert!(a.groups[1].parts.is_empty());
    }

    #[test]
    fn values_and_escapes() {
        assert_eq!(strtol("0x10z"), (16, "z"));
        assert_eq!(strtol("-1+s"), (-1, "+s"));
        assert_eq!(strtol("+s"), (0, "+s"));
        assert_eq!(unescape(br"a\x41\101\n\q"), b"aAA\nq");
        let a = p("-e \\x01 -I 0.0.0.0 -g 65 -l :\\x01\\x02 --ip-opt -O 1").unwrap();
        assert_eq!(a.groups[0].oob_char, Some(1));
        assert!(!a.ipv6 && a.custom_ttl && a.def_ttl == 65);
        assert_eq!(a.groups[0].fake(b""), [2]);
        assert_eq!(a.groups[0].ip_options.as_deref(), Some(&[0][..]));
    }
}
