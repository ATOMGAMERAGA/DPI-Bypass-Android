//! İlk istemci verisini DPI'ın birleştiremeyeceği biçimde gönderen adım makinesi
//! (byedpi `desync.c`).
//!
//! C sürümü adımlar arasında `nanosleep` ile bekler; motor tek iş parçacıklı
//! olduğundan o sırada BÜTÜN bağlantılar durur. Burada bekleme [`Step::Wait`] olarak
//! döner: olay döngüsü zamanlayıcı kurar ve diğer bağlantılara devam eder.

use crate::args::{Anchor, Mode, Params};
use crate::{packets, sys};
use std::io::{Error, Result};
use std::net::SocketAddr;
use std::os::fd::RawFd;
use std::sync::Arc;

const MAX_UNSENT_POLLS: u32 = 500;
const DEFAULT_FAKE_TTL: i32 = 8;

pub enum Step {
    /// Verinin tamamı gönderildi.
    Done,
    /// Soket doldu; yazılabilir olunca verilen konumdan sürdürülmeli.
    Again(usize),
    /// Verilen süre (ms) sonra yeniden çağrılmalı.
    Wait(u64),
    Fail(Error),
}

#[derive(Clone, Copy, PartialEq)]
enum Kind {
    Other,
    Http,
    Tls,
}

enum Phase {
    Send,
    /// Parçanın gerçekten ağa çıkması bekleniyor.
    Unsent(u32),
    Settle,
}

/// Parça ağa çıktıktan sonra geri alınacak soket ayarları.
enum Undo {
    None,
    Ttl,
    Fake(FakePage),
}

/// Bölünmüş TLS kayıtlarının (kayıt başı, kesim) listesi.
pub type Cuts = Vec<(usize, usize)>;

pub struct Job {
    fd: RawFd,
    params: Arc<Params>,
    group: usize,
    v4: bool,
    buf: Vec<u8>,
    offset: usize,
    kind: Kind,
    host: usize,
    part: usize,
    /// Şimdiye dek gönderilen bayt konumu ve sürmekte olan parçanın sonu.
    lp: usize,
    pos: usize,
    phase: Phase,
    sent: usize,
    undo: Undo,
}

impl Job {
    /// `data`: istemciden şimdiye dek gelen her şey; `offset`: (değiştirilmiş
    /// veride) önceden gönderilmiş kısım. `cuts` ilk turda doldurulur, sonraki
    /// turlarda aynen uygulanır: gönderilmiş baytların yeri asla kaymaz.
    pub fn new(fd: RawFd, dst: &SocketAddr, params: Arc<Params>, group: usize, data: &[u8], offset: usize, cuts: &mut Option<Cuts>) -> Result<Job> {
        let g = &params.groups[group];
        let mut buf = Vec::with_capacity(data.len() + 5 * g.tlsrec.len() + 1);
        buf.extend_from_slice(data);

        let (kind, host) = match (packets::parse_tls(&buf), packets::parse_http(&buf)) {
            (Some(r), _) => (Kind::Tls, r.start),
            (_, Some(r)) => (Kind::Http, r.start),
            _ => (Kind::Other, 0),
        };
        if kind == Kind::Http && g.mod_http != 0 {
            packets::mod_http(&mut buf, g.mod_http);
        }
        match cuts {
            Some(done) if offset > 0 => {
                for &(at, pos) in done.iter() {
                    packets::split_tls_record(&mut buf, at, pos);
                }
            }
            _ => {
                let mut done = Cuts::new();
                if kind == Kind::Tls {
                    let mut at = 0i64;
                    for (i, part) in g.tlsrec.iter().enumerate() {
                        let mut pos = part.pos + i as i64 * 5;
                        if part.anchor == Anchor::Sni {
                            pos += host as i64 - 5;
                        } else if pos < 0 {
                            pos += buf.len() as i64;
                        }
                        if pos < at {
                            break;
                        }
                        let cut = (at as usize, (pos - at) as usize);
                        if !packets::split_tls_record(&mut buf, cut.0, cut.1) {
                            break;
                        }
                        done.push(cut);
                        at = pos + 5;
                    }
                }
                *cuts = Some(done);
            }
        }
        if g.drop_sack {
            // Bazı çekirdekler süzgeci root olmayan uygulamalara yasaklar (EPERM). Süzgeç
            // yalnızca ek önlemdir; bağlantı onsuz sürer (C sürümü bağlantıyı keserdi).
            let _ = sys::drop_sack(fd);
        }
        Ok(Job {
            fd,
            v4: sys::is_v4(dst),
            params,
            group,
            buf,
            offset,
            kind,
            host,
            part: 0,
            lp: offset,
            pos: offset,
            phase: Phase::Send,
            sent: 0,
            undo: Undo::None,
        })
    }

    pub fn total(&self) -> usize {
        self.buf.len()
    }

