//! Linux soket çağrılarının ince sarmalayıcıları.

use libc::{c_int, c_void, socklen_t};
use std::io::{Error, Result};
use std::mem::{size_of, zeroed};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};

pub fn cvt(ret: c_int) -> Result<c_int> {
    if ret < 0 { Err(Error::last_os_error()) } else { Ok(ret) }
}

pub fn cvt_len(ret: libc::ssize_t) -> Result<usize> {
    if ret < 0 { Err(Error::last_os_error()) } else { Ok(ret as usize) }
}

pub fn errno(e: &Error) -> i32 {
    e.raw_os_error().unwrap_or(libc::EIO)
}

pub fn would_block(e: &Error) -> bool {
    matches!(errno(e), libc::EAGAIN | libc::EINTR)
}

pub fn set_opt<T>(fd: RawFd, level: c_int, name: c_int, value: &T) -> Result<()> {
    // SAFETY: `value` çağrı boyunca geçerlidir ve boyu tipinden gelir.
    cvt(unsafe { libc::setsockopt(fd, level, name, value as *const T as *const c_void, size_of::<T>() as socklen_t) }).map(drop)
}

pub fn set_opt_bytes(fd: RawFd, level: c_int, name: c_int, value: &[u8]) -> Result<()> {
    // SAFETY: dilim çağrı boyunca geçerlidir.
    cvt(unsafe { libc::setsockopt(fd, level, name, value.as_ptr().cast(), value.len() as socklen_t) }).map(drop)
}

pub fn socket(family: c_int, kind: c_int) -> Result<OwnedFd> {
    // SAFETY: dönen tanıtıcının tek sahibi biziz.
    unsafe {
        let fd = cvt(libc::socket(family, kind | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC, 0))?;
        Ok(OwnedFd::from_raw_fd(fd))
    }
}

/// Ayrıcalık istemeyen ICMP yankı soketi (`net.ipv4.ping_group_range`).
pub fn ping_socket() -> Result<OwnedFd> {
    // SAFETY: dönen tanıtıcının tek sahibi biziz.
    unsafe {
        let kind = libc::SOCK_DGRAM | libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC;
        Ok(OwnedFd::from_raw_fd(cvt(libc::socket(libc::AF_INET, kind, libc::IPPROTO_ICMP))?))
    }
}

/// `sockaddr` yazımı.
pub fn to_raw(addr: &SocketAddr) -> (libc::sockaddr_storage, socklen_t) {
    // SAFETY: sockaddr_storage her aileyi hizalı biçimde taşır; tümü sıfır geçerlidir.
    unsafe {
        let mut ss: libc::sockaddr_storage = zeroed();
        let len = match addr {
            SocketAddr::V4(a) => {
                let s = &mut *(&mut ss as *mut _ as *mut libc::sockaddr_in);
                s.sin_family = libc::AF_INET as _;
                s.sin_port = a.port().to_be();
                s.sin_addr.s_addr = u32::from_ne_bytes(a.ip().octets());
                size_of::<libc::sockaddr_in>()
            }
            SocketAddr::V6(a) => {
                let s = &mut *(&mut ss as *mut _ as *mut libc::sockaddr_in6);
                s.sin6_family = libc::AF_INET6 as _;
                s.sin6_port = a.port().to_be();
                s.sin6_addr.s6_addr = a.ip().octets();
                s.sin6_scope_id = a.scope_id();
                size_of::<libc::sockaddr_in6>()
            }
        };
        (ss, len as socklen_t)
    }
}

