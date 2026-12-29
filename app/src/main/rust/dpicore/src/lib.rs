//! DPI Bypass'ın Rust motoru.
//!
//! ByeDPI (ciadpi v13, <https://github.com/hufrea/byedpi>, GPL-3.0) motorunun Rust
//! karşılığıdır: aynı komut satırını kabul eder ve ağa aynı paketleri gönderir.
//! Bilinçli farklar (hepsi testlidir, bkz. `tests/engine.rs`):
//!
//!  * Desync adımları arasındaki bekleme olay döngüsünü DURDURMAZ. C sürümünde her
//!    `--disorder` / `--fake` adımı bütün bağlantıları birkaç ms uyutuyordu.
//!  * İlk yanıttan önce gelen üçüncü ve sonraki istemci parçaları kaybolmaz.
//!  * Tanıtıcı sınırı (EMFILE) motoru kapatmaz; kabul kısa süre ertelenir.
//!  * Yavaş alan adı çözümü diğer bağlantıları bekletmez.
//!  * Birkaç parça hâlinde gelen ClientHello önce birleştirilir, yöntem tamamına uygulanır.
//!  * `--low-latency`: büyük aktarımlar hattı doldurup ping'i yükseltmez (bkz. `pace`).
//!  * `--no-quic`: yalnızca QUIC (UDP 443) düşer; DNS, ses ve oyun UDP'si etkilenmez.
//!  * UDP oturumu tek hedefe bağlanmaz: her paket kendi hedefine gider.

pub mod args;
pub mod desync;
pub mod engine;
pub mod packets;
mod pace;
pub mod sys;

#[cfg(target_os = "android")]
mod android;
