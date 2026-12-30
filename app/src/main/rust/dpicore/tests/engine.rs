//! Motorun gerçek soketlerle uçtan uca sınanması.
//!
//! Sahte paketler (`--fake`) geri döngü arayüzünde TTL ile düşmediği için burada
//! yalnızca bağlantının sağlığı sınanır; bayt doğruluğu diğer yöntemlerde aranır.

use dpicore::args;
use dpicore::engine::{Engine, Stopper};
use dpicore::packets::TLS_DATA;
use std::io::{ErrorKind, Read, Write};
use std::net::{Shutdown, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::thread::{self, sleep, JoinHandle};
use std::time::{Duration, Instant};

const WAIT: Duration = Duration::from_secs(5);

struct Proxy {
    addr: SocketAddr,
    stop: Stopper,
    thread: Option<JoinHandle<()>>,
}

impl Proxy {
    fn start(line: &str) -> Proxy {
        let args: Vec<String> = format!("ciadpi -i 127.0.0.1 {line}").split_whitespace().map(Into::into).collect();
        let mut params = args::parse(&args).unwrap();
        params.listen.set_port(0);
        let engine = Engine::bind(params).unwrap();
        let (addr, stop) = (engine.local_addr().unwrap(), engine.stopper());
        Proxy { addr, stop, thread: Some(thread::spawn(move || engine.run().unwrap())) }
    }

    fn dial(&self) -> TcpStream {
        let s = TcpStream::connect(self.addr).unwrap();
        s.set_read_timeout(Some(WAIT)).unwrap();
        s.set_nodelay(true).unwrap();
        s
    }

    /// SOCKS5 ile `target`'a bağlanır, yanıt kodunu da döndürür.
    fn request(&self, command: u8, target: &[u8]) -> (TcpStream, [u8; 10]) {
        let mut s = self.dial();
        s.write_all(&[5, 1, 0]).unwrap();
        let mut hello = [0; 2];
        s.read_exact(&mut hello).unwrap();
        assert_eq!(hello, [5, 0]);
        s.write_all(&[&[5, command, 0], target].concat()).unwrap();
        let mut reply = [0; 10];
        s.read_exact(&mut reply).unwrap();
        (s, reply)
    }

    fn connect(&self, to: SocketAddr) -> TcpStream {
        let (s, reply) = self.request(1, &target(to));
        assert_eq!(reply[1], 0);
        s
    }
}

impl Drop for Proxy {
    fn drop(&mut self) {
        self.stop.stop();
        let ok = self.thread.take().unwrap().join().is_ok();
        assert!(ok || thread::panicking(), "motor panikledi");
    }
}

fn target(a: SocketAddr) -> Vec<u8> {
    let SocketAddr::V4(v4) = a else { panic!("IPv4 bekleniyordu") };
    [&[1][..], &v4.ip().octets(), &a.port().to_be_bytes()].concat()
}

fn domain(name: &str, port: u16) -> Vec<u8> {
    [&[3, name.len() as u8][..], name.as_bytes(), &port.to_be_bytes()].concat()
}

/// Her bağlantıyı sıra numarasıyla ayrı iş parçacığında işleyen sunucu.
///
/// IPv6 varsa `::1`'den de ulaşılır: "localhost" makineye göre iki adresten birine çözülür.
fn serve(f: impl Fn(usize, TcpStream) + Send + Sync + 'static) -> SocketAddr {
    let l = TcpListener::bind("[::]:0").or_else(|_| TcpListener::bind("127.0.0.1:0")).unwrap();
    let addr = SocketAddr::from(([127, 0, 0, 1], l.local_addr().unwrap().port()));
    let f = Arc::new(f);
    thread::spawn(move || {
        for (i, s) in l.incoming().flatten().enumerate() {
            let f = Arc::clone(&f);
            s.set_read_timeout(Some(WAIT)).unwrap();
            thread::spawn(move || f(i, s));
        }
    });
    addr
}

fn echo() -> SocketAddr {
    serve(|_, mut s| {
        let mut w = s.try_clone().unwrap();
        let _ = std::io::copy(&mut s, &mut w);
    })
}

/// İstemci `quiet` süre susana dek okur, okuduğunu olduğu gibi geri yollar.
fn collect(quiet: Duration) -> SocketAddr {
    serve(move |_, mut s| {
        let (mut all, mut b) = (Vec::new(), [0; 4096]);
        loop {
            match s.read(&mut b) {
                Ok(0) => break,
                Ok(n) => all.extend_from_slice(&b[..n]),
                Err(e) if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => break,
                Err(_) => return,
            }
            s.set_read_timeout(Some(quiet)).unwrap();
        }
        // Uzunluk + içerik; ilk bayt TLS sunucu yanıtı gibi görünsün diye 0x16.
        let _ = s.write_all(&[&server_hello()[..], &(all.len() as u32).to_be_bytes(), &all].concat());
        sleep(Duration::from_millis(200));
    })
}

fn server_hello() -> Vec<u8> {
    let mut h = vec![0x16, 3, 3, 0, 0x7a, 2];
    h.resize(127, 0);
    h
}

fn collected(s: &mut TcpStream) -> Vec<u8> {
    let mut head = [0; 131];
    s.read_exact(&mut head).unwrap();
    let mut all = vec![0; u32::from_be_bytes(head[127..].try_into().unwrap()) as usize];
    s.read_exact(&mut all).unwrap();
    all
}

/// TLS kayıtlarını birleştirir: `--tlsrec` yalnızca kayıt sınırlarını değiştirmeli.
fn handshake(mut b: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    while b.len() >= 5 && b[0] == 0x16 && b[1] == 3 {
        let n = (u16::from_be_bytes([b[3], b[4]]) as usize).min(b.len() - 5);
        out.extend_from_slice(&b[5..5 + n]);
        b = &b[5 + n..];
    }
    out.extend_from_slice(b);
    out
}

/// Uygulamadaki stratejilerin sahte paketsiz karşılıkları ve diğer birleşimler.
const LINES: &[&str] = &[
    "",
    "--split 1 --disorder 3+s --mod-http=h,d --auto=torst --tlsrec 1+s",
    "--split 2 --disorder 3",
    "--split 1 --oob 1 --disorder 3 --tlsrec 3+h",
    "-s1 -o1 -Ar -o1 -At -r1+s -As",
    "--tlsrec 3+s --auto=torst --timeout 3",
    "--disorder 1",
    "-r1+s -r5+s -s5+s -q8+s -e z",
    "-W -d1 -s4 -o6+e",
    "-Y -s1 -d-3",
];

#[test]
fn delivers_exact_bytes_however_the_client_chunks_them() {
    let server = collect(Duration::from_millis(400));
    thread::scope(|scope| {
        for line in LINES {
            for cuts in [&[][..], &[120], &[300, 517, 567], &[3, 60, 130, 200, 516]] {
                // İş parçacığının adı hata iletisinde hangi birleşimin düştüğünü gösterir.
                let case = thread::Builder::new().name(format!("{line:?} {cuts:?}"));
                let run = move || {
                    let proxy = Proxy::start(line);
                    let mut s = proxy.connect(server);
                    let sent = [&TLS_DATA[..], &[b'A'; 50], &[b'B'; 50]].concat();
                    let mut from = 0;
                    for &to in cuts.iter().chain([&sent.len()]) {
                        s.write_all(&sent[from..to]).unwrap();
                        from = to;
                        sleep(Duration::from_millis(60));
                    }
                    let got = collected(&mut s);
                    // Bütün ClientHello tek seferde gelmediyse kayıt bölme yapılamayabilir;
                    // her durumda el sıkışma baytları aynı kalmalı.
                    assert!(handshake(&got) == handshake(&sent), "bozuk veri: {line:?} {cuts:?} ({} / {})", got.len(), sent.len());
                };
                case.spawn_scoped(scope, run).unwrap();
            }
        }
    });
}

#[test]
fn fake_strategies_keep_the_connection_alive() {
    let server = collect(Duration::from_millis(150));
    for line in [
        "--split 2 --disorder 3 --fake -1 --ttl 5",
        "--split 1 --oob 1 --disorder 3 --mod-http=h,d --fake -1 --tlsrec 3+h",
        "-f1 -f3 -f9 -n example.org",
        "-S -f-1 -k",
    ] {
        let proxy = Proxy::start(line);
        let mut s = proxy.connect(server);
        s.write_all(TLS_DATA).unwrap();
        assert!(collected(&mut s).len() >= TLS_DATA.len(), "{line}");
    }
}

/// İlk bağlantıda `bad`, sonrakilerde düzgün yanıt veren sunucuyla `--auto`.
fn auto(line: &str, request: &[u8], bad: impl Fn(TcpStream) + Send + Sync + 'static) {
    let seen = Arc::new(AtomicUsize::new(0));
    let count = Arc::clone(&seen);
    let server = serve(move |i, mut s| {
        count.fetch_add(1, Ordering::SeqCst);
        let mut b = [0; 4096];
        let _ = s.read(&mut b);
        if i == 0 {
            return bad(s);
        }
        let _ = s.write_all(&server_hello());
        sleep(Duration::from_millis(100));
    });
    let proxy = Proxy::start(line);
    for _ in 0..2 {
        let mut s = proxy.connect(server);
        s.write_all(request).unwrap();
        let mut got = [0; 127];
        s.read_exact(&mut got).unwrap();
        assert_eq!(got[..], server_hello()[..], "{line}");
    }
    // İkinci bağlantı, öğrenilen grupla doğrudan başarmalı.
    assert_eq!(seen.load(Ordering::SeqCst), 3, "{line}");
}

fn reset(s: TcpStream) {
    use std::os::fd::AsRawFd;
    let l = libc::linger { l_onoff: 1, l_linger: 0 };
    // SAFETY: soket açık, yapı doğru boyda.
    unsafe { libc::setsockopt(s.as_raw_fd(), libc::SOL_SOCKET, libc::SO_LINGER, &l as *const _ as *const _, 8) };
}

#[test]
fn auto_retries_after_a_reset() {
    auto("--auto=torst --split 1", TLS_DATA, reset);
    auto("--tlsrec 3+s --auto=torst --timeout 3 -d1", TLS_DATA, reset);
}

#[test]
fn auto_retries_after_a_broken_tls_answer() {
    auto("--auto=ssl_err --split 1", TLS_DATA, |mut s| {
        let _ = s.write_all(b"HTTP/1.1 400 Bad\r\n\r\n");
        sleep(Duration::from_millis(100));
    });
    auto("--auto=ssl_err --split 1", TLS_DATA, |s| drop(s.shutdown(Shutdown::Both)));
}

#[test]
fn auto_retries_after_a_redirect_to_another_site() {
    let get = b"GET / HTTP/1.1\r\nHost: discord.com\r\n\r\n";
    auto("--auto=redirect --split 1", get, |mut s| {
        let _ = s.write_all(b"HTTP/1.1 302 Found\r\nLocation: http://uyari.example/\r\n\r\n");
        sleep(Duration::from_millis(100));
    });
}

#[test]
fn speaks_socks4_and_domains() {
    let server = echo();
    let proxy = Proxy::start("-s1");
    let port = server.port().to_be_bytes();
    let v4 = [&[4, 1][..], &port, &[127, 0, 0, 1], b"ben\0"].concat();
    let v4a = [&[4, 1][..], &port, &[0, 0, 0, 1], b"ben\0localhost\0"].concat();
    for req in [v4, v4a] {
        let mut s = proxy.dial();
        s.write_all(&req).unwrap();
        let mut reply = [0; 8];
        s.read_exact(&mut reply).unwrap();
        assert_eq!(reply[..2], [0, 0x5a]);
        ping(&mut s, b"merhaba");
    }
    let (mut s, reply) = proxy.request(1, &domain("localhost", server.port()));
    assert_eq!(reply[1], 0);
    ping(&mut s, b"alan adi");
}

fn ping(s: &mut TcpStream, data: &[u8]) {
    s.write_all(data).unwrap();
    let mut got = vec![0; data.len()];
    s.read_exact(&mut got).unwrap();
    assert_eq!(got, data);
}

#[test]
fn reports_failures_to_the_client() {
    let closed = TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap();
    let proxy = Proxy::start("");
    assert_eq!(proxy.request(1, &target(closed)).1[1], 5, "bağlantı reddi");
    assert_eq!(proxy.request(2, &target(closed)).1[1], 7, "bilinmeyen komut");
    assert_eq!(proxy.request(1, &domain("yok.invalid", 80)).1[1], 4, "çözülemeyen ad");
    // Çöp veri yalnızca o bağlantıyı kapatır.
    for junk in [&b"GET / HTTP/1.1\r\n\r\n"[..], &[5], &[4, 1], &[0; 1024], &[5, 255, 0]] {
        let mut s = proxy.dial();
        s.write_all(junk).unwrap();
        let _ = s.read(&mut [0; 16]);
    }
    ping(&mut proxy.connect(echo()), b"hala ayakta");
}

#[test]
fn relays_udp_both_ways() {
    let server = UdpSocket::bind("127.0.0.1:0").unwrap();
    let to = server.local_addr().unwrap();
    thread::spawn(move || {
        let mut b = [0; 2048];
        while let Ok((n, from)) = server.recv_from(&mut b) {
            let _ = server.send_to(&b[..n], from);
        }
    });
    for line in ["", "-a 2 -t 3"] {
        let proxy = Proxy::start(line);
        let (control, reply) = proxy.request(3, &[1, 0, 0, 0, 0, 0, 0]);
        assert_eq!(reply[1], 0);
        let relay = SocketAddr::from(([127, 0, 0, 1], u16::from_be_bytes([reply[8], reply[9]])));
        let me = UdpSocket::bind("127.0.0.1:0").unwrap();
        me.set_read_timeout(Some(WAIT)).unwrap();
        let mut b = [0; 2048];
        for i in 0..5u8 {
            let payload = [&[i][..], &[7; 1200]].concat();
            me.send_to(&[&[0, 0, 0][..], &target(to), &payload].concat(), relay).unwrap();
            // Geri döngüde sahte paketler de sunucuya ulaşıp yankılanır; atlanır.
            let n = loop {
                let n = me.recv(&mut b).unwrap();
                if n != 10 + 64 {
                    break n;
                }
            };
            assert_eq!(b[..10], [&[0, 0, 0][..], &target(to)].concat()[..]);
            assert_eq!(b[10..n], payload[..]);
        }
        // Denetim bağlantısı kapanınca aktarım da biter.
        drop(control);
        sleep(Duration::from_millis(100));
        let _ = me.send_to(&[&[0, 0, 0][..], &target(to), b"x"].concat(), relay);
        me.set_read_timeout(Some(Duration::from_millis(200))).unwrap();
        assert!(me.recv(&mut b).is_err(), "aktarım kapanmadı");
    }
}

fn udp_echo(reply: &'static [u8]) -> SocketAddr {
    let server = UdpSocket::bind("127.0.0.1:0").unwrap();
    let addr = server.local_addr().unwrap();
    thread::spawn(move || {
        let mut b = [0; 2048];
        while let Ok((n, from)) = server.recv_from(&mut b) {
            let _ = server.send_to(&[reply, &b[..n]].concat(), from);
        }
    });
    addr
}

/// UDP oturumu açar: denetim bağlantısı (kapanınca oturum biter), aktarım adresi, istemci.
fn udp_session(proxy: &Proxy) -> (TcpStream, SocketAddr, UdpSocket) {
    let (control, reply) = proxy.request(3, &[1, 0, 0, 0, 0, 0, 0]);
    assert_eq!(reply[1], 0);
    let me = UdpSocket::bind("127.0.0.1:0").unwrap();
    me.set_read_timeout(Some(WAIT)).unwrap();
    (control, SocketAddr::from(([127, 0, 0, 1], u16::from_be_bytes([reply[8], reply[9]]))), me)
}

/// Aynı uygulama soketi birçok sunucuyla konuşur (WebRTC, ses, oyun): her paket kendi
/// hedefine gitmeli, yanıt da geldiği adresle dönmeli.
#[test]
fn one_udp_session_reaches_many_destinations() {
    for line in ["", "-a 2 -t 3"] {
        let proxy = Proxy::start(line);
        let (_control, relay, me) = udp_session(&proxy);
        let servers = [(udp_echo(b"A"), b'A'), (udp_echo(b"B"), b'B'), (udp_echo(b"C"), b'C')];
        // Kapalı port, tanınmayan adres tipi ve yarım başlık oturumu bitirmez.
        let closed = UdpSocket::bind("127.0.0.1:0").unwrap().local_addr().unwrap();
        for bad in [[&[0, 0, 0][..], &target(closed), b"x"].concat(), vec![0, 0, 0, 9, 1, 2], vec![0, 0, 0, 1, 127], vec![0]] {
            me.send_to(&bad, relay).unwrap();
        }
        let mut b = [0; 2048];
        for i in 0..6u8 {
            for (to, tag) in servers {
                me.send_to(&[&[0, 0, 0][..], &target(to), &[i, 9]].concat(), relay).unwrap();
                loop {
                    let n = me.recv(&mut b).unwrap();
                    if n == 13 {
                        assert_eq!(b[..n], [&[0, 0, 0][..], &target(to), &[tag, i, 9]].concat()[..]);
                        break;
                    }
                }
            }
        }
    }
}

/// `--udp-fake`: sahte paketler HER yeni hedefe, yanıt gelene dek gider; sonra kesilir.
#[test]
fn udp_fakes_stop_per_destination_after_a_reply() {
    let proxy = Proxy::start("-a 2 -t 3");
    let (_control, relay, me) = udp_session(&proxy);
    let mut b = [0; 2048];
    for _ in 0..2 {
        let server = UdpSocket::bind("127.0.0.1:0").unwrap();
        server.set_read_timeout(Some(WAIT)).unwrap();
        let packet = [&[0, 0, 0][..], &target(server.local_addr().unwrap()), b"hi"].concat();
        me.send_to(&packet, relay).unwrap();
        let sizes: Vec<usize> = (0..3).map(|_| server.recv(&mut b).unwrap()).collect();
        assert_eq!(sizes, [64, 64, 2]);
        me.send_to(&packet, relay).unwrap();
        let from = (0..3).map(|_| server.recv_from(&mut b).unwrap().1).last().unwrap();
        server.send_to(b"ok", from).unwrap();
        me.recv(&mut b).unwrap();
        me.send_to(&packet, relay).unwrap();
        assert_eq!(server.recv(&mut b).unwrap(), 2, "yanıttan sonra sahte paket gönderildi");
    }
}

/// Alan adlı hedefler de paket başına çözülür.
#[test]
fn udp_sessions_accept_domain_targets() {
    let proxy = Proxy::start("-X");
    let (_control, relay, me) = udp_session(&proxy);
    let mut b = [0; 2048];
    for (server, tag) in [(udp_echo(b"A"), b'A'), (udp_echo(b"B"), b'B')] {
        for name in ["yok.invalid", "localhost"] {
            me.send_to(&[&[0, 0, 0][..], &domain(name, server.port()), b"x"].concat(), relay).unwrap();
        }
        let n = me.recv(&mut b).unwrap();
        assert_eq!(b[..n], [&[0, 0, 0][..], &target(server), &[tag, b'x']].concat()[..]);
    }
}

/// `--no-quic` yalnızca UDP 443'ü düşürür.
#[test]
fn no_quic_keeps_other_udp() {
    let proxy = Proxy::start("--no-quic");
    let (_control, relay, me) = udp_session(&proxy);
    let to = udp_echo(b"A");
    // 443 ayrıcalıklı porttur; açılabildiği makinede paketin gerçekten gelmediği de sınanır.
    let quic = UdpSocket::bind("127.0.0.1:443");
    me.send_to(&[&[0, 0, 0][..], &target(SocketAddr::from(([127, 0, 0, 1], 443))), b"q"].concat(), relay).unwrap();
    me.send_to(&[&[0, 0, 0][..], &target(to), b"d"].concat(), relay).unwrap();
    let mut b = [0; 2048];
    let n = me.recv(&mut b).unwrap();
    assert_eq!(b[..n], [&[0, 0, 0][..], &target(to), b"Ad"].concat()[..]);
    if let Ok(quic) = quic {
        quic.set_nonblocking(true).unwrap();
        assert!(quic.recv(&mut b).is_err(), "QUIC paketi geçti");
    }
}

#[test]
fn moves_large_transfers_through_slow_readers() {
    const SIZE: usize = 24 << 20;
    let byte = |i: usize| (i.wrapping_mul(2654435761) >> 13) as u8;
    let server = echo();
    let proxy = Proxy::start("-s1 -d3");
    let mut s = proxy.connect(server);
    let mut w = s.try_clone().unwrap();
    let writer = thread::spawn(move || {
        let data: Vec<u8> = (0..SIZE).map(byte).collect();
        w.write_all(&data).unwrap();
    });
    sleep(Duration::from_millis(300)); // okumadan önce tamponlar dolsun
    let (mut got, mut b) = (0, vec![0; 100_000]);
    while got < SIZE {
        let n = s.read(&mut b).unwrap();
        assert!(n > 0, "erken kapandı: {got}");
        assert!(b[..n].iter().enumerate().all(|(i, v)| *v == byte(got + i)), "bozuk veri: {got}");
        got += n;
    }
    writer.join().unwrap();
}

#[test]
fn desync_pauses_do_not_block_other_connections() {
    // `-W` ile her sahte parçadan sonra 3 ms beklenir; 60 bağlantının beklemeleri üst üste binmemeli.
    let server = collect(Duration::from_millis(50));
    let proxy = Proxy::start("-W -f1 -f2 -f3 -f4 -f5 -f6 -f7 -f8 -t1");
    let started = Instant::now();
    thread::scope(|scope| {
        for _ in 0..60 {
            scope.spawn(|| {
                let mut s = proxy.connect(server);
                s.write_all(TLS_DATA).unwrap();
                collected(&mut s);
            });
        }
    });
    // Sırayla beklenseydi en az 60 × 8 × 3 ms = 1,4 s sürerdi.
    assert!(started.elapsed() < Duration::from_millis(1000), "{:?}", started.elapsed());
}

#[test]
fn stops_with_live_connections_and_frees_the_port() {
    let server = echo();
    let proxy = Proxy::start("-d1");
    let addr = proxy.addr;
    let mut live: Vec<_> = (0..20).map(|_| proxy.connect(server)).collect();
    live.iter_mut().for_each(|s| ping(s, b"canli"));
    let at = Instant::now();
    drop(proxy);
    assert!(at.elapsed() < Duration::from_millis(500));
    for s in &mut live {
        assert!(matches!(s.read(&mut [0; 1]), Ok(0) | Err(_)));
    }
    assert!(TcpStream::connect(addr).is_err());
}

/// Chrome'unki gibi iki pakete taşan ClientHello: alan adı ikinci parçada.
fn big_hello(sni_at_end: bool) -> (Vec<u8>, &'static [u8]) {
    const HOST: &[u8] = b"engelli.example.com";
    let sni = [&[0, 0, 0, 24, 0, 22, 0, 0, 19][..], HOST].concat();
    let key = [&[0, 51, 0x04, 0xb0][..], &[7; 1200]].concat();
    let ext = if sni_at_end { [key, sni].concat() } else { [sni, key].concat() };
    let mut body = [&[3, 3][..], &[9; 32], &[32], &[8; 32], &[0, 2, 0x13, 1, 1, 0]].concat();
    body.extend((ext.len() as u16).to_be_bytes());
    body.extend(ext);
    let mut b = vec![0x16, 3, 1];
    b.extend((body.len() as u16 + 4).to_be_bytes());
    b.extend([1, 0]);
    b.extend((body.len() as u16).to_be_bytes());
    b.extend(body);
    (b, HOST)
}

fn contains(all: &[u8], part: &[u8]) -> bool {
    all.windows(part.len()).any(|w| w == part)
}

#[test]
fn hides_the_name_even_when_the_hello_arrives_in_pieces() {
    let server = collect(Duration::from_millis(300));
    for sni_at_end in [true, false] {
        let (hello, host) = big_hello(sni_at_end);
        let at = hello.windows(host.len()).position(|w| w == host).unwrap();
        assert!(contains(&hello, host));
        // Parça sınırı: alan adından önce, tam ortasında, sonrasında; ayrıca çok küçük parçalar.
        for cuts in [&[at - 40][..], &[at + 6], &[at + host.len()], &[1, 4, 7, 60, at + 2]] {
            let proxy = Proxy::start("--tlsrec 3+s");
            let mut s = proxy.connect(server);
            let mut from = 0;
            for &to in cuts.iter().chain([&hello.len()]) {
                s.write_all(&hello[from..to]).unwrap();
                from = to;
                sleep(Duration::from_millis(10));
            }
            let got = collected(&mut s);
            assert!(!contains(&got, host), "alan adı açıkta: {sni_at_end} {cuts:?}");
            assert_eq!(handshake(&got), handshake(&hello));
        }
    }
}

#[test]
fn a_hello_that_never_completes_is_still_sent() {
    let server = collect(Duration::from_millis(100));
    let proxy = Proxy::start("--tlsrec 3+s");
    let mut s = proxy.connect(server);
    s.write_all(&TLS_DATA[..300]).unwrap();
    assert_eq!(collected(&mut s).len() / 10, 30);
}

#[test]
fn low_latency_mode_keeps_bulk_data_intact() {
    let server = echo();
    let proxy = Proxy::start("--low-latency -d1");
    let mut s = proxy.connect(server);
    let mut w = s.try_clone().unwrap();
    let total = 24 << 20;
    let writer = thread::spawn(move || {
        let block: Vec<u8> = (0..65_521u32).map(|i| (i % 251) as u8).collect();
        let mut left = total;
        while left > 0 {
            let n = left.min(block.len());
            w.write_all(&block[..n]).unwrap();
            left -= n;
        }
    });
    let (mut got, mut b) = (0, vec![0; 1 << 16]);
    while got < total {
        let n = s.read(&mut b).unwrap();
        assert!(n > 0);
        assert!(b[..n].iter().enumerate().all(|(i, v)| *v == (((got + i) % 65_521) % 251) as u8));
        got += n;
    }
    writer.join().unwrap();
}

/// Büyük aktarım sürerken yavaş okuyan hedef: payı dolan yükleme sıraya girer, hiçbir bayt
/// kaybolmaz ya da yer değiştirmez.
#[test]
fn low_latency_uploads_arrive_in_order() {
    let total = 6 << 20;
    let (tx, rx) = std::sync::mpsc::channel();
    let server = serve(move |_, mut s| {
        let (mut got, mut b) = (0usize, vec![0; 1 << 15]);
        while got < total {
            let n = s.read(&mut b).unwrap();
            assert!(n > 0 && b[..n].iter().enumerate().all(|(i, v)| *v == ((got + i) % 251) as u8));
            got += n;
            sleep(Duration::from_millis(5));
        }
        tx.send(got).unwrap();
    });
    let proxy = Proxy::start("--low-latency -d1");
    let mut s = proxy.connect(server);
    let data: Vec<u8> = (0..total).map(|i| (i % 251) as u8).collect();
    s.write_all(&data).unwrap();
    assert_eq!(rx.recv_timeout(Duration::from_secs(20)).unwrap(), total);
}
