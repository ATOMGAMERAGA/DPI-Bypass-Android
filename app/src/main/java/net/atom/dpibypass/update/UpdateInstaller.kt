package net.atom.dpibypass.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import java.io.File

/** İndirilen APK'yı denetler ve Android'in paket yükleyicisine verir. */
open class UpdateInstaller(private val context: Context) {

    /** Kurulamayacaksa kullanıcıya gösterilecek neden, uygunsa null. */
    open fun problem(apk: File): String? {
        val pm = context.packageManager
        val new = pm.getPackageArchiveInfo(apk.path, SIGNATURE_FLAG) ?: return "İndirilen dosya açılamadı. Yeniden indir."
        if (new.packageName != context.packageName) return "Bu bir deneme derlemesi; yayınlanan sürüm bunun üzerine kurulamaz."
        val current = pm.getPackageInfo(context.packageName, SIGNATURE_FLAG)
        if (PackageInfoCompat.getLongVersionCode(new) <= PackageInfoCompat.getLongVersionCode(current)) {
            return "İndirilen sürüm kurulu olandan yeni değil."
        }
        // Android de reddederdi, ama anlaşılmaz bir hatayla.
        // Bazı Android 9 sürümleri dosyanın imzasını vermez; o zaman son sözü Android söyler.
        val theirs = signers(new)
        if (theirs.isNotEmpty() && theirs != signers(current)) {
            return "Kurulu kopya farklı bir imza taşıyor. Yeni sürüm için önce uygulamayı kaldırıp GitHub'daki APK'yı kur."
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo): Set<String> {
        val list = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.signingInfo?.apkContentsSigners else null)
            ?: info.signatures
        return list.orEmpty().map { it.toCharsString() }.toSet()
    }

    /** Son açılan oturum; bırakılan eskilerin "iptal" bildirimi yenisine sayılmasın. */
    @Volatile var session: Int = -1
        private set

    open fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    /** Sonuç [UpdateReceiver]'a gelir; başarıda süreç zaten yeni sürümle değişir. */
    open fun install(apk: File) {
        val installer = context.packageManager.packageInstaller
        // Yarım kalmış eski oturumlar yer kaplamasın.
        session = 0
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apk.length())
            setInstallReason(PackageManager.INSTALL_REASON_USER)
            // Önceki sürümü de bu uygulama kurduysa Android 12+ ikinci kez sormaz.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val id = installer.createSession(params)
        session = id
        installer.openSession(id).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val result = Intent(context, UpdateReceiver::class.java).setAction(UpdateReceiver.ACTION_RESULT)
            session.commit(
                PendingIntent.getBroadcast(context, id, result, PendingIntent.FLAG_UPDATE_CURRENT or mutable).intentSender,
            )
        }
    }

    private companion object {
        @Suppress("DEPRECATION")
        val SIGNATURE_FLAG = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            PackageManager.GET_SIGNATURES
        }
    }
}
