package net.atom.dpibypass.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import net.atom.dpibypass.R
import net.atom.dpibypass.vpn.ServiceController

/**
 * Uygulama simgesine basılı tutunca çıkan "Bağlan / Kes / Duraklat" kısayollarının
 * görünmeyen hedefi. Dışa kapalıdır: başka uygulamalar tüneli açıp kapatamaz.
 */
class ShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when (intent.action) {
            // İzin henüz verilmediyse onu ancak uygulamanın kendisi isteyebilir.
            CONNECT -> if (VpnService.prepare(this) == null) ServiceController.start(this)
            else startActivity(Intent(this, MainActivity::class.java))
            DISCONNECT -> ServiceController.stop(this)
            PAUSE -> ServiceController.pause(this)
        }
        finish()
    }

    companion object {
        const val CONNECT = "net.atom.dpibypass.shortcut.CONNECT"
        const val DISCONNECT = "net.atom.dpibypass.shortcut.DISCONNECT"
        const val PAUSE = "net.atom.dpibypass.shortcut.PAUSE"

        /** Duruma uygun kısayollar: kapalıyken "Bağlan", açıkken "Kes" ve "Duraklat". */
        fun publish(context: Context, connected: Boolean) {
            fun item(action: String, label: Int) = ShortcutInfoCompat.Builder(context, action)
                .setShortLabel(context.getString(label))
                .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
                .setIntent(Intent(context, ShortcutActivity::class.java).setAction(action))
                .build()
            val list = if (connected) {
                listOf(item(DISCONNECT, R.string.shortcut_disconnect), item(PAUSE, R.string.shortcut_pause))
            } else {
                listOf(item(CONNECT, R.string.action_connect))
            }
            // Bazı başlatıcılar sık güncellemeyi reddeder; kısayol eskiyse de iş görür.
            runCatching { ShortcutManagerCompat.setDynamicShortcuts(context, list) }
        }
    }
}
