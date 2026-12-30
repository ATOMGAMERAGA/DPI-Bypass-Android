package net.atom.dpibypass.ui.home

import net.atom.dpibypass.ui.design.TilePair
import net.atom.dpibypass.ui.design.WhileVisible
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import net.atom.dpibypass.R
import net.atom.dpibypass.data.AppFilterMode
import net.atom.dpibypass.data.ConnectionState
import net.atom.dpibypass.data.Features
import net.atom.dpibypass.data.Settings
import net.atom.dpibypass.data.OperationMode
import net.atom.dpibypass.ui.AppViewModel
import net.atom.dpibypass.ui.design.AppButton
import net.atom.dpibypass.ui.design.AppCard
import net.atom.dpibypass.ui.design.ButtonTone
import net.atom.dpibypass.ui.design.AppScaffold
import net.atom.dpibypass.ui.design.CardTone
import net.atom.dpibypass.ui.design.ContentMaxWidth
import net.atom.dpibypass.ui.design.DockSpacing
import net.atom.dpibypass.ui.design.IconBubble
import net.atom.dpibypass.ui.design.ListRow
import net.atom.dpibypass.social.Countries
import net.atom.dpibypass.ui.social.ExitHeadline
import net.atom.dpibypass.ui.social.ExitView
import net.atom.dpibypass.ui.design.LocalCardGate
import net.atom.dpibypass.ui.design.LocalChrome
import net.atom.dpibypass.ui.design.rememberCardGate
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import net.atom.dpibypass.ui.design.LocalTabletLayout
import net.atom.dpibypass.ui.design.PublishScroll
import net.atom.dpibypass.ui.design.RowDivider
import net.atom.dpibypass.ui.design.ScreenPadding
import net.atom.dpibypass.ui.design.TabletContentMaxWidth
import net.atom.dpibypass.ui.design.SectionHeader
import net.atom.dpibypass.ui.design.StatTile
import net.atom.dpibypass.ui.design.TagBadge
import net.atom.dpibypass.ui.design.VSpace
import net.atom.dpibypass.ui.design.connectionColor
import net.atom.dpibypass.ui.design.connectionHeadline
import net.atom.dpibypass.ui.design.connectionSupport
import net.atom.dpibypass.ui.design.entrance
import net.atom.dpibypass.ui.design.formatUptime
import net.atom.dpibypass.ui.design.upperTr
import net.atom.dpibypass.ui.design.rememberEntrance
import net.atom.dpibypass.ui.design.rememberHaptics
import net.atom.dpibypass.ui.nav.Dest
import net.atom.dpibypass.ui.nav.HelpRoute
import net.atom.dpibypass.ui.update.UpdateBanner
import net.atom.dpibypass.vpn.DpiVpnService
import net.atom.dpibypass.vpn.EngineChoice
import net.atom.dpibypass.vpn.VpnTunnelConfig

