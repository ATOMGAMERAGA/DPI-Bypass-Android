package net.atom.dpibypass.ui.update

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import net.atom.dpibypass.BuildConfig
import net.atom.dpibypass.ui.design.AppButton
import net.atom.dpibypass.ui.design.AppCard
import net.atom.dpibypass.ui.design.ButtonTone
import net.atom.dpibypass.ui.design.CardTone
import net.atom.dpibypass.ui.design.IconBubble
import net.atom.dpibypass.ui.design.VSpace
import net.atom.dpibypass.ui.theme.LocalStateColors
import net.atom.dpibypass.ui.theme.Motion
import net.atom.dpibypass.ui.theme.PillShape
import net.atom.dpibypass.update.Release
import net.atom.dpibypass.update.UpdateState
import net.atom.dpibypass.update.UpdateState.Phase

class UpdateActions(
    val install: () -> Unit,
    val later: () -> Unit,
    val cancel: () -> Unit,
    val openPermission: () -> Unit,
    val openPage: () -> Unit,
)

internal fun sizeLabel(release: Release): String =
    if (release.sizeBytes > 0) " (${(release.sizeBytes + 500_000) / 1_000_000} MB)" else ""

/** Yeni sürüm penceresi: ne eklendiğini gösterir, "İndir" ya da "Şimdi değil" diye sorar. */
@Composable
fun UpdateDialog(state: UpdateState, actions: UpdateActions) {
    val release = state.release ?: return
    val scheme = MaterialTheme.colorScheme
    Dialog(onDismissRequest = actions.later) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("update-dialog")
                .clip(MaterialTheme.shapes.extraLarge)
                .background(scheme.surfaceContainerHigh)
                .border(1.dp, scheme.outline, MaterialTheme.shapes.extraLarge)
                .padding(22.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconBubble(Icons.Rounded.SystemUpdate, size = 46.dp)
                Spacer(Modifier.width(14.dp))
                Column {
                    Text("Yeni sürüm: ${release.version}", style = MaterialTheme.typography.titleLarge, color = scheme.onSurface)
                    Text("Sende ${BuildConfig.VERSION_NAME} var", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
            }
            VSpace(18.dp)
            Column(
                modifier = Modifier.weight(1f, fill = false).heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                if (release.notes.isEmpty()) {
                    Text("Yenilikler GitHub sayfasında yazıyor.", style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                }
                release.notes.forEach { note ->
                    Row {
                        Box(Modifier.padding(top = 8.dp).size(6.dp).background(scheme.primary, CircleShape))
                        Spacer(Modifier.width(11.dp))
                        Text(note, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurface)
                    }
                }
            }
            VSpace(18.dp)
            UpdateControls(state, release, actions)
            if (state.phase != Phase.Downloading && state.phase != Phase.Installing) {
                VSpace(8.dp)
                AppButton("Şimdi değil", actions.later, tone = ButtonTone.Ghost, modifier = Modifier.fillMaxWidth().testTag("update-later"))
            }
        }
    }
}

/** Duruma göre tek ana düğme + ilerleme + hata; pencerede ve kartta aynıdır. */
@Composable
private fun UpdateControls(state: UpdateState, release: Release, actions: UpdateActions) {
    val scheme = MaterialTheme.colorScheme
    AnimatedVisibility(visible = state.phase == Phase.Downloading) {
        Column {
            val shown by animateFloatAsState(state.progress, Motion.effectsSlow(), label = "updateProgress")
            Box(
                Modifier.fillMaxWidth().height(8.dp).clip(PillShape).background(scheme.surfaceContainerHighest)
                    .semantics { progressBarRangeInfo = ProgressBarRangeInfo(state.progress, 0f..1f) },
            ) {
                Box(Modifier.fillMaxWidth(shown.coerceIn(0f, 1f)).height(8.dp).clip(PillShape).background(LocalStateColors.current.brandGradient()))
            }
            VSpace(12.dp)
        }
    }
    state.error?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.error, modifier = Modifier.testTag("update-error"))
        VSpace(10.dp)
        AppButton("GitHub sayfasını aç", actions.openPage, tone = ButtonTone.Tonal, modifier = Modifier.fillMaxWidth())
        VSpace(8.dp)
    }
    if (state.phase == Phase.NeedsPermission) {
        Text(
            "Android, güncellemeyi kurmak için senden bir kez izin istiyor. Açılan sayfada \"Bu kaynaktan izin ver\"i aç ve geri dön; kurulum kendisi başlar.",
            style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
        )
        VSpace(10.dp)
    }
    when (state.phase) {
        Phase.Downloading -> AppButton(
            "İndiriliyor %${(state.progress * 100).toInt()} · Vazgeç", actions.cancel,
            tone = ButtonTone.Tonal, modifier = Modifier.fillMaxWidth(),
        )
        Phase.NeedsPermission -> AppButton("İzin sayfasını aç", actions.openPermission, modifier = Modifier.fillMaxWidth().testTag("update-permission"))
        else -> AppButton(
            text = when (state.phase) {
                Phase.Installing -> "Kuruluyor… Pencereyi yeniden aç"
                Phase.Ready -> "Kur"
                else -> if (state.error != null) "Yeniden dene" else "İndir${sizeLabel(release)}"
            },
            onClick = actions.install,
            icon = Icons.Rounded.Download,
            tone = if (state.phase == Phase.Installing) ButtonTone.Tonal else ButtonTone.Primary,
            modifier = Modifier.fillMaxWidth().testTag("update-install"),
        )
    }
}

/** "Şimdi değil" denmiş olsa da duran güncelleme düğmesi (Durum ve Ayarlar). */
@Composable
fun UpdateBanner(state: UpdateState, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val release = state.release ?: return
    AppCard(tone = CardTone.Accent, modifier = modifier.fillMaxWidth().testTag("update-banner"), onClick = onOpen) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            IconBubble(Icons.Rounded.SystemUpdate)
            Spacer(Modifier.width(13.dp))
            Column(Modifier.weight(1f)) {
                Text("Güncellemeyi indir", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    text = when (state.phase) {
                        Phase.Downloading -> "İndiriliyor %${(state.progress * 100).toInt()}"
                        Phase.Ready, Phase.NeedsPermission -> "${release.version} indi, kurulmayı bekliyor"
                        Phase.Installing -> "${release.version} kuruluyor"
                        Phase.Idle -> "${release.version} hazır${sizeLabel(release)}"
                    },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text("Aç", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
    }
}
