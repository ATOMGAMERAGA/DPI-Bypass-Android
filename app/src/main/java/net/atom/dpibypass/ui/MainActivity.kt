package net.atom.dpibypass.ui

import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.WindowInsets
import net.atom.dpibypass.BuildConfig
import net.atom.dpibypass.R
import android.widget.Toast
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import net.atom.dpibypass.data.ConnectionState
import net.atom.dpibypass.ui.design.LocalReduceMotion
import net.atom.dpibypass.ui.help.HelpScreen
import net.atom.dpibypass.ui.nav.HelpRoute
import net.atom.dpibypass.ui.update.UpdateActions
import net.atom.dpibypass.ui.update.UpdateDialog
import net.atom.dpibypass.update.Releases
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import net.atom.dpibypass.ui.apps.AppsScreen
import net.atom.dpibypass.ui.design.AmbientBackground
import net.atom.dpibypass.ui.design.ChromeState
import net.atom.dpibypass.ui.design.LocalChrome
import net.atom.dpibypass.ui.design.LocalHapticsEnabled
import net.atom.dpibypass.ui.design.LocalTabletLayout
import net.atom.dpibypass.ui.design.connectionColor
import net.atom.dpibypass.ui.theme.Motion
import net.atom.dpibypass.ui.home.HomeScreen
import net.atom.dpibypass.ui.mode.ModeScreen
import net.atom.dpibypass.ui.nav.LiquidDock
import net.atom.dpibypass.ui.nav.TabletRail
import net.atom.dpibypass.ui.nav.Dest
import net.atom.dpibypass.ui.nav.SocialAdvancedRoute
import net.atom.dpibypass.ui.nav.SocialDiagnosticsRoute
import net.atom.dpibypass.ui.nav.SocialRoute
import net.atom.dpibypass.ui.nav.VpnRoute
import net.atom.dpibypass.ui.vpn.VpnConflictDialog
import net.atom.dpibypass.ui.vpn.VpnTunnelScreen
import net.atom.dpibypass.ui.nav.showsDock
import net.atom.dpibypass.ui.nav.tabRouteFor
import net.atom.dpibypass.data.Features
import androidx.navigation.compose.currentBackStackEntryAsState
import net.atom.dpibypass.ui.onboarding.OnboardingOverlay
import net.atom.dpibypass.ui.settings.SettingsScreen
import net.atom.dpibypass.ui.social.SocialAdvancedScreen
import net.atom.dpibypass.ui.social.SocialDiagnosticsScreen
import net.atom.dpibypass.ui.social.SocialExitScreen
import net.atom.dpibypass.ui.social.SocialGuideScreen
import net.atom.dpibypass.ui.theme.DpiBypassTheme
import net.atom.dpibypass.util.DeviceInfo
import net.atom.dpibypass.util.QuickTile
import net.atom.dpibypass.vpn.ServiceController

class MainActivity : ComponentActivity() {

    private val viewModel: AppViewModel by viewModels()

    // VPN izni sonucu → onaylanırsa servisi başlat.
    private val vpnPermissionLauncher =
        registerForActivityResultInternal()

