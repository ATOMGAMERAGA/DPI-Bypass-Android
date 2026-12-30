package net.atom.dpibypass.ui.help

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.HealthAndSafety
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import net.atom.dpibypass.BuildConfig
import net.atom.dpibypass.data.ConnectionState
import net.atom.dpibypass.data.Settings
import net.atom.dpibypass.diagnostics.HealthCheck
import net.atom.dpibypass.diagnostics.HealthItem
import net.atom.dpibypass.diagnostics.SpeedResult
import net.atom.dpibypass.diagnostics.SpeedTest
import net.atom.dpibypass.ui.AppViewModel
import net.atom.dpibypass.ui.design.AppButton
import net.atom.dpibypass.ui.design.AppCard
import net.atom.dpibypass.ui.design.AppScreen
import net.atom.dpibypass.ui.design.ButtonTone
import net.atom.dpibypass.ui.design.ListRow
import net.atom.dpibypass.ui.design.RowDivider
import net.atom.dpibypass.ui.design.SectionHeader
import net.atom.dpibypass.ui.design.StatTile
import net.atom.dpibypass.ui.design.SwitchRow
import net.atom.dpibypass.ui.design.VSpace
import net.atom.dpibypass.ui.theme.LocalStateColors
import net.atom.dpibypass.util.AppUsage

/** "Bir sorun mu var?": önce denetler, sonra tek dokunuşluk çözümleri sıralar. */
@Composable
fun HelpScreen(viewModel: AppViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val state by viewModel.connectionState.collectAsStateWithLifecycle()
    val profile by viewModel.profile.collectAsStateWithLifecycle()
    val health by viewModel.health.collectAsStateWithLifecycle()
    val checking by viewModel.healthRunning.collectAsStateWithLifecycle()
    val speed by viewModel.speed.collectAsStateWithLifecycle()

    // İzin sayfasından dönünce satır kendiliğinden kaybolsun.
    val batteryLimited = rememberBatteryLimited()

    AppScreen(
        title = "Bir sorun mu var?",
        subtitle = "Önce denetle; sorunun nerede olduğunu ve ne yapacağını söyler.",
        actions = { IconButton(onClick = onBack, modifier = Modifier.testTag("help-back")) { Icon(Icons.Rounded.Close, contentDescription = "Geri") } },
    ) {
        AppCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                health?.let { items ->
                    items.forEach { HealthRow(it) }
                    VSpace(8.dp)
                    Text(
                        HealthCheck.advice(items),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("health-advice"),
                    )
                    VSpace(14.dp)
                }
                AppButton(
                    text = if (checking) "Denetleniyor…" else if (health == null) "Şimdi denetle" else "Yeniden denetle",
                    onClick = viewModel::runHealthCheck,
                    enabled = !checking,
                    icon = Icons.Rounded.HealthAndSafety,
                    modifier = Modifier.fillMaxWidth().testTag("health-run"),
                )
            }
        }

        SectionHeader("Hızlı çözümler")
        AppCard(modifier = Modifier.fillMaxWidth()) {
            ListRow(
                title = "Siteler ya da uygulamalar açılmıyor",
                subtitle = "Yöntemi baştan tarar ve bu ağ için en iyisini seçer." +
                    if (state == ConnectionState.Connected) " Bağlantı birkaç saniye kesilir." else " Bağlanınca başlar.",
                icon = Icons.Rounded.Autorenew,
                onClick = viewModel::rescan,
                trailing = { Chevron() },
            )
            RowDivider()
            LowLatencyRow(settings.lowLatency, viewModel::setLowLatency)
            if (batteryLimited) {
                RowDivider()
                ListRow(
                    title = "Bağlantı kendi kendine kapanıyor",
                    subtitle = "Telefon pil için uygulamayı durdurabilir. Dokunup izin ver.",
                    icon = Icons.Rounded.BatteryAlert,
                    onClick = { requestBatteryExemption(context) },
                    trailing = { Chevron() },
                )
            }
        }

        SectionHeader("Hız ve ping")
        SpeedCard(speed, connected = state == ConnectionState.Connected, onRun = viewModel::runSpeedTest)

        SectionHeader("Hâlâ düzelmedi mi?")
        AppCard(modifier = Modifier.fillMaxWidth()) {
            ListRow(
                title = "Durum bilgisini paylaş",
                subtitle = "Sürüm, telefon modeli, yöntem ve denetim sonucu. IP adresi, sunucu, anahtar ya da uygulama listesi içermez.",
                icon = Icons.Rounded.Share,
                onClick = { share(context, report(settings, state, profile?.shortLabel(), health, speed)) },
                trailing = { Chevron() },
            )
        }
    }
}

/** Ayarlar'da da aynı metinle durur. */
@Composable
fun LowLatencyRow(checked: Boolean, onChange: (Boolean) -> Unit) = SwitchRow(
    title = "Düşük ping",
    subtitle = "Büyük bir indirme ya da yükleme sürerken modemde biriken paket sırasını kısaltır; oyun ve " +
        "görüşmeler takılmaz. Hızı düşürdüğünü görürse kendini geri çeker.",
    icon = Icons.Rounded.SportsEsports,
    checked = checked,
    onCheckedChange = onChange,
    modifier = Modifier.testTag("low-latency"),
)

