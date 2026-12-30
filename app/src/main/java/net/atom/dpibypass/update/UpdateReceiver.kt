package net.atom.dpibypass.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import net.atom.dpibypass.BuildConfig
import net.atom.dpibypass.util.NotificationUtils
import net.atom.dpibypass.vpn.ServiceController

/** Yeni sürümün ilk çalışması: güncelleme bildirilir, öncesinde bağlıysa yeniden bağlanılır. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val reconnect = UpdateCenter.get(context).finishUpdate { NotificationUtils.notifyUpdated(context, BuildConfig.VERSION_NAME) }
        if (reconnect && VpnService.prepare(context) == null) {
            runCatching { ServiceController.start(context) }
                .onFailure { Log.w("UpdateReceiver", "Güncelleme sonrası bağlanılamadı: ${it.message}") }
        }
    }
}