/// # Safety
/// `sa`, ailesine uygun ve geçerli bir adresi göstermelidir.
pub unsafe fn from_raw(sa: *const libc::sockaddr) -> Option<SocketAddr> {
    match (*sa).sa_family as c_int {
        libc::AF_INET => {
            let s = &*(sa as *const libc::sockaddr_in);
            Some(SocketAddr::new(Ipv4Addr::from(s.sin_addr.s_addr.to_ne_bytes()).into(), u16::from_be(s.sin_port)))
        }
        libc::AF_INET6 => {
            let s = &*(sa as *const libc::sockaddr_in6);
            Some(SocketAddr::new(Ipv6Addr::from(s.sin6_addr.s6_addr).into(), u16::from_be(s.sin6_port)))
        }
        _ => None,
    }
}

pub fn bind(fd: RawFd, addr: &SocketAddr) -> Result<()> {
    let (ss, len) = to_raw(addr);
    // SAFETY: `ss` ilk `len` baytı dolu bir adrestir.
    cvt(unsafe { libc::bind(fd, &ss as *const _ as *const _, len) }).map(drop)
}

pub fn connect(fd: RawFd, addr: &SocketAddr) -> Result<()> {
    let (ss, len) = to_raw(addr);
    // SAFETY: bkz. bind.
    cvt(unsafe { libc::connect(fd, &ss as *const _ as *const _, len) }).map(drop)
}

type NameFn = unsafe extern "C" fn(c_int, *mut libc::sockaddr, *mut socklen_t) -> c_int;

fn name_of(fd: RawFd, f: NameFn) -> Result<SocketAddr> {
    // SAFETY: tampon her aileyi alacak boydadır.
    unsafe {
        let mut ss: libc::sockaddr_storage = zeroed();
        let mut len = size_of::<libc::sockaddr_storage>() as socklen_t;
        cvt(f(fd, &mut ss as *mut _ as *mut _, &mut len))?;
        from_raw(&ss as *const _ as *const _).ok_or_else(|| Error::from_raw_os_error(libc::EAFNOSUPPORT))
    }
}

pub fn local_addr(fd: RawFd) -> Result<SocketAddr> {
    name_of(fd, libc::getsockname)
}

pub fn peer_addr(fd: RawFd) -> Result<SocketAddr> {
    name_of(fd, libc::getpeername)
}

pub fn accept(fd: RawFd) -> Result<(OwnedFd, SocketAddr)> {
    // SAFETY: bkz. name_of; dönen tanıtıcının sahibi biziz.
    unsafe {
        let mut ss: libc::sockaddr_storage = zeroed();
        let mut len = size_of::<libc::sockaddr_storage>() as socklen_t;
        let c = cvt(libc::accept4(fd, &mut ss as *mut _ as *mut _, &mut len, libc::SOCK_NONBLOCK | libc::SOCK_CLOEXEC))?;
        let c = OwnedFd::from_raw_fd(c);
        let addr = from_raw(&ss as *const _ as *const _).ok_or_else(|| Error::from_raw_os_error(libc::EAFNOSUPPORT))?;
        Ok((c, addr))
    }
}

pub fn send(fd: RawFd, data: &[u8], flags: c_int) -> Result<usize> {
    // SAFETY: dilim geçerli.
    cvt_len(unsafe { libc::send(fd, data.as_ptr().cast(), data.len(), flags | libc::MSG_NOSIGNAL) })
}

/// Bağlanmamış soketten tek pakete özel hedefle gönderim.
pub fn send_to(fd: RawFd, data: &[u8], addr: &SocketAddr) -> Result<usize> {
    let (ss, len) = to_raw(addr);
    // SAFETY: dilim ve adres geçerli.
    cvt_len(unsafe { libc::sendto(fd, data.as_ptr().cast(), data.len(), libc::MSG_NOSIGNAL, &ss as *const _ as *const _, len) })
}

pub fn recv(fd: RawFd, buf: &mut [u8]) -> Result<usize> {
    // SAFETY: dilim yazılabilir.
    cvt_len(unsafe { libc::recv(fd, buf.as_mut_ptr().cast(), buf.len(), 0) })
}

