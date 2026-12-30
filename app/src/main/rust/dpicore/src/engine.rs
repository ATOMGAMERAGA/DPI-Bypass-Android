//! Olay döngüsü: SOCKS4/5 sunucusu, tünel, UDP aktarımı ve `--auto` geri dönüşü
//! (byedpi `proxy.c`, `extend.c`, `conev.c`).
//!
//! Tek iş parçacığı + epoll. Bağlantılar bir dizide (`slots`) durur ve birbirini
//! dizin numarasıyla gösterir; her yuvanın kuşak numarası, kapanmış bir bağlantıya
//! ait gecikmiş olayların yeni bağlantıya gitmesini engeller.

use crate::args::{Params, DEFAULT_MAX_OPEN, DETECT_HTTP_LOCAT, DETECT_TLS_ERR, DETECT_TORST, IS_HTTP, IS_HTTPS, IS_TCP, IS_UDP};
use crate::desync::{send_udp, Cuts, Job, Step};
use crate::pace::{self, Pacer};
use crate::{packets, sys};
use std::cmp::Reverse;
use std::collections::{BinaryHeap, HashMap, HashSet};
use std::io::{Error, Result};
use std::net::{IpAddr, SocketAddr};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const IN: u32 = libc::EPOLLIN as u32;
const OUT: u32 = libc::EPOLLOUT as u32;
const ERR: u32 = libc::EPOLLERR as u32;
const HUP: u32 = libc::EPOLLHUP as u32;
const RDHUP: u32 = libc::EPOLLRDHUP as u32;

const LISTENER: usize = 0;
const TOKEN_STOP: u64 = u64::MAX;
const TOKEN_DNS: u64 = u64::MAX - 1;
const TOKEN_PROBE: u64 = u64::MAX - 2;

/// Tünel okuma tamponu; tek seferde büyük okuma, sistem çağrısı sayısını azaltır.
const TUNNEL_BUF: usize = 64 * 1024;
/// SOCKS5 UDP başlığının (IPv6) boyu; gelen paketin önünde yer ayrılır.
const UDP_HEADER: usize = 22;
/// Bir olayda art arda işlenecek en çok okuma: yoğun bir akış diğerlerini aç bırakmaz.
const TUNNEL_BURST: usize = 8;
const UDP_BURST: usize = 64;
/// Bir UDP oturumunda hatırlanan en çok hedef.
const MAX_ANSWERED: usize = 1024;
/// Bölünmüş ilk iletinin kalanı için en uzun bekleme.
const FIRST_DATA_WAIT: Duration = Duration::from_millis(200);
const ACCEPT_RETRY: Duration = Duration::from_millis(100);
/// Düşük gecikme kipinde hattın sırasını ölçen yankının hedefi.
const PROBE_TARGET: [u8; 4] = [1, 1, 1, 1];
/// Payı dolan yükleme bu aralıkla yeniden denenir.
const GATE_TICK: Duration = Duration::from_millis(5);
const MIN_WRITE: usize = 1400;

const S5_OK: u8 = 0;
const S5_GENERAL: u8 = 1;
const S5_NETWORK: u8 = 3;
const S5_HOST: u8 = 4;
const S5_REFUSED: u8 = 5;
const S5_COMMAND: u8 = 7;
const S5_ADDRESS: u8 = 8;

/// Bağlantı kapatılmalı.
struct Close;
type Flow = std::result::Result<(), Close>;

#[derive(Clone, Copy, PartialEq, Debug)]
enum State {
    Listen,
    /// SOCKS karşılaması / isteği bekleniyor.
    Request,
    /// Alan adı ayrı iş parçacığında çözülüyor.
    Resolving,
    /// Sunucu soketi bağlanıyor.
    Connect,
    /// Karşı uç hazır olana dek yalnızca kapanma izlenir.
    Idle,
    /// İstemciden ilk veriler toplanıyor / sunucuya parça parça gönderiliyor.
    Desync,
    /// İlk sunucu yanıtı engelleme belirtisi için denetlenecek.
    PreTunnel,
    Tunnel,
    /// UDP: istemci tarafı (`server == false`) ya da sunucu tarafı.
    Udp,
}

#[derive(Clone, Copy, PartialEq)]
enum Proto {
    None,
    Socks4,
    Socks5,
}

struct Conn {
    fd: OwnedFd,
    state: State,
    interest: u32,
    pair: Option<usize>,
    /// Hedefe açılan soket mi?
    server: bool,
    proto: Proto,
    addr: Option<SocketAddr>,
    /// Tünelde: karşı uca henüz yazılamayan veri. Öncesinde: istemcinin ilk verileri.
    buf: Vec<u8>,
    offset: usize,
    group: usize,
    /// Bu adres için öğrenilmiş grup, başarıda yeniden kaydedilsin mi?
    cache: bool,
    cuts: Option<Cuts>,
    job: Option<Box<Job>>,
    /// Kurulu zamanlayıcının anı; eskiyen zamanlayıcılar yok sayılır.
    wake: Option<Instant>,
    /// `--low-latency`: taşınan bayt; büyük aktarım olunca izlemeye alınır.
    moved: usize,
    /// `--low-latency`: bu hedefe giden, onaylanmamış en çok bayt.
    quota: Option<usize>,
    /// `buf`, hedefin payı dolduğu için bekliyor (soket yazılabilir olsa da).
    gated: bool,
    udp: Option<Box<UdpPeers>>,
}

/// UDP oturumunun sunucu tarafı. Bir uygulama soketi aynı anda birçok adrese paket
/// yollayabilir (WebRTC/STUN, sesli sohbet, oyun, P2P); tünel bunların hepsini tek
/// oturumda taşır, o yüzden hedef oturumun değil PAKETİN özelliğidir.
#[derive(Default)]
struct UdpPeers {
    /// `--udp-fake`: yanıt vermiş hedefler; onlara artık sahte paket gönderilmez.
    answered: HashSet<SocketAddr>,
    /// Son çözülen alan adı: çözüm motoru bekletir, her pakette yinelenmez.
    name: Option<(Vec<u8>, Option<IpAddr>)>,
}

#[derive(Default)]
struct Slot {
    gen: u32,
    conn: Option<Conn>,
}

#[derive(Clone, Copy)]
enum Command {
    Connect,
    Associate,
}

struct Resolved {
    token: u64,
    command: Command,
    addr: Option<SocketAddr>,
}

/// Motoru başka bir iş parçacığından durdurur. Motor bittikten sonra çağrılması
/// zararsızdır.
#[derive(Clone)]
pub struct Stopper(Arc<OwnedFd>);

impl Stopper {
    pub fn stop(&self) {
        signal(&self.0);
    }
}

