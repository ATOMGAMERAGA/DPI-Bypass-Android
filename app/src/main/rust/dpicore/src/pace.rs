//! Düşük gecikme kipi (`--low-latency`).
//!
//! Büyük bir aktarım hattı doldurduğunda paketler modemde/baz istasyonunda sıraya
//! girer ve oyun ile sesli görüşmenin ping'i yüzlerce milisaniyeye çıkar
//! ("bufferbloat"). Hattın hızını o sıranın UZUNLUĞU değil, hiç boşalmaması belirler:
//! hep dolu duran kısmı fazlalıktır. Burada yalnız o fazlalık alınır.
//!
//! * Sıra, büyük aktarım sürerken küçük bir yankı paketiyle (ICMP) ölçülür. Yankı
//!   yanıtlanmıyorsa aktarımların kendi gidiş-dönüş süresine bakılır.
//! * Bir turun EN KISA gecikmesine bakılır. Telsiz hattın doğal dalgalanmasında en
//!   kısa değer tabanda kalır; yalnız sıra hiç boşalmıyorsa yükselir. Ortalamaya ya da
//!   anlık değere bakmak dalgalanmayı "hat dolu" sanıp hızı boşuna kısar.
//! * Fazlalık hız sınırı konarak değil, YOLDAKİ VERİ kısaltılarak alınır: indirmede
//!   `TCP_WINDOW_CLAMP`, yüklemede çekirdeğe verilen ama onaylanmamış veri. Böylece hat
//!   hızlanınca aktarım da kendiliğinden hızlanır; sabit bir hız sınırı bunu yapamaz.
//! * Yoldaki veri, hattın son saniyelerdeki EN HIZLI anını dolduracak miktarın altına
//!   inmez. Telsiz hat sık sık duraklar; ortalama hıza göre kısmak duraklamadan sonraki
//!   hızı yok eder (v2.10.0'da 190-250 Mbit'lik hatta görülen kayıp).
//! * Sıra bir kez boşalırsa hat boş kalmış demektir: pay hemen büyür, hedef yükselir.
//!   Oynak hatta ping kazancından vazgeçilir, hızdan değil.
//! * Kısmak sırayı değil HIZI azaltıyorsa o gecikme hattın kendisindendir (ya da sırayı
//!   başkası dolduruyordur): kısıntı geri alınır ve o gecikme olağan sayılır.
//! * İndirme ile yükleme aynı anda hattı dolduruyorsa karışılmaz: hangisinin sırası
//!   olduğu ayırt edilemez.
//!
//! Büyük aktarım yokken zamanlayıcı da yankı da çalışmaz.

use crate::sys;
use std::os::fd::{AsRawFd, OwnedFd, RawFd};
use std::time::{Duration, Instant};

pub const TICK: Duration = Duration::from_millis(50);
/// Bu kadar veri taşımayan bağlantı "büyük aktarım" sayılmaz.
pub const BULK: usize = 64 * 1024;
/// Saniyede bundan azı "sessiz" sayılır; bu kadar sessiz kalan izlenmez.
const QUIET_RATE: f64 = 8.0 * 1024.0;
/// Öteki yönün bu oranından azı (istekler, onaylar) aktarım sayılmaz.
const MINOR: f64 = 0.03;
const QUIET: Duration = Duration::from_secs(2);