pub fn recv_from(fd: RawFd, buf: &mut [u8]) -> Result<(usize, Option<SocketAddr>)> {
    // SAFETY: tamponlar yazılabilir ve boyları doğru.
    unsafe {
        let mut ss: libc::sockaddr_storage = zeroed();
        let mut len = size_of::<libc::sockaddr_storage>() as socklen_t;
        let n = cvt_len(libc::recvfrom(fd, buf.as_mut_ptr().cast(), buf.len(), 0, &mut ss as *mut _ as *mut _, &mut len))?;
        Ok((n, from_raw(&ss as *const _ as *const _)))
    }
}

pub fn take_error(fd: RawFd) -> i32 {
    let mut err: c_int = 0;
    let mut len = size_of::<c_int>() as socklen_t;
    // SAFETY: `err` int boyundadır.
    if unsafe { libc::getsockopt(fd, libc::SOL_SOCKET, libc::SO_ERROR, &mut err as *mut _ as *mut _, &mut len) } < 0 {
        return errno(&Error::last_os_error());
    }
    err
}

/// Adres IPv4 mü (IPv6'ya eşlenmiş `::ffff:a.b.c.d` dahil)?
pub fn is_v4(addr: &SocketAddr) -> bool {
    match addr.ip() {
        IpAddr::V4(_) => true,
        IpAddr::V6(ip) => ip.to_ipv4_mapped().is_some(),
    }
}

/// IPv6 soketinden gönderilecek adres (IPv4 ise eşlenir) ya da tersi.
pub fn map_addr(addr: SocketAddr, v6: bool) -> SocketAddr {
    let ip = match addr.ip() {
        IpAddr::V4(ip) if v6 => IpAddr::V6(ip.to_ipv6_mapped()),
        IpAddr::V6(ip) if !v6 => ip.to_ipv4_mapped().map_or(IpAddr::V6(ip), IpAddr::V4),
        ip => ip,
    };
    SocketAddr::new(ip, addr.port())
}

pub fn set_ttl(fd: RawFd, ttl: i32, v4: bool) -> Result<()> {
    if v4 {
        set_opt(fd, libc::IPPROTO_IP, libc::IP_TTL, &ttl)
    } else {
        set_opt(fd, libc::IPPROTO_IPV6, libc::IPV6_UNICAST_HOPS, &ttl)
    }
}

pub fn default_ttl() -> Result<i32> {
    let s = socket(libc::AF_INET, libc::SOCK_STREAM)?;
    let mut ttl: c_int = 0;
    let mut len = size_of::<c_int>() as socklen_t;
    // SAFETY: `ttl` int boyundadır.
    cvt(unsafe { libc::getsockopt(s.as_raw_fd(), libc::IPPROTO_IP, libc::IP_TTL, &mut ttl as *mut _ as *mut _, &mut len) })?;
    if ttl < 1 { Err(Error::from_raw_os_error(libc::EINVAL)) } else { Ok(ttl) }
}

/// Alan adını çözer (engelleyen çağrı).
pub fn resolve(host: &[u8], kind: c_int, ipv6: bool) -> Option<IpAddr> {
    let name = std::ffi::CString::new(host).ok()?;
    // SAFETY: getaddrinfo sonucu freeaddrinfo ile bırakılır, arada yalnızca okunur.
    unsafe {
        let mut hints: libc::addrinfo = zeroed();
        hints.ai_socktype = kind;
        hints.ai_flags = libc::AI_ADDRCONFIG;
        hints.ai_family = if ipv6 { libc::AF_UNSPEC } else { libc::AF_INET };
        let mut res: *mut libc::addrinfo = std::ptr::null_mut();
        if libc::getaddrinfo(name.as_ptr(), std::ptr::null(), &hints, &mut res) != 0 || res.is_null() {
            return None;
        }
        let ip = from_raw((*res).ai_addr).map(|a| a.ip());
        libc::freeaddrinfo(res);
        ip
    }
}