    /// Bekleme gerekene ya da iş bitene kadar ilerler. `hurry`: karşı taraf
    /// kapandı, bekleme anlamsız.
    pub fn run(&mut self, hurry: bool) -> Step {
        loop {
            match self.phase {
                Phase::Send => match self.next_part() {
                    Some(mode) => {
                        if let Err(e) = self.send_part(mode) {
                            let undone = self.undo();
                            return if sys::would_block(&e) && undone.is_ok() { Step::Again(self.lp) } else { Step::Fail(e) };
                        }
                        let wait = self.params.wait_send || mode == Mode::Fake;
                        self.phase = if wait && !hurry { Phase::Unsent(0) } else { Phase::Settle };
                    }
                    None => return self.send_rest(),
                },
                Phase::Unsent(_) if hurry => self.phase = Phase::Settle,
                Phase::Unsent(tries) => {
                    // Olağan durum: veri çekirdekten hemen çıkmıştır, beklenmez. Sabit
                    // bekleme yalnızca bunun öğrenilemediği hâller içindir.
                    let state = if self.params.wait_send { sys::unsent(self.fd) } else { sys::Unsent::Unknown };
                    if state == sys::Unsent::Pending && tries < MAX_UNSENT_POLLS {
                        self.phase = Phase::Unsent(tries + 1);
                        return Step::Wait(1);
                    }
                    self.phase = Phase::Settle;
                    if state != sys::Unsent::Empty && self.params.delay_ms > 0 {
                        return Step::Wait(self.params.delay_ms);
                    }
                }
                Phase::Settle => {
                    if let Err(e) = self.undo() {
                        return Step::Fail(e);
                    }
                    self.phase = Phase::Send;
                    self.lp += self.sent;
                    if self.lp != self.pos {
                        return Step::Again(self.lp);
                    }
                }
            }
        }
    }

    /// Sıradaki uygulanabilir parçayı seçip bitiş konumunu [`Job::pos`]'a yazar.
    fn next_part(&mut self) -> Option<Mode> {
        let n = self.buf.len() as i64;
        while let Some(part) = self.params.groups[self.group].parts.get(self.part).copied() {
            self.part += 1;
            let mut pos = part.pos;
            match part.anchor {
                Anchor::Sni if self.kind != Kind::Tls => continue,
                Anchor::Host if self.kind != Kind::Http => continue,
                Anchor::Sni | Anchor::Host => pos += self.host as i64,
                Anchor::End => pos += n,
                Anchor::Start if pos < 0 => pos += n,
                Anchor::Start => {}
            }
            if self.offset > 0 && pos <= self.offset as i64 {
                continue;
            }
            if pos < self.lp as i64 || pos > n {
                self.part = usize::MAX; // C: ilk uyumsuz konumda kalan parçalar da atlanır.
                return None;
            }
            // Boş parça ağa bir şey göndermez; yalnızca OOB baytı anlamlıdır.
            if pos == self.lp as i64 && !matches!(part.mode, Mode::Oob | Mode::DisOob) {
                continue;
            }
            self.pos = pos as usize;
            return Some(part.mode);
        }
        None
    }

    fn send_part(&mut self, mode: Mode) -> Result<()> {
        let params = Arc::clone(&self.params);
        let group = &params.groups[self.group];
        match mode {
            Mode::Split => self.sent = sys::send(self.fd, &self.buf[self.lp..self.pos], 0)?,
            Mode::Disorder => {
                self.lower_ttl()?;
                self.sent = sys::send(self.fd, &self.buf[self.lp..self.pos], 0)?;
            }
            Mode::Oob => self.sent = self.send_oob(group.oob_char)?,
            Mode::DisOob => {
                self.lower_ttl()?;
                self.sent = self.send_oob(group.oob_char)?;
            }
            Mode::Fake => {
                let builtin = if self.kind == Kind::Http { &packets::HTTP_DATA[..] } else { &params.fake_tls[..] };
                let page = FakePage::new(self.pos - self.lp, group.fake(builtin))?;
                self.undo = Undo::Ttl;
                sys::set_ttl(self.fd, if group.ttl > 0 { group.ttl } else { DEFAULT_FAKE_TTL }, self.v4)?;
                if group.md5sig {
                    sys::md5sig(self.fd, &sys::peer_addr(self.fd)?, 5)?;
                }
                if let Some(o) = group.ip_options.as_deref().filter(|_| self.v4) {
                    sys::set_opt_bytes(self.fd, libc::IPPROTO_IP, libc::IP_OPTIONS, o)?;
                }
                let sent = page.send(self.fd);
                self.undo = Undo::Fake(page);
                self.sent = sent?;
            }
        }
        Ok(())
    }

    /// TTL 1: parça ilk yönlendiricide düşer, çekirdek onu sonradan (normal TTL
    /// ile) yeniden gönderir; DPI parçaları ters sırada görür.
    fn lower_ttl(&mut self) -> Result<()> {
        self.undo = Undo::Ttl;
        sys::set_ttl(self.fd, 1, self.v4)
    }