/// Bırakılan sıra (µs): başlangıçta bol tutulur, hat boş kalmadıkça en aza iner.
const START_TARGET: f64 = 80_000.0;
const TARGET: f64 = 30_000.0;
const MAX_TARGET: f64 = 100_000.0;
/// Hedefin bir turda inişi: ilk öğrenmede hızlı, hat bir kez boş kaldıktan sonra yavaş.
const EASE: f64 = 0.95;
const EASE_LEARNED: f64 = 0.985;
const FORGET: f64 = 0.998;
/// En kısa gecikme bunun altındaysa hat o turda boş kalmıştır.
const EMPTY: f64 = 3_000.0;
/// Bir turda en az bu kadar örnek toplanır.
const WINDOW: Duration = Duration::from_millis(250);
/// Yoldaki veri bu orana inince kısıntının neyi azalttığına bakılır: sırayı mı, hızı mı.
const JUDGE: f64 = 0.88;
/// Hız yakın geçmişin en iyisinin bu oranına inerse pay büyütülerek denenir.
const SLOWED: f64 = 0.98;
/// Hedefi aşan bir gecikmede art arda bu kadar kısıntı geri alınırsa bir süre karışılmaz.
const TRIES: u32 = 3;
const BACK_OFF: Duration = Duration::from_secs(10);
const MAX_BACK_OFF: Duration = Duration::from_secs(80);
/// Yankı bu kadar süredir yanıtsızsa ölçü olarak kullanılmaz.
const PROBE_LOST: Duration = Duration::from_millis(1500);
/// Hat boşken tabanı öğrenen yankılar en sık bu aralıkla gider.
const LEARN_EVERY: Duration = Duration::from_millis(200);

/// [indirme, yükleme]: yükleme hattı çok daha yavaş olabilir.
const MIN_WINDOW: [f64; 2] = [6_000.0, 3_000.0];

#[derive(Clone, Copy, PartialEq, Debug)]
enum Side {
    Down,
    Up,
}

/// İzlenen bir hedef bağlantısı.
struct Track {
    token: u64,
    fd: RawFd,
    /// Yolda durabilecek bayt: [indirme, yükleme].
    window: [Option<f64>; 2],
    /// Ölçülen en kısa gidiş-dönüş (µs): [indirme, yükleme].
    base: [u32; 2],
    info: sys::TcpInfo,
    /// Tur başındaki sayaçlar: [alınan, gönderilen].
    mark: [u64; 2],
    /// Son turun hızı (B/s): [indirme, yükleme].
    speed: [f64; 2],
    active: Instant,
}

impl Track {
    fn new(token: u64, fd: RawFd, now: Instant) -> Track {
        let info = sys::tcp_info(fd).unwrap_or_default();
        Track {
            token,
            fd,
            window: [None; 2],
            base: [u32::MAX; 2],
            mark: [info.bytes_received, info.bytes_acked],
            info,
            speed: [0.0; 2],
            active: now,
        }
    }

    fn busy(&self, side: Side) -> bool {
        self.speed[side as usize] > QUIET_RATE
    }

    /// Tur sonu: hızları hesaplar.
    fn measure(&mut self, seconds: f64, now: Instant) {
        let total = [self.info.bytes_received, self.info.bytes_acked];
        for i in 0..2 {
            self.speed[i] = total[i].saturating_sub(self.mark[i]) as f64 / seconds;
        }
        self.mark = total;
        if self.busy(Side::Down) || self.busy(Side::Up) {
            self.active = now;
        }
    }

    /// Aktarımın kendi gördüğü sıra (µs).
    fn own_queue(&mut self) -> Option<u32> {
        let received = self.info.bytes_received.saturating_sub(self.mark[0]);
        let side = usize::from(self.info.bytes_acked.saturating_sub(self.mark[1]) > received);
        let rtt = [self.info.rcv_rtt, self.info.rtt][side];
        if rtt == 0 {
            return None;
        }
        self.base[side] = self.base[side].min(rtt);
        if self.info.min_rtt > 0 {
            self.base[side] = self.base[side].min(self.info.min_rtt);
        }
        Some(rtt - self.base[side])
    }

    /// Aktarımın gördüğü gidiş-dönüş (µs).
    fn rtt(&self, side: Side) -> f64 {
        [self.info.rcv_rtt, self.info.rtt][side as usize].max(self.info.min_rtt).max(1_000) as f64
    }

    /// Yoldaki veri: hız × gidiş-dönüş.
    fn inflight(&self, side: Side) -> f64 {
        self.speed[side as usize] * self.rtt(side) / 1e6
    }

    /// Yoldaki verinin `share` kadarı kalır.
    fn cut(&mut self, side: Side, share: f64) {
        self.window[side as usize] = Some((self.flying(side) * share).max(MIN_WINDOW[side as usize]));
        self.apply(side);
    }

    /// Şu an yolda durabilen veri.
    fn flying(&self, side: Side) -> f64 {
        let now = self.inflight(side);
        self.window[side as usize].map_or(now, |w| w.min(now * 1.25))
    }