/// `struct tcp_info`'nun kullanılan alanları; eski çekirdekte bulunmayanlar 0 kalır.
#[derive(Default, Debug)]
pub struct TcpInfo {
    /// Mikrosaniye.
    pub rtt: u32,
    pub rcv_rtt: u32,
    pub min_rtt: u32,
    pub bytes_acked: u64,
    pub bytes_received: u64,
}

pub fn tcp_info(fd: RawFd) -> Option<TcpInfo> {
    let mut raw = [0u8; 256];
    let mut len = raw.len() as socklen_t;
    // SAFETY: çekirdek en fazla `len` bayt yazar.
    cvt(unsafe { libc::getsockopt(fd, libc::IPPROTO_TCP, libc::TCP_INFO, raw.as_mut_ptr().cast(), &mut len) }).ok()?;
    if raw[0] != 1 {
        return None; // TCP_ESTABLISHED değil
    }
    // Yazılmayan kısım sıfırdır: eksik alan 0 okunur.
    let u32_at = |i: usize| u32::from_ne_bytes([raw[i], raw[i + 1], raw[i + 2], raw[i + 3]]);
    let u64_at = |i: usize| u64::from_ne_bytes(raw[i..i + 8].try_into().unwrap_or_default());
    Some(TcpInfo {
        rtt: u32_at(68),
        rcv_rtt: u32_at(92),
        bytes_acked: u64_at(120),
        bytes_received: u64_at(128),
        min_rtt: u32_at(148),
    })
}

/// Çekirdeğe verilmiş ama karşı ucun henüz onaylamadığı bayt (`SIOCOUTQ`).
pub fn unacked(fd: RawFd) -> usize {
    let mut n: c_int = 0;
    // SAFETY: çekirdek tek bir int yazar.
    unsafe { libc::ioctl(fd, libc::TIOCOUTQ as _, &mut n) };
    n.max(0) as usize
}

/// Bağlantının gönderim durumu.
#[derive(Debug, PartialEq, Eq)]
pub enum Unsent {
    /// Kuyruk boş (son parça ağa çıktı) ya da bağlantı artık kurulu değil: beklenecek şey yok.
    Empty,
    Pending,
    /// Çekirdek bilgi vermiyor.
    Unknown,
}

pub fn unsent(fd: RawFd) -> Unsent {
    // linux/tcp.h: tcp_info.tcpi_notsent_bytes (Linux 4.6+; Android 8 daha eski çekirdekle
    // gelebilir, o yüzden dönen boy denetlenir).
    const NOTSENT: usize = 144;
    #[repr(C, align(8))]
    struct Info([u8; 256]);
    let mut info = Info([0; 256]);
    let mut len = 256 as socklen_t;
    // SAFETY: tampon 256 bayttır; çekirdek en fazla `len` bayt yazar.
    let r = unsafe { libc::getsockopt(fd, libc::IPPROTO_TCP, libc::TCP_INFO, info.0.as_mut_ptr().cast(), &mut len) };
    if r < 0 {
        return Unsent::Unknown;
    }
    if info.0[0] != 1 {
        return Unsent::Empty; // TCP_ESTABLISHED değil
    }
    if (len as usize) < NOTSENT + 4 {
        return Unsent::Unknown;
    }
    if info.0[NOTSENT..NOTSENT + 4] == [0; 4] { Unsent::Empty } else { Unsent::Pending }
}

/// SACK taşıyan gelen paketleri düşüren süzgeç (`--drop-sack`).
pub fn drop_sack(fd: RawFd) -> Result<()> {
    let f = |code, jt, jf, k| libc::sock_filter { code, jt, jf, k };
    let mut code = [
        f(0x30, 0, 0, 0x0c),
        f(0x74, 0, 0, 0x04),
        f(0x35, 0, 3, 0x0b),
        f(0x30, 0, 0, 0x22),
        f(0x15, 0, 1, 0x05),
        f(0x06, 0, 0, 0),
        f(0x06, 0, 0, 0x40000),
    ];
    let prog = libc::sock_fprog { len: code.len() as _, filter: code.as_mut_ptr() };
    set_opt(fd, libc::SOL_SOCKET, libc::SO_ATTACH_FILTER, &prog)
}

