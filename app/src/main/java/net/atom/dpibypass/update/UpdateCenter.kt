package net.atom.dpibypass.update

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.atom.dpibypass.BuildConfig
import net.atom.dpibypass.data.ConnectionState
import net.atom.dpibypass.util.NotificationUtils
import net.atom.dpibypass.vpn.VpnState
import java.io.File
import java.io.IOException

data class UpdateState(
    /** Kurulabilecek yeni sürüm; yoksa null. */
    val release: Release? = null,
    val phase: Phase = Phase.Idle,
    val progress: Float = 0f,
    val error: String? = null,
    val checking: Boolean = false,
    /** Son elle denetimin sonucu ("güncel" demek için). */
    val upToDate: Boolean = false,
    /** Pencere kendiliğinden açılsın mı? "Şimdi değil" denince aynı sürüm için bir daha açılmaz. */
    val ask: Boolean = false,
) {
    enum class Phase {
        Idle,
        Downloading,
        /** İndi ve denetlendi, kurulabilir. */
        Ready,
        /** "Bilinmeyen uygulama yükleme" izni bekleniyor. */
        NeedsPermission,
        Installing,
    }
}

/**
 * Uygulama içi güncelleme: yeni sürümü bulur, indirir, denetler, kurulumu başlatır.
 * İndirme ekrana değil sürece bağlıdır; kullanıcı ekran değiştirse de sürer.
 */