    /// Parçayı, sonuna akışa ait olmayan bir acil (OOB) bayt ekleyerek gönderir.
    fn send_oob(&mut self, oob: Option<u8>) -> Result<usize> {
        let c = oob.unwrap_or(b'a');
        let real = self.buf.get(self.pos).copied();
        match real {
            Some(_) => self.buf[self.pos] = c,
            None => self.buf.push(c),
        }
        let sent = sys::send(self.fd, &self.buf[self.lp..=self.pos], libc::MSG_OOB);
        match real {
            Some(r) => self.buf[self.pos] = r,
            None => self.buf.truncate(self.pos),
        }
        sent.map(|n| n.saturating_sub(1))
    }

    fn undo(&mut self) -> Result<()> {
        match std::mem::replace(&mut self.undo, Undo::None) {
            Undo::None => return Ok(()),
            Undo::Ttl => {}
            Undo::Fake(mut page) => {
                // Çekirdek yeniden gönderimde sayfayı okur: artık GERÇEK veri orada.
                page.fill(&self.buf[self.lp..self.pos]);
                let group = &self.params.groups[self.group];
                if group.ip_options.is_some() && self.v4 {
                    sys::set_opt_bytes(self.fd, libc::IPPROTO_IP, libc::IP_OPTIONS, &[])?;
                }
                if group.md5sig {
                    sys::md5sig(self.fd, &sys::peer_addr(self.fd)?, 0)?;
                }
            }
        }
        sys::set_ttl(self.fd, self.params.def_ttl, self.v4)
    }

    fn send_rest(&mut self) -> Step {
        if self.lp >= self.buf.len() {
            return Step::Done;
        }
        match sys::send(self.fd, &self.buf[self.lp..], 0) {
            Ok(n) if self.lp + n == self.buf.len() => Step::Done,
            Ok(n) => Step::Again(self.lp + n),
            Err(e) if sys::would_block(&e) => Step::Again(self.lp),
            Err(e) => Step::Fail(e),
        }
    }
}

/// `sendfile` ile kopyasız gönderilen paylaşımlı sayfa. Önce sahte veriyi taşır;
/// düşük TTL'li paket yolda düştükten sonra yeniden gönderim gerçek veriyi okur.
struct FakePage {
    fd: std::os::fd::OwnedFd,
    ptr: *mut u8,
    len: usize,
}

// SAFETY: eşlemenin tek sahibi bu yapıdır; hangi iş parçacığında olduğu önemsiz.
unsafe impl Send for FakePage {}

impl FakePage {
    fn new(len: usize, fake: &[u8]) -> Result<FakePage> {
        use std::os::fd::{AsRawFd, FromRawFd};
        // SAFETY: eşleme yalnızca bu yapıya aittir ve Drop'ta kaldırılır.
        unsafe {
            let fd = libc::syscall(libc::SYS_memfd_create, c"dpi".as_ptr(), libc::MFD_CLOEXEC);
            let fd = std::os::fd::OwnedFd::from_raw_fd(sys::cvt(fd as i32)?);
            sys::cvt(libc::ftruncate(fd.as_raw_fd(), len as _))?;
            let ptr = libc::mmap(std::ptr::null_mut(), len, libc::PROT_READ | libc::PROT_WRITE, libc::MAP_SHARED, fd.as_raw_fd(), 0);
            if ptr == libc::MAP_FAILED {
                return Err(Error::last_os_error());
            }
            let mut page = FakePage { fd, ptr: ptr.cast(), len };
            page.fill(fake);
            Ok(page)
        }
    }

    fn fill(&mut self, data: &[u8]) {
        // SAFETY: eşleme `len` bayttır ve kaynakla çakışmaz.
        unsafe { std::ptr::copy_nonoverlapping(data.as_ptr(), self.ptr, data.len().min(self.len)) }
    }

    fn send(&self, sock: RawFd) -> Result<usize> {
        use std::os::fd::AsRawFd;
        // SAFETY: her iki tanıtıcı da açık.
        sys::cvt_len(unsafe { libc::sendfile(sock, self.fd.as_raw_fd(), std::ptr::null_mut(), self.len) })
    }
}

impl Drop for FakePage {
    fn drop(&mut self) {
        // SAFETY: `ptr`, `new` içindeki eşlemedir.
        unsafe {
            libc::munmap(self.ptr.cast(), self.len);
        }
    }
}

/// Oturumun ilk UDP paketlerinden önce sahte paket gönderir, sonra gerçeği.
pub fn send_udp(fd: RawFd, dst: &SocketAddr, params: &Params, group: usize, data: &[u8]) -> Result<usize> {
    let g = &params.groups[group];
    if g.udp_fake_count > 0 {
        let v4 = sys::is_v4(dst);
        let fake = g.fake(&packets::UDP_DATA);
        sys::set_ttl(fd, if g.ttl > 0 { g.ttl } else { DEFAULT_FAKE_TTL }, v4)?;
        let sent = (0..g.udp_fake_count).try_for_each(|_| sys::send(fd, fake, 0).map(drop));
        sys::set_ttl(fd, params.def_ttl, v4)?;
        sent?;
    }
    sys::send(fd, data, 0)
}
