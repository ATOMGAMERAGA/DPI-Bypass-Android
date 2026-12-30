package net.atom.dpibypass.vpn

import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.atom.dpibypass.BuildConfig
import net.atom.dpibypass.R
import net.atom.dpibypass.data.ActiveProfile
import net.atom.dpibypass.data.ConnectionState
import net.atom.dpibypass.data.Settings
import net.atom.dpibypass.data.SettingsRepository
import net.atom.dpibypass.dns.DnsPlan
import net.atom.dpibypass.dns.DnsPlanner
import net.atom.dpibypass.dns.DohProvider
import net.atom.dpibypass.dns.DohResolver
import net.atom.dpibypass.engine.LocalPorts
import net.atom.dpibypass.util.HostList
import net.atom.dpibypass.util.NotificationUtils.Phase
import net.atom.dpibypass.engine.ByeDpiProxy
import net.atom.dpibypass.engine.EngineOwnership
import net.atom.dpibypass.engine.TProxyService
import net.atom.dpibypass.isp.IspDetector
import net.atom.dpibypass.isp.Transport
import net.atom.dpibypass.isp.networkChanges
import net.atom.dpibypass.strategy.Strategy
import net.atom.dpibypass.strategy.StrategyPool
import net.atom.dpibypass.strategy.StrategyScore
import net.atom.dpibypass.strategy.StrategyTester
import net.atom.dpibypass.update.UpdateCenter
import net.atom.dpibypass.util.NotificationUtils
import net.atom.dpibypass.util.shellSplit
import java.io.File
import net.atom.dpibypass.social.AlphaEngine
import net.atom.dpibypass.social.ExitProbe
import net.atom.dpibypass.social.ExitStatusBoard
import net.atom.dpibypass.social.SocialAccessRuntime
import net.atom.dpibypass.social.IneligibleCandidate
import net.atom.dpibypass.wg.WgEngine
import org.json.JSONArray
import org.json.JSONObject
import java.net.Socket
import java.net.InetSocketAddress

/**
 * Ana tünel servisi:
 *   VpnService (TUN) -> hev-socks5-tunnel -> ByeDPI (SOCKS5 + DPI desync) -> İnternet
 *
 * Foreground servis olarak kalıcı bildirimle çalışır. Otomatik modda strateji
 * testini yapar, watchdog ile arka planda ölürse kendini toparlar.
 *
 * PERFORMANS PRENSİBİ: trafik uzak sunucuya YÖNLENDİRİLMEZ; yalnızca bağlantı
 * kurulumundaki ilk paketler yerelde parçalanır. Böylece hız/ping kaybı olmaz.
 */
class DpiVpnService : LifecycleVpnService(), AlphaEngine {

    private lateinit var settingsRepo: SettingsRepository
    private var byeDpiProxy = ByeDpiProxy()
    private var proxyJob: Job? = null
    private var watchdogJob: Job? = null
    private var settingsJob: Job? = null
    private var tunFd: ParcelFileDescriptor? = null
    // Yurt dışı çıkış açıkken hev ile ByeDPI arasındaki yönlendirici (bkz. ExitRouter).
    private var exitRouter: ExitRouter? = null
    private var exitProbeJob: Job? = null
    private var vpnProbeJob: Job? = null
    private val mutex = Mutex()
    private val commands by lazy { CommandQueue(lifecycleScope) }
    /** Her kapatmada artar: kapanmış bir bağlantıya ait gecikmiş iş yenisine dokunmasın. */
    private var session = 0
    private var pauseJob: Job? = null
    private var networkJob: Job? = null
    private var updateJob: Job? = null
    /** Son alınan komutun kimliği; durdurma yalnızca kendisinden yeni komut yoksa servisi kapatır. */
    @Volatile private var lastStartId = 0
    private var inForeground = false
    private var tunStartedAt = 0L
    @Volatile private var stopping = false

    private var currentEngine: EngineChoice? = null
    /** Yöntem bu bağlantıda gerçekten ölçülüp çalıştı mı? İnternetsiz bağlanınca false kalır. */
    private var strategyVerified = false
    private var currentArgs: Array<String> = emptyArray()
    private var currentBaseArgs: Array<String> = emptyArray()
    private var currentVodafoneMode = false
    private var currentLowLatency = false
    private var currentNoQuic = false
    private var appliedConfig: TunnelConfig? = null
    private var currentProfile: ActiveProfile? = null
    private var currentDohUrl: String = DohProvider.Cloudflare.url
    /** Yazılan DNS sunucusunda DoH yoksa uygulamanın kendi sorguları buraya düşer. */
    private var dohFallback: String? = null
    /** O an gerçekten uygulanan DNS planı (bkz. [applyDnsPlan]). */
    private var dnsPlan: DnsPlan? = null
    // Samsung kalıcı VPN durum göstergesi (ayarlardan). Tünel açıkken bildirim
    // kapatılamaz hale gelir; sistem çubuğundaki VPN göstergesi görünür kalır.
    private var persistentIndicator = false
    // Bağlantının kurulduğu an — Now Bar / kilit ekranı bildirimindeki canlı "bağlı
    // süresi" kronometresi buradan sayar.
    private var connectedSince = 0L
    private var alphaOperation: String? = null
    private var alphaPreviousArgs: Array<String>? = null
    private var alphaInstalledArgs: Array<String>? = null
    private var alphaStrategyId: String? = null
    // Sosyal Erişim'de onaylanıp motorun TABANINA alınan plan (bkz. commitAlpha).
    // Taban değiştiği için tünel yeniden kurulumu ve Vodafone modu değişimi bu
    // planı korur; yalnız kullanıcının açık "Planı kaldır" komutu geri alır.
    private var committedOperation: String? = null
    private var committedPreviousBase: Array<String>? = null
    private var committedPreviousProfile: ActiveProfile? = null
    /** Otomatik kipte bu bağlantının ağ anahtarı (taşıyıcı + ISS); manuel kipte null. */
    private var currentNetworkKey: String? = null
    private var currentNetworkId: Long? = null
    private var engineToken: Long? = null

