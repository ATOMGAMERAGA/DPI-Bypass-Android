package net.atom.dpibypass.ui

import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import net.atom.dpibypass.BuildConfig
import net.atom.dpibypass.isp.networkChanges
import net.atom.dpibypass.util.HostList
import net.atom.dpibypass.util.searchKey
import android.app.Application
import android.content.pm.ApplicationInfo
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.atom.dpibypass.data.AppFilterMode
import net.atom.dpibypass.data.ConnectionState
import net.atom.dpibypass.data.OperationMode
import net.atom.dpibypass.data.Settings
import net.atom.dpibypass.data.SettingsRepository
import net.atom.dpibypass.data.ThemePref
import net.atom.dpibypass.diagnostics.HealthCheck
import net.atom.dpibypass.diagnostics.HealthItem
import net.atom.dpibypass.diagnostics.SpeedResult
import net.atom.dpibypass.diagnostics.SpeedTest
import net.atom.dpibypass.dns.DohProvider
import net.atom.dpibypass.dns.DohResolver
import net.atom.dpibypass.engine.EngineOwnership
import net.atom.dpibypass.isp.Isp
import net.atom.dpibypass.isp.IspDetector
import net.atom.dpibypass.isp.Transport
import net.atom.dpibypass.strategy.Socks5TestClient
import net.atom.dpibypass.strategy.StrategyPool
import net.atom.dpibypass.strategy.StrategyTestResult
import net.atom.dpibypass.strategy.StrategyTester
import net.atom.dpibypass.update.UpdateCenter
import net.atom.dpibypass.update.UpdateState
import net.atom.dpibypass.engine.LocalPorts
import net.atom.dpibypass.vpn.ServiceController
import net.atom.dpibypass.vpn.VpnState

/** Yüklü uygulama satırı (split tunneling ekranı için). */
data class AppEntry(
    val packageName: String,
    val label: String,
    val system: Boolean,
) {
    /** Arama ve sıralama anahtarı; liste arka planda kurulurken bir kez hesaplanır. */
    val sortKey: String = label.searchKey()
}

/**
 * O an gerçekten bağlı olunan ağın özeti. [isp] çözülene kadar null'dır; ASN
 * sorgusu ağ üzerinden yapıldığı için birkaç yüz milisaniye sürebilir.
 */
data class NetworkInfo(
    val transport: Transport = Transport.Unknown,
    val isp: Isp? = null,
    val resolving: Boolean = false,
) {
    /** Ekranda gösterilecek ad: çözülmüşse ISS adı, değilse taşıyıcı adı. */
    fun label(fallback: String): String = isp?.displayName
        ?: if (resolving) "Algılanıyor…" else fallback
}

class AppViewModel(app: Application) : AndroidViewModel(app), net.atom.dpibypass.ui.social.GuideBridge {

    private val repo = SettingsRepository(app)

    /**
     * Başlangıç değeri `Settings(loaded = false)`: DataStore okunana kadar arayüz
     * bunu kullanıcının gerçek tercihi gibi UYGULAMAMALI (bkz. [Settings.loaded]).
     */
    val settings: StateFlow<Settings> =
        repo.settings.stateIn(viewModelScope, SharingStarted.Eagerly, Settings())

    /** Son kaydetme hatası; arayüz "Kaydedildi" yerine bunu gösterir. */
    private val _saveError = MutableStateFlow<String?>(null)
    val saveError: StateFlow<String?> = _saveError.asStateFlow()
    fun clearSaveError() { _saveError.value = null }

    /** Bağlantı kurulamadıysa kullanıcıya gösterilecek neden. */
    val connectionFailure: StateFlow<String?> = VpnState.failureReason

    val connectionState: StateFlow<ConnectionState> = VpnState.state
    val profile = VpnState.profile

    /** Bağlantının kurulduğu an (epoch ms); ana ekrandaki süre sayacı okur. */
    val connectedSince: StateFlow<Long> = VpnState.connectedSince