pub struct Engine {
    params: Arc<Params>,
    epoll: OwnedFd,
    slots: Vec<Slot>,
    free: Vec<usize>,
    limit: usize,
    timers: BinaryHeap<Reverse<(Instant, u64)>>,
    pacer: Pacer,
    pace_at: Option<Instant>,
    /// Payı dolan yüklemeler ve yeniden deneneceği an.
    gated: Vec<u64>,
    gate_at: Option<Instant>,
    cache: HashMap<SocketAddr, (usize, Instant)>,
    buf: Vec<u8>,
    stop: Arc<OwnedFd>,
    dns_wake: Arc<OwnedFd>,
    dns_done: Arc<Mutex<Vec<Resolved>>>,
}

fn find(slots: &[Slot], token: u64) -> Option<usize> {
    let idx = (token & 0xffff_ffff) as usize;
    let slot = slots.get(idx)?;
    (slot.conn.is_some() && slot.gen == (token >> 32) as u32).then_some(idx)
}

fn event_fd() -> Result<OwnedFd> {
    // SAFETY: dönen tanıtıcının sahibi biziz.
    unsafe { Ok(OwnedFd::from_raw_fd(sys::cvt(libc::eventfd(0, libc::EFD_NONBLOCK | libc::EFD_CLOEXEC))?)) }
}

fn signal(fd: &OwnedFd) {
    let one = 1u64;
    // SAFETY: eventfd 8 bayt yazılmasını bekler.
    unsafe { libc::write(fd.as_raw_fd(), &one as *const u64 as *const _, 8) };
}

/// Varsayılan 512 bağlantılık havuz "tüm uygulamalar" kipinde (her DNS sorgusu ayrı
/// UDP oturumu) kolayca dolar; tanıtıcı sınırının izin verdiği kadar büyütülür.
/// Kullanıcı `-c` ile kendisi verdiyse dokunulmaz.
fn connection_limit(params: &Params, nofile: usize) -> usize {
    if params.max_open != DEFAULT_MAX_OPEN {
        return params.max_open;
    }
    (nofile.saturating_sub(512) / 3).clamp(128, 4096)
}

fn socks_error(err: i32) -> u8 {
    match err {
        0 => S5_OK,
        libc::ECONNREFUSED => S5_REFUSED,
        libc::EHOSTUNREACH | libc::ETIMEDOUT => S5_HOST,
        libc::ENETUNREACH => S5_NETWORK,
        _ => S5_GENERAL,
    }
}

impl Engine {
    /// Dinleme soketini kurar; [`Engine::run`] çağrılana dek bağlantı kabul edilmez
    /// ama çekirdek kuyruğa alır.
    pub fn bind(mut params: Params) -> Result<Engine> {
        // IPv6'sız çekirdekte çift yığınlı soket açılamaz; o durumda düz IPv4 kullanılır.
        if params.bind.is_ipv6() && params.bind.is_unspecified() && sys::socket(libc::AF_INET6, libc::SOCK_STREAM).is_err() {
            params.bind = IpAddr::from([0, 0, 0, 0]);
            params.ipv6 = false;
        }
        let nofile = sys::raise_nofile_limit();
        let family = if params.listen.is_ipv4() { libc::AF_INET } else { libc::AF_INET6 };
        let listener = sys::socket(family, libc::SOCK_STREAM)?;
        sys::set_opt(listener.as_raw_fd(), libc::SOL_SOCKET, libc::SO_REUSEADDR, &1i32)?;
        sys::bind(listener.as_raw_fd(), &params.listen)?;
        // SAFETY: dinleme soketi açık.
        sys::cvt(unsafe { libc::listen(listener.as_raw_fd(), 512) })?;

        // SAFETY: dönen tanıtıcının sahibi biziz.
        let epoll = unsafe { OwnedFd::from_raw_fd(sys::cvt(libc::epoll_create1(libc::EPOLL_CLOEXEC))?) };
        let mut engine = Engine {
            limit: connection_limit(&params, nofile) * 2 + 1,
            buf: vec![0; TUNNEL_BUF.max(params.bfsize) + UDP_HEADER],
            params: Arc::new(params),
            epoll,
            slots: Vec::new(),
            free: Vec::new(),
            timers: BinaryHeap::new(),
            pacer: Pacer::new(Instant::now()),
            pace_at: None,
            gated: Vec::new(),
            gate_at: None,
            cache: HashMap::new(),
            stop: Arc::new(event_fd()?),
            dns_wake: Arc::new(event_fd()?),
            dns_done: Arc::default(),
        };
        engine.watch(engine.stop.as_raw_fd(), TOKEN_STOP)?;
        engine.watch(engine.dns_wake.as_raw_fd(), TOKEN_DNS)?;
        engine.add(listener, State::Listen, IN)?;
        Ok(engine)
    }

    pub fn stopper(&self) -> Stopper {
        Stopper(Arc::clone(&self.stop))
    }

    /// Dinlenen adres (port 0 istendiyse çekirdeğin seçtiği port).
    pub fn local_addr(&self) -> Result<SocketAddr> {
        sys::local_addr(self.listen_fd())
    }

    pub fn listen_fd(&self) -> RawFd {
        self.conn(LISTENER).fd.as_raw_fd()
    }

    /// Durdurulana kadar bloke eder.
    pub fn run(mut self) -> Result<()> {
        let mut events = vec![libc::epoll_event { events: 0, u64: 0 }; 256];
        loop {
            let timeout = self.next_timeout();
            // SAFETY: dizi `len` olay alacak boydadır.
            let n = unsafe { libc::epoll_wait(self.epoll.as_raw_fd(), events.as_mut_ptr(), events.len() as i32, timeout) };
            let n = match sys::cvt(n) {
                Ok(n) => n as usize,
                Err(e) if sys::errno(&e) == libc::EINTR => continue,
                Err(e) => return Err(e),
            };
            for ev in &events[..n] {
                let (token, flags) = (ev.u64, ev.events);
                match token {
                    TOKEN_STOP => return Ok(()),
                    TOKEN_DNS => self.on_resolved(),
                    TOKEN_PROBE => self.pacer.on_probe(Instant::now()),
                    _ => {
                        if let Some(idx) = self.lookup(token) {
                            if self.on_event(idx, flags).is_err() {
                                if idx == LISTENER {
                                    return Ok(());
                                }
                                self.close(idx);
                            }
                        }
                    }
                }
            }
            self.run_timers();
        }
    }

    // ---- Yuvalar ve epoll ----

    fn watch(&self, fd: RawFd, token: u64) -> Result<()> {
        let mut ev = libc::epoll_event { events: IN, u64: token };
        // SAFETY: her iki tanıtıcı da açık.
        sys::cvt(unsafe { libc::epoll_ctl(self.epoll.as_raw_fd(), libc::EPOLL_CTL_ADD, fd, &mut ev) }).map(drop)
    }

    fn conn(&self, idx: usize) -> &Conn {
        self.slots[idx].conn.as_ref().expect("boş yuva")
    }

