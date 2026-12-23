//! Düşük gecikme kipi (`--low-latency`).
//!
//! Büyük bir aktarım hattı doldurduğunda paketler modemde/baz istasyonunda sıraya
//! girer ve oyun ile sesli görüşmenin ping'i yüzlerce milisaniyeye çıkar
//! ("bufferbloat"). Telefonda o sırayı yönetemeyiz, ama hiç oluşmamasını
//! sağlayabiliriz: büyük aktarımın kendi gecikmesi taban değerinin üstüne çıkınca
//! aktarım, hattın taşıdığı hızın hemen altına çekilir.
//!
//! * Yükleme: `SO_MAX_PACING_RATE` ile soketin gönderim hızı sınırlanır.
//! * İndirme: `TCP_WINDOW_CLAMP` ile karşı tarafın yolda tutabileceği veri sınırlanır.
//!
//! Yalnızca büyük aktarımlar izlenir; onlar yokken zamanlayıcı da çalışmaz.

use crate::sys;
use std::os::fd::RawFd;
use std::time::Duration;

pub const TICK: Duration = Duration::from_millis(100);
/// Bu kadar veri taşımayan bağlantı "büyük aktarım" sayılmaz.
pub const BULK: usize = 256 * 1024;
/// Android'in libc sandığında tanımlı değil; desteklenen bütün mimarilerde 47'dir.
const SO_MAX_PACING_RATE: libc::c_int = 47;
/// Bir turda bundan azı "sessiz" sayılır; bu kadar tur sessiz kalan izlenmez.
const QUIET_BYTES: usize = 8 * 1024;
const QUIET_TICKS: u32 = 20;

/// Sıra gecikmesi (µs): üstünde yavaşlanır, altında hız yeniden aranır.
const HIGH: u32 = 25_000;
const LOW: u32 = 8_000;
/// Yavaşladığımız hâlde sıra bu kadar tur boşalmazsa sırayı dolduran biz değiliz.
const GIVE_UP: u32 = 50;
const BACK_OFF: u32 = 100;

const MIN_RATE: f64 = 32.0 * 1024.0;
const MIN_WINDOW: f64 = 8.0 * 1024.0;

/// Tek yönün sınırlayıcısı.
#[derive(Default)]
struct Limit {
    /// Uygulanan sınır (B/s); 0 = sınırsız.
    rate: f64,
    /// Son turların taşınan hızı (B/s).
    carried: f64,
    /// Hattın taşıdığı hız: sıra varken ölçülen `carried`.
    capacity: f64,
    /// Son kısıntının etkisi ölçülene dek yeniden kısılmaz.
    settle: u32,
    over: u32,
    released: u32,
}

impl Limit {
    /// `rtt`: şu anki gidiş-dönüş, `queue`: bunun sırada geçen kısmı (µs).
    /// Sınır değiştiyse true.
    fn update(&mut self, rtt: u32, queue: u32, carried: f64) -> bool {
        self.carried = if self.carried == 0.0 { carried } else { self.carried * 0.7 + carried * 0.3 };
        if self.released > 0 {
            self.released -= 1;
            return false;
        }
        self.settle = self.settle.saturating_sub(1);
        if queue > HIGH {
            self.over += 1;
            if self.over > GIVE_UP {
                *self = Limit { carried: self.carried, released: BACK_OFF, ..Limit::default() };
                return true;
            }
            if self.over < 2 || self.settle > 0 {
                return false;
            }
            self.capacity = self.carried;
            self.rate = (self.capacity * 0.85).max(MIN_RATE);
            self.settle = 2 + 2 * rtt / TICK.as_micros() as u32;
            return true;
        }
        self.over = 0;
        if self.rate == 0.0 {
            return false;
        }
        // Sıra boşaldı: önce bilinen hızın hemen altına dönülür, sonra yavaşça aranır.
        self.rate = if queue < LOW { (self.rate * 1.02).max(self.capacity * 0.95) } else { self.rate * 1.003 };
        if self.rate > self.capacity * 4.0 {
            self.rate = 0.0; // hat hızlandı, sınırın hükmü kalmadı
        }
        true
    }
}

