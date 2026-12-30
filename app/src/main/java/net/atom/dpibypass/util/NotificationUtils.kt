package net.atom.dpibypass.util

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import net.atom.dpibypass.R
import net.atom.dpibypass.ui.MainActivity
import net.atom.dpibypass.vpn.DpiVpnService

/**
 * Bildirimler ve Samsung Now Bar / Android 16 "Live Update" entegrasyonu.
 *
 * ---------------------------------------------------------------------------
 * NEDEN NOW BAR'DA GÖRÜNMÜYORDUK
 * ---------------------------------------------------------------------------
 * One UI 8, Now Bar'ı Android 16'nın "promoted ongoing" bildirim mekanizmasına
 * bağladı. Sistem bir bildirimi Now Bar'a ancak `NotificationManagerService`
 * şu üç şey aynı anda doğruysa alır:
 *
 *   1. kullanıcı uygulama için canlı bildirimleri kapatmamış (varsayılan açık),
 *   2. kanal önemi IMPORTANCE_MIN'in ÜSTÜNDE,
 *   3. `Notification.hasPromotableCharacteristics()` → true.
 *
 * Kritik nokta 3. maddede: **bu sözleşme Android 16 içinde DEĞİŞTİ.** AOSP
 * kaynağı (frameworks/base, core/java/android/app/Notification.java):
 *
 *   android16-release:
 *       ongoing && başlık var && grup özeti değil && özel görünüm yok
 *       && isColorizedRequested()          ← setColorized(true) ZORUNLU
 *       && hasPromotableStyle()
 *
 *   android16-qpr1-release (ui_rich_ongoing bayrağı açıkken — One UI 8.5 dahil):
 *       isRequestPromotedOngoing()         ← setRequestPromotedOngoing ZORUNLU
 *       && ongoing && başlık var && stil uygun && grup özeti değil
 *       && özel görünüm yok
 *       && !isColorizedRequested()         ← setColorized(true) YASAK
 *
 * Yani iki sürümün şartları birbirini DIŞLIYOR: birinde zorunlu olan, diğerinde
 * diskalifiye sebebi. Eski kod `setColorized(true)` gönderiyordu; QPR1 ve
 * sonrasındaki cihazlarda bildirim bu yüzden hiç promote edilmedi, uygulama da
 * sistemin canlı bildirim listesinde belirmedi (o liste, en az bir kez uygun
 * bildirim göndermiş uygulamalarla dolar).
 *
 * ÇÖZÜM: sürüm tahmin etmiyoruz — CİHAZA SORUYORUZ. İki aday bildirim kurulur
 * ve platformun kendi yüklemi olan `hasPromotableCharacteristics()` ile hangisinin
 * kabul edildiği ölçülür (bkz. [isPromotable]). Hangi One UI/Android sürümü
 * olursa olsun doğru olanı gider; sözleşme ileride yine değişirse de kod
 * kendiliğinden uyum sağlar.
 *
 * SAMSUNG'UN EK KAPISI
 * Yukarıdaki şartlar sağlansa bile One UI (8.x için bildirildi) üçüncü taraf canlı
 * bildirimleri yalnız kendi izin listesindeki uygulamalar için Now Bar'a alır.
 * Listede olmayan bir uygulamanın tek dürüst yolu, kullanıcının geliştirici
 * seçeneklerinden "Live notifications for all apps" ayarını açmasıdır
 * (bkz. [liveUpdateState]).
 *
 * Bilerek KULLANILMAYAN yol: `android.ongoingActivityNoti.automation` extra'sı bu
 * listeyi atlatır, ama One UI bildirimi "Gemini" adı ve logosuyla gösterir. VPN
 * durumunu başka bir ürünün adıyla göstermek kullanıcıyı yanıltır.
 *
 * Not: Now Bar'ın ayrıca kullanıcı tarafında açık olması gerekir
 * (Ayarlar → Kilit ekranı ve AOD → Now bar → Canlı bildirimler).
 */
