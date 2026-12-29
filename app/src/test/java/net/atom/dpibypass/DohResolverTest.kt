package net.atom.dpibypass

import net.atom.dpibypass.dns.DnsMessage
import net.atom.dpibypass.dns.DohResolver
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import okio.ByteString.Companion.decodeBase64
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class DohResolverTest {
    private val server = MockWebServer()
    @After fun stop() = server.shutdown()

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /** Sorguyu yanıtlar: önce CNAME, sonra [ips]; adlar sıkıştırma göstergesiyle yazılır. */
    private fun answer(query: ByteArray, vararg ips: ByteArray): ByteArray {
        val out = query.copyOf()
        out[2] = 0x81.toByte(); out[3] = 0x80.toByte(); out[7] = (ips.size + 1).toByte()
        val type = query[query.size - 3]
        val cname = bytes(0xc0, 12, 0, 5, 0, 1, 0, 0, 0, 60, 0, 4, 1, 'x'.code, 0xc0, 12)
        return ips.fold(out + cname) { all, ip ->
            all + bytes(0xc0, 12, 0, type.toInt(), 0, 1, 0, 0, 0, 60, 0, ip.size) + ip
        }
    }

    private fun serve(handler: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = handler(request) }
        server.start()
    }

    private fun query(r: RecordedRequest): ByteArray? = r.requestUrl!!.queryParameter("dns")?.decodeBase64()?.toByteArray()
    private fun wire(body: ByteArray) = MockResponse().setHeader("Content-Type", "application/dns-message").setBody(Buffer().write(body))

    /** Google, AdGuard ve Quad9 gibi: `/dns-query` yalnız ikili biçimi anlar. */
    @Test fun worksWithServersThatOnlySpeakTheStandardFormat() {
        serve { r ->
            val q = query(r) ?: return@serve MockResponse().setResponseCode(400)
            assertEquals("application/dns-message", r.getHeader("Accept"))
            wire(answer(q, bytes(162, 159, 128, 233), bytes(162, 159, 129, 233)))
        }
        assertEquals(listOf("162.159.128.233", "162.159.129.233"), DohResolver(server.url("/dns-query").toString()).resolve("discord.com"))
    }

    @Test fun fallsBackToIpv6Answers() {
        serve { r ->
            val q = query(r)!!
            if (q[q.size - 3].toInt() == DnsMessage.A) wire(answer(q)) else wire(answer(q, ByteArray(16).also { it[0] = 0x20; it[15] = 1 }))
        }
        assertEquals(listOf("2000:0:0:0:0:0:0:1"), DohResolver(server.url("/dns-query").toString()).resolve("a.example"))
    }

    @Test fun stillWorksWithJsonOnlyServers() {
        serve { r ->
            if (query(r) != null) MockResponse().setResponseCode(400)
            else MockResponse().setBody("""{"Answer":[{"type":5,"data":"x."},{"type":1,"data":"1.2.3.4"}]}""")
        }
        assertEquals(listOf("1.2.3.4"), DohResolver(server.url("/resolve").toString()).resolve("a.example"))
    }

    /** Sunucunun kendi adı, telefonun (ele geçirilmiş olabilecek) DNS'ine sorulmaz. */
    @Test fun serverNameComesFromBootstrap() {
        serve { r -> wire(answer(query(r)!!, bytes(9, 9, 9, 9))) }
        val asked = mutableListOf<String>()
        val url = server.url("/dns-query").newBuilder().host("dns.kendi-sunucum.invalid").build().toString()
        val ips = DohResolver(url) { asked += it; listOf("127.0.0.1") }.resolve("a.example")
        assertEquals(listOf("9.9.9.9"), ips)
        assertEquals("dns.kendi-sunucum.invalid", asked.first())
    }

    /** Özel alana yazılan IP yalnız düz DNS konuşuyorsa uygulamanın sorguları yedeğe gider. */
    @Test fun fallsBackWhenTheServerDoesNotSpeakDoh() {
        serve { r ->
            if (r.path!!.startsWith("/yok")) MockResponse().setResponseCode(404)
            else wire(answer(query(r)!!, bytes(1, 2, 3, 4)))
        }
        val doh = DohResolver(server.url("/yok").toString(), server.url("/dns-query").toString())
        assertEquals(listOf("1.2.3.4"), doh.resolve("a.example"))
        val asked = server.requestCount
        assertEquals(listOf("1.2.3.4"), doh.resolve("b.example"))
        assertEquals("Çalışmayan sunucu her ad için yeniden denenmez", asked + 1, server.requestCount)
    }

    /** "Böyle bir ad yok" geçerli bir yanıttır; seçilen sunucunun kararı yedekle ezilmez. */
    @Test fun emptyAnswersAreNotReplacedByTheFallback() {
        serve { r -> if (r.path!!.startsWith("/yedek")) wire(answer(query(r)!!, bytes(1, 2, 3, 4))) else wire(answer(query(r)!!)) }
        val doh = DohResolver(server.url("/dns-query").toString(), server.url("/yedek").toString())
        assertTrue(doh.resolve("a.example").isEmpty())
    }

    @Test fun errorsGiveAnEmptyListNotACrash() {
        serve { MockResponse().setHeader("Content-Type", "application/dns-message").setBody("bozuk") }
        val doh = DohResolver(server.url("/dns-query").toString())
        assertTrue(doh.resolve("a.example").isEmpty())
        assertTrue(doh.resolve("").isEmpty())
        assertTrue(doh.resolve("a..b").isEmpty())
        assertTrue(DohResolver("adres değil").resolve("a.example").isEmpty())
    }

    @Test fun buildsTheQuestion() {
        val expected = bytes(0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 1, 'a'.code, 2, 'b'.code, 'c'.code, 0, 0, 1, 0, 1)
        assertArrayEquals(expected, DnsMessage.query("a.bc.", DnsMessage.A))
        assertNull(DnsMessage.query("a".repeat(64) + ".com", DnsMessage.A))
    }

    @Test fun survivesBrokenMessages() {
        val good = answer(DnsMessage.query("cdn.discordapp.com", DnsMessage.A)!!, bytes(1, 2, 3, 4))
        assertEquals(listOf("1.2.3.4"), DnsMessage.addresses(good, DnsMessage.A))
        val random = Random(1)
        repeat(50_000) {
            val m = good.copyOf(random.nextInt(good.size + 1))
            repeat(random.nextInt(5)) { if (m.isNotEmpty()) m[random.nextInt(m.size)] = random.nextInt().toByte() }
            DnsMessage.addresses(m, if (random.nextBoolean()) DnsMessage.A else DnsMessage.AAAA)
        }
    }
}
