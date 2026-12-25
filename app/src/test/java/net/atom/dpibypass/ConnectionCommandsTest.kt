package net.atom.dpibypass

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import net.atom.dpibypass.data.OperationMode
import net.atom.dpibypass.data.Settings
import net.atom.dpibypass.engine.LocalPorts
import net.atom.dpibypass.vpn.CommandQueue
import net.atom.dpibypass.vpn.EngineChoice
import net.atom.dpibypass.vpn.TunDns
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.random.Random

/** Bağlan / Kes / Duraklat komutlarının sırası ve servisin saf kararları. */
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionCommandsTest {

    /** Servisin yerine geçen model: açılması ve kapanması zaman alan tünel. */
    private class Tunnel(scope: TestScope) {
        val queue = CommandQueue(scope)
        val log = mutableListOf<String>()
        var open = false
        private var half = false

        private suspend fun start() {
            if (open) return
            check(!half) { "yarım kalan kurulum temizlenmeden yeniden başladı" }
            half = true
            delay(500)
            half = false
            open = true
            log += "açık"
        }

        private suspend fun stop() {
            delay(200)
            half = false
            open = false
            log += "kapalı"
        }

        fun connect() { if (!queue.isConnecting) queue.connect { start() } }
        fun disconnect() { queue.stop { stop() } }
        fun reconnect() { queue.connect(replace = true) { stop(); start() } }
    }

    @Test fun quickConnectDisconnectConnectEndsConnected() = runTest {
        val t = Tunnel(this)
        t.connect(); runCurrent()
        t.disconnect(); t.connect()
        advanceUntilIdle()
        assertTrue(t.open)
        assertEquals(listOf("kapalı", "açık"), t.log)
    }

    @Test fun disconnectWhileConnectingEndsDisconnected() = runTest {
        val t = Tunnel(this)
        t.connect(); delay(100)
        t.disconnect(); t.connect(); t.disconnect()
        advanceUntilIdle()
        assertFalse(t.open)
        assertFalse(t.queue.isConnecting)
    }

    @Test fun secondConnectIsIgnoredWhileConnecting() = runTest {
        val t = Tunnel(this)
        repeat(5) { t.connect() }
        advanceUntilIdle()
        assertEquals(listOf("açık"), t.log)
    }

    /** Yarıda kesilen kapatma motoru asılı bırakıyordu ("Proxy zaten çalışıyor"). */
    @Test fun stopIsNeverCutShort() = runTest {
        val queue = CommandQueue(this)
        val cleaned = CompletableDeferred<Unit>()
        val stop = queue.stop { delay(200); cleaned.complete(Unit) }
        runCurrent()
        stop.cancel()
        advanceUntilIdle()
        assertTrue(cleaned.isCompleted)
    }

    /** Ne kadar hızlı ve hangi sırayla basılırsa basılsın son komut kazanır. */
    @Test fun lastCommandWinsForRandomTapping() = runTest {
        val random = Random(7)
        repeat(300) { round ->
            val t = Tunnel(this)
            var expected = false
            repeat(1 + random.nextInt(8)) {
                when (random.nextInt(3)) {
                    0 -> { t.connect(); expected = true }
                    1 -> { t.disconnect(); expected = false }
                    else -> { t.reconnect(); expected = true }
                }
                delay(random.nextLong(0, 700))
            }
            advanceUntilIdle()
            assertEquals("tur $round", expected, t.open)
        }
    }

    // ---- motor seçimi ----

    @Test fun engineChoiceFollowsTheVisibleMode() {
        val s = Settings(operationMode = OperationMode.Manual, selectedStrategyId = "P3", advancedArgs = " --split 2 ")
        assertEquals(EngineChoice.Preset("P3"), EngineChoice.from(s))
        assertEquals(EngineChoice.Custom("--split 2"), EngineChoice.from(s.copy(advancedEnabled = true)))
        assertEquals(EngineChoice.Preset("P3"), EngineChoice.from(s.copy(advancedEnabled = true, advancedArgs = " ")))
        assertEquals(EngineChoice.Auto, EngineChoice.from(s.copy(advancedEnabled = true, operationMode = OperationMode.Auto)))
    }

    // ---- kapılar ----

    @After fun restorePorts() = LocalPorts.choose({ true })

    @Test fun usesAnotherPortWhenTheUsualOneIsTaken() {
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        LocalPorts.choose()
        val usual = LocalPorts.proxy
        ServerSocket(if (usual == LocalPorts.PROXY) usual else 0, 1, loopback).use {
            assertFalse(LocalPorts.isFree(it.localPort))
            LocalPorts.choose()
            assertNotEquals(it.localPort, LocalPorts.proxy)
            assertNotEquals(LocalPorts.proxy, LocalPorts.router)
            assertTrue(LocalPorts.isFree(LocalPorts.proxy))
        }
    }

    @Test fun routerNeverSharesTheEnginePort() {
        val any = ArrayDeque(listOf(LocalPorts.ROUTER, LocalPorts.ROUTER, 40_000))
        LocalPorts.choose(free = { it != LocalPorts.PROXY }, any = { any.removeFirst() })
        assertEquals(LocalPorts.ROUTER, LocalPorts.proxy)
        assertEquals(40_000, LocalPorts.router)
    }

    // ---- tünel DNS'i ----

    /** Tek bir IPv6 DNS bile bütün IPv6 trafiğini tünelin yanından geçiriyordu. */
    @Test fun ipv6DnsNeverOpensAHoleBesideTheTunnel() {
        assertEquals(TunDns(listOf("1.1.1.1"), false), TunDns.of(listOf("1.1.1.1", "2606:4700:4700::1111"), ipv6Captured = false))
        assertEquals(TunDns(listOf("2606:4700:4700::1111"), true), TunDns.of(listOf("2606:4700:4700::1111"), ipv6Captured = false))
        assertEquals(TunDns(listOf("1.1.1.1", "::1"), true), TunDns.of(listOf("1.1.1.1", "::1"), ipv6Captured = true))
        assertEquals(TunDns(listOf("9.9.9.9"), false), TunDns.of(listOf("9.9.9.9"), ipv6Captured = false))
    }
}