    private fun registerForActivityResultInternal() =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            // Sonuç rehbere de bildirilir: ret ayrı bir düzeltme adımıyla gösterilir.
            viewModel.onVpnPermissionResult(result.resultCode == RESULT_OK)
            if (result.resultCode == RESULT_OK) {
                ServiceController.start(this, visible = true)
            } else {
                Toast.makeText(this, R.string.vpn_permission_denied, Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            maybeRequestNotificationPermission()
            handle(intent)
        }
        lifecycleScope.launch {
            viewModel.saveError.collect {
                if (it == null) return@collect
                Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show()
                viewModel.clearSaveError()
            }
        }
        lifecycleScope.launch {
            viewModel.connectionState.collect { ShortcutActivity.publish(this@MainActivity, it == ConnectionState.Connected) }
        }

        // Paket sorgusu kompozisyonun dışında bir kez yapılır; eskiden her ayar
        // değişikliğindeki yeniden kompozisyonda PackageManager'a gidiliyordu.
        val discordInstalled = isDiscordInstalled()
        setContent {
            val settings by viewModel.settings.collectAsStateWithLifecycle()
            DpiBypassTheme(themePref = settings.theme) {
                // Haptik tercihi tüm arayüze buradan akar; her bileşen kendi
                // ayarını okumak zorunda kalmaz.
                Motion.reduced = settings.reduceMotion
                CompositionLocalProvider(
                    LocalHapticsEnabled provides settings.haptics,
                    LocalReduceMotion provides settings.reduceMotion,
                ) {
                    AppRoot(
                        viewModel = viewModel,
                        onConnect = { connect() },
                        onConnectAnyway = { connect(force = true) },
                        onDisconnect = ::disconnect,
                        onPause = { ServiceController.pause(this, visible = true) },
                        onRequestTile = ::requestQuickTile,
                        discordInstalled = discordInstalled,
                        updateActions = updateActions,
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onResume() {
        super.onResume()
        viewModel.onResume()
    }

    /** "Yeni sürüm" bildirimine dokunuldu. */
    private fun handle(intent: Intent?) {
        if (BuildConfig.SELF_UPDATE && intent?.action == ACTION_UPDATE) viewModel.showUpdate()
    }

    private val updateActions by lazy {
        UpdateActions(
            install = viewModel::installUpdate,
            later = viewModel::updateLater,
            cancel = viewModel::cancelUpdate,
            openPermission = {
                val page = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                runCatching { startActivity(page) }.onFailure { runCatching { startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) } }
            },
            openPage = { runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Releases.PAGE))) } },
        )
    }

    /**
     * Bağlan: VPN izni gerekiyorsa iste, yoksa doğrudan başlat. Başka bir VPN
     * uygulaması (Windscribe, Proton…) açıksa önce sorulur: Android ikisini
     * aynı anda çalıştırmaz, DPI Bypass açılınca o kapanır.
     */
    private fun connect(force: Boolean = false) {
        if (!force && viewModel.checkVpnConflict()) return
        viewModel.dismissVpnConflict()
        val prepare = VpnService.prepare(this)
        viewModel.clearVpnPermissionDenied()
        if (prepare != null) {
            runCatching { vpnPermissionLauncher.launch(prepare) }.onFailure { viewModel.onVpnPermissionResult(false) }
        } else {
            ServiceController.start(this, visible = true)
        }
    }

    private fun disconnect() {
        ServiceController.stop(this, visible = true)
    }

    /** Hızlı Panel kısayolunu (Android 13+ sistem onayıyla) ekle. */
    private fun requestQuickTile() {
        QuickTile.request(this)
    }