    /// Sıra boşalıyor: eksiği kadar geri verir. Sınır zaten bağlamıyorsa kaldırır.
    fn grow(&mut self, side: Side, missing: f64, least: f64) {
        let Some(w) = self.window[side as usize] else { return };
        let w = w * (1.0 + missing / self.rtt(side)).min(2.0).max(least);
        if w > self.inflight(side) * 4.0 {
            self.release(side);
        } else {
            self.window[side as usize] = Some(w);
            self.apply(side);
        }
    }

    /// Yükleme sınırını motor uygular (bkz. [`Pacer::quota`]).
    fn apply(&self, side: Side) {
        if side == Side::Down {
            // Çekirdek alım tamponunu büyüttükçe sınırı da yükseltir; o yüzden her adımda yazılır.
            let window = self.window[0].map_or(i32::MAX / 2, |w| w as i32);
            let _ = sys::set_opt(self.fd, libc::IPPROTO_TCP, libc::TCP_WINDOW_CLAMP, &window);
        }
    }

    fn release(&mut self, side: Side) {
        if self.window[side as usize].take().is_some() {
            self.apply(side);
        }
    }
}

/// `excess` µs'lik sıra alınınca yoldaki verinin kalan oranı.
fn keep(excess: f64, rtt: f64) -> f64 {
    (1.0 - excess / rtt).clamp(0.5, 1.0)
}

/// Yankı (ICMP) ölçümü: oyunun gördüğü sıranın ta kendisi.
struct Probe {
    fd: OwnedFd,
    start: Instant,
    seq: u16,
    base: u32,
    sent: Option<Instant>,
    heard: Option<Instant>,
}

impl Probe {
    fn send(&mut self, now: Instant) {
        self.sent = Some(now);
        self.seq = self.seq.wrapping_add(1);
        let at = now.duration_since(self.start).as_micros() as u64;
        // Tür 8 (yankı isteği); sağlama ve kimliği çekirdek yazar.
        let mut packet = [0u8; 16];
        packet[0] = 8;
        packet[6..8].copy_from_slice(&self.seq.to_be_bytes());
        packet[8..].copy_from_slice(&at.to_be_bytes());
        let _ = sys::send(self.fd.as_raw_fd(), &packet, 0);
    }
}

/// Süren kısıntı: başlarkenki sıra (µs) ve hız, o günden beri kalan oran.
#[derive(Clone, Copy, Debug)]
struct Trial {
    queue: f64,
    speed: f64,
    share: f64,
}

/// Yönlerin en hızlı anı: kısa aralıkların hızlarından son [`Meter::KEEP`] tanesinin en büyüğü.
struct Meter {
    from: Instant,
    bytes: [f64; 2],
    recent: std::collections::VecDeque<[f64; 2]>,
}

impl Meter {
    const SPAN: Duration = Duration::from_millis(200);
    const KEEP: usize = 50;

    fn new(now: Instant) -> Meter {
        Meter { from: now, bytes: [0.0; 2], recent: Default::default() }
    }

    fn add(&mut self, bytes: [f64; 2], now: Instant) {
        self.bytes = [self.bytes[0] + bytes[0], self.bytes[1] + bytes[1]];
        let span = now.saturating_duration_since(self.from);
        if span < Self::SPAN {
            return;
        }
        if self.recent.len() == Self::KEEP {
            self.recent.pop_front();
        }
        self.recent.push_back(self.bytes.map(|b| b / span.as_secs_f64()));
        (self.from, self.bytes) = (now, [0.0; 2]);
    }

    fn peak(&self, side: Side) -> f64 {
        self.recent.iter().map(|r| r[side as usize]).fold(0.0, f64::max)
    }
}

