package net.atom.dpibypass.vpn

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import net.atom.dpibypass.data.ConnectionState

/**
 * Süreç bağlıyken ölürse (bellek baskısı, üreticinin pil yöneticisi, native çökme)
 * tüneli geri getiren küçük bekçi.
 *
 * [DpiVpnService] `START_STICKY` döndürür, ama bu yeni Android'lerde tek başına
 * yetmiyor: süreç ölünce TUN arayüzü de kapanır ve sistem VPN bağını çoğu zaman
 * sürecin öldüğünü işlemeden ÖNCE koparır. O sırada servisi süreçten ayırdığı için
 * yeniden başlatmayı hiç planlamaz; kayıt "başlatılmış ama sahipsiz" kalır ve VPN
 * sessizce kapanmış olur (Android 16'da görüldü).
 *
 * Bu servise VPN bağı değmez, o yüzden sistem onu her zaman geri getirir. Uyanınca
 * [DpiVpnService]'e bağlanması, sahipsiz kaydın boş intent ile — yani sistemin kendi
 * yeniden başlatmasıyla aynı yoldan — çalıştırılmasına yeter. Arka plandan servis
 * başlatma yasağına takılmamak için `startForegroundService` kullanılmaz.
 */
class TunnelGuardService : Service() {
    private var link: ServiceConnection? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Boş intent: süreç öldü, sistem bekçiyi yeniden kurdu.
        if (intent == null && VpnState.state.value == ConnectionState.Disconnected) revive()
        return START_STICKY
    }

    private fun revive() {
        if (link != null) return
        Log.i(TAG, "Süreç bağlıyken ölmüş; tünel geri getiriliyor")
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = release()
            override fun onNullBinding(name: ComponentName?) = release()
            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        link = connection
        val bound = runCatching {
            bindService(Intent(this, DpiVpnService::class.java), connection, Context.BIND_AUTO_CREATE)
        }.getOrElse { Log.w(TAG, "Tünel servisine bağlanılamadı", it); false }
        if (!bound) release()
    }

    /** Servis ayağa kalkınca bağ bırakılır; açık kalsaydı "Kes" servisi kapatamazdı. */
    private fun release() {
        link?.let { runCatching { unbindService(it) } }
        link = null
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TunnelGuard"

        fun start(context: Context) {
            runCatching { context.startService(Intent(context, TunnelGuardService::class.java)) }
                .onFailure { Log.w(TAG, "Bekçi başlatılamadı", it) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, TunnelGuardService::class.java)) }
        }
    }
}