    /** Discord kurulu mu? Kurulum sihirbazının Discord adımını tetikler. */
    private fun isDiscordInstalled(): Boolean = try {
        packageManager.getPackageInfo(AppViewModel.DISCORD_PACKAGE, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                registerForActivityResult(ActivityResultContracts.RequestPermission()) {}
                    .launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    companion object {
        const val ACTION_UPDATE = "net.atom.dpibypass.UPDATE"
    }
}

@Composable
private fun AppRoot(
    viewModel: AppViewModel,
    onConnect: () -> Unit,
    onConnectAnyway: () -> Unit,
    onDisconnect: () -> Unit,
    onPause: () -> Unit,
    onRequestTile: () -> Unit,
    discordInstalled: Boolean,
    updateActions: UpdateActions,
) {
    val navController = rememberNavController()
    val backStack by navController.currentBackStackEntryAsState()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    // Ekranların kaydırma durumu kabuk öğeleriyle (başlık şeridi, dock) burada
    // buluşur; dock hangi ekranda olduğumuzu bilmeden ekrana tepki verebilir.
    val chrome = remember { ChromeState() }

    // Ekran geçişi: derinlik ekseni. Giren ekran hafifçe büyüyerek ve aşağıdan
    // gelerek yerleşir, çıkan ekran öne doğru büyüyüp solar. Yatay kaydırma
    // seçilmedi, çünkü dock sekmelerinin sırası hiyerarşik bir yol değildir.
    val enter = remember(settings.reduceMotion) { if (settings.reduceMotion) EnterTransition.None else fadeIn(tween(Motion.SCREEN_ENTER_MS, easing = Motion.EmphasizedDecelerate)) +
        scaleIn(
            initialScale = 0.965f,
            animationSpec = tween(Motion.SCREEN_ENTER_MS, easing = Motion.EmphasizedDecelerate),
        ) +
        slideInVertically(
            animationSpec = tween(Motion.SCREEN_ENTER_MS, easing = Motion.EmphasizedDecelerate),
            initialOffsetY = { it / 22 },
        )
    }
    val exit = remember(settings.reduceMotion) { if (settings.reduceMotion) ExitTransition.None else fadeOut(tween(Motion.SCREEN_EXIT_MS, easing = Motion.EmphasizedAccelerate)) +
        scaleOut(
            targetScale = 1.03f,
            animationSpec = tween(Motion.SCREEN_EXIT_MS, easing = Motion.EmphasizedAccelerate),
        )
    }

    // Zemin, bağlantı durumunun rengini alır: uygulama bir bütün olarak durum
    // değiştirir, sadece bir düğme değil.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val tablet = maxWidth >= 600.dp
        CompositionLocalProvider(
            LocalChrome provides chrome,
            LocalTabletLayout provides tablet,
            // Rengi açıkça verilmeyen her yazı temaya uyar; varsayılanı siyahtır ve
            // koyu temada okunmaz.
            LocalContentColor provides MaterialTheme.colorScheme.onBackground,
        ) {
        AmbientBackground(
            accent = connectionColor(connectionState),
            modifier = Modifier.fillMaxSize(),
            transitionKey = backStack?.destination?.route,
            overlay = {
                // Dock ve sihirbaz, arka plan KAYDININ DIŞINDA durur: kendini
                // içeren bir katmanı bulanıklaştıran cam olamaz (bkz. Glass.kt).
                if (tablet) {
                    TabletRail(
                        navController = navController,
                        modifier = Modifier.align(Alignment.CenterStart),
                    )
                } else if (showsDock(backStack?.destination?.route)) {
                    LiquidDock(
                        navController = navController,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .padding(bottom = 14.dp),
                    )
                }

                // İlk açılış kurulum sihirbazı — her şeyin üstüne biner. Ayarlar
                // okunmadan önceki varsayılan (onboardingDone=false) gerçek değer
                // sayılmaz: eski kullanıcıya sihirbaz bir an görünüp "Sadece
                // Discord"a yanlışlıkla dokunulmasına yol açmasın.
                val conflict by viewModel.vpnConflict.collectAsStateWithLifecycle()
                conflict?.let { c ->
                    VpnConflictDialog(
                        conflict = c,
                        onConnect = onConnectAnyway,
                        onSetup = {
                            viewModel.dismissVpnConflict()
                            navController.navigate(VpnRoute) { launchSingleTop = true }
                        },
                        onDismiss = viewModel::dismissVpnConflict,
                        onNeverAsk = { viewModel.setVpnConflictAsk(false); onConnectAnyway() },
                    )
                }

                val update by viewModel.update.collectAsStateWithLifecycle()
                if (BuildConfig.SELF_UPDATE && update.ask && conflict == null && settings.loaded && settings.onboardingDone) {
                    UpdateDialog(update, updateActions)
                }

                if (settings.loaded && !settings.onboardingDone) {
                    OnboardingOverlay(
                        discordInstalled = discordInstalled,
                        brandName = DeviceInfo.brandName(),
                        quickPanelName = DeviceInfo.quickPanelName(),
                        onEnableDiscordMode = viewModel::enableDiscordOnlyMode,
                        onRequestTile = onRequestTile,
                        onFinish = { viewModel.setOnboardingDone(true) },
                    )
                }
            },
        ) {
            NavHost(
                navController = navController,
                startDestination = Dest.Home.route,
                // Yatay tutunca kamera deliği ve yandaki gezinme düğmeleri içeriğin üstüne binmesin.
                modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                    .padding(start = if (tablet) 88.dp else 0.dp),
                enterTransition = { enter },
                exitTransition = { exit },
                popEnterTransition = { enter },
                popExitTransition = { exit },
            ) {
                composable(Dest.Home.route) {
                    HomeScreen(
                        viewModel = viewModel,
                        onConnect = onConnect,
                        onDisconnect = onDisconnect,
                        onNavigate = { route ->
                            navController.navigate(route) {
                                popUpTo(Dest.Home.route)
                                launchSingleTop = true
                            }
                        },
                        onRequestTile = onRequestTile,
                        onPause = onPause,
                    )
                }
                composable(Dest.Mode.route) { ModeScreen(viewModel) }
                composable(Dest.Apps.route) { AppsScreen(viewModel, onOpenVpn = { navController.navigate(VpnRoute) { launchSingleTop = true } }) }
                composable(VpnRoute) {
                    VpnTunnelScreen(
                        viewModel = viewModel,
                        onBack = { if (!navController.popBackStack()) navController.navigate(tabRouteFor(VpnRoute)) },
                        onConnect = onConnect,
                        onOpenApps = {
                            navController.navigate(Dest.Apps.route) {
                                popUpTo(Dest.Home.route)
                                launchSingleTop = true
                            }
                        },
                    )
                }
                composable(Dest.Settings.route) {
                    SettingsScreen(
                        viewModel,
                        onRequestTile = onRequestTile,
                        onOpenHelp = { navController.navigate(HelpRoute) { launchSingleTop = true } },
                        onOpenSocial = { navController.navigate(SocialRoute) { launchSingleTop = true } },
                        onOpenExit = {
                            navController.navigate(Dest.Social.route) {
                                popUpTo(Dest.Home.route)
                                launchSingleTop = true
                            }
                        },
                    )
                }
                val openTab: (String) -> Unit = { route ->
                    navController.navigate(route) {
                        popUpTo(Dest.Home.route)
                        launchSingleTop = true
                    }
                }
                if (Features.SOCIAL_ACCESS) {
                    composable(Dest.Social.route) {
                        SocialExitScreen(
                            viewModel = viewModel,
                            onConnect = onConnect,
                            onOpenGuide = { navController.navigate(SocialRoute) { launchSingleTop = true } },
                            onOpenVpn = { navController.navigate(VpnRoute) { launchSingleTop = true } },
                        )
                    }
                    composable(SocialRoute) {
                        SocialGuideScreen(
                            viewModel = viewModel,
                            onClose = { navController.popBackStack() },
                            onOpenHome = { openTab(Dest.Home.route) },
                            onOpenAdvanced = { navController.navigate(SocialAdvancedRoute) { launchSingleTop = true } },
                            onOpenDiagnostics = { navController.navigate(SocialDiagnosticsRoute) { launchSingleTop = true } },
                            onConnect = onConnect,
                        )
                    }
                    composable(SocialAdvancedRoute) {
                        SocialAdvancedScreen(
                            viewModel = viewModel,
                            onBack = { navController.popBackStack() },
                            onOpenDiagnostics = { navController.navigate(SocialDiagnosticsRoute) { launchSingleTop = true } },
                            onOpenSettings = { openTab(Dest.Settings.route) },
                            onOpenApps = { openTab(Dest.Apps.route) },
                        )
                    }
                    composable(SocialDiagnosticsRoute) {
                        SocialDiagnosticsScreen(onBack = { navController.popBackStack() })
                    }
                } else {
                    // Güncellemeden önce bu sayfalardan biri açık kaldıysa kayıtlı gezinme
                    // geri yüklenirken rota aranır; bulunamazsa uygulama çöker.
                    for (route in listOf(Dest.Social.route, SocialRoute, SocialAdvancedRoute, SocialDiagnosticsRoute)) {
                        composable(route) { LaunchedEffect(Unit) { openTab(Dest.Home.route) } }
                    }
                }
                composable(HelpRoute) {
                    HelpScreen(viewModel, onBack = { if (!navController.popBackStack()) openTab(Dest.Settings.route) })
                }
            }
        }
        }
    }
}