    override fun onCreate() {
        super.onCreate()
        settingsRepo = SettingsRepository(applicationContext)
        SocialAccessRuntime.initialize(applicationContext)
        NotificationUtils.registerChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        lastStartId = startId
        when (intent?.action) {
            // SERVICE_INTERFACE: sistem "Her zaman açık VPN" için servisi kendisi başlatır.
            ACTION_START, VpnService.SERVICE_INTERFACE -> requestStart()
            ACTION_STOP -> requestStop(startId)
            ACTION_PAUSE -> requestPause(startId)
            ACTION_RECONNECT -> requestReconnect()
            // START_STICKY: süreç bağlıyken öldü, sistem servisi yeniden kurdu.
            // İzin hâlâ varsa bağlantı geri getirilir; yoksa servis kapanır.
            null -> if (VpnService.prepare(this) == null) requestStart() else requestStop(startId)
            else -> {
                Log.w(TAG, "Bilinmeyen action: ${intent.action}")
                if (VpnState.state.value == ConnectionState.Disconnected) requestStop(startId)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        // Servis, durdurma yolundan geçmeden yok edildiyse (ör. sistem) native
        // motor ve tünel açık kalmasın. lifecycleScope artık iptal edildiği için
        // temizlik ayrı bir kapsamda, ana iş parçacığını bekletmeden yapılır.
        val token = engineToken
        engineToken = null
        if (tunFd != null || proxyJob != null) {
            stopping = true
            session++
            watchdogJob?.cancel(); settingsJob?.cancel()
            val proxy = byeDpiProxy
            val engine = proxyJob
            val fd = tunFd
            val router = exitRouter
            tunFd = null; exitRouter = null; proxyJob = null
            // Hemen yazılır: geç yazılırsa yeni bir servisin "Bağlanıyor"unu ezerdi.
            VpnState.update(ConnectionState.Disconnected, null)
            cleanup = CoroutineScope(Dispatchers.IO).launch {
                runCatching { TProxyService.TProxyStopService() }
                runCatching { fd?.close() }
                runCatching { router?.close() }
                runCatching { WgEngine.release(WgEngine.OWNER_SERVICE) }
                runCatching { proxy.stopProxy() }
                engine?.join()
                // Motor ancak gerçekten durunca başkasına verilir.
                token?.let(EngineOwnership::release)
            }
        } else {
            token?.let(EngineOwnership::release)
            if (VpnState.isRunning()) VpnState.update(ConnectionState.Disconnected, null)
        }
        VpnState.updatePaused(0L)
        TunnelGuardService.stop(this)
        super.onDestroy()
    }

    override fun onRevoke() {
        Log.i(TAG, "VPN izni geri alındı")
        // Android bunu ana iş parçacığında ÇAĞIRMAZ (binder); komut sırası ve bildirim
        // durumu ise yalnız ana iş parçacığından kullanılır.
        lifecycleScope.launch { requestStop(lastStartId) }
    }

    // ---- yaşam döngüsü ----

    private fun requestStart() {
        clearPause()
        if (commands.isConnecting) {
            Log.i(TAG, "Bağlanma zaten sürüyor")
            return
        }
        // Sıradaki bir kapatma beklenirken de ön planda olunmalı (bkz. requestStop).
        ensureForeground(getString(R.string.status_connecting), Phase.Connecting)
        TunnelGuardService.start(this)
        commands.connect { start() }
    }

    private fun requestStop(stopId: Int) {
        // startForegroundService ile gelindiyse servis kısa süre içinde ön plana
        // geçmek ZORUNDADIR; geçmeden durursa Android uygulamayı çökertir
        // ("did not then call Service.startForeground"). Servis zaten çalışmıyor
        // olsa bile (ör. bildirimden/kısayoldan "Kes") bu sözleşme yerine getirilir.
        ensureForeground()
        clearPause()
        commands.stop { stop(stopId = stopId) }
    }

    /**
     * Tüneli kısa süre kapatır, sonra kendisi bağlanır: VPN açıkken çalışmayan
     * uygulamalar (bankalar gibi) için. Servis ön planda kalır; süre bitmeden
     * bildirimden "Bağlan" ya da "Kes" denebilir.
     */
    private fun requestPause(startId: Int) {
        // Koruma kapalıyken eski bir kısayoldan gelen "Duraklat", 5 dakika sonra
        // kendiliğinden bağlanmaya yol açmasın.
        if (!VpnState.isRunning() && !commands.isConnecting && VpnState.pausedUntil.value == 0L) return requestStop(startId)
        ensureForeground()
        clearPause()
        val until = System.currentTimeMillis() + PAUSE_MINUTES * 60_000L
        val stopped = commands.stop { stop(keepService = true) }
        pauseJob = lifecycleScope.launch {
            stopped.join()
            connectedSince = 0L
            VpnState.updatePaused(until)
            goForeground(getString(R.string.status_paused, PAUSE_MINUTES), Phase.Paused)
            // Telefon uyurken bekleme sayacı durur; duvar saatine bakılır ki süre uzamasın.
            while (System.currentTimeMillis() < until) delay((until - System.currentTimeMillis()).coerceIn(1L, 15_000L))
            pauseJob = null
            requestStart()
        }
    }

    private fun clearPause() {
        pauseJob?.cancel()
        pauseJob = null
        VpnState.updatePaused(0L)
    }

    /** Yöntemi baştan seçerek yeniden bağlanır. */
    private fun requestReconnect() {
        ensureForeground()
        clearPause()
        TunnelGuardService.start(this)
        commands.connect(replace = true) {
            withContext(NonCancellable) { stop(keepService = true) }
            start()
        }
    }

    private fun ensureForeground(text: String = getString(R.string.status_disconnected), phase: Phase = Phase.Off) {
        if (inForeground) return
        runCatching { goForeground(text, phase) }
            .onFailure { Log.w(TAG, "Ön plana geçilemedi: ${it.message}") }
    }

    private suspend fun start() {
        if (VpnState.state.value == ConnectionState.Connected && tunFd != null) {
            Log.w(TAG, "Zaten bağlı")
            return
        }
        // Dokunuşun karşılığı hemen görünsün: DNS hazırlığı saniyeler sürebilir.
        VpnState.update(ConnectionState.Connecting, null)
        VpnState.updateFailure(null)

        try {
            // Foreground'a erken gir (ANR/limit riskini azalt), sonra çalış. Arka plandan
            // yeniden kurulurken Android bunu yasaklayabilir; çökmek yerine hata gösterilir.
            goForeground(getString(R.string.status_connecting), Phase.Connecting)
            // Durdurulmadan yok edilen önceki servisin temizliği sürüyorsa beklenir: native
            // tünel süreçte tekildir, geç gelen kapatma yeni bağlantıyı düşürürdü.
            cleanup?.join()
            cleanup = null
            // Native motor süreçte TEKİLDİR. Kullanıcının bağlanma komutu önceliklidir:
            // süren strateji testi iptal ettirilir ve kaynaklarını bırakması beklenir.
            if (engineToken == null) engineToken = EngineOwnership.acquireForVpn()
                ?: throw IllegalStateException("ENGINE_BUSY")
            val settings = settingsRepo.settings.first()
            // "Yalnızca seçili" kipinde kapsamda kurulu uygulama yoksa Android tüm
            // trafiği tünele alırdı: kurulmaz, neden açıkça gösterilir.
            if (scopeDecision(settings) == ScopeDecision.EmptyInclude) throw IllegalStateException("EMPTY_INCLUDE_SCOPE")
            persistentIndicator = settings.samsungVpnIndicator
            // DNS planı strateji testinden ÖNCE kurulur: test de aynı DoH'u kullanır.
            applyDnsPlan(settings)
            val plan = resolvePlan(settings)
            currentProfile = ActiveProfile(
                plan.strategy.id,
                plan.strategy.name,
                plan.ispName,
                plan.latencyMs?.toInt(),
                plan.coverage,
            )
            currentEngine = EngineChoice.from(settings)
            LocalPorts.choose()
            currentBaseArgs = plan.strategy.toArgv(LocalPorts.proxy)
            currentVodafoneMode = settings.vodafoneUnlimitedMode
            currentLowLatency = settings.lowLatency
            currentNoQuic = settings.disableQuic
            currentArgs = engineArgs(currentBaseArgs)

            mutex.withLock {
                VpnState.update(ConnectionState.Connecting)
                startProxy(currentArgs)
                check(byeDpiProxy.awaitListening()) { if (plan.strategy.id == CUSTOM_ID) "BAD_ARGS" else "ENGINE_START" }
                syncVpnBridge(settings)
                startTun2Socks(settings)
                appliedConfig = TunnelConfig.from(settings)
            }

            VpnState.update(ConnectionState.Connected, currentProfile)
            SocialAccessRuntime.adapter.engine = this
            SocialAccessRuntime.engineStarted(plan.strategy.id)
            VpnState.updateVodafoneMode(currentVodafoneMode)
            connectedSince = System.currentTimeMillis()
            goForeground(
                getString(R.string.notification_connected, currentProfile!!.shortLabel()), Phase.Connected,
            )
            startWatchdog()
            startSettingsWatcher()
            startNetworkWatcher()
            startUpdateWatcher()
            Log.i(TAG, "Bağlandı: ${currentProfile?.shortLabel()} · DNS=${dnsPlan?.servers}")
        } catch (e: CancellationException) {
            // Kullanıcı bağlanma sürerken "Kes" dedi; temizliği requestStop yapar.
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Başlatma başarısız", e)
            VpnState.update(ConnectionState.Failed, null)
            VpnState.updateFailure(when (e.message) {
                "EMPTY_INCLUDE_SCOPE" -> "\"Yalnızca seçili\" kipinde kurulu, seçili uygulama yok. Uygulamalar ekranından seçin ya da \"Tümü\"ne geçin; aksi hâlde Android bütün trafiği tünele alırdı."
                "BAD_ARGS" -> "Serbest argümanlarla motor başlamadı. Strateji ekranından argümanları düzeltin ya da hazır bir strateji seçin."
                "ENGINE_START" -> "DPI motoru başlamadı. Yeniden deneyin; sürerse telefonu yeniden başlatın."
                "ENGINE_BUSY" -> "Strateji testi motoru bırakmadı; birkaç saniye sonra yeniden deneyin."
                else -> "Tünel kurulamadı. Tekrar deneyin; sürerse VPN iznini kontrol edin."
            })
            withContext(NonCancellable) { stop(keepFailure = true) }
        }
    }

    /** Yalnız [commands] sırasından ve iptal edilemez biçimde çağrılır: yarım kapatma motoru asılı bırakır. */
    private suspend fun stop(keepFailure: Boolean = false, stopId: Int = lastStartId, keepService: Boolean = false) {
        Log.i(TAG, "Durduruluyor")
        session++
        SocialAccessRuntime.vpnStopped()
        watchdogJob?.cancel()
        watchdogJob = null
        networkJob?.cancel()
        networkJob = null
        updateJob?.cancel()
        updateJob = null
        settingsJob?.cancel()
        settingsJob = null
        mutex.withLock {
            stopping = true
            try {
                stopTun2Socks()
                stopProxy()
                withContext(Dispatchers.IO) { WgEngine.release(WgEngine.OWNER_SERVICE) }
            } catch (e: Exception) {
                Log.e(TAG, "Durdurma hatası", e)
            } finally {
                stopping = false
            }
        }
        if (!keepFailure) VpnState.update(ConnectionState.Disconnected, null)
        appliedConfig = null
        committedOperation = null; committedPreviousBase = null; committedPreviousProfile = null
        alphaOperation = null; alphaPreviousArgs = null; alphaInstalledArgs = null; alphaStrategyId = null
        engineToken?.let { EngineOwnership.release(it) }
        engineToken = null
        // Durdurma kuyruğa girdikten sonra yeni bir "Bağlan" geldiyse servis
        // kapatılmaz; o komut sıradaki iş olarak çalışacak.
        if (stopId == lastStartId && !keepService) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            inForeground = false
            TunnelGuardService.stop(this)
            stopSelf(stopId)
        }
    }

    /** Ayar izleyicisi gibi iç işlerden kapatma: komut sırasına girer; bağlantı bu arada yenilendiyse dokunmaz. */
    private fun stopFromWatcher(of: Int) {
        commands.then { if (session == of) stop(keepFailure = true) }
    }

    // ---- DNS ----

    /** Uygulamanın kendi sorguları; DoH sunucusunun adı da plandaki adreslerinden çözülür. */
    private fun resolver() = DohResolver(currentDohUrl, dohFallback) { dnsPlan?.servers.orEmpty() }

    /**
     * Seçilen/yazılan DNS'i UYGULANABİLİR hâle getirir ve sakla.
     *
     * Ad çözümlemesi ağa çıkar, bu yüzden IO'da yapılır ve tünel kurulmadan ÖNCE
     * bir kez çalışır: `buildTun` ana iş parçacığında çağrıldığı için orada ağ
     * işi yapılamaz.
     *
     * Bootstrap bilinçli olarak SEÇİLİ SAĞLAYICININ DoH'u üzerinden yapılır:
     * kullanıcının yazdığı ana bilgisayar adını sistem DNS'ine sormak, tam da
     * kaçınmaya çalıştığımız ele geçirilmiş sunucuya sormak olurdu.
     */
    private suspend fun applyDnsPlan(settings: Settings): DnsPlan = planDns(settings).also { plan ->
        dnsPlan = plan
        currentDohUrl = plan.dohUrl
        dohFallback = settings.dohProvider.url
        plan.warning?.let { Log.w(TAG, "DNS: $it") }
    }

    private suspend fun planDns(settings: Settings): DnsPlan = withContext(Dispatchers.IO) {
        DnsPlanner.plan(provider = settings.dohProvider, customRaw = settings.customDohUrl) { host, bootstrapDohUrl ->
            DohResolver(bootstrapDohUrl).resolve(host)
        }
    }

    /**
     * Ayar değişikliklerini CANLI uygular.
     *
     * DNS sunucuları ve UDP kararı TUN'un kendi yapılandırmasındadır ve eskiden
     * yalnızca bağlanma anında okunuyordu: kullanıcı DNS'i değiştirdiğinde bir
     * sonraki bağlanmaya kadar hiçbir şey olmuyordu — "seçtiğim DNS etki etmiyor"
     * şikâyetinin en görünür sebebi buydu. Artık değişiklik anında uygulanır;
     * Vodafone modu değişirse proxy de yeni TTL ile yeniden kurulur.
     */
    private fun startSettingsWatcher() {
        settingsJob?.cancel()
        settingsJob = lifecycleScope.launch {
            // "Now Bar'da göster" bağlıyken değişince bildirim hemen yenilenir; eskiden
            // yalnız bağlanırken okunuyor, anahtar bir sonraki bağlantıya dek işlemiyordu.
            launch {
                settingsRepo.settings.map { it.samsungVpnIndicator }.distinctUntilChanged().collect { on ->
                    if (on == persistentIndicator) return@collect
                    persistentIndicator = on
                    val profile = currentProfile ?: return@collect
                    if (VpnState.state.value != ConnectionState.Connected) return@collect
                    runCatching { goForeground(getString(R.string.notification_connected, profile.shortLabel()), Phase.Connected) }
                        .onFailure { Log.w(TAG, "Bildirim yenilenemedi: ${it.message}") }
                }
            }
            settingsRepo.settings
                .map { TunnelConfig.from(it) to EngineChoice.from(it) }
                .distinctUntilChanged()
                // Özel DNS alanı her tuş vuruşunda kaydedilir; her harfte TUN'u
                // yeniden kurmak olmaz. collectLatest, yeni bir değer gelince
                // bekleyen işi iptal eder — yani yazma bitene kadar sayaç başa
                // döner, tünel yalnızca bir kez yeniden kurulur.
                .collectLatest { (config, engine) ->
                    if (config == appliedConfig && engine == currentEngine) return@collectLatest
                    delay(SETTINGS_SETTLE_MS)
                    // Yeni bir ayar gelince bekleme iptal edilir; yeniden kurulum
                    // başladıktan sonra yarıda bırakılırsa tünel kapanık kalır.
                    withContext(NonCancellable) {
                        if (config != appliedConfig) reconfigureTunnel()
                        if (engine != currentEngine) applyEngineChoice(engine)
                    }
                }
        }
    }

    /**
     * Bağlıyken Strateji ekranında yapılan seçimi hemen uygular. Eskiden seçim yalnız
     * kaydediliyor, bir sonraki bağlanmaya kadar hiçbir etkisi olmuyordu.
     */
    private suspend fun applyEngineChoice(choice: EngineChoice) {
        if (VpnState.state.value != ConnectionState.Connected) return
        if (choice == EngineChoice.Auto) return requestReconnect()
        val ispName = currentProfile?.ispName ?: settingsRepo.settings.first().selectedIsp.displayName
        // Ağ izleyicisi sürer; ağ anahtarı null olduğu için yöntemi artık değiştirmez.
        switchStrategy(strategyOf(choice), null, ispName)
        // Başlamayan (yarım yazılmış) argümanda önceki yöntem sürer; bir sonraki değişiklikte yine denenir.
        currentEngine = choice
    }

    /**
     * Wi-Fi'dan mobil veriye (ya da tersine) geçildiğinde sağlayıcı ve DPI da değişir.
     * Eskiden evde seçilen yöntem sokakta da kalıyor, "bağlı ama açılmıyor" oluyordu.
     * O ağda daha önce kazanan yöntem hatırlanıyorsa yalnız motor değişir; ilk kez
     * görülen ağda baştan taranır. Elle seçimde ve onaylı Sosyal Erişim planında dokunulmaz.
     *
     * İnternet yokken kurulan bağlantının yarım kalan parçaları (bkz. [retryOfflineParts])
     * elle seçimde de tamamlanır.
     */
    private fun startNetworkWatcher() {
        networkJob?.cancel()
        networkJob = lifecycleScope.launch {
            networkChanges(applicationContext).collectLatest {
                delay(NETWORK_SETTLE_MS)
                val detector = IspDetector(applicationContext)
                val id = detector.activeNetworkId()
                // Otomatik kipte yöntem hiç ölçülmediyse aşağıda zaten baştan bağlanılır.
                if (id != null && (currentNetworkKey == null || strategyVerified)) withContext(NonCancellable) { retryOfflineParts() }
                if (currentNetworkKey == null) return@collectLatest
                if (id == null || id == currentNetworkId) return@collectLatest
                val transport = detector.activeTransport()
                if (transport == Transport.Unknown) return@collectLatest
                // Yeni ağda ilk sorgu cevapsız kalabilir; öğrenilemezse yanlış karar vermektense beklenir.
                var isp = detector.bestGuess()
                repeat(3) {
                    if (isp == null) {
                        delay(NETWORK_SETTLE_MS)
                        isp = detector.bestGuess()
                    }
                }
                if (isp == null && !strategyVerified) return@collectLatest requestReconnect()
                val provider = isp ?: return@collectLatest
                val key = IspDetector.networkKey(transport, provider)
                currentNetworkId = id
                // İnternet yokken bağlanıldıysa yöntem hiç ölçülmemiştir; ağ gelince baştan seçilir.
                if (key == currentNetworkKey && !strategyVerified) return@collectLatest requestReconnect()
                if (key == currentNetworkKey || alphaOperation != null || committedOperation != null) return@collectLatest
                val known = StrategyPool.byId(runCatching { settingsRepo.networkProfile(key) }.getOrNull()?.strategyId)
                Log.i(TAG, "Ağ değişti: $currentNetworkKey → $key (${known?.id ?: "yeni ağ"})")
                if (known == null) {
                    requestReconnect()
                    return@collectLatest
                }
                val switched = withContext(NonCancellable) { switchStrategy(known, key, provider.displayName) }
                if (!switched && VpnState.state.value == ConnectionState.Connected) {
                    Log.w(TAG, "Motor değiştirilemedi, yeniden bağlanılıyor")
                    requestReconnect()
                }
            }
        }
    }

    /**
     * Cihaz açılışında olduğu gibi internet gelmeden bağlanıldıysa DNS sunucusunun adı
     * çözülemez, WireGuard köprüsü de kurulamaz. Eskiden ikisi de elle yeniden bağlanana
     * dek öyle kalıyordu: yazılan DNS hiç kullanılmıyor, VPN uygulamaları bağlanamıyordu.
     */
    private suspend fun retryOfflineParts() {
        if (VpnState.state.value != ConnectionState.Connected) return
        val of = session
        val settings = settingsRepo.settings.first()
        if (dnsPlan?.warning != null && planDns(settings).warning == null) {
            Log.i(TAG, "DNS sunucusunun adı artık çözülüyor; tünele uygulanıyor")
            // Köprü de bu yoldan yeniden kurulur.
            return reconfigureTunnel()
        }
        // WgEngine kilidi, sürmekte olan bir kurulum boyunca tutulur; ana iş parçacığında beklenmez.
        val bridgeDown = withContext(Dispatchers.IO) { !WgEngine.isRunning || WgEngine.probe.value?.ok == false }
        if (bridgeDown && VpnTunnelConfig.bridgeNeeded(settings)) {
            mutex.withLock {
                if (!stopping && session == of) syncVpnBridge(settings)
            }
        }
    }

    /**
     * Tüneli kapatmadan yalnız motoru değiştirir. Yenisi başlamazsa öncekine dönülür.
     * [networkKey] null ise seçim elle yapılmıştır. @return yeni yöntem çalışıyor mu?
     */
    private suspend fun switchStrategy(strategy: Strategy, networkKey: String?, ispName: String): Boolean {
        val of = session
        mutex.withLock {
            if (stopping || session != of || VpnState.state.value != ConnectionState.Connected) return false
            val base = strategy.toArgv(LocalPorts.proxy)
            val args = engineArgs(base)
            if (!args.contentEquals(currentArgs)) {
                stopProxy()
                startProxy(args)
                if (!byeDpiProxy.awaitListening()) {
                    Log.w(TAG, "${strategy.id} başlamadı; önceki yönteme dönülüyor")
                    stopProxy()
                    startProxy(currentArgs)
                    return false
                }
                currentArgs = args
                alphaOperation = null; alphaPreviousArgs = null; alphaInstalledArgs = null; alphaStrategyId = null
                committedOperation = null; committedPreviousBase = null; committedPreviousProfile = null
            }
            currentBaseArgs = base
            currentNetworkKey = networkKey
            currentProfile = ActiveProfile(strategy.id, strategy.name, ispName, null)
            VpnState.update(ConnectionState.Connected, currentProfile)
            goForeground(getString(R.string.notification_connected, currentProfile!!.shortLabel()), Phase.Connected)
        }
        return true
    }

    /** Uygulamayı hiç açmayıp yalnız kısayolu kullananlar da yeni sürümden haberdar olsun. */
    private fun startUpdateWatcher() {
        if (!BuildConfig.SELF_UPDATE) return
        updateJob?.cancel()
        updateJob = lifecycleScope.launch {
            delay(UPDATE_FIRST_CHECK_MS)
            while (isActive) {
                if (settingsRepo.settings.first().updateCheck) {
                    runCatching { UpdateCenter.get(applicationContext).checkAndNotify() }
                }
                delay(UpdateCenter.CHECK_INTERVAL_MS)
            }
        }
    }

    private suspend fun reconfigureTunnel() {
        if (VpnState.state.value != ConnectionState.Connected) return
        val of = session
        // Süren geçici Sosyal Erişim denemesi geri alınır; onaylı plan motorun
        // tabanında olduğu için korunur. Kurtarma gerekse bile kullanıcının yeni
        // DNS/kapsam/QUIC ayarı UYGULANIR (eskiden burada sessizce atlanıyordu).
        SocialAccessRuntime.settingsChanging()
        val settings = settingsRepo.settings.first()
        if (scopeDecision(settings) == ScopeDecision.EmptyInclude) {
            Log.w(TAG, "Yalnızca seçili kipinde uygulama kalmadı; tünel kapatılıyor")
            VpnState.update(ConnectionState.Failed, null)
            VpnState.updateFailure("\"Yalnızca seçili\" listesinde kurulu uygulama kalmadı; bütün trafiği tünele almamak için bağlantı kapatıldı.")
            stopFromWatcher(of)
            return
        }
        applyDnsPlan(settings)
        var failed = false
        mutex.withLock {
            // DNS çözülürken "Kes" denmiş olabilir; kapanmış tünel yeniden açılmasın.
            if (stopping || session != of) return
            try {
                val modeChanged = currentVodafoneMode != settings.vodafoneUnlimitedMode || currentLowLatency != settings.lowLatency ||
                    currentNoQuic != settings.disableQuic
                VpnState.updateVodafoneMode(false)
                stopTun2Socks()
                // Native tarafın kapanmayı bitirmesi için kısa bir nefes: aynı
                // fd/kaynaklar hemen yeniden açılmasın.
                delay(TUN_RESTART_GAP_MS)
                if (modeChanged) {
                    stopProxy()
                    currentVodafoneMode = settings.vodafoneUnlimitedMode
                    currentLowLatency = settings.lowLatency
                    currentNoQuic = settings.disableQuic
                    // Taban (onaylı plan dahil) korunur; yalnız Vodafone ekleri değişir.
                    // Geri alınamamış bir deneme kaldıysa artık geçersizdir.
                    alphaOperation = null; alphaPreviousArgs = null; alphaInstalledArgs = null; alphaStrategyId = null
                    currentArgs = engineArgs(currentBaseArgs)
                    startProxy(currentArgs)
                    check(byeDpiProxy.awaitListening()) { "ENGINE_START" }
                }
                syncVpnBridge(settings)
                startTun2Socks(settings)
                appliedConfig = TunnelConfig.from(settings)
                VpnState.updateVodafoneMode(currentVodafoneMode)
                Log.i(TAG, "Tünel yeniden yapılandırıldı · DNS=${dnsPlan?.servers}")
            } catch (e: Exception) {
                Log.e(TAG, "Yeniden yapılandırma başarısız", e)
                failed = true
            }
        }
        if (failed) {
            VpnState.update(ConnectionState.Failed, null)
            VpnState.updateFailure("Yeni ayar uygulanamadı ve bağlantı kapandı. Yeniden bağlanın.")
            // stop() bu izleyici işi iptal eder; kendi içinden çağrılırsa
            // temizlik yarıda kalırdı. Ayrı bir coroutine'de çalıştırılır.
            stopFromWatcher(of)
        }
    }

    // ---- strateji seçimi ----

    /** Bağlanma kararı: hangi strateji, ölçülen gecikmesi ve gösterilecek ISS adı. */
    private data class ConnectionPlan(
        val strategy: Strategy,
        val latencyMs: Long?,
        val ispName: String,
        val coverage: String? = null,
    )

    /**
     * Otomatik kipte strateji seçimi iki aşamalıdır:
     *
     *   1. HIZLI YOL — bu ağda en son kazanan strateji hatırlanıyorsa YALNIZCA o
     *      denenir. Çalışıyorsa bağlantı ~1 saniyede kurulur. Bu, hatırlanan
     *      değeri körü körüne kullanmak değildir: strateji o an canlı olarak
     *      doğrulanır, yani "çalıştığı kanıtlanmış" olur.
     *   2. YARIŞ — hatırlanan yoksa, eskiyse ya da artık çalışmıyorsa bütün
     *      havuz ölçülür ve (başarı, gecikme) sırasına göre EN İYİSİ seçilir.
     *      Kazanan ağ profiline yazılır; sonraki bağlanmalar 1. adımdan çıkar.
     *
     * Eskiden burada "ilk çalışanı al" vardı ve liste sırası yüzünden bu pratikte
     * hep P1 demekti (bkz. StrategyTester başlığı).
     */
    private suspend fun resolvePlan(settings: Settings): ConnectionPlan {
        currentNetworkKey = null
        strategyVerified = false
        // Elle seçim: ISS tespiti için ağ sorgusu yapılmaz — manuel kipte kimse
        // tahmini beklemiyor, bağlanma anında kurulmalı.
        val choice = EngineChoice.from(settings)
        if (choice != EngineChoice.Auto) return ConnectionPlan(strategyOf(choice), null, settings.selectedIsp.displayName)

        VpnState.update(ConnectionState.Testing)
        val detector = IspDetector(applicationContext)
        currentNetworkId = detector.activeNetworkId()
        val transport = detector.activeTransport()
        // O an GERÇEKTEN bağlı olunan ağa göre: Wi-Fi'daysak SIM'e değil, dış
        // IP'nin ASN'sine bakılır (bkz. IspDetector). TEK KEZ sorulur; eskiden
        // aynı sorgu strateji sırası ve ISS adı için iki kez yapılıyordu.
        val isp = detector.bestGuess() ?: settings.selectedIsp
        val ispName = isp.displayName
        val networkKey = IspDetector.networkKey(transport, isp)

        // `currentDohUrl` applyDnsPlan tarafından zaten normalleştirildi (özel
        // alana çıplak IP yazılmış olabilir); ham ayarı tekrar ayrıştırmayız.
        val doh = resolver()
        val tester = StrategyTester(lifecycleScope, doh, settings.vodafoneUnlimitedMode)
        // Çoklu uygulama: Sosyal Erişim'de seçili platformların alan adları da aynı
        // doğrulamaya girer; kazanan hepsine birlikte bakılarak seçilir.
        val social = if (settings.socialAccessEnabled) SocialAccessRuntime.probeHosts(settings.socialPlatforms) else emptyList()
        val games = if (robloxInTunnel(settings)) StrategyTester.ROBLOX_HOSTS else emptyList()
        val hosts = (StrategyTester.DEFAULT_BLOCKED_HOSTS + extraHosts(settings) + social + games).distinct()
        currentNetworkKey = networkKey

        // --- 1. aşama: hatırlanan kazananı doğrula ---
        val remembered = runCatching { settingsRepo.networkProfile(networkKey) }.getOrNull()
        val rememberedStrategy = StrategyPool.byId(remembered?.strategyId)
        // İnternet yokken ölçülecek bir şey de yok: kullanıcı boşuna bekletilmez,
        // ağ gelince yöntem kendiliğinden seçilir (bkz. startNetworkWatcher).
        if (currentNetworkId == null) {
            Log.i(TAG, "Ağ yok; yöntem ağ gelince seçilecek")
            return ConnectionPlan(rememberedStrategy ?: StrategyPool.orderedFor(isp.family).first(), null, ispName)
        }
        if (remembered != null && rememberedStrategy != null &&
            remembered.isFresh(System.currentTimeMillis())
        ) {
            val latency = tester.verify(rememberedStrategy, hosts)
            if (latency != null) {
                strategyVerified = true
                Log.i(TAG, "Hızlı yol: ${rememberedStrategy.id} doğrulandı (${latency} ms)")
                return ConnectionPlan(rememberedStrategy, latency, ispName, tester.lastBest?.let(StrategyScore::coverageLabel))
            }
            Log.i(TAG, "Hatırlanan ${rememberedStrategy.id} artık çalışmıyor; yarış başlıyor")
        }

        // --- 2. aşama: yarış ---
        val ordered = StrategyPool.raceOrder(isp.family, rememberedStrategy)
        val best = tester.run(
            strategies = ordered,
            blockedHosts = hosts,
            timeoutMs = StrategyTester.QUICK_TIMEOUT_MS,
            budgetMs = RACE_BUDGET_MS,
        )
        if (best != null) {
            strategyVerified = true
            // Ağ profiline kaydet: aynı ağa bir daha bağlanırken doğrudan hızlı yol.
            runCatching { settingsRepo.saveNetworkProfile(networkKey, best.first.id) }
            Log.i(TAG, "Yarış kazananı: ${best.first.id} (${best.second} ms)")
            return ConnectionPlan(best.first, best.second, ispName, tester.lastBest?.let(StrategyScore::coverageLabel))
        }

        // Hiçbiri çalışmadı → yine de en olası preset ile dene.
        Log.w(TAG, "Otomatik test hiçbir çalışan strateji bulamadı; ilk preset kullanılıyor")
        return ConnectionPlan(ordered.first(), null, ispName)
    }

    private fun strategyOf(choice: EngineChoice): Strategy = when (choice) {
        is EngineChoice.Custom -> Strategy(CUSTOM_ID, getString(R.string.strategy_custom), "", choice.args)
        is EngineChoice.Preset -> StrategyPool.byId(choice.id) ?: StrategyPool.P1
        EngineChoice.Auto -> StrategyPool.P1
    }

    private fun robloxInTunnel(settings: Settings): Boolean =
        runCatching { packageManager.getApplicationInfo(StrategyTester.ROBLOX_PACKAGE, 0) }.isSuccess &&
            AppScope.covers(settings.appFilterMode, settings.selectedApps, settings.vodafoneUnlimitedMode, StrategyTester.ROBLOX_PACKAGE)

    private fun extraHosts(settings: Settings): List<String> = HostList.parse(settings.extraBlockedHosts)

    // ---- ByeDPI proxy ----

    /** Stratejinin üstüne, kullanıcının açtığı motor kipleri. */
    private fun engineArgs(base: Array<String>): Array<String> =
        VodafoneModePolicy.proxyArgs(base, currentVodafoneMode) + EngineModes.args(currentLowLatency, currentNoQuic)

    /**
     * Paket taşıyan iş parçacıkları yüksek öncelikle çalışır: oyun bütün çekirdekleri
     * doldururken paketler işlemci sırasında beklemesin.
     */
    private inline fun <T> withUrgentThread(block: () -> T): T {
        val tid = Process.myTid()
        val before = Process.getThreadPriority(tid)
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        return try {
            block()
        } finally {
            runCatching { Process.setThreadPriority(before) }
        }
    }

    private fun startProxy(args: Array<String>) {
        if (proxyJob != null) throw IllegalStateException("Proxy zaten çalışıyor")
        byeDpiProxy = ByeDpiProxy()
        proxyJob = lifecycleScope.launch(Dispatchers.IO) {
            val code = withUrgentThread { byeDpiProxy.startProxy(args) }
            withContext(Dispatchers.Main) {
                if (code != 0 && !stopping) {
                    Log.e(TAG, "Proxy $code koduyla durdu")
                }
            }
        }
    }

    private suspend fun stopProxy() {
        if (proxyJob == null) return
        try {
            byeDpiProxy.stopProxy()
        } catch (e: Exception) {
            Log.w(TAG, "stopProxy: ${e.message}")
        }
        proxyJob?.join()
        proxyJob = null
    }

    // ---- hev-socks5-tunnel ----

    private suspend fun startTun2Socks(settings: Settings) {
        if (tunFd != null) throw IllegalStateException("TUN zaten açık")

        // Yurt dışı çıkış: hev ByeDPI yerine yönlendiriciye bağlanır; yönlendirici
        // platform bağlantılarını yurt dışı sunucuya, gerisini ByeDPI'a iletir.
        val exit = ExitConfig.from(settings)
        // VPN Tüneli: seçili uygulamaların UID'leri; yönlendirici bağlantı sahibine göre ayırır.
        val vpn = VpnTunnelConfig.from(settings)
        val appUids = vpn?.apps.orEmpty().mapNotNull { pkg ->
            runCatching { packageManager.getApplicationInfo(pkg, 0).uid }.getOrNull()
        }.toSet()
        val routes = ExitRouter.Routes(
            domainExit = exit?.server,
            matcher = exit?.matcher ?: net.atom.dpibypass.social.ExitMatcher(emptyList()),
            appExit = if (appUids.isNotEmpty()) WgEngine.server else null,
            appUids = appUids,
            owner = if (appUids.isNotEmpty()) AndroidConnectionOwner(applicationContext) else null,
        )
        val useRouter = routes.domainActive || routes.appActive
        val socksPort = if (useRouter) {
            exitRouter = ExitRouter(LocalPorts.router, LocalPorts.proxy, routes) { Log.w(TAG, it) }.also { it.start() }
            LocalPorts.router
        } else LocalPorts.proxy
        // Yamalı hev, yalnız bu kullanıcı adıyla her oturumun kaynak adresini
        // yönlendiriciye iletir (uygulama bazlı ayrım için). ByeDPI'a doğrudan
        // bağlanırken gönderilmez: ByeDPI kimlik doğrulama kabul etmez.
        val authLines = if (useRouter) "\n  username: 'dpib-src'\n  password: '-'" else ""
        // connect-timeout: SOCKS el sıkışması ByeDPI'ın uzak sunucuya TCP
        // bağlantısını da kapsar; mobil ağda 5 sn'lik varsayılan, oyunun giriş
        // isteklerini zayıf çekimde gereksiz yere düşürüyordu.
        val config = """
            |misc:
            |  task-stack-size: 81920
            |  connect-timeout: 10000
            |socks5:
            |  mtu: $TUN_MTU
            |  address: 127.0.0.1
            |  port: $socksPort
            |  udp: 'udp'$authLines
        """.trimMargin()

        // Sabit dosya adı: eskiden her bağlanma/yeniden kurulum önbellekte yeni bir
        // geçici dosya bırakıyordu ve hiç silinmiyordu. Dosya diske ana iş
        // parçacığı dışında yazılır.
        val configFile = withContext(Dispatchers.IO) {
            cacheDir.listFiles { f -> f.name.startsWith("tun2socks") && f.name != CONFIG_FILE }
                ?.forEach { runCatching { it.delete() } }
            File(cacheDir, CONFIG_FILE).apply { writeText(config) }
        }

        val applied = mutableListOf<String>()
        val fd = buildTun(settings, applied).establish()
            ?: throw IllegalStateException("VPN establish() null döndü")
        tunFd = fd
        // hev'in iş parçacığı önceliğini başlatandan alır.
        withUrgentThread { TProxyService.TProxyStartService(configFile.absolutePath, fd.fd) }
        tunStartedAt = SystemClock.elapsedRealtime()
        exit?.let { probeExit(it) }
        // Arayüze ancak TUN gerçekten kurulduktan sonra "etkin" denir; niyet ile
        // sonucu ayırmak, "seçtim ama olmadı" durumunun görünmesini sağlar.
        VpnState.updateDns(applied, dnsPlan?.label.orEmpty())
    }

    /**
     * Tüneli kapatır. Native durdurma, tünel iş parçacığının bitmesini
     * (`pthread_join`) bekler; eskiden ANA iş parçacığında çağrılıyordu ve
     * bağlantı keserken / ayar değiştirirken arayüz donabiliyordu.
     */
    private suspend fun stopTun2Socks() {
        exitProbeJob?.cancel()
        exitProbeJob = null
        vpnProbeJob?.cancel()
        vpnProbeJob = null
        val router = exitRouter
        exitRouter = null
        val fd = tunFd
        tunFd = null
        if (fd != null) {
            // hev, durdurma sinyalini ancak kendi olay kanalı kurulduktan sonra
            // alabilir; çok erken gelen sinyal kaybolur ve `pthread_join` sonsuza
            // dek bekler. Kurulumun bitmesi için kısa bir süre tanınır.
            val sinceStart = SystemClock.elapsedRealtime() - tunStartedAt
            if (sinceStart in 0 until TUN_MIN_UPTIME_MS) delay(TUN_MIN_UPTIME_MS - sinceStart)
        }
        withContext(Dispatchers.IO + NonCancellable) {
            try {
                TProxyService.TProxyStopService()
            } catch (e: Exception) {
                Log.w(TAG, "TProxyStopService: ${e.message}")
            }
            runCatching { fd?.close() }
            router?.close()
        }
    }

    /**
     * Çıkış ülkesini bağlanır bağlanmaz ölçer: sunucu Türkiye'deyse ya da
     * ulaşılamıyorsa kullanıcı bunu Sosyal Erişim ekranında hemen görür.
     */
    private fun probeExit(exit: ExitConfig) {
        exitProbeJob?.cancel()
        ExitStatusBoard.probed(null)
        exitProbeJob = lifecycleScope.launch(Dispatchers.IO) {
            val result = ExitProbe.check(exit.server)
            if (isActive) ExitStatusBoard.probed(result)
        }
    }

    /** [appliedDns], gerçekten kabul edilen DNS adresleriyle doldurulur. */
    private fun buildTun(settings: Settings, appliedDns: MutableList<String>): Builder {
        val builder = Builder()
        builder.setSession(getString(R.string.app_name))
        // Verilmezse Android 1500 kullanır ve her 1,5 KB için hev ile uygulama arasında ayrı
        // bir sistem çağrısı yapılır. Büyük paketler yalnız telefonun içindedir; ağa çıkan
        // paketlerin boyunu motorun kendi soketleri belirler.
        builder.setMtu(TUN_MTU)
        builder.addAddress("10.10.10.10", 32)
        builder.addRoute("0.0.0.0", 0)
        // Yurt dışı çıkışta IPv6 da tünele alınır: aksi hâlde platform IPv6 üzerinden
        // tünelin yanından geçer ve Türkiye adresini görür.
        val plan = TunDns.of(
            dnsPlan?.servers.orEmpty().ifEmpty { listOf(DEFAULT_DNS) },
            ipv6Captured = VodafoneModePolicy.captureIpv6(settings.vodafoneUnlimitedMode) || ExitConfig.from(settings) != null ||
                VpnTunnelConfig.from(settings)?.apps?.isNotEmpty() == true,
        )
        if (plan.captureIpv6) {
            // IPv6 hotspot'ta ikinci bir kaynak adresi gösterebilir. Tam rota
            // TUN'a girer; ByeDPI -X ile genel IPv6 çıkışını reddeder.
            builder.addAddress("fd00:10:10::10", 128)
            builder.addRoute("::", 0)
        }

        // Seçilen DNS'in adresleri uygulamalara BURADA verilir; sorgu ISS'in
        // hijack ettiği yerel DNS yerine bu sunuculara, desync tüneli üzerinden
        // gider. Liste `dnsPlan`den gelir: kullanıcı özel bir adres yazdıysa o,
        // yazmadıysa seçili sağlayıcının adres çifti (bkz. applyDnsPlan).
        plan.servers.forEach { ip ->
            try {
                builder.addDnsServer(ip)
                appliedDns += ip
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "DNS adresi kabul edilmedi: $ip (${e.message})")
            }
        }
        // Hiçbiri kabul edilmediyse tünel DNS'siz kalır ve uygulamalar ağın kendi
        // (ele geçirilmiş olabilecek) sunucusuna döner — bu sessizce olmamalı.
        if (appliedDns.isEmpty()) {
            Log.w(TAG, "Geçerli DNS adresi yok; $DEFAULT_DNS kullanılıyor")
            builder.addDnsServer(DEFAULT_DNS)
            appliedDns += DEFAULT_DNS
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        applySplitTunneling(builder, settings)
        return builder
    }

    /** Uygulama kapsamı kararı (saf, birim testli: [AppScope]). Kendi paketimiz daima tünel dışında. */
    private fun scopeDecision(settings: Settings): ScopeDecision = AppScope.decide(
        settings.appFilterMode, settings.selectedApps, settings.vodafoneUnlimitedMode, applicationContext.packageName,
        forced = VpnTunnelConfig.from(settings)?.apps.orEmpty(),
    ) { pkg -> runCatching { packageManager.getApplicationInfo(pkg, 0) }.isSuccess }

    // ---- VPN Tüneli (WireGuard) ----

    /**
     * WireGuard köprüsünü ayarlara uydurur: gerekiyorsa başlatır (aynı
     * yapılandırma zaten çalışıyorsa dokunmaz), gerekmiyorsa bırakır. Köprü
     * kurulamazsa DPI bağlantısı yine açılır; VPN uygulamalarının bağlantıları
     * Türkiye'den gönderilmez, kapatılır ve hata VPN Tüneli ekranında görünür.
     */
    private suspend fun syncVpnBridge(settings: Settings) = withContext(Dispatchers.IO) {
        vpnProbeJob?.cancel()
        val vpn = VpnTunnelConfig.from(settings)
        if (vpn == null || !VpnTunnelConfig.bridgeNeeded(settings)) {
            WgEngine.release(WgEngine.OWNER_SERVICE)
            return@withContext
        }
        val error = WgEngine.acquire(WgEngine.OWNER_SERVICE, vpn.config) { host -> resolver().resolve(host) }
        if (error != null) {
            Log.w(TAG, "VPN Tüneli: $error")
            return@withContext
        }
        vpnProbeJob = lifecycleScope.launch(Dispatchers.IO) {
            WgEngine.probed(null)
            val result = ExitProbe.check(WgEngine.server)
            if (isActive) WgEngine.probed(result)
        }
    }

    /** Uygulama ayırma (split tunneling). Kendi paketini daima hariç tut (döngü olmasın). */
    private fun applySplitTunneling(builder: Builder, settings: Settings) {
        when (val decision = scopeDecision(settings)) {
            is ScopeDecision.AllExcept -> decision.disallowed.forEach { safeDisallow(builder, it) }
            is ScopeDecision.Only -> {
                var added = 0
                decision.allowed.forEach { pkg ->
                    try {
                        builder.addAllowedApplication(pkg); added++
                    } catch (e: PackageManager.NameNotFoundException) {
                        Log.w(TAG, "Uygulama bulunamadı: $pkg")
                    }
                }
                // Karar ile kurulum arasında paket kaldırıldıysa izin listesi boş
                // kalır ve Android tüm trafiği alırdı.
                check(added > 0) { "EMPTY_INCLUDE_SCOPE" }
            }
            ScopeDecision.EmptyInclude -> throw IllegalStateException("EMPTY_INCLUDE_SCOPE")
        }
    }

    private fun safeDisallow(builder: Builder, pkg: String) {
        try {
            builder.addDisallowedApplication(pkg)
        } catch (e: PackageManager.NameNotFoundException) {
            Log.w(TAG, "Uygulama bulunamadı: $pkg")
        }
    }

    // ---- watchdog ----

    /**
     * Motoru yalnızca KENDİSİ bozulduğunda toparlar (bkz. [ProxyWatchdogPolicy]).
     * Olay döngüsünün bitişi `join` ile anında yakalanır; eskiden bu 2 dakikaya
     * kadar sürüyordu ve tüm uygulamalar o süre bağlantısız kalıyordu.
     */
    private fun startWatchdog() {
        watchdogJob?.cancel()
        val policy = ProxyWatchdogPolicy()
        watchdogJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive && !stopping) {
                val job = proxyJob
                if (job?.isActive == true) withTimeoutOrNull(LISTENER_PROBE_INTERVAL_MS) { job.join() }
                else delay(DEAD_RECHECK_MS)
                if (stopping) break
                // Strateji/ayar değişimi motoru o an kendisi yeniden kuruyor.
                if (mutex.isLocked) continue
                val alive = proxyJob?.isActive == true
                val responds = alive && ProxyListenerProbe.responds(LocalPorts.proxy)
                if (policy.observe(alive, responds, SystemClock.elapsedRealtime()) == ProxyWatchdogPolicy.Action.Restart) {
                    Log.w(TAG, "Watchdog: motor ${if (alive) "yanıt vermiyor" else "durmuş"}; yeniden başlatılıyor")
                    restartProxy()
                }
            }
        }
    }

    private suspend fun restartProxy() {
        mutex.withLock {
            if (stopping) return
            try {
                stopProxy()
                startProxy(currentArgs)
            } catch (e: Exception) {
                Log.e(TAG, "Proxy yeniden başlatılamadı", e)
            }
        }
    }

    /** No second native engine: Alpha borrows this existing service under its ownership mutex. */
    override fun resolveAlphaHost(host: String): List<String> = resolver().resolve(host)

    override suspend fun applyAlpha(strategyId: String, operationId: String) {
        mutex.withLock {
            check(!stopping && VpnState.state.value == ConnectionState.Connected)
            if (alphaOperation == operationId) return
            check(alphaOperation == null) { "Existing Alpha owner" }
            val strategy = checkNotNull(StrategyPool.byId(strategyId))
            val args = engineArgs(strategy.toArgv(LocalPorts.proxy))
            if (args.contentEquals(currentArgs)) throw IneligibleCandidate("NO_OP_EFFECT")
            val record = checkNotNull(SocialAccessRuntime.adapter.journal.read())
            check(record.optString("operationId") == operationId)
            // Undo is durable before the first native stop/start can mutate anything.
            record.put("previousArgs", JSONArray(currentArgs.toList())).put("installedArgs", JSONArray(args.toList()))
            SocialAccessRuntime.adapter.journal.write(record)
            alphaPreviousArgs = currentArgs.copyOf(); alphaInstalledArgs = args.copyOf(); alphaOperation = operationId; alphaStrategyId = strategyId
            stopProxy()
            currentArgs = args
            startProxy(currentArgs)
            check(waitForAlphaProxy()) { "ALPHA_LISTENER_UNAVAILABLE" }
        }
    }

    override suspend fun rollbackAlpha(operationId: String): Boolean = withTimeoutOrNull(15_000) { mutex.withLock {
        if (alphaOperation == null) return@withLock true
        if (alphaOperation != operationId) return@withLock false
        val previous = alphaPreviousArgs ?: return@withLock false
        val installed = alphaInstalledArgs ?: return@withLock false
        // Preserve external/user edits rather than overwriting a full old settings snapshot.
        if (!currentArgs.contentEquals(installed) && !currentArgs.contentEquals(previous)) return@withLock false
        stopProxy(); currentArgs = previous; startProxy(currentArgs)
        val restored = currentArgs.contentEquals(previous) && waitForAlphaProxy()
        if (restored) { alphaOperation = null; alphaPreviousArgs = null; alphaInstalledArgs = null; alphaStrategyId = null }
        restored
    } } ?: false

    /**
     * Uygulanmış ve onaylanmış adayı motorun TABANI yapar. Bundan sonra tünel
     * yeniden kurulumu, Vodafone modu değişimi ve watchdog bu ayarla çalışır;
     * sonraki denemeler bu planın üstüne kurulur ve geri alındığında buna döner.
     * Otomatik kipte bu ağın profiline de yazılır (manuel kipte kullanıcının
     * seçimi sessizce değiştirilmez).
     */
    override suspend fun commitAlpha(operationId: String): Boolean = mutex.withLock {
        if (alphaOperation != operationId) return@withLock false
        val installed = alphaInstalledArgs ?: return@withLock false
        if (!currentArgs.contentEquals(installed)) return@withLock false
        val strategy = StrategyPool.byId(alphaStrategyId) ?: return@withLock false
        committedPreviousBase = currentBaseArgs.copyOf()
        committedPreviousProfile = currentProfile
        committedOperation = operationId
        currentBaseArgs = strategy.toArgv(LocalPorts.proxy)
        alphaOperation = null; alphaPreviousArgs = null; alphaInstalledArgs = null; alphaStrategyId = null
        currentProfile = currentProfile?.copy(strategyId = strategy.id, strategyName = strategy.name, latencyMs = null, coverage = null, socialPlan = true)
        VpnState.update(ConnectionState.Connected, currentProfile)
        currentNetworkKey?.let { key -> runCatching { settingsRepo.saveNetworkProfile(key, strategy.id) } }
        true
    }

    /** Onaylı planı, kurulmadan önceki tabana döndürür. Dışarıdan değişmiş ayarı ezmez. */
    override suspend fun revertCommittedAlpha(operationId: String): Boolean = withTimeoutOrNull(15_000) { mutex.withLock {
        if (committedOperation == null) return@withLock true
        if (committedOperation != operationId || alphaOperation != null) return@withLock false
        val previousBase = committedPreviousBase ?: return@withLock false
        if (!currentArgs.contentEquals(engineArgs(currentBaseArgs))) return@withLock false
        stopProxy()
        currentBaseArgs = previousBase
        currentArgs = engineArgs(currentBaseArgs)
        startProxy(currentArgs)
        val restored = waitForAlphaProxy()
        if (restored) {
            currentProfile = committedPreviousProfile ?: currentProfile
            VpnState.update(ConnectionState.Connected, currentProfile)
            committedOperation = null; committedPreviousBase = null; committedPreviousProfile = null
        }
        restored
    } } ?: false

    private suspend fun waitForAlphaProxy(): Boolean = withContext(Dispatchers.IO) {
        repeat(30) {
            if (proxyJob?.isActive != true) return@withContext false
            val ready = runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", LocalPorts.proxy), 100) }; true }.getOrDefault(false)
            if (ready) return@withContext true
            delay(50)
        }
        false
    }

    // ---- foreground/bildirim ----

    private fun goForeground(content: String, phase: NotificationUtils.Phase) {
        val notification = NotificationUtils.buildNotification(
            this,
            getString(R.string.app_name),
            content,
            phase,
            liveIndicator = persistentIndicator,
            connectedSinceMs = if (connectedSince > 0L) connectedSince else System.currentTimeMillis(),
            // Durum çubuğu "chip"i için en kısa özet: bağlıysa strateji kimliği,
            // değilse tek kelimelik durum.
            shortStatus = when (phase) {
                Phase.Connected -> currentProfile?.strategyLabel ?: "Açık"
                Phase.Connecting -> "Kuruluyor"
                Phase.Paused -> "Duraklatıldı"
                Phase.Off -> "Kapalı"
            },
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NotificationUtils.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NotificationUtils.NOTIFICATION_ID, notification)
        }
        inForeground = true
    }

    companion object {
        private const val TAG = "DpiVpnService"
        /** Durdurulmadan yok edilen servisin süren temizliği (bkz. [onDestroy]). */
        @Volatile private var cleanup: Job? = null
        const val ACTION_START = "net.atom.dpibypass.START"
        const val ACTION_STOP = "net.atom.dpibypass.STOP"
        const val ACTION_PAUSE = "net.atom.dpibypass.PAUSE"
        const val ACTION_RECONNECT = "net.atom.dpibypass.RECONNECT"
        const val PAUSE_MINUTES = 5

        /** Ağ geçişinde bağlantı bir an iki ağ arasında gider gelir. */
        private const val NETWORK_SETTLE_MS = 2_500L
        private const val UPDATE_FIRST_CHECK_MS = 30_000L
        private const val CUSTOM_ID = ActiveProfile.CUSTOM_ID
        private const val DEFAULT_DNS = "1.1.1.1"
        /** Motor yaşarken yerel dinleyicinin yoklanma aralığı (yalnız loopback). */
        private const val LISTENER_PROBE_INTERVAL_MS = 15_000L

        /** Motor durmuşken yeniden başlatma için tekrar bakma aralığı. */
        private const val DEAD_RECHECK_MS = 1_000L

        /**
         * Ayar değişikliğinden sonra tünelin yeniden kurulması için beklenen süre.
         * Özel DNS alanına yazarken her tuş vuruşu bir kayıt üretir; bu pencere
         * yazmanın bitmesini bekler.
         */
        private const val SETTINGS_SETTLE_MS = 1200L

        /** TUN kapanışı ile yeniden açılışı arasındaki emniyet payı. */
        private const val TUN_RESTART_GAP_MS = 150L

        /** Tünel açıldıktan sonra durdurma sinyalinin güvenle alınabileceği en kısa süre. */
        private const val TUN_MIN_UPTIME_MS = 300L

        private const val CONFIG_FILE = "tun2socks.yml"
        /** hev'in TCP parçası en çok 8191 bayttır; başlıklarla birlikte tek pakete sığar. */
        private const val TUN_MTU = 8500

        /**
         * Strateji yarışının üst sınırı. Dolduğunda o ana kadarki EN İYİSİ ile
         * bağlanılır; kullanıcı "bağlan" dedikten sonra belirsiz süre beklemez.
         * Yalnızca hatırlanan strateji yoksa ya da artık çalışmıyorsa devreye
         * girer — olağan bağlanma bu yola hiç uğramaz.
         */
        private const val RACE_BUDGET_MS = 9_000L
    }
}