// ---------------------------------------------------------------------------
// Ana ekran.
//
// Bilgi hiyerarşisi bilinçlidir ve yukarıdan aşağı şu soruları sırayla yanıtlar:
//   1. Hangi ağdayım, hangi moddayım?      → üstteki rozetler
//   2. Bağlı mıyım?                        → kahraman daire (en büyük öğe)
//   3. Ne oluyor / ne yapmalıyım?          → düz Türkçe başlık + açıklama
//   4. Ne kadar iyi çalışıyor?             → canlı ölçümler (ISS, strateji, ping, süre)
//   5. Sık yaptığım şeyler nerede?         → hızlı işlem kartları
//   6. Bu uygulama tam olarak ne yapıyor?  → güven kartı (şeffaflık)
//
// Eski ekranda 2. adımdan sonrası yoktu: koca bir daire ve bir satır yazı. Bir
// VPN/erişim aracında kullanıcının SORDUĞU şey "çalışıyor mu, ne kadar hızlı?"
// olduğu için ölçümler artık ilk ekranda.
// ---------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeScreen(
    viewModel: AppViewModel,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onNavigate: (String) -> Unit,
    onRequestTile: () -> Unit,
    onPause: () -> Unit = {},
) {
    val state by viewModel.connectionState.collectAsStateWithLifecycle()
    val profile by viewModel.profile.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val connectedSince by viewModel.connectedSince.collectAsStateWithLifecycle()
    val network by viewModel.network.collectAsStateWithLifecycle()
    val update by viewModel.update.collectAsStateWithLifecycle()
    val pausedUntil by viewModel.pausedUntil.collectAsStateWithLifecycle()
    val failure by viewModel.connectionFailure.collectAsStateWithLifecycle()
    val permissionDenied by viewModel.vpnPermissionDenied.collectAsStateWithLifecycle()

    // Bağlantı durumu her değiştiğinde ağ yeniden çözülür: Wi-Fi'dan mobile
    // geçmiş olabiliriz ve gösterilen sağlayıcı bayatlamamalı.
    LaunchedEffect(state) { viewModel.refreshNetwork() }

    val scroll = rememberScrollState()
    PublishScroll(scroll)
    val chrome = LocalChrome.current
    val tablet = LocalTabletLayout.current
    val brandFadePx = with(LocalDensity.current) { 56.dp.toPx() }
    val entranceState = rememberEntrance()
    val entrance = { entranceState.value }
    val haptics = rememberHaptics()

    // Canlı süre sayacı: yalnızca bağlıyken çalışır, saniyede bir tik atar.
    // Yalnızca [Live] içinde okunur: her saniye bütün ekran değil, sayaçlar yenilenir.
    val now = remember { mutableLongStateOf(System.currentTimeMillis()) }
    WhileVisible(state, connectedSince, pausedUntil) {
        while ((state == ConnectionState.Connected && connectedSince > 0L) || pausedUntil > 0L) {
            now.longValue = System.currentTimeMillis()
            delay(1000)
        }
    }
    val uptime = {
        if (state == ConnectionState.Connected && connectedSince > 0L) formatUptime(now.longValue - connectedSince) else null
    }

    val paused = pausedUntil > 0L && state == ConnectionState.Disconnected
    val auto = settings.operationMode == OperationMode.Auto
    val discordOnly = settings.appFilterMode == AppFilterMode.Include &&
        settings.selectedApps == setOf(AppViewModel.DISCORD_PACKAGE)
    val vpnTunnel = remember(settings.vpnTunnelEnabled, settings.vpnConfig, settings.vpnApps) {
        VpnTunnelConfig.from(settings)?.apps?.isNotEmpty() == true
    }
    val accent = connectionColor(state)

    val gate = rememberCardGate()
    AppScaffold(title = "DPI Bypass") { padding ->
        CompositionLocalProvider(LocalCardGate provides gate) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(
                modifier = Modifier
                    .widthIn(max = if (tablet) TabletContentMaxWidth else ContentMaxWidth)
                    .fillMaxWidth()
                    .verticalScroll(scroll)
                    .padding(padding)
                    .padding(horizontal = ScreenPadding)
                    .padding(bottom = if (tablet) 32.dp else DockSpacing),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                VSpace(46.dp)

                // 0 — Marka satırı. Kaydırınca solar ve yerini üstteki cam
                // şeritteki küçük başlığa bırakır (devir teslim).
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .entrance(entrance, 0)
                        .graphicsLayer {
                            val c = chrome.collapse(brandFadePx)
                            alpha = (1f - c * 1.6f).coerceIn(0f, 1f)
                            translationY = -c * 10.dp.toPx()
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        painter = painterResource(R.drawable.logo),
                        contentDescription = null,
                        modifier = Modifier.size(40.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            text = "DPI Bypass",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Text(
                            text = "Engellenen sitelere kolay erişim",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (update.release != null) {
                    VSpace(16.dp)
                    UpdateBanner(update, viewModel::showUpdate, Modifier.entrance(entrance, 0))
                }

                VSpace(20.dp)

                // 1 — Bağlam rozetleri
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .entrance(entrance, 0),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TagBadge(if (auto) "OTOMATİK" else "MANUEL", color = MaterialTheme.colorScheme.primary)
                    // Taşıyıcı rozeti: "hangi ağdayım" sorusunun ilk yarısı.
                    // Sağlayıcı adı (ikinci yarısı) hemen yanında.
                    TagBadge(
                        text = network.transport.displayName.upperTr(),
                        color = MaterialTheme.colorScheme.secondary,
                    )
                    if (discordOnly) {
                        TagBadge("SADECE DISCORD", color = MaterialTheme.colorScheme.secondary)
                    }
                }

                VSpace(22.dp)

                // 2 — Kahraman daire
                Box(Modifier.entrance(entrance, 1)) {
                    Live {
                        ConnectOrb(
                            state = state,
                            uptimeText = uptime(),
                            onClick = {
                                when (state) {
                                    ConnectionState.Connected,
                                    ConnectionState.Connecting,
                                    ConnectionState.Testing,
                                    -> onDisconnect()
                                    else -> onConnect()
                                }
                            },
                        )
                    }
                }

                VSpace(24.dp)

                // 3 — Durumun düz Türkçe karşılığı
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .entrance(entrance, 2),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = if (paused) "Koruma duraklatıldı" else connectionHeadline(state),
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center,
                    )
                    VSpace(6.dp)
                    Live {
                        Text(
                            text = if (paused) {
                                "${formatUptime(pausedUntil - now.longValue)} sonra kendisi bağlanır. Hemen bağlanmak için düğmeye dokunun."
                            } else {
                                connectionSupport(state)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                    }
                    // Bağlantı kurulamadıysa nedeni (iç kod değil, okunur açıklama).
                    when {
                        state == ConnectionState.Failed -> failure
                        state == ConnectionState.Disconnected && permissionDenied -> VPN_DENIED
                        else -> null
                    }?.let {
                        VSpace(6.dp)
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                    }
                    if (state == ConnectionState.Connected || paused) {
                        VSpace(12.dp)
                        // VPN açıkken çalışmayan uygulamalar (bankalar gibi) için.
                        AppButton(
                            text = if (paused) "Kapalı kalsın" else "${DpiVpnService.PAUSE_MINUTES} dakika ara ver",
                            onClick = if (paused) onDisconnect else onPause,
                            tone = ButtonTone.Ghost,
                            icon = if (paused) null else Icons.Rounded.Pause,
                            modifier = Modifier.testTag("home-pause"),
                        )
                    }
                    // Sosyal Erişim planı ve eksik kapsam; her şey açılıyorsa söylenecek bir şey yoktur.
                    listOfNotNull(
                        profile?.takeIf { it.socialPlan }?.let { "Sosyal Erişim planı etkin (${it.strategyId})" },
                        profile?.coverage?.let(::coverageNote),
                    ).takeIf { state == ConnectionState.Connected && it.isNotEmpty() }?.let {
                        VSpace(6.dp)
                        Text(
                            text = it.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }

                VSpace(28.dp)

                // 4 — Canlı ölçümler
                AppCard(modifier = Modifier
                    .fillMaxWidth()
                    .entrance(entrance, 3)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 18.dp, end = 14.dp, top = 16.dp, bottom = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Bağlantı özeti",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        TagBadge(
                            text = when (state) {
                                ConnectionState.Connected -> "AÇIK"
                                ConnectionState.Connecting, ConnectionState.Testing -> "BAĞLANIYOR"
                                ConnectionState.Failed, ConnectionState.Disconnected -> "KAPALI"
                            },
                            color = accent,
                        )
                    }
                    RowDivider()
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        TilePair(
                            { tile ->
                                StatTile(
                                    label = "Operatör",
                                    // Bağlıyken tünelin kullandığı sağlayıcı; değilken
                                    // o an bağlı olunan ağdan canlı çözülen sağlayıcı.
                                    value = profile?.ispName
                                        ?: network.label(settings.selectedIsp.displayName),
                                    icon = Icons.Rounded.Router,
                                    modifier = tile,
                                )
                            },
                            { tile ->
                                StatTile(
                                    label = "Yöntem",
                                    // Serbest argüman seçiliyken hazır yöntemin adı gösterilmez: motor onu kullanmaz.
                                    value = profile?.strategyLabel ?: when (EngineChoice.from(settings)) {
                                        EngineChoice.Auto -> "Otomatik"
                                        is EngineChoice.Custom -> "Özel"
                                        is EngineChoice.Preset -> settings.selectedStrategyId
                                    },
                                    icon = Icons.Rounded.Tune,
                                    modifier = tile,
                                )
                            },
                        )
                        TilePair(
                            { tile ->
                                StatTile(
                                    // En yavaş hedefin TLS el sıkışması; uygulamanın ping'i değildir.
                                    label = "Yanıt süresi",
                                    value = profile?.latencyMs?.let { "$it ms" } ?: "—",
                                    icon = Icons.Rounded.Speed,
                                    valueColor = if (profile?.latencyMs != null) accent else MaterialTheme.colorScheme.onSurface,
                                    modifier = tile,
                                )
                            },
                            { tile ->
                                Live {
                                    StatTile(
                                        label = "Süre",
                                        value = uptime() ?: "—",
                                        icon = Icons.Rounded.Timer,
                                        modifier = tile,
                                    )
                                }
                            },
                        )
                    }
                }

                // 5 — Sosyal Erişim: e-Devlet doğrulaması olmadan platformlar
                if (Features.SOCIAL_ACCESS) SocialAccessSection(viewModel, settings, state, entrance) { onNavigate(Dest.Social.route) }

                // 6 — Hızlı işlemler
                SectionHeader("Hızlı işlemler", modifier = Modifier.entrance(entrance, 4))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .entrance(entrance, 4),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Açıklaması uzun olan kart yanındakinden uzun kalmasın.
                    TilePair(
                        { tile ->
                            QuickAction(
                                icon = Icons.Rounded.Tune,
                                title = "En iyisini bul",
                                caption = "Yöntemleri dener",
                                modifier = tile,
                                onClick = { onNavigate(Dest.Mode.route) },
                            )
                        },
                        { tile ->
                            QuickAction(
                                icon = Icons.Rounded.Apps,
                                title = "Uygulamalar",
                                caption = "Hangilerinde çalışsın?",
                                modifier = tile,
                                onClick = { onNavigate(Dest.Apps.route) },
                            )
                        },
                    )
                    TilePair(
                        { tile ->
                            QuickAction(
                                icon = Icons.Rounded.Forum,
                                title = "Sadece Discord",
                                // Açıkken dokunmak önceki uygulama kapsamını geri yükler:
                                // kullanıcının kendi listesi kalıcı olarak silinmez.
                                caption = if (discordOnly) {
                                    if (settings.scopeBackupAvailable) "Açık · kapatmak için dokunun" else "Açık"
                                } else "Yalnızca orada çalışsın",
                                selected = discordOnly,
                                modifier = tile,
                                onClick = {
                                    haptics.confirm()
                                    if (discordOnly && settings.scopeBackupAvailable) viewModel.restoreScopeBackup()
                                    else viewModel.enableDiscordOnlyMode()
                                },
                            )
                        },
                        { tile ->
                            QuickAction(
                                icon = Icons.Rounded.Bolt,
                                title = "Hızlı panel",
                                caption = "Kısayol ekleyin",
                                modifier = tile,
                                onClick = onRequestTile,
                            )
                        },
                    )
                }

                VSpace(10.dp)
                AppCard(modifier = Modifier.fillMaxWidth().entrance(entrance, 4), onClick = { onNavigate(HelpRoute) }) {
                    ListRow(
                        title = "Bir sorun mu var?",
                        subtitle = "Site açılmıyorsa, yavaşsa ya da kopuyorsa",
                        icon = Icons.Rounded.HealthAndSafety,
                    )
                }

                // 7 — Şeffaflık kartı
                SectionHeader("Bu uygulama ne yapar", modifier = Modifier.entrance(entrance, 5))
                AppCard(modifier = Modifier
                    .fillMaxWidth()
                    .entrance(entrance, 5)) {
                    ListRow(
                        title = "İnternetinizi yavaşlatmaz",
                        subtitle = "Gecikmenizi (ping) artırmaz. " + when {
                            settings.exitEnabled -> "Yalnızca Sosyal Erişim'de seçtiğiniz platformlar verdiğiniz sunucudan geçer."
                            vpnTunnel -> "Yalnızca VPN için seçtiğiniz uygulamalar VPN sunucunuzdan geçer."
                            else -> "Bağlantınız başka bir ülkeye ya da sunucuya uğramaz."
                        },
                        icon = Icons.Rounded.Speed,
                    )
                    RowDivider()
                    ListRow(
                        title = "İnternet hızınızı artırabilir",
                        subtitle = "Sağlayıcınızın yavaşlattığı siteler ve uygulamalar daha hızlı açılabilir. " +
                            "Sonuç internetinize göre değişir.",
                        icon = Icons.Rounded.RocketLaunch,
                    )
                    RowDivider()
                    ListRow(
                        title = "Kimliğinizi gizlemez",
                        subtitle = "İnternetteki adresiniz (IP) aynı kalır ve bağlantınız ayrıca şifrelenmez.",
                        icon = Icons.Rounded.Lock,
                        iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        }
    }
}

private const val VPN_DENIED = "VPN izni verilmedi, bu yüzden bağlanılamadı. Düğmeye yeniden dokunup açılan pencerede \"Tamam\"ı seçin. " +
    "Pencere hiç açılmıyorsa telefonun VPN ayarlarında başka bir uygulama \"Her zaman açık\" olabilir; önce onu kapatın."

/** "4/6 hedef" → kontrol edilen sitelerden açılmayan varsa sade bir cümle, hepsi açılıyorsa null. */
internal fun coverageNote(coverage: String): String? {
    val (open, all) = Regex("""^(\d+)/(\d+)""").find(coverage)?.destructured ?: return null
    return if (open == all) null else "Kontrol edilen $all siteden $open tanesi açılıyor"
}

/** Kendi yenilenme alanı: içinde okunan sayaç yalnızca burayı yeniden kurar. */
@Composable
private fun Live(content: @Composable () -> Unit) = content()

@Composable
private fun SocialAccessSection(
    viewModel: AppViewModel,
    settings: Settings,
    state: ConnectionState,
    entrance: () -> Float,
    onOpen: () -> Unit,
) {
    SectionHeader("Sosyal erişim", modifier = Modifier.entrance(entrance, 4))
    val exitProbe by viewModel.exitProbe.collectAsStateWithLifecycle()
    val exitStatus by viewModel.exitStatus.collectAsStateWithLifecycle()
    val exitHeadline = ExitView.headline(settings, state, exitStatus, exitProbe)
    AppCard(
        modifier = Modifier
            .fillMaxWidth()
            .entrance(entrance, 4)
            .testTag("home-exit"),
        tone = when (exitHeadline) {
            ExitHeadline.WORKING -> CardTone.Accent
            ExitHeadline.SERVER_DOWN,
            ExitHeadline.SERVER_IN_TURKEY -> CardTone.Danger
            else -> CardTone.Plain
        },
        onClick = onOpen,
    ) {
        ListRow(
            title = "e-Devlet doğrulaması olmadan",
            subtitle = homeExitLine(exitHeadline, exitProbe?.countryCode, settings.exitPlatforms.size),
            icon = Icons.Rounded.Public,
            onClick = onOpen,
        )
    }
}

/** Ana ekrandaki Sosyal Erişim satırının tek cümlelik özeti. */
private fun homeExitLine(headline: ExitHeadline, country: String?, platforms: Int): String =
    when (headline) {
        ExitHeadline.OFF -> "Kapalı · Instagram, X, TikTok gibi platformları yurt dışından bağla"
        ExitHeadline.NEED_PLATFORMS -> "Platform seçilmedi"
        ExitHeadline.NEED_SERVER -> "Yurt dışı sunucu adresi gerekli"
        ExitHeadline.NEED_CONNECT -> "Hazır · bağlanınca $platforms platform yurt dışından çıkar"
        ExitHeadline.APPLYING, ExitHeadline.CHECKING -> "Çıkış kontrol ediliyor…"
        ExitHeadline.WORKING -> country.orEmpty().let {
            "${Countries.flag(it)} ${Countries.name(it)} üzerinden · $platforms platform".trim()
        }
        ExitHeadline.SERVER_IN_TURKEY -> "Sunucu Türkiye'de; doğrulama yine istenir"
        ExitHeadline.SERVER_DOWN -> "Sunucuya ulaşılamıyor; platform bağlantıları kesildi"
    }

/** Hızlı işlem kartı: büyük dokunma alanı, ikon + iki satır metin. */
@Composable
private fun QuickAction(
    icon: ImageVector,
    title: String,
    caption: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
) {
    AppCard(
        modifier = modifier,
        tone = if (selected) CardTone.Accent else CardTone.Plain,
        shape = MaterialTheme.shapes.large,
        onClick = onClick,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            IconBubble(
                icon = icon,
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                size = 38.dp,
            )
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = caption,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
