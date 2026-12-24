package net.atom.dpibypass.data

/** Kodu duran ama kullanıcıya sunulmayan özellikler. */
object Features {
    /**
     * Sosyal Erişim (yurt dışı çıkış, rehber, deneyler). İstenen düzeye gelene kadar kapalı:
     * dock'ta, sayfalarda ve VPN Tüneli'nde görünmez; daha önce açmış olanlarda da ÇALIŞMAZ
     * (kapatacak yer kalmadığı için arka planda sürmemeli). Kayıtlı sunucu, platform ve
     * tercihler silinmez: `true` yapılınca kaldığı yerden döner.
     */
    const val SOCIAL_ACCESS = false
}
