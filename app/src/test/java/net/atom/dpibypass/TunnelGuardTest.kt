package net.atom.dpibypass

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import net.atom.dpibypass.data.ConnectionState
import net.atom.dpibypass.vpn.TunnelGuardService
import net.atom.dpibypass.vpn.VpnState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Süreç bağlıyken ölünce tünelin geri gelmesi (bkz. [TunnelGuardService]). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TunnelGuardTest {
    private val app = shadowOf(ApplicationProvider.getApplicationContext<Application>())

    @Before @After fun reset() = VpnState.update(ConnectionState.Disconnected, null)

    private fun bound() = app.boundServiceConnections.size

    @Test fun afterProcessDeathTheTunnelServiceIsWokenUp() {
        val guard = Robolectric.buildService(TunnelGuardService::class.java).create()
        guard.get().onStartCommand(null, 0, 1)
        assertEquals(1, bound())
        // Bağ açık kalsaydı "Kes" servisi kapatamazdı.
        guard.destroy()
        assertEquals(0, bound())
    }

    @Test fun anOrdinaryStartWakesNothing() {
        val guard = Robolectric.buildService(TunnelGuardService::class.java).create()
        guard.get().onStartCommand(Intent(), 0, 1)
        assertEquals(0, bound())
    }

    @Test fun aTunnelTheSystemAlreadyRestartedIsLeftAlone() {
        VpnState.update(ConnectionState.Connecting, null)
        val guard = Robolectric.buildService(TunnelGuardService::class.java).create()
        guard.get().onStartCommand(null, 0, 1)
        assertEquals(0, bound())
    }
}