pub fn detach_filter(fd: RawFd) -> Result<()> {
    set_opt(fd, libc::SOL_SOCKET, libc::SO_DETACH_FILTER, &0i32)
}

/// TCP_MD5SIG: `key_len` 0 ise imza kaldırılır.
pub fn md5sig(fd: RawFd, peer: &SocketAddr, key_len: u16) -> Result<()> {
    #[repr(C)]
    struct Md5Sig {
        addr: libc::sockaddr_storage,
        flags: u8,
        prefix: u8,
        key_len: u16,
        ifindex: u32,
        key: [u8; 80],
    }
    const TCP_MD5SIG: c_int = 14;
    let sig = Md5Sig { addr: to_raw(peer).0, flags: 0, prefix: 0, key_len, ifindex: 0, key: [0; 80] };
    set_opt(fd, libc::IPPROTO_TCP, TCP_MD5SIG, &sig)
}

/// Süreç başına tanıtıcı sınırını izin verilen en yükseğe çeker. ByeDPI ve hev aynı
/// süreçtedir; "tüm uygulamalar" kipinde varsayılan sınır kolayca dolar.
pub fn raise_nofile_limit() -> usize {
    // SAFETY: `rl` geçerli bir rlimit.
    unsafe {
        let mut rl: libc::rlimit = zeroed();
        if libc::getrlimit(libc::RLIMIT_NOFILE, &mut rl) < 0 {
            return 1024;
        }
        let old = rl.rlim_cur;
        if rl.rlim_cur < rl.rlim_max {
            rl.rlim_cur = rl.rlim_max;
            if libc::setrlimit(libc::RLIMIT_NOFILE, &rl) < 0 {
                rl.rlim_cur = old;
            }
        }
        if rl.rlim_cur == libc::RLIM_INFINITY { 65_536 } else { rl.rlim_cur as usize }
    }
}

/// Soketi `--protect-path` yolundaki hizmete SCM_RIGHTS ile gönderip onayını bekler.
pub fn protect(fd: RawFd, path: &str) -> Result<()> {
    use std::io::Read;
    use std::os::unix::net::UnixStream;
    use std::time::Duration;
    let mut s = UnixStream::connect(path)?;
    s.set_read_timeout(Some(Duration::from_secs(1)))?;
    s.set_write_timeout(Some(Duration::from_secs(1)))?;
    // SAFETY: denetim tamponu tek bir int taşıyacak boyda ve hizalıdır.
    unsafe {
        let mut control = [0u64; 8];
        let mut byte = b'1';
        let mut iov = libc::iovec { iov_base: &mut byte as *mut u8 as *mut c_void, iov_len: 1 };
        let mut msg: libc::msghdr = zeroed();
        msg.msg_iov = &mut iov;
        msg.msg_iovlen = 1;
        msg.msg_control = control.as_mut_ptr().cast();
        msg.msg_controllen = libc::CMSG_SPACE(size_of::<c_int>() as u32) as _;
        let c = libc::CMSG_FIRSTHDR(&msg);
        (*c).cmsg_level = libc::SOL_SOCKET;
        (*c).cmsg_type = libc::SCM_RIGHTS;
        (*c).cmsg_len = libc::CMSG_LEN(size_of::<c_int>() as u32) as _;
        std::ptr::write_unaligned(libc::CMSG_DATA(c) as *mut c_int, fd);
        cvt_len(libc::sendmsg(s.as_raw_fd(), &msg, libc::MSG_NOSIGNAL))?;
    }
    s.read_exact(&mut [0u8])
}
