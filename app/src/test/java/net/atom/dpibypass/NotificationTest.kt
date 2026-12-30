package net.atom.dpibypass

import android.app.Application
import android.app.Notification
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import net.atom.dpibypass.ui.AppEntry
import net.atom.dpibypass.ui.vpn.VpnView
import net.atom.dpibypass.util.NotificationUtils
import net.atom.dpibypass.util.NotificationUtils.LiveUpdateState
import net.atom.dpibypass.util.NotificationUtils.Phase
import net.atom.dpibypass.util.searchKey
import net.atom.dpibypass.vpn.DpiVpnService
import net.atom.dpibypass.vpn.ServiceController
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NotificationTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private fun buttons(phase: Phase): List<Pair<String, String?>> {
        val n: Notification = NotificationUtils.buildNotification(context, "DPI Bypass", "…", phase)
        return n.actions.map { it.title.toString() to shadowOf(it.actionIntent).savedIntent.action }
    }

    /** Bağlanırken bildirimde "Bağlan" yazıyordu; vazgeçmenin yolu yoktu. */
    @Test fun buttonsMatchTheRealState() {
        assertEquals(listOf("Kes" to DpiVpnService.ACTION_STOP), buttons(Phase.Connecting))
        assertEquals(listOf("Bağlan" to DpiVpnService.ACTION_START), buttons(Phase.Off))
        assertEquals(listOf(DpiVpnService.ACTION_STOP, DpiVpnService.ACTION_PAUSE), buttons(Phase.Connected).map { it.second })
        assertEquals(listOf(DpiVpnService.ACTION_START, DpiVpnService.ACTION_STOP), buttons(Phase.Paused).map { it.second })
    }

    /** Samsung kapısı kapalıyken ayarlar "Sistem hazır" diyordu; bildirim ise Now Bar'a hiç düşmüyordu. */
    @Test fun nowBarHelpNamesTheRealObstacle() {
        fun state(sdk: Int = 36, on: Boolean = true, samsung: Boolean = true, all: Boolean = false, allowed: Boolean? = true) =
            NotificationUtils.liveUpdateState(sdk, on, samsung, all, allowed)
        assertEquals(LiveUpdateState.SamsungGate, state())
        assertEquals(LiveUpdateState.Ready, state(all = true))
        // One UI 8 ayar açıkken de "false" diyebiliyor.
        assertEquals(LiveUpdateState.Ready, state(all = true, allowed = false))
        assertEquals(LiveUpdateState.NotificationsOff, state(on = false))
        assertEquals(LiveUpdateState.Unsupported, state(sdk = 35, all = true))
        assertEquals(LiveUpdateState.Blocked, state(samsung = false, allowed = false))
        assertEquals(LiveUpdateState.Ready, state(samsung = false, allowed = null))
    }

    /** Ekrandan basınca süre sınırlı `startForegroundService` kullanılmaz: yavaş telefonda çöktürüyordu. */
    @Test fun visibleAppStartsTheServiceWithoutADeadline() {
        val calls = mutableListOf<String>()
        val recorder = object : ContextWrapper(context) {
            var background = false
            override fun startService(i: Intent) = null.also { if (background) throw IllegalStateException(); calls += "düz " + i.action }
            override fun startForegroundService(i: Intent) = null.also { calls += "ön plan " + i.action }
        }
        ServiceController.start(recorder, visible = true)
        ServiceController.stop(recorder)
        recorder.background = true
        ServiceController.start(recorder, visible = true)
        assertEquals(
            listOf("düz ${DpiVpnService.ACTION_START}", "ön plan ${DpiVpnService.ACTION_STOP}", "ön plan ${DpiVpnService.ACTION_START}"),
            calls,
        )
    }

    /** "İ" küçültülünce iki karaktere dönüşüyor, adı İ ile başlayan uygulama bulunamıyordu. */
    @Test fun turkishAppNamesAreFound() {
        val apps = listOf("İşCep", "Çiçeksepeti", "Instagram", "Yıldız").mapIndexed { i, n -> AppEntry("p$i", n, false) }
        fun find(q: String) = VpnView.visibleApps(apps, emptySet(), q).map { it.label }
        for (q in listOf("iş", "İŞ", "is", "işcep")) assertEquals(q, listOf("İşCep"), find(q))
        for (q in listOf("INSTA", "insta", "ınsta")) assertEquals(q, listOf("Instagram"), find(q))
        assertEquals(listOf("Çiçeksepeti"), find("cicek"))
        assertEquals(listOf("Yıldız"), find("YILDIZ"))
        assertEquals("yildiz", " YILDIZ ".searchKey())
    }
}