    /**
     * Tünel açıkken uygulamalara gerçekten verilen DNS adresleri. Boşsa tünel
     * kapalıdır ve ayarlar ekranı yalnızca "verilecek" önizlemeyi gösterir.
     */
    val activeDnsServers: StateFlow<List<String>> = VpnState.dnsServers

    // ---- canlı strateji testi ----
    private val _testResults = MutableStateFlow<List<StrategyTestResult>>(emptyList())
    val testResults: StateFlow<List<StrategyTestResult>> = _testResults.asStateFlow()

    private val _testing = MutableStateFlow(false)
    val testing: StateFlow<Boolean> = _testing.asStateFlow()

    /** Son test sonuna kadar sürdü ama hiçbir yöntem çalışmadı. */
    private val _testFailed = MutableStateFlow(false)
    val testFailed: StateFlow<Boolean> = _testFailed.asStateFlow()

    private val _testWinner = MutableStateFlow<StrategyTestResult?>(null)
    val testWinner: StateFlow<StrategyTestResult?> = _testWinner.asStateFlow()

    // ---- yüklü uygulamalar ----
    private var appsJob: Job? = null
    private val _apps = MutableStateFlow<List<AppEntry>>(emptyList())
    val apps: StateFlow<List<AppEntry>> = _apps.asStateFlow()

    // ---- aktif ağ ----
    private val _network = MutableStateFlow(NetworkInfo())
    val network: StateFlow<NetworkInfo> = _network.asStateFlow()