/// Bütün büyük aktarımların ortak denetleyicisi.
pub struct Pacer {
    tracks: Vec<Track>,
    probe: Option<Probe>,
    /// Sırada bırakılan pay (µs).
    target: f64,
    /// Hattın kendisinden geldiği görülen gecikme (µs); hedef bunun altına inmez, yavaşça unutulur.
    floor: f64,
    /// Bu turun örnekleri: en kısa sıra (µs) ve sayısı.
    low: u32,
    samples: u32,
    turn: Instant,
    /// Sınır değişince etkisi görülene dek örnek alınmaz.
    listen_from: Instant,
    side: Side,
    trial: Option<Trial>,
    /// Son hız ve yakın geçmişin en iyisi (B/s).
    speed: f64,
    best: f64,
    /// Kısa aralıkların taşınan baytı ve son saniyelerin en hızlı aralıkları (B/s).
    meter: Meter,
    ease: f64,
    undone: u32,
    back_off: Duration,
    released_until: Option<Instant>,
}

impl Pacer {
    pub fn new(now: Instant) -> Pacer {
        Pacer {
            tracks: Vec::new(),
            probe: None,
            target: START_TARGET,
            floor: TARGET,
            low: u32::MAX,
            samples: 0,
            turn: now,
            listen_from: now,
            side: Side::Down,
            trial: None,
            speed: 0.0,
            best: 0.0,
            meter: Meter::new(now),
            ease: EASE,
            undone: 0,
            back_off: BACK_OFF,
            released_until: None,
        }
    }

    pub fn has_probe(&self) -> bool {
        self.probe.is_some()
    }

    /// Bağlanmış yankı soketi (epoll'e ekleyen motordur).
    pub fn set_probe(&mut self, fd: OwnedFd, now: Instant) {
        self.probe = Some(Probe { fd, start: now, seq: 0, base: u32::MAX, sent: None, heard: None });
    }

    /// Yeni bir bağlantı açılıyor: hat henüz boşken taban öğrenilir. Büyük aktarım
    /// başladıktan sonraki ilk yankı sırayı da içerir ve taban olamaz.
    pub fn learn(&mut self, now: Instant) {
        if let Some(p) = &mut self.probe {
            if self.tracks.is_empty() && p.sent.is_none_or(|at| now.duration_since(at) >= LEARN_EVERY) {
                p.send(now);
            }
        }
    }

    pub fn is_idle(&self) -> bool {
        self.tracks.is_empty()
    }

    pub fn watch(&mut self, token: u64, fd: RawFd, now: Instant) {
        if self.tracks.iter().any(|t| t.token == token) {
            return;
        }
        if self.tracks.is_empty() {
            self.start_turn(now, Duration::ZERO);
            (self.trial, self.speed, self.best, self.meter) = (None, 0.0, 0.0, Meter::new(now));
        }
        self.tracks.push(Track::new(token, fd, now));
    }