    fn conn_mut(&mut self, idx: usize) -> &mut Conn {
        self.slots[idx].conn.as_mut().expect("boş yuva")
    }

    fn fd(&self, idx: usize) -> RawFd {
        self.conn(idx).fd.as_raw_fd()
    }

    fn pair(&self, idx: usize) -> std::result::Result<usize, Close> {
        self.conn(idx).pair.ok_or(Close)
    }

    fn token(&self, idx: usize) -> u64 {
        (self.slots[idx].gen as u64) << 32 | idx as u64
    }

    fn lookup(&self, token: u64) -> Option<usize> {
        find(&self.slots, token)
    }

    fn add(&mut self, fd: OwnedFd, state: State, interest: u32) -> Result<usize> {
        if self.slots.len() - self.free.len() >= self.limit {
            return Err(Error::from_raw_os_error(libc::EMFILE));
        }
        let idx = self.free.pop().unwrap_or_else(|| {
            self.slots.push(Slot::default());
            self.slots.len() - 1
        });
        let slot = &mut self.slots[idx];
        // En üst bit hiç kullanılmaz: özel belirteçlerle (TOKEN_*) çakışmaz.
        slot.gen = slot.gen.wrapping_add(1) & 0x7fff_ffff;
        let raw = fd.as_raw_fd();
        slot.conn = Some(Conn {
            fd,
            state,
            interest,
            pair: None,
            server: false,
            proto: Proto::None,
            addr: None,
            buf: Vec::new(),
            offset: 0,
            group: 0,
            cache: false,
            cuts: None,
            job: None,
            wake: None,
            moved: 0,
            quota: None,
            gated: false,
            udp: None,
        });
        let mut ev = libc::epoll_event { events: interest, u64: self.token(idx) };
        // SAFETY: her iki tanıtıcı da açık.
        if let Err(e) = sys::cvt(unsafe { libc::epoll_ctl(self.epoll.as_raw_fd(), libc::EPOLL_CTL_ADD, raw, &mut ev) }) {
            self.release(idx);
            return Err(e);
        }
        Ok(idx)
    }

    /// Yuvayı boşaltır; soket kapanınca epoll kaydı da çekirdekte silinir.
    fn release(&mut self, idx: usize) -> Option<Conn> {
        let conn = self.slots[idx].conn.take()?;
        self.free.push(idx);
        Some(conn)
    }

    /// Bağlantıyı ve bağlı olduğu eşleri kapatır (UDP'de üçlü halka).
    fn close(&mut self, idx: usize) {
        let mut next = Some(idx);
        while let Some(i) = next {
            next = self.release(i).and_then(|c| c.pair);
        }
    }

    fn set_interest(&mut self, idx: usize, interest: u32) -> Flow {
        if self.conn(idx).interest == interest {
            return Ok(());
        }
        let mut ev = libc::epoll_event { events: interest, u64: self.token(idx) };
        // SAFETY: her iki tanıtıcı da açık.
        let r = unsafe { libc::epoll_ctl(self.epoll.as_raw_fd(), libc::EPOLL_CTL_MOD, self.fd(idx), &mut ev) };
        sys::cvt(r).map_err(|_| Close)?;
        self.conn_mut(idx).interest = interest;
        Ok(())
    }

    // ---- Zamanlayıcılar ----

    fn schedule(&mut self, idx: usize, after: Duration) {
        let at = Instant::now() + after;
        self.conn_mut(idx).wake = Some(at);
        self.timers.push(Reverse((at, self.token(idx))));
    }

    fn next_timeout(&self) -> i32 {
        let timer = self.timers.peek().map(|Reverse((at, _))| *at);
        match timer.into_iter().chain(self.pace_at).chain(self.gate_at).min() {
            None => -1,
            Some(at) => {
                let left = at.saturating_duration_since(Instant::now());
                left.as_micros().div_ceil(1000).min(60_000) as i32
            }
        }
    }

    fn run_timers(&mut self) {
        let now = Instant::now();
        while let Some(&Reverse((at, token))) = self.timers.peek() {
            if at > now {
                break;
            }
            self.timers.pop();
            let Some(idx) = self.lookup(token) else { continue };
            if self.conn(idx).wake != Some(at) {
                continue;
            }
            self.conn_mut(idx).wake = None;
            let flow = match self.conn(idx).state {
                State::Listen => self.set_interest(LISTENER, IN),
                // İlk iletinin kalanı gelmedi: eldekiyle devam edilir.
                State::Desync => self.first_data_ready(idx),
                _ => self.drive(idx, false),
            };
            if flow.is_err() && idx != LISTENER {
                self.close(idx);
            }
        }
        if self.pace_at.is_some_and(|at| at <= now) {
            self.run_pace(now);
        }
        if self.gate_at.is_some_and(|at| at <= now) {
            self.run_gate();
        }
    }

    // ---- Düşük gecikme ----

    /// Büyük aktarım yapan bağlantıyı izlemeye alır.
    fn watch_bulk(&mut self, idx: usize, n: usize) {
        let conn = self.conn_mut(idx);
        let before = conn.moved;
        conn.moved += n;
        if before >= pace::BULK || conn.moved < pace::BULK {
            return;
        }
        let server = if conn.server { Some(idx) } else { conn.pair };
        let Some(server) = server else { return };
        let now = Instant::now();
        self.pacer.watch(self.token(server), self.fd(server), now);
        if self.pace_at.is_none() {
            self.pace_at = Some(now + pace::TICK);
        }
    }

    /// `--low-latency`: hattın boştaki gecikmesini öğrenir.
    fn learn_base(&mut self) {
        let now = Instant::now();
        if !self.pacer.has_probe() {
            // Yankı açılamıyorsa aktarımların kendi süresi ölçülür.
            let Ok(fd) = self.open_probe() else { return };
            if self.watch(fd.as_raw_fd(), TOKEN_PROBE).is_err() {
                return;
            }
            self.pacer.set_probe(fd, now);
        }
        self.pacer.learn(now);
    }

    /// Hattın sırasını ölçen yankı soketi; TTL ve `protect` öteki soketlerle aynıdır.
    fn open_probe(&self) -> Result<OwnedFd> {
        let addr = SocketAddr::from((PROBE_TARGET, 0));
        let fd = sys::ping_socket()?;
        self.protect(fd.as_raw_fd(), &addr)?;
        sys::connect(fd.as_raw_fd(), &addr)?;
        Ok(fd)
    }

    fn run_pace(&mut self, now: Instant) {
        let slots = &self.slots;
        let dropped = self.pacer.tick(now, |token| find(slots, token).is_some());
        for token in dropped {
            let Some(idx) = self.lookup(token) else { continue };
            // Yeniden büyürse tekrar izlenebilsin.
            let conn = self.conn_mut(idx);
            (conn.moved, conn.quota) = (0, None);
            if let Some(client) = self.conn(idx).pair {
                self.conn_mut(client).moved = 0;
            }
        }
        for (token, quota) in self.pacer.quotas() {
            if let Some(conn) = find(&self.slots, token).and_then(|i| self.slots[i].conn.as_mut()) {
                conn.quota = quota;
            }
        }
        self.pace_at = (!self.pacer.is_idle()).then(|| now + pace::TICK);
    }