    /**
     * Sosyal Erişim bildirimlerinin bağlamı. Tek yerde hesaplanır ki rehberin
     * açılış anındaki bağlamı ile kabul anındaki bağlamı AYNI kurala göre
     * karşılaştırılsın (bkz. [net.atom.dpibypass.social.RouteContexts]).
     */
    val routeContext: StateFlow<net.atom.dpibypass.social.RouteContext?> by lazy {
        combine(settings, network, VpnState.profile, VpnState.state,
            net.atom.dpibypass.social.SocialAccessRuntime.coordinator.state) { s, n, profile, connection, trial ->
            net.atom.dpibypass.social.RouteContexts.of(
                networkResolving = n.resolving, transport = n.transport.name, ispFamily = n.isp?.family?.name,
                contextGeneration = trial.contextGeneration, engineConnected = connection == ConnectionState.Connected,
                engineStrategy = profile?.strategyId, trial = trial,
                dnsKey = "${s.dohProvider.name}:${s.customDohUrl.hashCode()}", disableQuic = s.disableQuic,
                scopeKey = "${s.appFilterMode.name}:${s.selectedApps.sorted().hashCode()}", vodafone = s.vodafoneUnlimitedMode,
                processId = net.atom.dpibypass.social.SocialAccessRuntime.processId,
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    }

    /** Son VPN izni penceresinin sonucu (rehber reddi ayrı bir düzeltme adımıyla gösterir). */
    private val _vpnPermissionDenied = MutableStateFlow(false)
    val vpnPermissionDenied: StateFlow<Boolean> = _vpnPermissionDenied.asStateFlow()
    fun onVpnPermissionResult(granted: Boolean) { _vpnPermissionDenied.value = !granted }
    fun clearVpnPermissionDenied() { _vpnPermissionDenied.value = false }

    override fun routeContextNow(): net.atom.dpibypass.social.RouteContext? = routeContext.value
    override fun settingsNow(): Settings = settings.value
    override fun ispFamilyNow() = socialIspFamily()
    override suspend fun saveSocialMode(mode: net.atom.dpibypass.social.TestMode) { repo.setSocialAccessMode(mode) }

    // ---- uygulama içi güncelleme ----
    // Google Play sürümünde hiç kurulmaz: orada yalnız Play günceller, uygulama yeni sürüm sormaz.
    private val updates = if (BuildConfig.SELF_UPDATE) UpdateCenter.get(app) else null
    val update: StateFlow<UpdateState> = updates?.state ?: MutableStateFlow(UpdateState())
    fun checkUpdate() { updates?.checkNow() }
    fun showUpdate() { updates?.show() }
    fun updateLater() { updates?.later() }
    fun installUpdate() { updates?.downloadAndInstall() }
    fun cancelUpdate() { updates?.cancelDownload() }

    /** Ekran öne geldi: izin verildiyse kurulum sürer, zamanı geldiyse yeni sürüm sorulur. */
    fun onResume() {
        if (updates == null) return
        updates.onResume()
        viewModelScope.launch {
            val s = repo.settings.first()
            if (s.updateCheck && s.onboardingDone) updates.checkQuietly()
        }
    }

    // ---- sorun giderme ----
    val pausedUntil: StateFlow<Long> = VpnState.pausedUntil

    private val _health = MutableStateFlow<List<HealthItem>?>(null)
    /** Son denetimin satırları; hiç yapılmadıysa null. */
    val health: StateFlow<List<HealthItem>?> = _health.asStateFlow()
    private val _healthRunning = MutableStateFlow(false)
    val healthRunning: StateFlow<Boolean> = _healthRunning.asStateFlow()

    fun runHealthCheck() {
        if (_healthRunning.value) return
        _healthRunning.value = true
        viewModelScope.launch {
            try {
                val s = settings.value
                val doh = DohResolver.of(s)
                val connected = connectionState.value == ConnectionState.Connected
                _health.value = HealthCheck(
                    transport = IspDetector(getApplication<Application>())::activeTransport,
                    resolve = doh::resolve,
                    throughEngine = if (!connected) null else { ip, host -> Socks5TestClient.testTls(LocalPorts.proxy, ip, host) },
                    hosts = (StrategyTester.DEFAULT_BLOCKED_HOSTS + extraHosts(s)).distinct().take(6),
                ).run()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("AppViewModel", "Denetim yarıda kaldı: ${e.message}")
            } finally {
                _healthRunning.value = false
            }
        }
    }

    /** Hatırlanan yöntemleri unutup baştan tarar; tünel açıksa hemen yeniden bağlanır. */
    fun rescan() = launch {
        repo.forgetNetworkProfiles()
        repo.setAdvancedEnabled(false)
        repo.setOperationMode(OperationMode.Auto)
        _health.value = null
        if (connectionState.value == ConnectionState.Connected) ServiceController.reconnect(getApplication<Application>(), visible = true)
    }

    private val _speed = MutableStateFlow<SpeedResult?>(null)
    val speed: StateFlow<SpeedResult?> = _speed.asStateFlow()
    private var speedJob: Job? = null

    fun runSpeedTest() {
        if (speedJob?.isActive == true) return
        speedJob = viewModelScope.launch {
            val connected = connectionState.value == ConnectionState.Connected
            SpeedTest(proxyPort = if (connected) LocalPorts.proxy else null).run { _speed.value = it }
        }
    }

    init {
        net.atom.dpibypass.social.SocialAccessRuntime.initialize(app)
        net.atom.dpibypass.ui.social.SocialGuideHost.attach(this)
        // Bağlam akışı hemen başlasın: rehber ilk açılışı okurken null görmesin.
        routeContext.value
        // Wi-Fi ↔ mobil geçişinde Durum ekranı açıkken de gösterilen ağ yenilenir.
        viewModelScope.launch {
            networkChanges(app).catch { }.onStart { emit(Unit) }.collectLatest {
                delay(NETWORK_SETTLE_MS)
                refreshNetwork()
            }
        }
        // Sosyal Erişim açık/kapalı durumu, kaydedilmiş GERÇEK değerden izlenir.
        // `settings` StateFlow'u DataStore okunana kadar varsayılan `Settings()`
        // (kapalı) yayınlar; eskiden ekran bu ilk değeri görüp süren bir denemeyi
        // durdurabiliyordu.
        viewModelScope.launch {
            // Okuma hatasında varsayılan "kapalı" değeri gerçek tercih sayılmaz.
            repo.settings.filter { !it.readError }.map { it.socialAccessEnabled }.distinctUntilChanged().collect { enabled ->
                net.atom.dpibypass.social.SocialAccessRuntime.coordinator.enabled(enabled)
                net.atom.dpibypass.social.SocialAccessRuntime.observeNetworks(enabled)
            }
        }
    }

    private var networkRefresh: Job? = null

    /**
     * Aktif ağı yeniden çözer. Taşıyıcı (Wi-Fi / mobil) anında bilinir ve hemen
     * yayınlanır; ISS adı ağ üzerinden geldiği için arkadan tamamlanır. Böylece
     * ekran "Bilinmiyor"da takılı kalmaz, kademeli olarak dolar.
     */
    fun refreshNetwork() {
        val detector = IspDetector(getApplication<Application>())
        // Önceki ağın geç gelen sağlayıcı adı yenisinin üstüne yazılmasın.
        networkRefresh?.cancel()
        networkRefresh = viewModelScope.launch {
            // Sistem servisine soru: ana iş parçacığında sorulunca ana ekranın açılışı takılıyordu.
            val transport = withContext(Dispatchers.IO) { runCatching { detector.activeTransport() }.getOrDefault(Transport.Unknown) }
            _network.value = NetworkInfo(transport = transport, isp = null, resolving = true)
            val isp = runCatching { detector.bestGuess() }.getOrNull()
            ensureActive()
            _network.value = NetworkInfo(transport = transport, isp = isp, resolving = false)
        }
    }

    // ---- ayar setter'ları ----
    fun setOperationMode(mode: OperationMode) = launch { repo.setOperationMode(mode) }
    fun setSelectedIsp(isp: Isp) = launch { repo.setSelectedIsp(isp) }
    /** Hazır strateji seçmek serbest argümanı bırakır; açık kalırsa seçilen hiç uygulanmazdı. */
    fun setSelectedStrategy(id: String) = launch {
        repo.setSelectedStrategy(id)
        repo.setAdvancedEnabled(false)
    }
    fun setAdvancedEnabled(v: Boolean) = launch { repo.setAdvancedEnabled(v) }
    fun setAdvancedArgs(v: String) = launch { repo.setAdvancedArgs(v) }
    fun setDohProvider(p: DohProvider) = launch { repo.setDohProvider(p) }
    fun setCustomDohUrl(v: String) = launch { repo.setCustomDohUrl(v) }
    fun setAppFilterMode(m: AppFilterMode) = launch { repo.setAppFilterMode(m) }
    /** DataStore içinde atomik: hızlı art arda dokunuşlarda seçim kaybolmaz. */
    fun toggleApp(pkg: String, selected: Boolean) = launch {
        repo.updateSelectedApps { if (selected) it + pkg else it - pkg }
    }
    fun clearSelectedApps() = launch { repo.setSelectedApps(emptySet()) }
    fun setAutoConnectOnBoot(v: Boolean) = launch { repo.setAutoConnectOnBoot(v) }
    fun setVodafoneUnlimitedMode(v: Boolean) = launch { repo.setVodafoneUnlimitedMode(v) }
    val vodafoneModeActive: StateFlow<Boolean> = VpnState.vodafoneModeActive
    fun setTheme(t: ThemePref) = launch { repo.setTheme(t) }
    fun setReduceMotion(v: Boolean) = launch { repo.setReduceMotion(v) }
    fun setLowLatency(v: Boolean) = launch { repo.setLowLatency(v) }
    fun setUpdateCheck(v: Boolean) = launch { repo.setUpdateCheck(v) }
    fun setHaptics(v: Boolean) = launch { repo.setHaptics(v) }
    fun setDisableQuic(v: Boolean) = launch { repo.setDisableQuic(v) }
    fun setExtraBlockedHosts(v: String) = launch { repo.setExtraBlockedHosts(v) }
    fun setOnboardingDone(v: Boolean) = launch { repo.setOnboardingDone(v) }
    fun setSamsungVpnIndicator(v: Boolean) = launch { repo.setSamsungVpnIndicator(v) }
    fun setSocialAccessEnabled(v: Boolean) = launch { repo.setSocialAccessEnabled(v) }
    fun setSocialPlatform(id: String, selected: Boolean) = launch {
        repo.updateSocialPlatforms { if (selected) it + id else it - id }
    }
    fun setSocialTargetUrl(v: String) = launch { repo.setSocialTargetUrl(v) }
    fun setSocialBrowserPackage(v: String) = launch { repo.setSocialBrowserPackage(v) }
    fun setSocialPrimary(id: String) = launch { repo.setSocialPrimary(id) }
    /** Kapsam dışındaki platform için tek adımlı düzeltme (kullanıcının açık komutu). */
    fun bringIntoScope(packages: Set<String>) = launch { repo.bringIntoScope(packages) }
    fun restoreScopeBackup() = launch { repo.restoreScopeBackup() }

    // ---- yurt dışı çıkış (e-Devlet doğrulaması olmadan erişim) ----
    val exitStatus = net.atom.dpibypass.social.ExitStatusBoard.status
    val exitProbe = net.atom.dpibypass.social.ExitStatusBoard.probe
    fun setExitEnabled(v: Boolean) = launch { repo.setExitEnabled(v) }
    fun setExitServer(v: String) = launch { repo.setExitServer(v) }
    fun setExitExtraDomains(v: String) = launch { repo.setExitExtraDomains(v) }
    fun setExitPlatform(id: String, selected: Boolean) = launch {
        repo.updateExitPlatforms { if (selected) it + id else it - id }
    }

    private val _exitChecking = MutableStateFlow(false)
    val exitChecking: StateFlow<Boolean> = _exitChecking.asStateFlow()

    /** Yazılan sunucuyu tünelden bağımsız olarak dener ve çıkış ülkesini ölçer. */
    fun checkExitServer(raw: String) {
        val server = net.atom.dpibypass.social.ExitServer.parse(raw) ?: return
        if (_exitChecking.value) return
        _exitChecking.value = true
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                net.atom.dpibypass.social.ExitProbe.check(server)
            }
            net.atom.dpibypass.social.ExitStatusBoard.probed(result)
            _exitChecking.value = false
        }
    }
    // ---- VPN Tüneli (Windscribe / Proton VPN WireGuard) ----
    val vpnStatus: StateFlow<net.atom.dpibypass.wg.WgStatus> = net.atom.dpibypass.wg.WgEngine.status
    val vpnProbe: StateFlow<net.atom.dpibypass.social.ExitProbe.Result?> = net.atom.dpibypass.wg.WgEngine.probe
    val vpnBridgeAvailable: Boolean get() = net.atom.dpibypass.wg.WgNative.available

