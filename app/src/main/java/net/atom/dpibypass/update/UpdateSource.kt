package net.atom.dpibypass.update

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import net.atom.dpibypass.data.ConnectionState
import net.atom.dpibypass.util.Http
import net.atom.dpibypass.vpn.DpiVpnService
import net.atom.dpibypass.vpn.VpnState
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** Yeni sürümü sorar ve APK'yı indirir. Adresler testte yerel sunucuya çevrilir. */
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

    /** [target] ancak dosya eksiksiz ve özeti doğruysa oluşur. */
    suspend fun download(release: Release, target: File, progress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val part = File(target.path + ".part")
        target.parentFile?.mkdirs()
        try {
            firstWorking { client -> fetch(client, release, part, progress) }
            if (!part.renameTo(target)) throw IOException("Dosya yazılamadı")
        } finally {
            part.delete()
        }
    }

    private suspend fun fetch(client: OkHttpClient, release: Release, part: File, progress: (Float) -> Unit) {
        client.newCall(Request.Builder().url(release.apkUrl).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val body = r.body!!
            val total = body.contentLength().takeIf { it > 0 } ?: release.sizeBytes
            val hash = MessageDigest.getInstance("SHA-256")
            var done = 0L
            part.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                val input = body.byteStream()
                while (true) {
                    coroutineContext.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    hash.update(buffer, 0, n)
                    done += n
                    if (total > 0) progress((done.toFloat() / total).coerceIn(0f, 1f))
                }
            }
            if (release.sizeBytes > 0 && done != release.sizeBytes) throw IOException("Dosya eksik indi")
            val digest = hash.digest().joinToString("") { "%02x".format(it) }
            if (release.sha256 != null && digest != release.sha256) throw IOException("Dosya bozuk indi")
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
            val engine = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", DpiVpnService.PROXY_PORT))
            return listOf(direct, direct.newBuilder().proxy(engine).build())
        }
    }
}
