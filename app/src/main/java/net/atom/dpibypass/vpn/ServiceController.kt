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
    fun start(context: Context) = send(context, DpiVpnService.ACTION_START)

    fun stop(context: Context) = send(context, DpiVpnService.ACTION_STOP)

    /** Kısa süre kapatır, süre bitince kendisi bağlanır. */
    fun pause(context: Context) = send(context, DpiVpnService.ACTION_PAUSE)

    /** Yöntemi yeniden seçerek bağlanır. */
    fun reconnect(context: Context) = send(context, DpiVpnService.ACTION_RECONNECT)

    private fun send(context: Context, action: String) {
        ContextCompat.startForegroundService(context, Intent(context, DpiVpnService::class.java).setAction(action))
    }
}
