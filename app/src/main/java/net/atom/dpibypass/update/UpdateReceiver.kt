package net.atom.dpibypass.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.VpnService
import android.util.Log
import androidx.core.content.IntentCompat
import net.atom.dpibypass.BuildConfig
import net.atom.dpibypass.util.NotificationUtils
import net.atom.dpibypass.vpn.ServiceController

/** Paket yükleyicinin sonucu ve güncelleme sonrası ilk açılış. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val center = UpdateCenter.get(context)
        when (intent.action) {
            ACTION_RESULT -> when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                    val shown = confirm != null && runCatching {
                        context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }.isSuccess
                    if (!shown) center.installFailed("Kurulum penceresi açılamadı.")
                }
                PackageInstaller.STATUS_SUCCESS -> Unit
                else -> {
                    Log.w(TAG, "Kurulum: $status ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                    center.installFailed(reason(status), intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1))
                }
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val reconnect = center.finishUpdate { NotificationUtils.notifyUpdated(context, BuildConfig.VERSION_NAME) }
                if (reconnect && VpnService.prepare(context) == null) {
                    runCatching { ServiceController.start(context) }
                        .onFailure { Log.w(TAG, "Güncelleme sonrası bağlanılamadı: ${it.message}") }
                }
            }
        }
    }

    companion object {
        private const val TAG = "UpdateReceiver"
        const val ACTION_RESULT = "net.atom.dpibypass.UPDATE_RESULT"

        /** null: kullanıcı vazgeçti, hata gösterilmez. */
        fun reason(status: Int): String? = when (status) {
            PackageInstaller.STATUS_FAILURE_ABORTED -> null
            PackageInstaller.STATUS_FAILURE_STORAGE -> "Telefonda yeterli boş yer yok."
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "Kurulum telefon tarafından engellendi (Play Protect ya da cihaz yöneticisi)."
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "Kurulu kopyanın imzası farklı. Önce uygulamayı kaldırman gerekir."
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "Yeni sürüm bu telefonla uyumlu değil."
            else -> "Kurulum tamamlanamadı."
        }
    }
}