    fun setVpnTunnelEnabled(v: Boolean) = launch { repo.setVpnTunnelEnabled(v) }
    fun setVpnConflictAsk(v: Boolean) = launch { repo.setVpnConflictAsk(v) }
    fun setVpnApp(pkg: String, selected: Boolean) = launch { repo.updateVpnApps { if (selected) it + pkg else it - pkg } }
    fun clearVpnApps() = launch { repo.updateVpnApps { emptySet() } }

    /** Sosyal Erişim çıkışını VPN Tüneli'ne bağlar (platform seçimi boşsa önerilenleri ekler). */
    fun setExitViaVpn(v: Boolean) = launch {
        repo.setExitViaVpn(v)
        if (v && settings.value.exitPlatforms.isEmpty() && settings.value.exitExtraDomains.isBlank()) {
            repo.updateExitPlatforms {
                setOf(net.atom.dpibypass.social.ExitPlatform.INSTAGRAM, net.atom.dpibypass.social.ExitPlatform.X,
                    net.atom.dpibypass.social.ExitPlatform.TIKTOK, net.atom.dpibypass.social.ExitPlatform.YOUTUBE,
                    net.atom.dpibypass.social.ExitPlatform.FACEBOOK).map { it.id }.toSet()
            }
        }
    }

    /** Son içe aktarma/yapıştırma sonucu (hata ya da özet); arayüz gösterir. */
    private val _vpnImportMessage = MutableStateFlow<String?>(null)
    val vpnImportMessage: StateFlow<String?> = _vpnImportMessage.asStateFlow()