/// İzlenen bir hedef bağlantısı.
pub struct Track {
    pub token: u64,
    fd: RawFd,
    up: Limit,
    down: Limit,
    base_down: u32,
    last_sent: u64,
    last_received: u64,
    quiet: u32,
}

impl Track {
    pub fn new(token: u64, fd: RawFd) -> Track {
        let info = sys::tcp_info(fd).unwrap_or_default();
        Track {
            token,
            fd,
            up: Limit::default(),
            down: Limit::default(),
            base_down: u32::MAX,
            last_sent: info.bytes_acked,
            last_received: info.bytes_received,
            quiet: 0,
        }
    }

    /// Bir tur ölçer ve sınırları günceller; false → artık izlenmesin.
    pub fn tick(&mut self, seconds: f64) -> bool {
        let Some(info) = sys::tcp_info(self.fd) else { return false };
        let sent = info.bytes_acked.saturating_sub(self.last_sent) as usize;
        let received = info.bytes_received.saturating_sub(self.last_received) as usize;
        (self.last_sent, self.last_received) = (info.bytes_acked, info.bytes_received);

        if sent.max(received) < QUIET_BYTES {
            self.quiet += 1;
            if self.quiet >= QUIET_TICKS {
                self.release();
                return false;
            }
            return true;
        }
        self.quiet = 0;

        if sent >= QUIET_BYTES && info.min_rtt > 0 && self.up.update(info.rtt, info.rtt.saturating_sub(info.min_rtt), sent as f64 / seconds) {
            let rate = if self.up.rate > 0.0 { self.up.rate as u32 } else { u32::MAX };
            let _ = sys::set_opt(self.fd, libc::SOL_SOCKET, SO_MAX_PACING_RATE, &rate);
        }
        if received >= QUIET_BYTES && info.rcv_rtt > 0 {
            self.base_down = self.base_down.min(info.rcv_rtt);
            if info.min_rtt > 0 {
                self.base_down = self.base_down.min(info.min_rtt);
            }
            let changed = self.down.update(info.rcv_rtt, info.rcv_rtt.saturating_sub(self.base_down), received as f64 / seconds);
            if changed || self.down.rate > 0.0 {
                // Çekirdek alım tamponunu büyüttükçe sınırı da yükseltir; o yüzden her turda yazılır.
                self.clamp();
            }
        }
        true
    }

    fn clamp(&self) {
        let window = if self.down.rate > 0.0 {
            let round = (self.base_down + LOW) as f64 / 1e6;
            (self.down.rate * round).max(MIN_WINDOW) as i32
        } else {
            i32::MAX / 2
        };
        let _ = sys::set_opt(self.fd, libc::IPPROTO_TCP, libc::TCP_WINDOW_CLAMP, &window);
    }

    fn release(&mut self) {
        if self.up.rate > 0.0 {
            let _ = sys::set_opt(self.fd, libc::SOL_SOCKET, SO_MAX_PACING_RATE, &u32::MAX);
        }
        if self.down.rate > 0.0 {
            self.down.rate = 0.0;
            self.clamp();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn slows_down_only_while_a_queue_builds() {
        let mut l = Limit::default();
        assert!(!l.update(30_000, 2_000, 1e6) && l.rate == 0.0);
        l.update(90_000, 60_000, 1e6);
        l.update(90_000, 60_000, 1e6);
        assert_eq!(l.rate, 0.85e6);
        // Kısıntının etkisi ölçülmeden ikinci kez kısılmaz.
        assert!(!l.update(90_000, 60_000, 1e6));
        // Boşalınca hattın hızına döner.
        l.update(31_000, 1_000, 0.85e6);
        assert!(l.rate >= 0.95e6 && l.rate < 1e6, "{}", l.rate);
    }

    #[test]
    fn gives_up_when_the_queue_is_not_ours() {
        let mut l = Limit::default();
        for _ in 0..=GIVE_UP {
            l.update(230_000, 200_000, 1e6);
        }
        assert_eq!(l.rate, 0.0);
        assert!(!l.update(230_000, 200_000, 1e6), "bir süre karışmamalı");
    }
}