class UpdateCenter(
    private val context: Context,
    private val source: UpdateSource = UpdateSource(),
    private val installer: UpdateInstaller = UpdateInstaller(context),
    private val installed: Version = Version.parse(BuildConfig.VERSION_NAME) ?: Version(0, 0, 0),
    private val automatic: Boolean = !BuildConfig.DEBUG,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {
    private val prefs: SharedPreferences = context.getSharedPreferences("update", Context.MODE_PRIVATE)
    private val dir = File(context.cacheDir, "updates")
    private var download: Job? = null

    private val _state = MutableStateFlow(restore())
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    /** Bulunmuş güncelleme çevrimdışıyken de, uygulama yeniden açılınca da görünür. */
    private fun restore(): UpdateState {
        val release = prefs.getString(KEY_RELEASE, null)?.let(Release::fromJson)?.takeIf { it.version > installed }
        return UpdateState(release = release, ask = release != null && release.version.toString() != prefs.getString(KEY_LATER, null))
    }

    private fun file(release: Release) = File(dir, "DPIBypass-${release.version}.apk")

    /** Günde birkaç kez, sessizce. Hata gösterilmez. */
    suspend fun checkQuietly(now: Long = System.currentTimeMillis()) {
        // Yayınlanan sürüm deneme derlemesinin üzerine kurulamaz; boşuna sorulmaz.
        if (!automatic) return
        if (now - prefs.getLong(KEY_CHECKED, 0) in 0 until CHECK_INTERVAL_MS) return
        check(manual = false, now = now)
    }

    fun checkNow() {
        scope.launch { check(manual = true) }
    }

    internal suspend fun check(manual: Boolean, now: Long = System.currentTimeMillis()) {
        val s = _state.value
        if (s.checking || s.phase == UpdateState.Phase.Downloading || s.phase == UpdateState.Phase.Installing) return
        _state.update { it.copy(checking = true, error = null, upToDate = false) }
        try {
            val found = source.newest(installed)
            prefs.edit().putLong(KEY_CHECKED, now).putString(KEY_RELEASE, found?.toJson()).apply()
            _state.update {
                val same = found?.version == it.release?.version
                it.copy(
                    release = found,
                    phase = if (same) it.phase else UpdateState.Phase.Idle,
                    upToDate = found == null,
                    ask = found != null && (manual || found.version.toString() != prefs.getString(KEY_LATER, null)),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Güncelleme denetimi: ${e.message}")
            if (manual) _state.update { it.copy(error = "Güncelleme denetlenemedi. İnternetini kontrol edip yeniden dene.") }
        } finally {
            _state.update { it.copy(checking = false) }
        }
    }

    /** Pencereyi yeniden açar (ana ekrandaki ve Ayarlar'daki düğme). */
    fun show() = _state.update { it.copy(ask = it.release != null) }

    /** "Şimdi değil": pencere kapanır, düğme kalır. */
    fun later() {
        _state.value.release?.let { prefs.edit().putString(KEY_LATER, it.version.toString()).apply() }
        _state.update { it.copy(ask = false, error = null) }
    }

    /** İndirir (daha önce indiyse atlar), denetler ve kurulumu başlatır. */
    fun downloadAndInstall() {
        val release = _state.value.release ?: return
        if (download?.isActive == true) return
        download = scope.launch {
            val apk = file(release)
            try {
                if (!apk.exists()) {
                    _state.update { it.copy(phase = UpdateState.Phase.Downloading, progress = 0f, error = null) }
                    withContext(Dispatchers.IO) { dir.listFiles()?.forEach(File::delete) }
                    source.download(release, apk) { p -> _state.update { it.copy(progress = p) } }
                }
                val problem = withContext(Dispatchers.IO) { installer.problem(apk) }
                if (problem != null) {
                    apk.delete()
                    fail(problem)
                    return@launch
                }
                _state.update { it.copy(phase = UpdateState.Phase.Ready, error = null) }
                if (!installer.canInstall()) {
                    _state.update { it.copy(phase = UpdateState.Phase.NeedsPermission) }
                    return@launch
                }
                _state.update { it.copy(phase = UpdateState.Phase.Installing) }
                prefs.edit().putBoolean(KEY_RECONNECT, VpnState.state.value == ConnectionState.Connected).commit()
                withContext(Dispatchers.IO) { installer.install(apk) }
            } catch (e: CancellationException) {
                _state.update { it.copy(phase = UpdateState.Phase.Idle) }
                throw e
            } catch (e: IOException) {
                Log.w(TAG, "Güncelleme: ${e.message}")
                fail("İndirilemedi: ${e.message ?: "bağlantı koptu"}. Yeniden dene.")
            } catch (e: Exception) {
                Log.w(TAG, "Güncelleme", e)
                fail("Kurulum başlatılamadı.")
            }
        }
    }

    fun cancelDownload() {
        download?.cancel()
    }

    /** İzin ekranından dönüldü: izin verildiyse kurulum kendiliğinden sürer. */
    fun onResume() {
        val phase = _state.value.phase
        if (phase == UpdateState.Phase.NeedsPermission && installer.canInstall()) {
            _state.update { it.copy(phase = UpdateState.Phase.Ready) }
            downloadAndInstall()
        }
    }

    internal fun installFailed(reason: String?, session: Int = -1) {
        if (session != -1 && installer.session != -1 && session != installer.session) return
        prefs.edit().remove(KEY_RECONNECT).apply()
        _state.update { it.copy(phase = UpdateState.Phase.Ready, error = reason) }
    }

    private fun fail(reason: String) = _state.update { it.copy(phase = UpdateState.Phase.Idle, error = reason) }

    /**
     * Yeni sürümün ilk çalışması: artıklar silinir; öncesinde bağlıysak true.
     * [byUs]: güncellemeyi bu ekrandan başlattıysak çağrılır.
     */
    internal fun finishUpdate(byUs: () -> Unit = {}): Boolean {
        if (prefs.contains(KEY_RECONNECT)) byUs()
        val reconnect = prefs.getBoolean(KEY_RECONNECT, false)
        prefs.edit().remove(KEY_RECONNECT).remove(KEY_RELEASE).remove(KEY_LATER).apply()
        _state.value = UpdateState()
        scope.launch(Dispatchers.IO) { dir.deleteRecursively() }
        return reconnect
    }

    /** Uygulama kapalıyken (tünel açık) bulunan güncelleme, sürüm başına bir kez bildirilir. */
    suspend fun checkAndNotify() {
        checkQuietly()
        val release = _state.value.release ?: return
        val version = release.version.toString()
        if (prefs.getString(KEY_NOTIFIED, null) == version || prefs.getString(KEY_LATER, null) == version) return
        prefs.edit().putString(KEY_NOTIFIED, version).apply()
        NotificationUtils.notifyUpdate(context, version, release.notes.firstOrNull())
    }

    companion object {
        private const val TAG = "UpdateCenter"
        const val CHECK_INTERVAL_MS = 6L * 60 * 60 * 1000
        private const val KEY_CHECKED = "checked_at"
        private const val KEY_RELEASE = "release"
        private const val KEY_LATER = "later"
        private const val KEY_NOTIFIED = "notified"
        private const val KEY_RECONNECT = "reconnect"

        @Volatile private var instance: UpdateCenter? = null

        fun get(context: Context): UpdateCenter = instance ?: synchronized(this) {
            instance ?: UpdateCenter(context.applicationContext).also { instance = it }
        }

        /** Test: sahte kaynakla kurulmuş merkez. */
        internal fun replaceForTest(center: UpdateCenter?) { instance = center }
    }
}
