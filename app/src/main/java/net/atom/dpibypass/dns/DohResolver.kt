package net.atom.dpibypass.dns

import android.util.Log
import net.atom.dpibypass.data.Settings
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * DNS-over-HTTPS (DoH) sağlayıcıları.
 *
 * KRİTİK: Türk Telekom, Turkcell/Superonline ve Vodafone düz DNS'i ele geçiriyor
 * (hijack). Bu yüzden çoğu "Discord açılmıyor" durumunun asıl sebebi DPI değil
 * DNS'tir. DoH sunucusuna **doğrudan IP ile** bağlanırız (bootstrap); böylece
 * hijack edilen sistem DNS'ine bağımlı kalmayız. IP literaline yapılan TLS'te
 * SNI gönderilmediği için DPI SNI-filtreleyemez.
 */
enum class DohProvider(
    val displayName: String,
    val url: String,
    /**
     * Aynı sağlayıcının DÜZ DNS adresleri. Tünel kurulurken uygulamalara bunlar
     * verilir (`VpnService.Builder.addDnsServer`).
     *
     * İki adres verilir çünkü tek adres yazıldığında o sunucuya erişilemediği anda
     * Android bir sonraki DNS'e — yani ağın kendi (ele geçirilmiş) sunucusuna —
     * düşer. İkinci adres aynı sağlayıcıdan olduğu için seçim korunur.
     *
     * Eskiden bu liste yoktu; adres DoH URL'inden ayrıştırılıyordu ve URL'de
     * ana bilgisayar adı (IP değil) geçtiği anda sessizce 1.1.1.1'e düşülüyordu.
     * Kullanıcının "seçtiğim DNS etki etmiyor" demesinin sebeplerinden biri buydu.
     */
    val dnsServers: List<String>,
) {
    Cloudflare(
        "Cloudflare",
        "https://1.1.1.1/dns-query",
        listOf("1.1.1.1", "1.0.0.1"),
    ),

    // AdGuard'ın filtresiz çifti. (Eskiden bu girdiye 94.140.14.14 yazılıydı; o
    // adres AdGuard'ın REKLAM ENGELLEYEN çiftidir — etiket ile davranış
    // birbirini tutmuyordu.)
    AdGuard(
        "AdGuard (filtresiz)",
        "https://94.140.14.140/dns-query",
        listOf("94.140.14.140", "94.140.14.141"),
    ),

    AdGuardAds(
        "AdGuard (reklam engelli)",
        "https://94.140.14.14/dns-query",
        listOf("94.140.14.14", "94.140.15.15"),
    ),

    Google(
        "Google",
        "https://8.8.8.8/dns-query",
        listOf("8.8.8.8", "8.8.4.4"),
    );

    companion object {
        fun fromName(name: String?): DohProvider =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: Cloudflare
    }
}

/**
 * DoH ile A/AAAA çözümlemesi yapan hafif çözümleyici.
 *
 * Asıl biçim RFC 8484'tür (`?dns=`, ikili ileti): her sağlayıcının `/dns-query` adresi
 * bunu anlar. Eskiden yalnız JSON biçimi (`?name=&type=`) kullanılıyordu; Google,
 * AdGuard ve Quad9 bunu o adreste KABUL ETMEZ. O sağlayıcılardan biri seçiliyken hiçbir
 * hedef çözülemiyor, otomatik yöntem seçimi ölçüm yapmadan listenin ilkine düşüyordu.
 * JSON, yalnız onu destekleyen özel sunucular için yedektir.
 *
 * [bootstrap]: DoH sunucusunun kendi adı (IP yazılmadıysa) buradan çözülür. Boş dönerse
 * telefonun DNS'ine bakılır.
 *
 * [fallbackUrl]: sunucu DoH'a yanıt vermiyorsa sorulacak adres. Özel alana yazılan düz bir
 * IP çoğu zaman yalnız düz DNS konuşur (ISS ya da ev sunucusu); yedek olmadan otomatik
 * yöntem seçimi hiçbir hedefi çözemiyor, ölçüm yapmadan listenin ilkine düşüyordu.
 */