    /// Hedefe şu an verilebilecek bayt. Kırıntı gönderilmez: küçük paketler hattı boşa doldurur.
    fn room(&self, to: usize, want: usize) -> usize {
        let Some(quota) = self.conn(to).quota else { return want };
        let room = quota.saturating_sub(sys::unacked(self.fd(to)));
        if room < want.min(MIN_WRITE) { 0 } else { room.min(want) }
    }

    fn set_gated(&mut self, from: usize, gated: bool) {
        if gated && !self.conn(from).gated {
            self.gated.push(self.token(from));
            self.gate_at.get_or_insert_with(|| Instant::now() + GATE_TICK);
        }
        self.conn_mut(from).gated = gated;
    }

    fn run_gate(&mut self) {
        self.gate_at = None;
        for token in std::mem::take(&mut self.gated) {
            let Some(from) = self.lookup(token) else { continue };
            if !std::mem::take(&mut self.conn_mut(from).gated) {
                continue;
            }
            let flow = self.pair(from).and_then(|to| self.flush(from, to));
            if flow.is_err() {
                self.close(from);
            }
        }
    }

    // ---- Olaylar ----

    fn on_event(&mut self, idx: usize, ev: u32) -> Flow {
        match self.conn(idx).state {
            State::Listen => {
                if ev & (HUP | ERR) != 0 {
                    return Err(Close);
                }
                self.on_accept()
            }
            State::Request if ev & HUP != 0 => Err(Close),
            State::Request => self.on_request(idx),
            State::Resolving | State::Idle => {
                // Sunucu yalnızca parçalı gönderim sürerken boşta bekler: kapandıysa
                // bekleme kısaltılır ki `--auto torst` hemen devreye girebilsin.
                match self.conn(idx).pair {
                    Some(client) if self.conn(idx).server && self.conn(client).job.is_some() => self.drive(client, true),
                    _ => Err(Close),
                }
            }
            State::Connect => self.on_connect(idx, ev),
            State::Desync if self.conn(idx).server => {
                let client = self.pair(idx)?;
                self.start_desync(client)
            }
            State::Desync => self.on_first_data(idx),
            State::PreTunnel => self.on_first_response(idx),
            State::Tunnel => self.on_tunnel(idx, ev),
            State::Udp if self.conn(idx).server => self.on_udp_from_server(idx),
            State::Udp => self.on_udp_from_client(idx),
        }
    }

    fn on_accept(&mut self) -> Flow {
        loop {
            match sys::accept(self.listen_fd()) {
                Ok((fd, peer)) => {
                    let _ = sys::set_opt(fd.as_raw_fd(), libc::IPPROTO_TCP, libc::TCP_NODELAY, &1i32);
                    // Havuz doluysa soket burada kapanır.
                    if let Ok(idx) = self.add(fd, State::Request, IN) {
                        self.conn_mut(idx).addr = Some(peer);
                    }
                }
                Err(e) => match sys::errno(&e) {
                    libc::EAGAIN => return Ok(()),
                    libc::EINTR | libc::ECONNABORTED | libc::EPROTO | libc::EAFNOSUPPORT => {}
                    libc::EMFILE | libc::ENFILE | libc::ENOBUFS | libc::ENOMEM => {
                        // Geçici darlık: yaşayan bağlantılar sürsün, kabul birazdan denensin.
                        self.schedule(LISTENER, ACCEPT_RETRY);
                        return self.set_interest(LISTENER, 0);
                    }
                    _ => return Err(Close),
                },
            }
        }
    }

    // ---- SOCKS ----

    fn reply(&self, idx: usize, err: i32) -> Flow {
        let sent = match self.conn(idx).proto {
            Proto::None => return Ok(()),
            Proto::Socks4 => sys::send(self.fd(idx), &[0, if err == 0 { 0x5a } else { 0x5b }, 0, 0, 0, 0, 0, 0], 0),
            Proto::Socks5 => return self.reply5(idx, socks_error(err)),
        };
        sent.map(drop).map_err(|_| Close)
    }

    fn reply5(&self, idx: usize, code: u8) -> Flow {
        sys::send(self.fd(idx), &[5, code, 0, 1, 0, 0, 0, 0, 0, 0], 0).map(drop).map_err(|_| Close)
    }

    fn on_request(&mut self, idx: usize) -> Flow {
        let mut buf = [0u8; 1024];
        let n = match sys::recv(self.fd(idx), &mut buf) {
            Ok(0) => return Err(Close),
            Ok(n) => n,
            Err(e) if sys::would_block(&e) => return Ok(()),
            Err(_) => return Err(Close),
        };
        let req = &buf[..n];
        match (req[0], self.conn(idx).proto) {
            (5, Proto::Socks5) => self.on_request5(idx, req),
            (5, _) => {
                if n <= 2 || req[1] as usize != n - 2 {
                    return Err(Close);
                }
                let ok = req[2..].contains(&0);
                sys::send(self.fd(idx), &[5, if ok { 0 } else { 0xff }], 0).map_err(|_| Close)?;
                self.conn_mut(idx).proto = Proto::Socks5;
                if ok { Ok(()) } else { Err(Close) }
            }
            (4, _) => {
                self.conn_mut(idx).proto = Proto::Socks4;
                self.on_request4(idx, req)
            }
            _ => Err(Close),
        }
    }

    fn on_request4(&mut self, idx: usize, req: &[u8]) -> Flow {
        let fail = |e: &Engine| e.reply(idx, libc::EINVAL).and(Err(Close));
        if req.len() < 9 || req[1] != 1 {
            return fail(self);
        }
        let port = u16::from_be_bytes([req[2], req[3]]);
        let ip = [req[4], req[5], req[6], req[7]];
        if u32::from_be_bytes(ip) > 255 {
            return self.on_target(idx, Command::Connect, SocketAddr::new(IpAddr::from(ip), port));
        }
        // SOCKS4a: kullanıcı adı \0 alan adı \0
        let domain = req[8..].split(|b| *b == 0).nth(1).unwrap_or(&[]);
        if !self.params.resolve || req.last() != Some(&0) || !(3..=255).contains(&domain.len()) {
            return fail(self);
        }
        self.resolve_then(idx, Command::Connect, domain, port)
    }

