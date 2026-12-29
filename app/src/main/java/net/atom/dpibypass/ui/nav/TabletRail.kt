package net.atom.dpibypass.ui.nav

import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.background
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import androidx.navigation.compose.currentBackStackEntryAsState
import net.atom.dpibypass.ui.theme.LocalIsDarkTheme
import net.atom.dpibypass.ui.design.GlassLevel
import net.atom.dpibypass.ui.design.GlassSurface
import net.atom.dpibypass.ui.design.LocalChrome
import net.atom.dpibypass.ui.design.LocalShellBackdrop
import net.atom.dpibypass.ui.design.focusRing
import net.atom.dpibypass.ui.design.rememberHaptics

/** Tabletlerde telefon dock'unun yerine sabit ve etiketli gezinme. */
@Composable
fun TabletRail(navController: NavController, modifier: Modifier = Modifier) {
    val backStack by navController.currentBackStackEntryAsState()
    val current = tabRouteFor(backStack?.destination?.route)
    val haptics = rememberHaptics()
    val shell = LocalShellBackdrop.current
    val chrome = LocalChrome.current

    GlassSurface(
        // Boydan boya uzayan parlama koyu temada gri bir leke gibi duruyordu.
        sheen = !LocalIsDarkTheme.current,
        modifier = modifier.fillMaxHeight(),
        shape = RoundedCornerShape(topEnd = 26.dp, bottomEnd = 26.dp),
        level = GlassLevel.Shell,
        backdrop = shell,
    ) {
        Column(
            modifier = Modifier
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical))
                .width(88.dp)
                .fillMaxHeight()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Dest.tabs.forEach { dest ->
                val isSelected = current == dest.route
                val shape = RoundedCornerShape(20.dp)
                val interaction = remember { MutableInteractionSource() }
                Column(
                    modifier = Modifier
                        .width(76.dp)
                        .focusRing(interaction, corner = 20.dp)
                        .clip(shape)
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                            else MaterialTheme.colorScheme.surface.copy(alpha = 0f)
                        )
                        .clickable(interactionSource = interaction, indication = LocalIndication.current) {
                            if (isSelected) haptics.tick() else haptics.select()
                            navController.selectTab(dest, chrome)
                        }
                        .clearAndSetSemantics {
                            contentDescription = dest.label
                            selected = isSelected
                        }
                        .padding(vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(Modifier.size(30.dp), contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (isSelected) dest.iconSelected else dest.icon,
                            contentDescription = null,
                            tint = if (isSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = dest.label,
                        // Ray sabit genişliktedir: çok büyük yazıda "Uygulamalar" ortasından bölünmesin.
                        style = MaterialTheme.typography.labelSmall.let {
                            it.copy(fontSize = it.fontSize / (LocalDensity.current.fontScale / 1.1f).coerceAtLeast(1f))
                        },
                        maxLines = 1,
                        softWrap = false,
                        color = if (isSelected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