    /**
     * WireGuard yapılandırmasını doğrular ve kaydeder. Geçersizse kaydetmez,
     * nedenini döndürür. İlk geçerli yapılandırmada VPN Tüneli açılır.
     */
    fun saveVpnConfig(text: String) {
        when (val r = net.atom.dpibypass.wg.WireGuardConfig.parse(text)) {
            is net.atom.dpibypass.wg.WireGuardConfig.ParseResult.Error -> _vpnImportMessage.value = r.message
            is net.atom.dpibypass.wg.WireGuardConfig.ParseResult.Ok -> {
                _vpnImportMessage.value = "Eklendi: ${r.config.summary}"
                net.atom.dpibypass.wg.WgEngine.probed(null)
                launch {
                    repo.setVpnConfig(text.trim())
                    repo.setVpnTunnelEnabled(true)
                }
            }
        }
    }

    fun removeVpnConfig() = launch {
        repo.setVpnConfig("")
        repo.setVpnTunnelEnabled(false)
        net.atom.dpibypass.wg.WgEngine.probed(null)
        _vpnImportMessage.value = null
    }

    /** Dosya seçiciden gelen .conf dosyasını okur (en çok 64 KB). */
    fun importVpnConfig(uri: android.net.Uri) {
        viewModelScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().contentResolver.openInputStream(uri)?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        while (out.size() < 64 * 1024) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                        out.toString("UTF-8")
                    }
                }.getOrNull()
            }
            if (text == null) _vpnImportMessage.value = "Dosya okunamadı." else saveVpnConfig(text)
        }
    }

    private val _vpnChecking = MutableStateFlow(false)
    val vpnChecking: StateFlow<Boolean> = _vpnChecking.asStateFlow()

    /**
     * VPN Tüneli'ni dener ve çıkış ülkesini ölçer. DPI bağlantısı kapalıyken de
     * çalışır: köprü geçici olarak açılır (DPI Bypass kendi tünelinin dışındadır).
     */
    fun testVpn() {
        val config = net.atom.dpibypass.wg.WireGuardConfig.parseOrNull(settings.value.vpnConfig) ?: return
        if (_vpnChecking.value) return
        _vpnChecking.value = true
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching {
                val engine = net.atom.dpibypass.wg.WgEngine
                val doh = DohResolver.of(settings.value)
                val err = engine.acquire(engine.OWNER_TEST, config) { host -> doh.resolve(host) }
                try {
                    if (err != null) net.atom.dpibypass.social.ExitProbe.Result(false, error = err)
                    else net.atom.dpibypass.social.ExitProbe.check(engine.server, timeoutMs = 15_000)
                } finally {
                    if (err == null) engine.release(engine.OWNER_TEST)
                }
            }.getOrElse { net.atom.dpibypass.social.ExitProbe.Result(false, error = it.message ?: "error") } }
            net.atom.dpibypass.wg.WgEngine.probed(result)
            _vpnChecking.value = false
        }
    }

    /** VPN ekranı açıkken canlı sayaçları yeniler. */
    fun refreshVpnStatus() {
        viewModelScope.launch(Dispatchers.IO) { net.atom.dpibypass.wg.WgEngine.refresh() }
    }

    // ---- başka bir VPN uygulaması açık mı? ----

    /** Bağlanmadan önce gösterilecek "başka VPN açık" uyarısı. */
    data class VpnConflict(val apps: List<String>, val tunnelReady: Boolean)

    private val _vpnConflict = MutableStateFlow<VpnConflict?>(null)
    val vpnConflict: StateFlow<VpnConflict?> = _vpnConflict.asStateFlow()
    fun dismissVpnConflict() { _vpnConflict.value = null }

    /**
     * Başka bir VPN (Windscribe, Proton VPN…) açıksa uyarıyı gösterir ve true
     * döner: Android aynı anda tek VPN'e izin verdiği için DPI Bypass açılınca o
     * kapanır. Kullanıcı "bu uyarıyı gösterme" dediyse ya da kendi tünelimiz
     * zaten açıksa false.
     */
    fun checkVpnConflict(): Boolean {
        val s = settings.value
        if (!s.vpnConflictAsk || connectionState.value == ConnectionState.Connected) return false
        val app = getApplication<Application>()
        if (!net.atom.dpibypass.wg.OtherVpn.active(app)) return false
        _vpnConflict.value = VpnConflict(
            apps = net.atom.dpibypass.wg.OtherVpn.installedNames(app),
            tunnelReady = net.atom.dpibypass.vpn.VpnTunnelConfig.from(s) != null,
        )
        return true
    }

    fun setSocialAccessMode(v: net.atom.dpibypass.social.TestMode) = launch {
        repo.setSocialAccessMode(v)
        if (v == net.atom.dpibypass.social.TestMode.MANUAL) net.atom.dpibypass.social.SocialAccessRuntime.coordinator.manual()
        else net.atom.dpibypass.social.SocialAccessRuntime.coordinator.automatic()
    }

    /**
     * Yalnız tercihi kaydeder; süren ya da biten bir denemeye dokunmaz (rehberde kip,
     * yeni tur başlatılırken o tura verilir). [setSocialAccessMode] ise süren denemeyi
     * de o kipe geçirir (Gelişmiş ayarlar).
     */
    fun saveSocialModeOnly(v: net.atom.dpibypass.social.TestMode) = launch { repo.setSocialAccessMode(v) }

    /** Sosyal Erişim yöntem sırası: o an bağlı olunan ağın ISS ailesine göre. */
    fun socialIspFamily() = (network.value.isp ?: settings.value.selectedIsp).family

    /**
     * Sosyal Erişim'de onaylanan yerel DPI profilini kullanıcının MANUEL strateji
     * seçimi de yapar (açık komut). Otomatik kipte ağ profili, plan onaylandığında
     * servis tarafından zaten yazılır. Strateji tüneli yeniden kurdurmaz.
     * [onDone] yalnız kayıt GERÇEKTEN başarılı olunca true alır.
     */
    fun keepSocialStrategy(strategyId: String, onDone: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val ok = StrategyPool.byId(strategyId) != null && runCatching {
                repo.setSelectedStrategy(strategyId)
                val detector = IspDetector(getApplication<Application>())
                val transport = detector.activeTransport()
                val isp = network.value.isp ?: runCatching { detector.bestGuess() }.getOrNull() ?: settings.value.selectedIsp
                repo.saveNetworkProfile(IspDetector.networkKey(transport, isp), strategyId)
            }.isSuccess
            if (!ok) _saveError.value = "Profil kaydedilemedi; ayarlar değişmedi."
            onDone(ok)
        }
    }

    /**
     * "Sadece Discord" modu: uygulama yalnızca Discord'un trafiğini tünelden
     * geçirir (split tunneling → Include, seçili = Discord) ve en iyi stratejiyi
     * otomatik bulur. Kurulum sihirbazından çağrılır.
     */
    fun enableDiscordOnlyMode() = launch {
        // Tek atomik yazım; önceki kapsam yedeklenir ve geri yüklenebilir.
        repo.enableOnlyApps(setOf(DISCORD_PACKAGE))
    }

    /**
     * Test şu an çalıştırılabilir mi? ByeDPI'ın native durumu tekildir (global
     * `params`): tünel açıkken ikinci bir motor örneği açmak çalışan tüneli
     * bozar. Bu yüzden test yalnızca tünel kapalıyken yapılır.
     */
    val canRunTest: StateFlow<Boolean> = connectionState
        .map { it == ConnectionState.Disconnected || it == ConnectionState.Failed }
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /**
     * Canlı strateji testi — VPN kurmadan, yerel SOCKS + DoH ile her preset'i tek
     * tek dener; en düşük ping'li çalışanı seçer ve kaydeder. "Gerçek interneti
     * yavaşlatmadan" testin çekirdeği burasıdır.
     *
     * Kazanan iki yere yazılır: manuel kipte önseçili olsun diye ayarlara, ve bu
     * ağın profiline — böylece "Otomatik"te bağlanırken hızlı yol doğrudan bu
     * stratejiyi doğrular. Testin bulduğu kazanan ile bağlanmanın seçtiği
     * strateji artık ayrışmaz.
     */
    private var testJob: Job? = null

    fun runStrategyTest() {
        if (_testing.value || !canRunTest.value) return
        // Motor tekil: VPN (ya da başka bir test) sahipken test başlamaz. Kullanıcı
        // test sürerken bağlanırsa servis testi iptal ettirir (bkz. EngineOwnership).
        val token = EngineOwnership.tryAcquire(EngineOwnership.Owner.STRATEGY_TEST) { testJob?.cancel() } ?: return
        _testing.value = true
        _testWinner.value = null
        _testFailed.value = false
        testJob = viewModelScope.launch {
            try {
                val s = settings.value
                val doh = DohResolver.of(s)
                val tester = StrategyTester(viewModelScope, doh, s.vodafoneUnlimitedMode)
                val detector = IspDetector(getApplication<Application>())
                // Testin sıralaması da gerçek ağa göre yapılır: ev Wi-Fi'ında
                // SIM operatörünün stratejileriyle başlamak zaman kaybıdır.
                val transport = detector.activeTransport()
                val isp = detector.bestGuess() ?: s.selectedIsp
                val ordered = StrategyPool.orderedFor(isp.family)
                val social = if (s.socialAccessEnabled) net.atom.dpibypass.social.SocialAccessRuntime.probeHosts(s.socialPlatforms) else emptyList()
                val hosts = (StrategyTester.DEFAULT_BLOCKED_HOSTS + extraHosts(s) + social).distinct()

                // Tester sonuçlarını UI'a canlı yansıt. Test işinin çocuğudur:
                // test iptal edilirse ayna da durur.
                val mirror = this.launch {
                    tester.results.collect { _testResults.value = it }
                }
                // Tanı ekranı: süre bütçesi yok — kullanıcıya tüm preset sonuçları
                // gösterilir, ölçüm de cömert zaman aşımıyla yapılır.
                val best = tester.run(
                    strategies = ordered,
                    blockedHosts = hosts,
                    timeoutMs = StrategyTester.DEFAULT_TIMEOUT_MS,
                )
                mirror.cancel()
                _testResults.value = tester.results.value
                _testFailed.value = best == null
                if (best != null) {
                    repo.setSelectedStrategy(best.first.id)
                    repo.saveNetworkProfile(
                        IspDetector.networkKey(transport, isp),
                        best.first.id,
                    )
                    _testWinner.value = _testResults.value.firstOrNull { it.strategy.id == best.first.id }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _saveError.value = "Strateji testi tamamlanamadı."
            } finally {
                _testing.value = false
                EngineOwnership.release(token)
            }
        }
    }

    /** Her açılışta yeniden okunur ki yeni kurulan ya da kaldırılan uygulamalar listede doğru görünsün. */
    fun loadInstalledApps() {
        if (appsJob?.isActive == true) return
        appsJob = viewModelScope.launch {
            val list = withContext(Dispatchers.IO) { runCatching {
                val pm = getApplication<Application>().packageManager
                val self = getApplication<Application>().packageName
                pm.getInstalledApplications(0)
                    .asSequence()
                    .filter { it.packageName != self }
                    // İnternet izni olanları öne çıkarmak yerine hepsini gösteriyoruz;
                    // sık kullanılanlar UI'da üste alınır.
                    .map {
                        AppEntry(
                            packageName = it.packageName,
                            label = pm.getApplicationLabel(it).toString(),
                            system = (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                        )
                    }
                    .sortedWith(compareBy({ it.system }, { it.sortKey }))
                    .toList()
            }.getOrNull() }
            if (list != null) _apps.value = list
        }
    }

    override fun onCleared() {
        net.atom.dpibypass.ui.social.SocialGuideHost.detach(this)
        super.onCleared()
    }

    private fun extraHosts(s: Settings): List<String> =
        HostList.parse(s.extraBlockedHosts)

    /** Ayar yazımı başarısız olursa uygulama çökmez ve sessiz de kalmaz. */
    private fun launch(block: suspend () -> Unit) {
        viewModelScope.launch {
            try { block() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { _saveError.value = "Ayar kaydedilemedi; önceki değer geçerli." }
        }
    }

    companion object {
        const val DISCORD_PACKAGE = "com.discord"
        private const val NETWORK_SETTLE_MS = 250L
    }
}