object NotificationUtils {

    /** Canlı tünel durumu kanalı. Eski kanal (dpi_vpn_status) IMPORTANCE_LOW idi. */
    const val CHANNEL_ID = "dpi_vpn_live"

    private const val LEGACY_CHANNEL_ID = "dpi_vpn_status"

    const val NOTIFICATION_ID = 1
    private const val UPDATE_CHANNEL = "updates"
    private const val UPDATE_ID = 2

    /** Android 16. compileSdk 35 olduğu için sabit adı yerine sayısı yazılır. */
    private const val SDK_ANDROID_16 = 36

    // One UI mavisi — bildirimin vurgu rengi; Now Bar / kilit ekranı göstergesinde
    // marka rengini verir.
    private const val ACCENT_COLOR = 0xFF0072F5.toInt()

    // Android 16 "Live Update" extra anahtarları. Platform sabitleri compileSdk 36
    // gerektirir; anahtarlar AOSP'de bu adlarla sabittir
    // (Notification.EXTRA_REQUEST_PROMOTED_ONGOING / EXTRA_SHORT_CRITICAL_TEXT).
    private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
    private const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"

    fun registerChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        // Eski düşük önemli kanalı temizle: aynı işi yapan iki kanal, kullanıcı
        // ayarlarında kafa karıştırır ve eskisi Live Update için uygun değildir.
        runCatching { manager.deleteNotificationChannel(LEGACY_CHANNEL_ID) }

        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_channel_name),
            // Live Update için kanal önemi IMPORTANCE_MIN'in üzerinde olmalı.
            // DEFAULT seçildi ama sesi/titreşimi kapatıldı: yüksek öncelik,
            // sıfır rahatsızlık.
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.notification_channel_desc)
            setSound(null, null)
            enableLights(false)
            enableVibration(false)
            setShowBadge(false)
            // Kilit ekranında tam görünür olmalı ki canlı gösterge oraya düşebilsin.
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    /** Bildirimin anlattığı durum; düğmeler de buna göre seçilir. */
    enum class Phase { Off, Connecting, Connected, Paused }

    /**
     * Bağlantı durum bildirimi. Bildirim küçük ikonu tek renk beyaz siluettir
     * (ic_notification), Android bunu tepside beyaz gösterir.
     *
     * [liveIndicator] kullanıcının "Now Bar'da göster" tercihidir: açıkken
     * bildirim promosyon talep eder ve tünel süresince kapatılamaz olur.
     */
    fun buildNotification(
        context: Context,
        title: String,
        content: String,
        phase: Phase,
        liveIndicator: Boolean = false,
        connectedSinceMs: Long = System.currentTimeMillis(),
        shortStatus: String? = null,
    ): Notification {
        fun variant(colorized: Boolean, requestPromotion: Boolean): Notification =
            build(
                context = context,
                title = title,
                content = content,
                phase = phase,
                ongoing = phase == Phase.Connected || liveIndicator,
                connectedSinceMs = connectedSinceMs,
                shortStatus = shortStatus,
                colorized = colorized,
                requestPromotion = requestPromotion,
            )

        if (!liveIndicator || Build.VERSION.SDK_INT < SDK_ANDROID_16) {
            return variant(colorized = false, requestPromotion = false)
        }

        // Android 16 QPR1+ sözleşmesi: promosyon TALEP edilir, renklendirme YASAK.
        val requested = variant(colorized = false, requestPromotion = true)
        if (isPromotable(requested)) return requested

        // Android 16 ilk sürüm sözleşmesi: renklendirme ZORUNLU, talep gereksiz
        // (ama zararsız — bilinmeyen extra'lar yok sayılır).
        val colorizedVariant = variant(colorized = true, requestPromotion = true)
        if (isPromotable(colorizedVariant)) return colorizedVariant

        // Yüklem hiç çalışmadıysa (yansıma başarısız / bayrak kapalı) ölçemedik.
        // O zaman API VARLIĞINA bakarız: setRequestPromotedOngoing yalnızca yeni
        // sözleşmeyle birlikte geldi; varsa yeni, yoksa eski sözleşme cihazıyız.
        // Bu ayrım olmasaydı ölçüm başarısızlığında Android 16 ilk sürümündeki
        // çalışan davranışı bozardık.
        return if (supportsPromotionRequest) requested else colorizedVariant
    }

    /** `Notification.Builder#setRequestPromotedOngoing` bu cihazda var mı? */
    private val supportsPromotionRequest: Boolean by lazy {
        runCatching {
            Notification.Builder::class.java.getMethod(
                "setRequestPromotedOngoing",
                Boolean::class.javaPrimitiveType,
            )
            true
        }.getOrDefault(false)
    }

    private fun build(
        context: Context,
        title: String,
        content: String,
        phase: Phase,
        ongoing: Boolean,
        connectedSinceMs: Long,
        shortStatus: String?,
        colorized: Boolean,
        requestPromotion: Boolean,
    ): Notification {
        val contentIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val connected = phase == Phase.Connected
        // Bağlanırken de "Kes" gösterilir: vazgeçmenin başka yolu yoktu.
        val running = connected || phase == Phase.Connecting
        val actionIntent = PendingIntent.getService(
            context, 1,
            Intent(context, DpiVpnService::class.java).setAction(
                if (running) DpiVpnService.ACTION_STOP else DpiVpnService.ACTION_START
            ),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val actionLabel = context.getString(
            if (running) R.string.action_disconnect else R.string.action_connect
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            // Promote edilebilirliğin değişmeyen üç şartı: başlık, ongoing,
            // özel görünüm/grup özeti YOK. (setSilent de KULLANILMIYOR — grup
            // anahtarı ekler; sessizlik kanal düzeyinde sağlanıyor.)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .addAction(0, actionLabel, actionIntent)
            .apply {
                if (phase == Phase.Paused) {
                    val stop = Intent(context, DpiVpnService::class.java).setAction(DpiVpnService.ACTION_STOP)
                    addAction(0, context.getString(R.string.action_stay_off), PendingIntent.getService(context, 3, stop, PendingIntent.FLAG_IMMUTABLE))
                }
                if (connected) {
                    val pause = Intent(context, DpiVpnService::class.java).setAction(DpiVpnService.ACTION_PAUSE)
                    addAction(
                        0, context.getString(R.string.action_pause, DpiVpnService.PAUSE_MINUTES),
                        PendingIntent.getService(context, 2, pause, PendingIntent.FLAG_IMMUTABLE),
                    )
                }
            }
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setColor(ACCENT_COLOR)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        if (colorized) builder.setColorized(true)

        if (connected) {
            // Canlı "bağlı süresi" kronometresi. Hem kullanıcıya bilgi verir hem
            // Now Bar'a bildirimin gerçekten CANLI olduğunu söyler.
            builder
                .setWhen(connectedSinceMs)
                .setShowWhen(true)
                .setUsesChronometer(true)
        } else {
            builder.setShowWhen(false)
        }

        if (requestPromotion) {
            builder.addExtras(
                Bundle().apply {
                    putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                    // Durum çubuğundaki daralmış "chip" metni. Kısa tutulmalı;
                    // uzun metin sistem tarafından kırpılır.
                    shortStatus?.let { putString(EXTRA_SHORT_CRITICAL_TEXT, it) }
                },
            )
        }

        return builder.build()
    }

    /**
     * Bildirimi platformun kendi yüklemine sorar: "bunu Now Bar'a alır mıydın?"
     *
     * `hasPromotableCharacteristics()` API 36 ile gelen genel API'dir; compileSdk
     * 35 olduğu için yansımayla çağrılır. Yoksa/başarısızsa `false` döner —
     * çağıran taraf o zaman bilinen sözleşmelerden birine düşer.
     */
    private fun isPromotable(notification: Notification): Boolean = runCatching {
        Notification::class.java
            .getMethod("hasPromotableCharacteristics")
            .invoke(notification) as? Boolean ?: false
    }.getOrDefault(false)

    /** Yeni sürüm bildirimi; dokununca uygulama güncelleme penceresiyle açılır. */
    fun notifyUpdate(context: Context, version: String, note: String?) = post(
        context, UPDATE_ID,
        context.getString(R.string.update_available_title, version),
        note ?: context.getString(R.string.update_available_text),
        Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_UPDATE),
    )

    /** Uygulama kendini güncelleyince Android onu kapatır; buradan geri açılır. */
    fun notifyUpdated(context: Context, version: String) = post(
        context, UPDATE_ID,
        context.getString(R.string.updated_title, version), context.getString(R.string.updated_text),
        Intent(context, MainActivity::class.java),
    )

    fun cancelUpdate(context: Context) = NotificationManagerCompat.from(context).cancel(UPDATE_ID)

    private fun post(context: Context, id: Int, title: String, text: String, open: Intent) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(UPDATE_CHANNEL, context.getString(R.string.update_channel_name), NotificationManager.IMPORTANCE_LOW),
        )
        val notification = NotificationCompat.Builder(context, UPDATE_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setColor(ACCENT_COLOR)
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context, id, open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()
        // İzin verilmediyse sistem bildirimi sessizce atar.
        runCatching { manager.notify(id, notification) }
    }

    /** Canlı gösterge (Now Bar) için sistemin o anki durumu — ayarlarda gösterilir. */
    enum class LiveUpdateState {
        /** Android 16 öncesi: promoted ongoing mekanizması yok. */
        Unsupported,

        /** Uygulamanın bildirimleri kapalı — hiçbir gösterge çıkamaz. */
        NotificationsOff,

        /** Samsung: "tüm uygulamalar için canlı bildirimler" geliştirici ayarı açık görünmüyor. */
        SamsungGate,

        /** Kullanıcı bu uygulama için canlı bildirimleri kapatmış. */
        Blocked,

        /** Her şey hazır. */
        Ready,
    }

    fun liveUpdateState(context: Context): LiveUpdateState = liveUpdateState(
        sdk = Build.VERSION.SDK_INT,
        notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled(),
        samsung = DeviceInfo.isSamsung(),
        samsungAllApps = samsungAllAppsEnabled(context),
        promotionAllowed = canPostPromoted(context),
    )

    /**
     * Saf karar. Samsung'da `canPostPromotedNotifications()` cevabına BAKILMAZ: One UI 8,
     * geliştirici ayarı açıkken de false döndürebiliyor; belirleyici olan o ayardır.
     */
    internal fun liveUpdateState(
        sdk: Int,
        notificationsEnabled: Boolean,
        samsung: Boolean,
        samsungAllApps: Boolean,
        promotionAllowed: Boolean?,
    ): LiveUpdateState = when {
        sdk < SDK_ANDROID_16 -> LiveUpdateState.Unsupported
        !notificationsEnabled -> LiveUpdateState.NotificationsOff
        samsung -> if (samsungAllApps) LiveUpdateState.Ready else LiveUpdateState.SamsungGate
        promotionAllowed == false -> LiveUpdateState.Blocked
        else -> LiveUpdateState.Ready
    }

    /** One UI geliştirici seçeneği "Live notifications for all apps". Okunamazsa kapalı sayılır. */
    private fun samsungAllAppsEnabled(context: Context): Boolean = runCatching {
        Settings.Secure.getInt(context.contentResolver, "enable_notification_nowbar_test", 0) == 1
    }.getOrDefault(false)

    private fun canPostPromoted(context: Context): Boolean? {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return null
        // API 36: NotificationManager.canPostPromotedNotifications()
        return runCatching {
            NotificationManager::class.java
                .getMethod("canPostPromotedNotifications")
                .invoke(manager) as? Boolean
        }.getOrNull()
    }
}
