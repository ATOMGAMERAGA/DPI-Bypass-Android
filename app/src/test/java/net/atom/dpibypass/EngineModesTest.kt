package net.atom.dpibypass

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import net.atom.dpibypass.data.ActiveProfile
import net.atom.dpibypass.util.HostList
import net.atom.dpibypass.vpn.EngineModes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class EngineModesTest {
    @Test fun engineSwitchesAreIndependent() {
        assertTrue(EngineModes.args(lowLatency = false, noQuic = false).isEmpty())
        assertEquals(listOf("--no-quic"), EngineModes.args(lowLatency = false, noQuic = true).toList())
        assertEquals(listOf("--low-latency", "--no-quic"), EngineModes.args(lowLatency = true, noQuic = true).toList())
    }

    @Test fun hostListAcceptsPastedAddresses() {
        assertEquals(
            listOf("discord.com", "media.discordapp.net", "www.site.com", "a.b", "xn--rnek-4qa.com"),
            HostList.parse(" discord.com,media.discordapp.net;https://www.site.com:443/sayfa?x=1\n\t*.A.b.  örnek.com discord.com"),
        )
        assertTrue(HostList.parse(" ,;\n https:// <x> ").isEmpty())
    }

    @Test fun customArgumentsShowAReadableName() {
        val custom = ActiveProfile(ActiveProfile.CUSTOM_ID, "Özel (Gelişmiş)", "Türk Telekom", null)
        assertEquals("Türk Telekom · Özel", custom.shortLabel())
        assertEquals("Türk Telekom · P3 · TLS 40 ms", custom.copy(strategyId = "P3", latencyMs = 40).shortLabel())
    }

    /** Televizyon ana ekranı yalnız LEANBACK_LAUNCHER kategorisini listeler. */
    @Test fun isListedOnTelevisions() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER).setPackage(app.packageName)
        assertEquals(1, app.packageManager.queryIntentActivities(home, 0).size)
        assertTrue("TV afişi yok", app.applicationInfo.banner != 0)
    }
}