@Composable
private fun Chevron() = Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun HealthRow(item: HealthItem) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            if (item.ok) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
            contentDescription = if (item.ok) "Tamam" else "Sorun var",
            tint = if (item.ok) LocalStateColors.current.connected else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(20.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(item.title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Text(item.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SpeedCard(result: SpeedResult?, connected: Boolean, onRun: () -> Unit) {
    val running = result != null && result.step != SpeedResult.Step.Done && result.step != SpeedResult.Step.Failed
    fun ms(v: Int?) = v?.let { "$it ms" } ?: "—"
    fun mbps(v: Double?) = v?.let { if (it < 10) "%.1f Mbit/s".format(it) else "%.0f Mbit/s".format(it) } ?: "—"
    AppCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (result != null) {
                Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatTile("İndirme", mbps(result.downMbps), Modifier.weight(1f).fillMaxHeight())
                    StatTile("Yükleme", mbps(result.upMbps), Modifier.weight(1f).fillMaxHeight())
                }
                Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatTile("Ping (boşta)", ms(result.ping), Modifier.weight(1f).fillMaxHeight())
                    StatTile("Ping (dolu hat)", ms(listOfNotNull(result.pingDown, result.pingUp).maxOrNull()), Modifier.weight(1f).fillMaxHeight())
                }
            }
            Text(
                text = when (result?.step) {
                    SpeedResult.Step.Done -> SpeedTest.verdict(result)
                    SpeedResult.Step.Failed -> "Ölçülemedi. İnternetini denetle."
                    null -> (if (connected) "DPI Bypass açıkken ölçer." else "Koruma kapalıyken ölçer; açıp yeniden ölçersen farkı görürsün.") +
                        " Yaklaşık 50 MB veri harcar."
                    else -> "15 saniye kadar sürer."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            AppButton(
                text = when (result?.step) {
                    SpeedResult.Step.Ping -> "Ping ölçülüyor…"
                    SpeedResult.Step.Download -> "İndirme ölçülüyor…"
                    SpeedResult.Step.Upload -> "Yükleme ölçülüyor…"
                    null -> "Hızı ölç"
                    else -> "Yeniden ölç"
                },
                onClick = onRun,
                enabled = !running,
                tone = ButtonTone.Tonal,
                icon = Icons.Rounded.Speed,
                modifier = Modifier.fillMaxWidth().testTag("speed-run"),
            )
        }
    }
}

/** Paylaşılan metin: IP, sunucu adresi, anahtar ve uygulama listesi BİLEREK yoktur. */
internal fun report(s: Settings, state: ConnectionState, profile: String?, health: List<HealthItem>?, speed: SpeedResult?): String = buildString {
    appendLine("DPI Bypass ${BuildConfig.VERSION_NAME}")
    appendLine(AppUsage.deviceSummary())
    appendLine("Durum: $state${profile?.let { " · $it" } ?: ""}")
    appendLine("Yöntem seçimi: ${s.operationMode}${if (s.advancedEnabled) " (özel)" else ""} · DNS: ${if (s.customDohUrl.isBlank()) s.dohProvider.displayName else "özel"}")
    val on = listOfNotNull(
        "düşük ping".takeIf { s.lowLatency }, "Vodafone modu".takeIf { s.vodafoneUnlimitedMode },
        "QUIC kapalı".takeIf { s.disableQuic }, "Sosyal Erişim".takeIf { s.exitEnabled }, "VPN Tüneli".takeIf { s.vpnTunnelEnabled },
    )
    appendLine("Açık olanlar: ${on.joinToString().ifEmpty { "yok" }} · Kapsam: ${s.appFilterMode}")
    health?.forEach { appendLine("${if (it.ok) "✓" else "✗"} ${it.title}: ${it.detail}") }
    speed?.let { appendLine("İndirme ${it.downMbps?.toInt() ?: "?"} / yükleme ${it.upMbps?.toInt() ?: "?"} Mbit/s · ping ${it.ping ?: "?"} → ${it.pingDown ?: "?"} / ${it.pingUp ?: "?"} ms") }
}.trim()

private fun share(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    runCatching { context.startActivity(Intent.createChooser(send, "Durum bilgisini paylaş")) }
}

private var lastBatteryLimited = false

/**
 * Pil kısıtı var mı? İzin sayfasından dönünce yeniden sorulur. Sistem servisine soru
 * arka planda gider; ana iş parçacığında sorulunca sayfanın açılışı takılıyordu.
 */
@Composable
fun rememberBatteryLimited(): Boolean {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var limited by remember { mutableStateOf(lastBatteryLimited) }
    LifecycleResumeEffect(Unit) {
        val job = scope.launch {
            limited = withContext(Dispatchers.IO) { !AppUsage.isIgnoringBatteryOptimizations(context) }
            lastBatteryLimited = limited
        }
        onPauseOrDispose { job.cancel() }
    }
    return limited
}

@SuppressLint("BatteryLife")
fun requestBatteryExemption(context: Context) {
    // Google Play sürümünde tek dokunuşluk izin istenmez; sistemin kendi pil listesi açılır.
    if (!BuildConfig.SELF_UPDATE) {
        runCatching { context.startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        return
    }
    val direct = Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).setData(Uri.parse("package:${context.packageName}"))
    runCatching { context.startActivity(direct) }.onFailure {
        runCatching { context.startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
    }
}
