package net.atom.dpibypass.update

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.atom.dpibypass.data.ConnectionState
import net.atom.dpibypass.util.Http
import net.atom.dpibypass.engine.LocalPorts
import net.atom.dpibypass.vpn.VpnState
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** Yeni sürümü sorar. Adresler testte yerel sunucuya çevrilir. */
class UpdateSource(
    private val api: String = "https://api.github.com/repos/${Releases.REPO}/releases?per_page=15",
    private val page: String = Releases.PAGE,
    private val clients: () -> List<OkHttpClient> = ::defaultClients,
) {
    /**
     * Yeni sürüm yoksa null. GitHub'ın API'si IP başına saatte 60 istek verir; mobil
     * operatörlerde aynı IP'yi binlerce kişi paylaştığından sınır sık dolar. O durumda
     * sürüm numarası, sınırı olmayan "son sürüm" sayfasının yönlendirmesinden okunur.
     */
    suspend fun newest(installed: Version): Release? = withContext(Dispatchers.IO) {
        firstWorking { client ->
            client.newCall(Request.Builder().url(api).header("Accept", "application/vnd.github+json").build()).execute().use { r ->
                if (r.isSuccessful) return@firstWorking Releases.newest(r.body!!.string(), installed)
            }
            val direct = client.newBuilder().followRedirects(false).build()
            direct.newCall(Request.Builder().url(page).head().build()).execute().use { r ->
                val tag = r.header("Location")?.substringAfterLast("/tag/", "")?.takeIf { it.isNotEmpty() }
                    ?: throw IOException("HTTP ${r.code}")
                Releases.fromTag(tag)?.takeIf { it.version > installed }
            }
        }
    }

    /** Doğrudan yol çalışmazsa (GitHub engellenmişse) açık tünelin motoru denenir. */
    private suspend fun <T> firstWorking(block: suspend (OkHttpClient) -> T): T {
        var failure: IOException? = null
        for (client in clients()) {
            try {
                return block(client)
            } catch (e: IOException) {
                failure = e
            }
        }
        throw failure ?: IOException("Bağlantı yok")
    }

    private companion object {
        fun defaultClients(): List<OkHttpClient> {
            val direct = Http.base.newBuilder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
            if (VpnState.state.value != ConnectionState.Connected) return listOf(direct)
            val engine = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", LocalPorts.proxy))
            return listOf(direct, direct.newBuilder().proxy(engine).build())
        }
    }
}