    fn on_request5(&mut self, idx: usize, req: &[u8]) -> Flow {
        let command = match req.get(1) {
            Some(1) => Command::Connect,
            Some(3) if self.params.udp => Command::Associate,
            _ => return self.reply5(idx, S5_COMMAND).and(Err(Close)),
        };
        match parse_target(req, &self.params) {
            Ok((Target::Addr(addr), _)) => self.on_target(idx, command, addr),
            Ok((Target::Domain(name, port), _)) => self.resolve_then(idx, command, name, port),
            Err(code) => self.reply5(idx, code).and(Err(Close)),
        }
    }

    fn resolve_then(&mut self, idx: usize, command: Command, name: &[u8], port: u16) -> Flow {
        self.set_interest(idx, RDHUP)?;
        self.conn_mut(idx).state = State::Resolving;
        let kind = if matches!(command, Command::Connect) { libc::SOCK_STREAM } else { libc::SOCK_DGRAM };
        let (name, token, ipv6) = (name.to_vec(), self.token(idx), self.params.ipv6);
        let (done, wake) = (Arc::clone(&self.dns_done), Arc::clone(&self.dns_wake));
        std::thread::Builder::new()
            .name("dpi-dns".into())
            .stack_size(256 * 1024)
            .spawn(move || {
                let addr = sys::resolve(&name, kind, ipv6).map(|ip| SocketAddr::new(ip, port));
                done.lock().unwrap_or_else(|p| p.into_inner()).push(Resolved { token, command, addr });
                signal(&wake);
            })
            .map(drop)
            .map_err(|_| Close)
    }

    fn on_resolved(&mut self) {
        let mut count = 0u64;
        // SAFETY: eventfd 8 bayt okur.
        unsafe { libc::read(self.dns_wake.as_raw_fd(), &mut count as *mut u64 as *mut _, 8) };
        let done = std::mem::take(&mut *self.dns_done.lock().unwrap_or_else(|p| p.into_inner()));
        for r in done {
            // İstemci bu arada kapandıysa sonuç atılır.
            let Some(idx) = self.lookup(r.token) else { continue };
            let flow = match r.addr {
                Some(addr) => self.on_target(idx, r.command, addr),
                None => self.reply(idx, libc::EHOSTUNREACH).and(Err(Close)),
            };
            if flow.is_err() {
                self.close(idx);
            }
        }
    }

    fn on_target(&mut self, idx: usize, command: Command, addr: SocketAddr) -> Flow {
        let result = match command {
            Command::Connect => {
                let learned = self.learned_group(&addr);
                let client = self.conn_mut(idx);
                client.cache = learned == Some(0);
                client.group = learned.unwrap_or(0);
                self.open_server(idx, addr, State::Connect)
            }
            Command::Associate => self.associate(idx),
        };
        result.or_else(|e| self.reply(idx, sys::errno(&e)).and(Err(Close)))
    }

    // ---- Hedefe bağlanma ----

    fn protect(&self, fd: RawFd, addr: &SocketAddr) -> Result<()> {
        if self.params.custom_ttl {
            sys::set_ttl(fd, self.params.def_ttl, sys::is_v4(addr))?;
        }
        match &self.params.protect_path {
            Some(path) => sys::protect(fd, path),
            None => Ok(()),
        }
    }

    /// Çıkış soketi. Belirli bir çıkış adresi verilmediyse `bind` atlanır: adresi ve
    /// portu bağlanırken çekirdek seçer (sonuç aynı, port aralığı boşa harcanmaz).
    fn outbound(&self, kind: i32) -> Result<OwnedFd> {
        let v6 = self.params.bind.is_ipv6();
        let fd = sys::socket(if v6 { libc::AF_INET6 } else { libc::AF_INET }, kind)?;
        if v6 {
            sys::set_opt(fd.as_raw_fd(), libc::IPPROTO_IPV6, libc::IPV6_V6ONLY, &0i32)?;
        }
        if !self.params.bind.is_unspecified() {
            sys::bind(fd.as_raw_fd(), &SocketAddr::new(self.params.bind, 0))?;
        }
        Ok(fd)
    }

    fn outbound_addr(&self, dst: SocketAddr) -> Result<SocketAddr> {
        let addr = sys::map_addr(dst, self.params.bind.is_ipv6());
        if addr.is_ipv6() != self.params.bind.is_ipv6() {
            return Err(Error::from_raw_os_error(libc::ENETUNREACH));
        }
        Ok(addr)
    }

    fn open_server(&mut self, client: usize, dst: SocketAddr, next: State) -> Result<()> {
        let addr = self.outbound_addr(dst)?;
        if self.params.low_latency {
            self.learn_base();
        }
        let sock = self.outbound(libc::SOCK_STREAM)?;
        let fd = sock.as_raw_fd();
        self.protect(fd, &addr)?;
        sys::set_opt(fd, libc::IPPROTO_TCP, libc::TCP_SYNCNT, &1i32)?;
        if self.params.tfo {
            sys::set_opt(fd, libc::IPPROTO_TCP, libc::TCP_FASTOPEN_CONNECT, &1i32)?;
        }
        sys::set_opt(fd, libc::IPPROTO_TCP, libc::TCP_NODELAY, &1i32)?;
        if let Err(e) = sys::connect(fd, &addr) {
            if !matches!(sys::errno(&e), libc::EINPROGRESS | libc::EAGAIN) {
                return Err(e);
            }
        }
        let idx = self.add(sock, next, OUT)?;
        let server = self.conn_mut(idx);
        server.server = true;
        server.pair = Some(client);
        server.addr = Some(dst);
        let c = self.conn_mut(client);
        c.pair = Some(idx);
        c.state = State::Idle;
        // Karşı uç hazır olmadan gelen veri çekirdekte bekler; okunmadığı hâlde
        // izlenirse epoll sürekli uyanıp işlemciyi meşgul ederdi.
        self.set_interest(client, RDHUP).map_err(|_| Error::last_os_error())
    }

    fn on_connect(&mut self, idx: usize, ev: u32) -> Flow {
        let client = self.pair(idx)?;
        if ev & (ERR | HUP) != 0 {
            let err = match sys::take_error(self.fd(idx)) {
                0 => libc::ECONNREFUSED,
                e => e,
            };
            return self.reply(client, err).and(Err(Close));
        }
        self.conn_mut(idx).state = State::Tunnel;
        self.set_interest(idx, IN)?;
        self.conn_mut(client).state = State::Desync;
        self.set_interest(client, IN)?;
        self.reply(client, 0)
    }

    // ---- İlk veri ve desync ----

    fn on_first_data(&mut self, client: usize) -> Flow {
        let have = self.conn(client).buf.len();
        let room = self.params.bfsize.saturating_sub(have);
        if room == 0 {
            // Tampon doldu: yanıt denetimi artık yapılamaz, düz tünele geçilir.
            return self.enter_tunnel(client);
        }
        let n = match sys::recv(self.fd(client), &mut self.buf[..room]) {
            Ok(0) => return Err(Close),
            Ok(n) => n,
            Err(e) if sys::would_block(&e) => return Ok(()),
            Err(_) => return Err(Close),
        };
        let conn = self.slots[client].conn.as_mut().ok_or(Close)?;
        conn.buf.extend_from_slice(&self.buf[..n]);
        if conn.offset == 0 && packets::is_partial(&conn.buf, self.params.bfsize) {
            if conn.wake.is_none() {
                self.schedule(client, FIRST_DATA_WAIT);
            }
            return Ok(());
        }
        self.first_data_ready(client)
    }

