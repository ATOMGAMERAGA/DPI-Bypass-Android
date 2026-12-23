package net.atom.dpibypass.diagnostics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import net.atom.dpibypass.isp.Transport
import java.net.InetSocketAddress
import java.net.Socket

/** Denetimin tek satırı. */
data class HealthItem(val title: String, val ok: Boolean, val detail: String)

/**
 * "Bir sorun mu var?" denetimi: ağ → internet → DNS → engelli siteler. İlk bozuk
 * halka sorunun yeridir; sonrakiler ondan etkilendiği için ayrıca yorumlanmaz.
 */
class HealthCheck(
    private val transport: () -> Transport,
    private val reachable: (host: String) -> Boolean = ::tcp,
    private val resolve: (String) -> List<String>,
    /** Açık tünelin motorundan TLS el sıkışması (ms); tünel kapalıysa null. */
    private val throughEngine: ((ip: String, host: String) -> Long?)?,
    private val hosts: List<String>,
) {
    suspend fun run(): List<HealthItem> = withContext(Dispatchers.IO) {
        val items = mutableListOf<HealthItem>()
        val network = transport()
        items += HealthItem("Ağ", network != Transport.Unknown, if (network != Transport.Unknown) network.displayName else "Wi-Fi ve mobil veri kapalı")
        if (!items.last().ok) return@withContext items

        val internet = listOf("1.1.1.1", "8.8.8.8", "9.9.9.9").any(reachable)
        items += HealthItem("İnternet", internet, if (internet) "Erişim var" else "Ağa bağlısın ama internet yok")
        if (!internet) return@withContext items

        val ips = coroutineScope { hosts.map { h -> async { h to resolve(h).firstOrNull() } }.awaitAll() }
        val solved = ips.count { it.second != null }
        items += HealthItem("DNS", solved == hosts.size, if (solved == hosts.size) "Adresler doğru çözülüyor" else "${hosts.size - solved} adres çözülemedi")
        if (solved == 0) return@withContext items

        if (throughEngine == null) {
            items += HealthItem("Engelli siteler", false, "Koruma kapalı; önce bağlan")
        } else {
            val times = coroutineScope {
                ips.mapNotNull { (h, ip) -> ip?.let { async { throughEngine.invoke(it, h) } } }.awaitAll()
            }
            val open = times.count { it != null }
            items += HealthItem("Engelli siteler", open == times.size, "${times.size} siteden $open tanesi açılıyor")
        }
        items
    }

    companion object {
        /** Denetimin sonunda gösterilen tek cümlelik öneri. */
        fun advice(items: List<HealthItem>): String = when (items.firstOrNull { !it.ok }?.title) {
            null -> "Her şey yolunda görünüyor. Bir uygulama yine de açılmıyorsa onu kapatıp yeniden aç."
            "Ağ" -> "Wi-Fi'ı ya da mobil veriyi aç."
            "İnternet" -> "Sorun uygulamada değil, ağda. Modemi yeniden başlat ya da mobil veriye geç."
            "DNS" -> "Ayarlar'dan başka bir DNS sağlayıcı seç."
            else -> if (items.last().detail.startsWith("Koruma")) "Bağlanıp yeniden denetle." else "Aşağıdan yöntemi yeniden tarat."
        }

        private fun tcp(host: String): Boolean = runCatching {
            Socket().use { it.connect(InetSocketAddress(host, 443), 2500) }
        }.isSuccess
    }
}
