package net.atom.dpibypass.vpn

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * VPN servisini başlatmak/durdurmak için tek giriş noktası. Tile, bildirim ve UI
 * hepsi buradan geçer — böylece "servis arkada ölürse tıklayınca kendini başlatsın"
 * garantisi tek yerde toplanır.
 */
object ServiceController {
    /** [visible]: komut, ekranda açık kalan uygulamadan geldi (bkz. [send]). */
    fun start(context: Context, visible: Boolean = false) = send(context, DpiVpnService.ACTION_START, visible)

    fun stop(context: Context, visible: Boolean = false) = send(context, DpiVpnService.ACTION_STOP, visible)

    /** Kısa süre kapatır, süre bitince kendisi bağlanır. */
    fun pause(context: Context, visible: Boolean = false) = send(context, DpiVpnService.ACTION_PAUSE, visible)

    /** Yöntemi yeniden seçerek bağlanır. */
    fun reconnect(context: Context, visible: Boolean = false) = send(context, DpiVpnService.ACTION_RECONNECT, visible)

    /**
     * `startForegroundService`, servis birkaç saniyede ön plana geçemezse uygulamayı
     * çökertir ("did not then call Service.startForeground"); çok yavaşlamış bir
     * telefonda bu gerçekten oluyordu. Uygulama ekrandayken düz `startService`
     * yeter ve süre sınırı yoktur. Arka plandan Android buna izin vermez.
     */
    private fun send(context: Context, action: String, visible: Boolean) {
        val intent = Intent(context, DpiVpnService::class.java).setAction(action)
        if (visible) {
            try {
                context.startService(intent)
                return
            } catch (e: IllegalStateException) {
                // Uygulama tam bu sırada arka plana geçti.
            }
        }
        ContextCompat.startForegroundService(context, intent)
    }
}