    /// Yüklemede çekirdekte (onaylanmamış) durabilecek bayt; sınır yoksa None.
    pub fn quotas(&self) -> impl Iterator<Item = (u64, Option<usize>)> + '_ {
        self.tracks.iter().map(|t| (t.token, t.window[1].map(|w| w as usize)))
    }

    fn start_turn(&mut self, now: Instant, settle: Duration) {
        (self.low, self.samples, self.turn, self.listen_from) = (u32::MAX, 0, now, now + settle);
    }

    fn sample(&mut self, queue: u32, sent: Instant) {
        if sent >= self.listen_from {
            self.low = self.low.min(queue);
            self.samples += 1;
        }
    }

    /// Yankı yanıtları geldi.
    pub fn on_probe(&mut self, now: Instant) {
        let mut buf = [0u8; 64];
        loop {
            let Some(p) = &mut self.probe else { return };
            let Ok(n) = sys::recv(p.fd.as_raw_fd(), &mut buf) else { return };
            if n < 16 || buf[0] != 0 {
                continue;
            }
            let sent = p.start + Duration::from_micros(u64::from_be_bytes(buf[8..16].try_into().unwrap_or_default()));
            let rtt = now.saturating_duration_since(sent).as_micros() as u32;
            p.base = p.base.min(rtt);
            p.heard = Some(now);
            let queue = rtt - p.base;
            self.sample(queue, sent);
        }
    }

    /// Her [`TICK`]'te çağrılır; `alive` kapanmış bağlantıları ayıklar, bırakılanlar döner.
    pub fn tick(&mut self, now: Instant, alive: impl Fn(u64) -> bool) -> Vec<u64> {
        let mut dropped = Vec::new();
        let mut moved = [0.0; 2];
        self.tracks.retain_mut(|t| {
            let Some(info) = alive(t.token).then(|| sys::tcp_info(t.fd)).flatten() else { return false };
            moved[0] += info.bytes_received.saturating_sub(t.info.bytes_received) as f64;
            moved[1] += info.bytes_acked.saturating_sub(t.info.bytes_acked) as f64;
            t.info = info;
            if now.duration_since(t.active) > QUIET {
                t.release(Side::Down);
                t.release(Side::Up);
                dropped.push(t.token);
                return false;
            }
            if t.window[0].is_some() {
                t.apply(Side::Down);
            }
            true
        });
        if self.tracks.is_empty() {
            return dropped;
        }
        self.meter.add(moved, now);
        let mut heard = false;
        if let Some(p) = &mut self.probe {
            p.send(now);
            match p.heard {
                Some(at) if now.duration_since(at) < PROBE_LOST => heard = true,
                // Yanıt kesildi: ağ değişmiş olabilir. Yeni soket yeni tabanla açılır.
                Some(_) => self.probe = None,
                _ => {}
            }
        }
        if !heard {
            if let Some(q) = self.tracks.iter_mut().filter_map(Track::own_queue).min() {
                self.sample(q, now);
            }
        }
        // Boşalmış sıra tek örnekle bellidir; hat boş durmasın diye turun sonu beklenmez.
        let empty = self.samples >= 1 && (self.low as f64) < EMPTY && self.limited();
        if empty || self.samples >= 3 && now >= self.listen_from + WINDOW {
            self.evaluate(now);
        }
        dropped
    }

    fn evaluate(&mut self, now: Instant) {
        let seconds = now.duration_since(self.turn).as_secs_f64().max(0.001);
        for t in &mut self.tracks {
            t.measure(seconds, now);
        }
        let queue = self.low as f64;
        let settle = self.control(queue, now);
        self.start_turn(now, settle);
    }

    /// Bir turun kararı; dönen süre, etkinin görülmesi için beklenecek süredir.
    fn control(&mut self, queue: f64, now: Instant) -> Duration {
        if self.released_until.is_some_and(|at| now < at) {
            return Duration::ZERO;
        }
        self.released_until = None;
        let total = [0, 1].map(|i| self.tracks.iter().map(|t| t.speed[i]).sum::<f64>());
        let busy = |i: usize| total[i] > QUIET_RATE && total[i] > total[1 - i] * MINOR;
        let side = match (busy(0), busy(1)) {
            (true, false) => Side::Down,
            (false, true) => Side::Up,
            (false, false) => return Duration::ZERO,
            (true, true) => {
                // Sırayı hangi yönün doldurduğu buradan ayırt edilemez; yanlış yönü kısmak
                // yalnız hız kaybettirir.
                self.trial = None;
                self.release_all();
                return Duration::ZERO;
            }
        };
        if side != self.side {
            (self.side, self.trial, self.speed, self.best) = (side, None, 0.0, 0.0);
        }
        let speed = total[side as usize];
        self.speed = if self.speed == 0.0 { speed } else { (self.speed + speed) / 2.0 };
        self.best = (self.best * 0.995).max(self.speed);
        let settle = Duration::from_micros((queue * 1.2) as u64 + 50_000);
        if let Some(t) = self.trial.filter(|t| t.share < JUDGE) {
            let slower = speed < t.speed * (1.0 - (1.0 - t.share) * 0.35);
            let shorter = queue < (t.queue + self.target) / 2.0;
            if slower && (!shorter || queue <= self.target * 1.4) {
                self.undo(t, queue, now);
                return settle;
            }
            self.trial = None;
        }

        if queue > self.target * 1.4 {
            let busy = || self.tracks.iter().filter(|t| t.busy(side));
            let slowest = busy().map(|t| t.rtt(side)).fold(1_000.0, f64::max);
            let flying: f64 = busy().map(|t| t.flying(side)).sum();
            // Tur ortalaması duraklamaları da içerir. Hattın en hızlı anını dolduracak veri
            // her zaman yolda kalır, yoksa duraklamadan sonraki hız kaybolur.
            let needed = self.peak() * (slowest - queue + self.target).max(1_000.0) / 1e6;
            let share = keep(queue - self.target, slowest).max(needed / flying.max(1.0));
            if share >= 1.0 {
                self.trial = None;
                return settle;
            }
            self.trial.get_or_insert(Trial { queue, speed, share: 1.0 }).share *= share;
            for t in self.tracks.iter_mut().filter(|t| t.busy(side)) {
                t.cut(side, share);
            }
            return settle;
        }
        self.trial = None;
        (self.undone, self.back_off) = (0, BACK_OFF);
        self.floor = (self.floor * FORGET).max(TARGET);
        let limited = self.limited();
        if limited && queue < EMPTY {
            self.target = (self.target * 1.5).min(MAX_TARGET);
            self.ease = EASE_LEARNED;
        } else if limited {
            self.target = (self.target * self.ease).max(self.floor);
        }
        // Sıra kısa ama hız eskisinden düşük: gecikmenin bir kısmı hattın kendisinden olabilir.
        // Pay biraz büyütülür; hız gerçekten düşmüşse sıra uzar ve pay yeniden kısılır.
        let slowed = limited && self.speed < self.best * SLOWED;
        if slowed {
            self.floor = self.floor.max(queue.min(MAX_TARGET));
            self.target = self.target.max(self.floor);
        }
        if queue < self.target * 0.6 || slowed {
            let least = if queue < EMPTY { 1.25 } else if slowed { 1.1 } else { 1.0 };
            for t in &mut self.tracks {
                t.grow(Side::Down, self.target - queue, least);
                t.grow(Side::Up, self.target - queue, least);
            }
        }
        settle
    }

    fn release_all(&mut self) {
        for t in &mut self.tracks {
            t.release(Side::Down);
            t.release(Side::Up);
        }
    }

    fn peak(&self) -> f64 {
        self.meter.peak(self.side)
    }

    fn limited(&self) -> bool {
        self.tracks.iter().any(|t| t.window.iter().any(Option::is_some))
    }

    /// Kısıntı hızı düşürdü: geri alınır. Bu gecikme hattın olağan hâlidir, hedef onun
    /// üstüne çıkar. Hedefin çıkabileceğinden de uzunsa bir süre hiç karışılmaz.
    fn undo(&mut self, trial: Trial, queue: f64, now: Instant) {
        self.trial = None;
        let side = self.side;
        self.ease = EASE_LEARNED;
        self.undone += 1;
        if queue > MAX_TARGET * 1.4 && self.undone >= TRIES {
            self.undone = 0;
            self.release_all();
            self.released_until = Some(now + self.back_off);
            self.back_off = (self.back_off * 2).min(MAX_BACK_OFF);
            return;
        }
        self.target = self.target.max(queue * 1.3).min(MAX_TARGET);
        self.floor = self.floor.max(queue.min(MAX_TARGET));
        for t in &mut self.tracks {
            t.grow(side, 0.0, 1.0 / trial.share);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Tek darboğazlı hat: aktarımlar pencereleri kadar veriyi yolda tutar.
    struct Line {
        pacer: Pacer,
        now: Instant,
        /// B/s ve µs.
        capacity: f64,
        rtt: f64,
        /// Yük altında hattın kendi eklediği, bizim azaltamayacağımız gecikme (µs).
        inherent: f64,
        /// Sınır yokken aktarımın yolda tuttuğu bayt (modemin tamponu dolu).
        greedy: f64,
    }

    impl Line {
        fn new(capacity: f64, rtt: f64) -> Line {
            let now = Instant::now();
            let mut pacer = Pacer::new(now);
            for token in 0..2 {
                pacer.tracks.push(Track::new(token, -1, now));
            }
            Line { pacer, now, capacity, rtt, inherent: 0.0, greedy: capacity * (rtt + 200_000.0) / 1e6 }
        }

        /// Bir tur; (hız, sıra µs) döner.
        fn turn(&mut self, side: Side) -> (f64, f64) {
            let i = side as usize;
            let share = self.greedy / self.pacer.tracks.len() as f64;
            let flying: Vec<f64> = self.pacer.tracks.iter().map(|t| t.window[i].unwrap_or(share).min(share)).collect();
            let total: f64 = flying.iter().sum();
            let path = self.rtt + self.inherent;
            let speed = self.capacity.min(total * 1e6 / path);
            let queue = total * 1e6 / speed - path;
            for (t, f) in self.pacer.tracks.iter_mut().zip(&flying) {
                t.speed = [0.0; 2];
                t.speed[i] = speed * f / total;
                t.info.rcv_rtt = (path + queue) as u32;
                t.info.rtt = t.info.rcv_rtt;
            }
            self.now += Duration::from_millis(400);
            let mut moved = [0.0; 2];
            moved[i] = speed * 0.4;
            self.pacer.meter.add(moved, self.now);
            self.pacer.control(queue + self.inherent, self.now);
            (speed, queue)
        }

        /// `turns` turdan sonra ortalama (hız, sıra).
        fn settle(&mut self, side: Side, turns: usize) -> (f64, f64) {
            for _ in 0..turns {
                self.turn(side);
            }
            let last: Vec<_> = (0..50).map(|_| self.turn(side)).collect();
            (last.iter().map(|x| x.0).sum::<f64>() / 50.0, last.iter().map(|x| x.1).sum::<f64>() / 50.0)
        }
    }

    #[test]
    fn drains_the_queue_without_losing_speed() {
        for side in [Side::Down, Side::Up] {
            let mut line = Line::new(5e6, 30_000.0);
            let (speed, queue) = line.settle(side, 50);
            assert!(speed > 0.999 * 5e6, "{side:?} {speed}");
            assert!(queue < 45_000.0, "{side:?} {queue}");
        }
    }

    #[test]
    fn follows_a_line_that_gets_faster() {
        let mut line = Line::new(2e6, 30_000.0);
        line.settle(Side::Down, 50);
        (line.capacity, line.greedy) = (10e6, 10e6 * 0.23);
        let (speed, _) = line.settle(Side::Down, 15);
        assert!(speed > 0.99 * 10e6, "{speed}");
    }

    /// Telsiz hat yük altında kendiliğinden yavaş yanıt verir. Bunu "hat dolu" sanmak
    /// eski sürümde hızın %20-50'sini yiyordu.
    #[test]
    fn does_not_mistake_the_lines_own_delay_for_a_queue() {
        for inherent in [15_000.0, 40_000.0, 70_000.0] {
            let mut line = Line::new(5e6, 20_000.0);
            line.inherent = inherent;
            let (speed, _) = line.settle(Side::Down, 100);
            assert!(speed > 0.97 * 5e6, "{inherent}: {speed}");
        }
    }

    /// Duraklayan hızlı hat: ortalama hız, hattın en hızlı anının çok altındadır. Yolda
    /// kalan veri ortalamayı değil o anı doldurmalıdır.
    #[test]
    fn keeps_enough_in_flight_for_the_fastest_moment() {
        let (peak, average, path) = (30e6, 15e6, 30_000.0);
        let mut line = Line::new(average, path);
        for _ in 0..30 {
            line.now += Duration::from_millis(400);
            line.pacer.meter.add([peak * 0.4, 0.0], line.now);
            for t in &mut line.pacer.tracks {
                t.speed = [average / 2.0, 0.0];
                t.info.rcv_rtt = 230_000;
            }
            line.pacer.control(200_000.0, line.now);
            let flying: f64 = line.pacer.tracks.iter().map(|t| t.flying(Side::Down)).sum();
            assert!(flying >= 0.999 * peak * path / 1e6, "{flying}");
        }
    }

    #[test]
    fn stays_out_when_both_directions_are_full() {
        let mut line = Line::new(5e6, 30_000.0);
        line.settle(Side::Down, 20);
        assert!(line.pacer.limited());
        for t in &mut line.pacer.tracks {
            t.speed = [2e6, 1e6];
        }
        line.pacer.control(150_000.0, line.now);
        assert!(!line.pacer.limited());
    }
}