    /// İlk ileti tamam (ya da beklemekten vazgeçildi): strateji grubu seçilip gönderilir.
    fn first_data_ready(&mut self, client: usize) -> Flow {
        self.conn_mut(client).wake = None;
        if self.conn(client).group == 0 {
            let server = self.pair(client)?;
            let port = self.conn(server).addr.map_or(0, |a| a.port());
            let data = &self.conn(client).buf;
            let group = self.params.groups.iter().position(|g| {
                g.detect == 0
                    && g.ports.is_none_or(|(from, to)| (from..=to).contains(&port))
                    && (g.proto == 0
                        || g.proto & IS_TCP != 0
                        || g.proto & IS_HTTP != 0 && packets::is_http(data)
                        || g.proto & IS_HTTPS != 0 && packets::is_tls_chello(data))
                    && g.hosts.as_ref().is_none_or(|h| host_listed(h, data))
            });
            self.conn_mut(client).group = group.ok_or(Close)?;
        }
        self.start_desync(client)
    }

    fn start_desync(&mut self, client: usize) -> Flow {
        let server = self.pair(client)?;
        let fd = self.fd(server);
        if self.params.timeout_ms > 0 {
            sys::set_opt(fd, libc::IPPROTO_TCP, libc::TCP_USER_TIMEOUT, &self.params.timeout_ms).map_err(|_| Close)?;
        }
        let dst = self.conn(server).addr.ok_or(Close)?;
        let params = Arc::clone(&self.params);
        let conn = self.conn_mut(client);
        let job = Job::new(fd, &dst, params, conn.group, &conn.buf, conn.offset, &mut conn.cuts).map_err(|_| Close)?;
        conn.job = Some(Box::new(job));
        self.drive(client, false)
    }

    /// Parçalı gönderimi sürdürür.
    fn drive(&mut self, client: usize, hurry: bool) -> Flow {
        let Some(mut job) = self.conn_mut(client).job.take() else { return Ok(()) };
        let server = self.pair(client)?;
        match job.run(hurry) {
            Step::Done => {
                let conn = self.conn_mut(client);
                conn.offset = job.total();
                conn.state = State::Desync;
                self.conn_mut(server).state = State::PreTunnel;
                self.set_interest(client, IN)?;
                self.set_interest(server, IN)
            }
            Step::Again(offset) => {
                let conn = self.conn_mut(client);
                conn.offset = offset;
                conn.state = State::Idle;
                self.conn_mut(server).state = State::Desync;
                self.set_interest(client, RDHUP)?;
                self.set_interest(server, OUT)
            }
            Step::Wait(ms) => {
                let conn = self.conn_mut(client);
                conn.job = Some(job);
                conn.state = State::Idle;
                self.conn_mut(server).state = State::Idle;
                self.set_interest(client, 0)?;
                self.set_interest(server, 0)?;
                self.schedule(client, Duration::from_millis(ms));
                Ok(())
            }
            Step::Fail(e) => {
                drop(job);
                if is_reset(sys::errno(&e)) { self.on_reset(server) } else { Err(Close) }
            }
        }
    }

    // ---- İlk yanıt ve otomatik geri dönüş ----

    fn on_first_response(&mut self, server: usize) -> Flow {
        let client = self.pair(server)?;
        let room = self.params.bfsize;
        let n = match sys::recv(self.fd(server), &mut self.buf[..room]) {
            Ok(0) => return self.on_early_close(server),
            Ok(n) => n,
            Err(e) if sys::would_block(&e) => return Ok(()),
            Err(e) if is_reset(sys::errno(&e)) => return self.on_reset(server),
            Err(_) => return self.on_early_close(server),
        };
        let req = &self.conn(client).buf;
        let resp = &self.buf[..n];
        let blocked = self.next_group(client, |detect| {
            detect & DETECT_HTTP_LOCAT != 0 && packets::is_http_redirect(req, resp)
                || detect & DETECT_TLS_ERR != 0
                    && (packets::is_tls_chello(req) && !packets::is_tls_shello(resp) || packets::neq_tls_sid(req, resp))
        });
        if let Some(group) = blocked {
            return self.reconnect(server, group);
        }

        let group = self.conn(client).group;
        if self.params.timeout_ms > 0 {
            let _ = sys::set_opt(self.fd(server), libc::IPPROTO_TCP, libc::TCP_USER_TIMEOUT, &0u32);
        }
        if self.params.groups[group].drop_sack {
            let _ = sys::detach_filter(self.fd(server));
        }
        if self.conn(client).cache {
            if let Some(addr) = self.conn(server).addr {
                self.learn(addr, group);
            }
        }
        self.enter_tunnel(client)?;
        self.forward(server, client, n).map(drop)
    }

    /// İstemcinin sonraki `--auto` gruplarından belirtiye uyan ilki. Belirtisiz bir
    /// gruba gelindiğinde arama biter.
    fn next_group(&self, client: usize, matches: impl Fn(u8) -> bool) -> Option<usize> {
        let next = self.conn(client).group + 1;
        let rest = self.params.groups.get(next..)?;
        let i = rest.iter().take_while(|g| g.detect != 0).position(|g| matches(g.detect))?;
        Some(next + i)
    }

    /// Bağlantı sıfırlandı ya da zaman aşımına uğradı.
    fn on_reset(&mut self, server: usize) -> Flow {
        let client = self.pair(server)?;
        match self.next_group(client, |d| d & DETECT_TORST != 0) {
            Some(group) => self.reconnect(server, group),
            None => {
                if let Some(addr) = self.conn(server).addr {
                    self.cache.remove(&addr);
                }
                Err(Close)
            }
        }
    }

    /// Sunucu hiç yanıt vermeden kapattı.
    fn on_early_close(&mut self, server: usize) -> Flow {
        let client = self.pair(server)?;
        let tls = packets::is_tls_chello(&self.conn(client).buf);
        let group = self.next_group(client, |d| tls && d & DETECT_TLS_ERR != 0).ok_or(Close)?;
        self.reconnect(server, group)
    }

    /// Aynı istemci verisini `group` stratejisiyle yeni bir bağlantıdan yeniden dener.
    fn reconnect(&mut self, server: usize, group: usize) -> Flow {
        let client = self.pair(server)?;
        let dst = self.conn(server).addr.ok_or(Close)?;
        self.conn_mut(server).pair = None;
        self.release(server);
        let c = self.conn_mut(client);
        c.pair = None;
        c.group = group;
        c.cache = true;
        c.offset = 0;
        c.cuts = None;
        if self.open_server(client, dst, State::Desync).is_err() {
            // Çağıran, artık var olmayan sunucuyu kapatmaya çalışır; istemciyi biz kapatırız.
            self.close(client);
        }
        Ok(())
    }