class DohResolver(
    private val endpointUrl: String = DohProvider.Cloudflare.url,
    fallbackUrl: String? = null,
    private val bootstrap: (String) -> List<String> = { emptyList() },
) {
    private val fallback = fallbackUrl?.takeIf { it != endpointUrl }?.let { DohResolver(it) }

    /** Sunucu DoH sorusunu yanıtlayamadı ("böyle bir ad yok" yanıtı buna girmez). */
    @Volatile private var unusable = false

    private val client: OkHttpClient by lazy {
        sharedClient.newBuilder().dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                bootstrap(hostname).filter(DnsPlanner::isIpLiteral)
                    .mapNotNull { runCatching { InetAddress.getByName(it) }.getOrNull() }
                    .ifEmpty { Dns.SYSTEM.lookup(hostname) }
        }).build()
    }

    /**
     * Verilen host için IP adreslerini döndürür (önce A, boşsa AAAA).
     * Ağ/engel durumunda boş liste döner (çağıran karar verir).
     */
    fun resolve(host: String): List<String> {
        if (fallback == null) return resolveType(host, DnsMessage.A).ifEmpty { resolveType(host, DnsMessage.AAAA) }
        for (type in listOf(DnsMessage.A, DnsMessage.AAAA)) {
            if (unusable) break
            resolveType(host, type).ifEmpty { null }?.let { return it }
        }
        return if (unusable) fallback.resolve(host) else emptyList()
    }

    private fun resolveType(host: String, type: Int): List<String> = try {
        val base = endpointUrl.toHttpUrlOrNull()
        val query = DnsMessage.query(host, type)
        if (base == null || query == null) emptyList() else wire(base, query, type) ?: json(base, host, type)
    } catch (e: Exception) {
        unusable = true
        Log.w(TAG, "DoH çözümleme başarısız ($host): ${e.message}")
        emptyList()
    }

    /** @return adresler; sunucu ikili biçimi desteklemiyorsa null. */
    private fun wire(base: HttpUrl, query: ByteArray, type: Int): List<String>? {
        val dns = query.toByteString().base64Url().trimEnd('=')
        return get(base.newBuilder().addQueryParameter("dns", dns).build(), WIRE) { response ->
            val body = response.body
            if (!response.isSuccessful || body?.contentType()?.toString()?.startsWith(WIRE) != true) null
            else DnsMessage.addresses(body.bytes(), type)
        }
    }

    private fun json(base: HttpUrl, host: String, type: Int): List<String> {
        val url = base.newBuilder().addQueryParameter("name", host).addQueryParameter("type", type.toString()).build()
        return get(url, "application/dns-json") { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val answers = JSONObject(response.body?.string().orEmpty()).optJSONArray("Answer") ?: return@get emptyList()
            (0 until answers.length()).map(answers::getJSONObject)
                .filter { it.optInt("type") == type }
                .map { it.optString("data") }.filter { it.isNotBlank() }
        }
    }

    private fun <T> get(url: HttpUrl, accept: String, read: (Response) -> T): T =
        client.newCall(Request.Builder().url(url).header("Accept", accept).build()).execute().use(read)

    companion object {
        private const val TAG = "DohResolver"
        private const val WIRE = "application/dns-message"

        /**
         * Ayarlardaki DNS ile çözer. Özel alana sunucu ADI yazıldıysa o ad, seçili
         * sağlayıcının DoH'undan çözülür; telefonun (ele geçirilmiş olabilecek) DNS'inden değil.
         */
        fun of(settings: Settings): DohResolver {
            val provider by lazy { DohResolver(settings.dohProvider.url) }
            return DohResolver(settings.effectiveDohUrl(), settings.dohProvider.url) { host -> provider.resolve(host) }
        }

        /** Tüm çözümleyiciler bağlantıları paylaşır: aynı DoH sunucusuna tekrar TLS kurulmaz. */
        private val sharedClient: OkHttpClient by lazy {
            net.atom.dpibypass.util.Http.base.newBuilder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(4, TimeUnit.SECONDS)
                .callTimeout(6, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }
}
