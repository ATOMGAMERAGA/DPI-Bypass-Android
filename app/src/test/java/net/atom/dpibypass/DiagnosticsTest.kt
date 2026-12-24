package net.atom.dpibypass

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import net.atom.dpibypass.data.ConnectionState
import net.atom.dpibypass.data.Settings
import net.atom.dpibypass.diagnostics.*
import net.atom.dpibypass.isp.Transport
import net.atom.dpibypass.strategy.*
import net.atom.dpibypass.ui.help.report
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class DiagnosticsTest {
    private fun check(t: Transport = Transport.WiFi, net: Boolean = true, dns: Boolean = true, engine: ((String, String) -> Long?)? = { _, _ -> 20L }) =
        runBlocking { HealthCheck({ t }, { net }, { if (dns) listOf("1.2.3.4") else emptyList() }, engine, listOf("a", "b")).run() }

    @Test fun firstBrokenLinkDecidesTheAdvice() {
        assertTrue(check().all { it.ok })
        assertEquals(1, check(t = Transport.Unknown).size)
        assertEquals("İnternet", check(net = false).last().title)
        assertTrue("DNS" in HealthCheck.advice(check(dns = false)))
        assertTrue("Bağlan" in HealthCheck.advice(check(engine = null)))
        val half = check(engine = { _, h -> if (h == "a") 5L else null })
        assertEquals("2 siteden 1 tanesi açılıyor", half.last().detail)
        assertTrue("tarat" in HealthCheck.advice(half))
    }

    private fun result(id: String, ok: Int, ms: Long) = StrategyTestResult(StrategyPool.byId(id)!!, StrategyTestResult.State.Success, ok, 2, ms)

    @Test fun finalsPreferTheReliableOne() = runBlocking {
        // P2 ilk turda şans eseri en hızlı; sonra düşüyor.
        val first = listOf(result("P1", 2, 40), result("P2", 2, 10), result("P3", 1, 5))
        val calls = mutableListOf<String>()
        val finals = StrategyScore.confirm(first) { s ->
            calls += s.id
            if (s.id == "P2") result("P2", 0, 10).copy(latencyMs = null) else result("P1", 2, 60)
        }
        assertEquals(listOf("P2", "P1", "P2", "P1"), calls)
        val best = finals.fold(null as StrategyTestResult?) { b, r -> if (StrategyScore.isBetter(r, b)) r else b }!!
        assertEquals("P1", best.strategy.id)
        assertEquals(60L, best.latencyMs)
        // Süre bittiyse ölçülmez, ilk tur geçerli kalır.
        assertEquals(10L, StrategyScore.confirm(first, timeLeft = { false }) { error("ölçülmemeli") }.first().latencyMs)
        assertTrue(StrategyScore.confirm(listOf(result("P1", 0, 1))) { error("ölçülmemeli") }.isEmpty())
    }

    @Test fun speedTestMeasuresBothDirections() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                if (request.path!!.startsWith("/__down")) MockResponse().setBody(Buffer().write(ByteArray(10_000_000)))
                    .throttleBody(500_000, 100, TimeUnit.MILLISECONDS)
                else MockResponse()
        }
        server.start()
        try {
            val steps = mutableListOf<SpeedResult.Step>()
            val r = SpeedTest(null, server.url("/").toString().trimEnd('/'), InetSocketAddress("127.0.0.1", server.port), seconds = 2)
                .run { steps += it.step }
            assertEquals(SpeedResult.Step.entries.dropLast(1), steps)
            // 3 akış × 5 MB/s = 120 Mbit/s; CI yavaş olabilir diye geniş aralık.
            assertTrue("${r.downMbps}", r.downMbps!! in 40.0..160.0)
            assertTrue("${r.upMbps}", r.upMbps!! > 1)
            assertNotNull(r.ping)
            assertNotNull(r.pingDown)
        } finally {
            server.shutdown()
        }
    }

    @Test fun speedTestReportsAnUnreachableServer() = runBlocking {
        val r = SpeedTest(null, "http://127.0.0.1:1", InetSocketAddress("127.0.0.1", 1), seconds = 1).run { }
        assertEquals(SpeedResult.Step.Failed, r.step)
        assertNull(r.ping)
    }

    @Test fun verdicts() {
        fun v(idle: Int, loaded: Int) = SpeedTest.verdict(SpeedResult(ping = idle, pingDown = loaded))
        assertTrue("iyi" in v(30, 45)); assertTrue("biraz" in v(30, 120)); assertTrue("çok" in v(30, 400))
    }

    @Test fun sharedReportHasNoSecrets() {
        val s = Settings(exitServer = "socks5://user:SIFRE@203.0.113.7:1080", exitEnabled = true, vpnConfig = "PrivateKey=GIZLI",
            customDohUrl = "https://ozel.example/dns", selectedApps = setOf("com.banka"), extraBlockedHosts = "gizli.example")
        val text = report(s, ConnectionState.Connected, "Ev · P1", null, null)
        for (secret in listOf("203.0.113.7", "SIFRE", "GIZLI", "ozel.example", "com.banka", "gizli.example")) assertFalse(secret, secret in text)
        assertTrue("P1" in text)
    }
}