    fn learned_group(&self, addr: &SocketAddr) -> Option<usize> {
        let (group, at) = self.cache.get(addr)?;
        Some(if at.elapsed().as_secs() > self.params.cache_ttl { 0 } else { *group })
    }

    fn learn(&mut self, addr: SocketAddr, group: usize) {
        if group == 0 {
            self.cache.remove(&addr);
        } else {
            self.cache.insert(addr, (group, Instant::now()));
        }
    }

    // ---- Tünel ----

    fn enter_tunnel(&mut self, client: usize) -> Flow {
        let server = self.pair(client)?;
        let c = self.conn_mut(client);
        c.buf = Vec::new();
        c.offset = 0;
        c.state = State::Tunnel;
        self.conn_mut(server).state = State::Tunnel;
        self.update_tunnel(client)
    }

    /// Her uç: kendi verisi beklemiyorsa okunur, karşı uçtan bekleyen veri varsa yazılır.
    fn update_tunnel(&mut self, a: usize) -> Flow {
        let b = self.pair(a)?;
        let pending = |i: usize| self.conn(i).state == State::Tunnel && !self.conn(i).buf.is_empty();
        let (pa, pb) = (pending(a), pending(b));
        // Payı dolan veri zamanlayıcıyla gider; OUT izlenseydi döngü boşa dönerdi.
        let (oa, ob) = (pa && !self.conn(a).gated, pb && !self.conn(b).gated);
        let mask = |own: bool, other: bool| (if own { 0 } else { IN }) | (if other { OUT } else { 0 });
        self.set_interest(a, mask(pa, ob))?;
        self.set_interest(b, mask(pb, oa))
    }

    fn on_tunnel(&mut self, idx: usize, ev: u32) -> Flow {
        let peer = self.pair(idx)?;
        if ev & OUT != 0 && self.conn(peer).state == State::Tunnel {
            self.flush(peer, idx)?;
        }
        if ev & (IN | HUP | ERR) == 0 {
            return Ok(());
        }
        if !self.conn(idx).buf.is_empty() {
            return if ev & (HUP | ERR) != 0 { Err(Close) } else { Ok(()) };
        }
        for _ in 0..TUNNEL_BURST {
            let n = match sys::recv(self.fd(idx), &mut self.buf[..TUNNEL_BUF]) {
                Ok(0) => return Err(Close),
                Ok(n) => n,
                Err(e) if sys::would_block(&e) => return Ok(()),
                Err(_) => return Err(Close),
            };
            if !self.forward(idx, peer, n)? || n < TUNNEL_BUF {
                break;
            }
        }
        Ok(())
    }

    /// Ortak tampondaki ilk `n` baytı karşı uca yazar; sığmayan kısım saklanır.
    fn forward(&mut self, from: usize, to: usize, n: usize) -> std::result::Result<bool, Close> {
        if self.params.low_latency {
            self.watch_bulk(from, n);
        }
        let room = self.room(to, n);
        let sent = match sys::send(self.fd(to), &self.buf[..room], 0) {
            Ok(sent) => sent,
            Err(e) if sys::would_block(&e) => 0,
            Err(_) => return Err(Close),
        };
        if sent == n {
            return Ok(true);
        }
        let conn = self.slots[from].conn.as_mut().ok_or(Close)?;
        conn.buf.extend_from_slice(&self.buf[sent..n]);
        conn.offset = 0;
        self.set_gated(from, room < n && sent == room);
        self.update_tunnel(from)?;
        Ok(false)
    }

    fn flush(&mut self, from: usize, to: usize) -> Flow {
        let conn = self.conn(from);
        let left = conn.buf.len() - conn.offset;
        if left == 0 {
            return Ok(());
        }
        let room = self.room(to, left);
        let sent = match sys::send(self.fd(to), &conn.buf[conn.offset..conn.offset + room], 0) {
            Ok(n) => n,
            Err(e) if sys::would_block(&e) => 0,
            Err(_) => return Err(Close),
        };
        let conn = self.conn_mut(from);
        if sent == left {
            conn.buf = Vec::new();
            conn.offset = 0;
        } else {
            conn.offset += sent;
        }
        self.set_gated(from, room < left && sent == room);
        self.update_tunnel(from)
    }

    // ---- UDP ----

    /// Üçlü halka: TCP denetim bağlantısı → istemci soketi → sunucu soketi → TCP.
    /// Biri kapanınca hepsi kapanır.
    ///
    /// İstekteki adres istemcinin KENDİ adresidir (RFC 1928 §7), hedef değil; kullanılmaz.
    fn associate(&mut self, control: usize) -> Result<()> {
        let sock = self.outbound(libc::SOCK_DGRAM)?;
        // Soket bağlanmaz: iki aileye de paket taşıyabilir, TTL ikisine de verilir.
        if self.params.custom_ttl && self.params.bind.is_ipv6() {
            let _ = sys::set_ttl(sock.as_raw_fd(), self.params.def_ttl, false);
        }
        self.protect(sock.as_raw_fd(), &SocketAddr::from(([0, 0, 0, 0], 0)))?;
        let mut local = sys::local_addr(self.fd(control))?;
        local.set_port(0);
        let family = if local.is_ipv4() { libc::AF_INET } else { libc::AF_INET6 };
        let relay = sys::socket(family, libc::SOCK_DGRAM)?;
        sys::bind(relay.as_raw_fd(), &local)?;
        let relay_addr = sys::local_addr(relay.as_raw_fd())?;

        let server = self.add(sock, State::Udp, IN)?;
        let client = match self.add(relay, State::Udp, IN) {
            Ok(i) => i,
            Err(e) => {
                self.close(server);
                return Err(e);
            }
        };
        let s = self.conn_mut(server);
        s.server = true;
        s.udp = Some(Box::default());
        s.pair = Some(control);
        // İstemci tarafında `addr` yalnızca ilk paketten sonra dolar.
        self.conn_mut(client).pair = Some(server);
        let c = self.conn_mut(control);
        c.pair = Some(client);
        c.state = State::Idle;

        let mut head = [0u8; UDP_HEADER];
        let at = write_udp_header(&mut head, &relay_addr);
        head[at] = 5;
        sys::send(self.fd(control), &head[at..], 0)?;
        self.set_interest(control, RDHUP).map_err(|_| Error::last_os_error())
    }

