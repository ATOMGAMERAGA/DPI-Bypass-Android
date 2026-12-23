package net.atom.dpibypass.diagnostics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.atom.dpibypass.util.Http
import okhttp3.Call
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class SpeedResult(
    val step: Step = Step.Ping,
    /** Hat boşken ping (ms). */
    val ping: Int? = null,
    val downMbps: Double? = null,
    /** İndirme sürerken ping: oyunda/görüşmede hissedilen değer budur. */
    val pingDown: Int? = null,
    val upMbps: Double? = null,
    val pingUp: Int? = null,
) {
    enum class Step { Ping, Download, Upload, Done, Failed }
}

/**
 * Hız ve ping ölçümü. Tünel açıkken aktarımlar motorun içinden geçer; yani
 * "DPI Bypass internetimi yavaşlatıyor mu" sorusu tahminle değil ölçümle yanıtlanır.
 * Aktarım [limitDown] / [limitUp] baytı ya da [seconds] saniyeyi aşmaz.
 */
class SpeedTest(
    private val proxyPort: Int?,
    private val base: String = "https://speed.cloudflare.com",
    private val pingTarget: InetSocketAddress = InetSocketAddress("1.1.1.1", 443),
    private val limitDown: Long = 30_000_000,
    private val limitUp: Long = 15_000_000,
    private val seconds: Int = 6,
) {
    private val client: OkHttpClient = Http.base.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).writeTimeout(5, TimeUnit.SECONDS)
        .apply { proxyPort?.let { proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", it))) } }
        .build()

    suspend fun run(onStep: (SpeedResult) -> Unit): SpeedResult = withContext(Dispatchers.IO) {
        var r = SpeedResult()
        fun publish(next: SpeedResult) { r = next; onStep(next) }
        publish(r)
        val idle = List(IDLE_PINGS) { pingOnce().also { delay(60) } }
        publish(r.copy(step = SpeedResult.Step.Download, ping = median(idle.filterNotNull())))
        val down = transfer(limitDown) { moved, open -> download(moved, open) }
        publish(r.copy(step = SpeedResult.Step.Upload, downMbps = down?.first, pingDown = down?.second))
        val up = transfer(limitUp) { moved, open -> upload(moved, open) }
        val ok = down != null || up != null
        publish(r.copy(step = if (ok) SpeedResult.Step.Done else SpeedResult.Step.Failed, upMbps = up?.first, pingUp = up?.second))
        r
    }

    /** Hedefe TCP bağlantısının kurulma süresi (bir gidiş-dönüş). */
    private fun pingOnce(): Int? = try {
        Socket().use { s ->
            val from = System.nanoTime()
            s.connect(pingTarget, 2000)
            ((System.nanoTime() - from) / 1_000_000).toInt()
        }
    } catch (e: IOException) {
        null
    }

    /** @return (Mbit/s, yük altında ortanca ping); hiç veri taşınamadıysa null. */
    private suspend fun transfer(limit: Long, call: (AtomicLong, AtomicBoolean) -> Call): Pair<Double, Int?>? = coroutineScope {
        val moved = AtomicLong()
        val open = AtomicBoolean(true)
        val calls = CopyOnWriteArrayList<Call>()
        val pings = CopyOnWriteArrayList<Int>()
        val streams = List(STREAMS) {
            async {
                while (open.get() && moved.get() < limit) {
                    val c = call(moved, open).also(calls::add)
                    val ok = try {
                        c.execute().use { r ->
                            r.body?.source()?.let { source ->
                                val sink = ByteArray(64 * 1024)
                                while (open.get() && moved.get() < limit) {
                                    val n = source.read(sink)
                                    if (n < 0) break
                                    if (c.request().method == "GET") moved.addAndGet(n.toLong())
                                }
                            }
                            r.isSuccessful
                        }
                    } catch (e: IOException) {
                        false
                    }
                    if (!ok) break
                }
            }
        }
        val pinger = launch {
            delay(WARMUP_MS)
            while (isActive) {
                pingOnce()?.let(pings::add)
                delay(150)
            }
        }
        // Bağlantı kurulumu ve TCP'nin hızlanması ölçüme katılmaz.
        val started = System.nanoTime()
        var fromBytes = 0L
        var from = started
        while ((System.nanoTime() - started) / 1e9 < seconds && moved.get() < limit && streams.any { it.isActive }) {
            delay(50)
            if (from == started && System.nanoTime() - started >= WARMUP_MS * 1_000_000) {
                from = System.nanoTime()
                fromBytes = moved.get()
            }
        }
        val elapsed = (System.nanoTime() - from) / 1e9
        val bytes = moved.get()
        open.set(false)
        pinger.cancel()
        calls.forEach(Call::cancel)
        streams.awaitAll()
        if (bytes == 0L || elapsed <= 0) null else (bytes - fromBytes) * 8 / 1e6 / elapsed to median(pings)
    }

    private fun download(moved: AtomicLong, open: AtomicBoolean): Call =
        client.newCall(Request.Builder().url("$base/__down?bytes=$CHUNK").build())

    private fun upload(moved: AtomicLong, open: AtomicBoolean): Call {
        val body = object : RequestBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength() = CHUNK
            override fun writeTo(sink: BufferedSink) {
                val block = ByteArray(32 * 1024)
                var left = CHUNK
                while (left > 0) {
                    if (!open.get()) throw IOException("bitti")
                    val n = minOf(left, block.size.toLong()).toInt()
                    sink.write(block, 0, n)
                    sink.flush()
                    left -= n
                    moved.addAndGet(n.toLong())
                }
            }
        }
        return client.newCall(Request.Builder().url("$base/__up").post(body).build())
    }

    companion object {
        private const val STREAMS = 3
        private const val IDLE_PINGS = 6
        private const val CHUNK = 10_000_000L
        private const val WARMUP_MS = 700L

        fun median(values: List<Int>): Int? = values.sorted().let { it.getOrNull((it.size - 1) / 2) }

        /** Ping'in yük altında ne kadar arttığının tek cümlelik yorumu. */
        fun verdict(r: SpeedResult): String {
            val idle = r.ping ?: return "Ping ölçülemedi."
            val loaded = listOfNotNull(r.pingDown, r.pingUp).maxOrNull() ?: return "Yük altındaki ping ölçülemedi."
            return when {
                loaded - idle < 40 -> "Hat doluyken de ping düşük. Oyun ve görüşme için iyi."
                loaded - idle < 120 -> "Büyük indirmede ping biraz artıyor. Oyunda hafif takılma olabilir."
                else -> "Hat dolunca ping çok artıyor. \"Düşük ping\" ayarı bunu azaltır."
            }
        }
    }
}