    fn on_udp_from_client(&mut self, client: usize) -> Flow {
        let server = self.pair(client)?;
        for _ in 0..UDP_BURST {
            let (n, from) = match sys::recv_from(self.fd(client), &mut self.buf) {
                Ok(r) => r,
                Err(e) if sys::would_block(&e) => return Ok(()),
                Err(_) => return Err(Close),
            };
            if self.conn(client).addr.is_none() {
                // Yalnızca denetim bağlantısını açan adresin ilk paketi kabul edilir.
                let control = self.pair(server)?;
                let owner = self.conn(control).addr.map(|a| a.ip());
                let Some(from) = from.filter(|f| Some(f.ip()) == owner) else { continue };
                sys::connect(self.fd(client), &from).map_err(|_| Close)?;
                self.conn_mut(client).addr = Some(from);
            }
            // Tek bir bozuk ya da gönderilemeyen paket oturumu bitirmez: aynı soketin
            // öteki hedeflerle konuşması sürmelidir.
            if self.buf[..n].get(2) != Some(&0) {
                continue; // Parçalanmış SOCKS5 UDP desteklenmez.
            }
            let Ok((target, header)) = parse_target(&self.buf[..n], &self.params) else { continue };
            let addr = match target {
                Target::Addr(a) => a,
                Target::Domain(name, port) => {
                    let ipv6 = self.params.ipv6;
                    let last = self.slots[server].conn.as_mut().and_then(|c| c.udp.as_mut()).map(|u| &mut u.name).ok_or(Close)?;
                    if last.as_ref().is_none_or(|(n, _)| n != name) {
                        *last = Some((name.to_vec(), sys::resolve(name, libc::SOCK_DGRAM, ipv6)));
                    }
                    let Some(ip) = last.as_ref().and_then(|(_, ip)| *ip) else { continue };
                    SocketAddr::new(ip, port)
                }
            };
            if self.params.no_quic && addr.port() == 443 {
                continue;
            }
            let Ok(dst) = self.outbound_addr(addr) else { continue };
            let group = self.params.groups.iter().find(|g| {
                g.detect == 0
                    && (g.proto == 0 || g.proto & IS_UDP != 0)
                    && g.ports.is_none_or(|(from, to)| (from..=to).contains(&dst.port()))
            });
            let Some(group) = group else { continue };
            let (fd, data) = (self.fd(server), &self.buf[header..n]);
            let answered = |u: &UdpPeers| u.answered.contains(&dst);
            let _ = if group.udp_fake_count == 0 || self.conn(server).udp.as_deref().is_some_and(answered) {
                sys::send_to(fd, data, &dst)
            } else {
                send_udp(fd, &dst, &self.params, group, data)
            };
        }
        Ok(())
    }

    fn on_udp_from_server(&mut self, server: usize) -> Flow {
        let control = self.pair(server)?;
        let client = self.pair(control)?;
        let fakes = self.params.groups.iter().any(|g| g.udp_fake_count > 0);
        for _ in 0..UDP_BURST {
            let (n, from) = match sys::recv_from(self.fd(server), &mut self.buf[UDP_HEADER..]) {
                Ok(r) => r,
                Err(e) if sys::would_block(&e) => return Ok(()),
                Err(_) => return Err(Close),
            };
            let from = from.ok_or(Close)?;
            if fakes {
                if let Some(u) = self.conn_mut(server).udp.as_mut() {
                    if u.answered.len() >= MAX_ANSWERED && !u.answered.contains(&from) {
                        u.answered.clear();
                    }
                    u.answered.insert(from);
                }
            }
            let from = sys::map_addr(from, false);
            let head: &mut [u8; UDP_HEADER] = (&mut self.buf[..UDP_HEADER]).try_into().map_err(|_| Close)?;
            let at = write_udp_header(head, &from);
            udp_sent(sys::send(self.fd(client), &self.buf[at..UDP_HEADER + n], 0))?;
        }
        Ok(())
    }
}

/// Dolu bir UDP soketi oturumu bitirmez; paket düşer, uygulama yeniden gönderir.
fn udp_sent(r: Result<usize>) -> Flow {
    match r {
        Err(e) if !sys::would_block(&e) && sys::errno(&e) != libc::ENOBUFS => Err(Close),
        _ => Ok(()),
    }
}

fn is_reset(err: i32) -> bool {
    matches!(err, libc::ECONNRESET | libc::ECONNREFUSED | libc::ETIMEDOUT | libc::EPIPE)
}

/// `discord.com` listedeyse `cdn.discord.com` da uyar.
fn host_listed(hosts: &std::collections::HashSet<Vec<u8>>, data: &[u8]) -> bool {
    let Some(range) = packets::parse_tls(data).or_else(|| packets::parse_http(data)) else { return false };
    let host = data[range].to_ascii_lowercase();
    let mut rest = &host[..];
    loop {
        if hosts.contains(rest) {
            return true;
        }
        match packets::find(rest, b'.') {
            Some(dot) => rest = &rest[dot + 1..],
            None => return false,
        }
    }
}

enum Target<'a> {
    Addr(SocketAddr),
    Domain(&'a [u8], u16),
}

/// SOCKS5 isteği ya da UDP başlığındaki hedef ve başlığın toplam boyu.
fn parse_target<'a>(b: &'a [u8], params: &Params) -> std::result::Result<(Target<'a>, usize), u8> {
    let size = match b.get(3) {
        Some(1) => 10,
        Some(3) => 7 + *b.get(4).ok_or(S5_GENERAL)? as usize,
        Some(4) => 22,
        _ => return Err(S5_ADDRESS),
    };
    if b.len() < size {
        return Err(S5_GENERAL);
    }
    let port = u16::from_be_bytes([b[size - 2], b[size - 1]]);
    let body = &b[4..size - 2];
    let addr = |ip: IpAddr| Ok((Target::Addr(SocketAddr::new(ip, port)), size));
    match b[3] {
        1 => addr(IpAddr::from(<[u8; 4]>::try_from(body).map_err(|_| S5_GENERAL)?)),
        4 if !params.ipv6 => Err(S5_ADDRESS),
        4 => addr(IpAddr::from(<[u8; 16]>::try_from(body).map_err(|_| S5_GENERAL)?)),
        _ if !params.resolve => Err(S5_ADDRESS),
        _ if body.len() < 4 => Err(S5_HOST),
        _ => Ok((Target::Domain(&body[1..], port), size)),
    }
}

/// SOCKS5 adres başlığını tamponun SONUNA yazar, başlangıç konumunu döner.
fn write_udp_header(head: &mut [u8; UDP_HEADER], addr: &SocketAddr) -> usize {
    head.fill(0);
    let at = match addr.ip() {
        IpAddr::V4(ip) => {
            head[15] = 1;
            head[16..20].copy_from_slice(&ip.octets());
            12
        }
        IpAddr::V6(ip) => {
            head[3] = 4;
            head[4..20].copy_from_slice(&ip.octets());
            0
        }
    };
    head[20..].copy_from_slice(&addr.port().to_be_bytes());
    at
}
