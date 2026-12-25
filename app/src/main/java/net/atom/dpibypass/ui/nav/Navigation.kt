package net.atom.dpibypass.ui.nav

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavController
import net.atom.dpibypass.data.Features
import net.atom.dpibypass.ui.design.ChromeState

enum class Dest(
    val route: String,
    val label: String,
    /** Dock'ta ikonun altındaki kısa ad; ekran okuyucu [label] okur. */
    val shortLabel: String,
    val icon: ImageVector,
    val iconSelected: ImageVector,
) {
    Home("home", "Durum", "Durum", Icons.Outlined.Shield, Icons.Rounded.Shield),
    Social("social-access", "Sosyal Erişim", "Sosyal", Icons.Outlined.Public, Icons.Rounded.Public),
    Mode("mode", "Strateji", "Strateji", Icons.Outlined.Tune, Icons.Rounded.Tune),
    Apps("apps", "Uygulamalar", "Uygulamalar", Icons.Outlined.Apps, Icons.Rounded.Apps),
    Settings("settings", "Ayarlar", "Ayarlar", Icons.Outlined.Settings, Icons.Rounded.Settings);

    companion object {
        /** Dock'ta ve tablet rayında görünen sekmeler. */
        val tabs: List<Dest> = entries.filter { it != Social || Features.SOCIAL_ACCESS }
    }
}

/** Dock'ta yer almayan alt sayfalar: Sosyal Erişim'e aittir, gezinmede o sekme seçili kalır. */
const val SocialRoute = "social"
const val SocialAdvancedRoute = "social/advanced"
const val SocialDiagnosticsRoute = "social/diagnostics"
/** VPN Tüneli (Windscribe / Proton WireGuard): Sosyal Erişim açıkken onun, değilken Uygulamalar sekmesinindir. */
const val VpnRoute = "social/vpn"
/** "Bir sorun mu var?": Ayarlar sekmesine aittir. */
const val HelpRoute = "settings/help"

/** Bir rotanın dock/raydaki sekmesi; alt sayfalar ait oldukları sekmeyi gösterir. */
fun tabRouteFor(route: String?): String = when (route) {
    null -> Dest.Home.route
    SocialRoute, SocialAdvancedRoute, SocialDiagnosticsRoute -> Dest.Social.route
    VpnRoute -> if (Features.SOCIAL_ACCESS) Dest.Social.route else Dest.Apps.route
    HelpRoute -> Dest.Settings.route
    else -> route
}

/**
 * Rehber tam ekran bir görev akışıdır: alttaki ana eylem düğmesi dock'un altında
 * kalmasın diye dock bu sayfada gizlenir (geri ve kapat her zaman üstte).
 */
fun showsDock(route: String?): Boolean = route != SocialRoute

/** Sekme değiştirir. Geri tuşu her sekmeden Durum'a döner. */
fun NavController.openTab(route: String) = navigate(route) {
    popUpTo(Dest.Home.route)
    launchSingleTop = true
}

/**
 * Gezinmede bir sekmeye dokunuldu. Zaten o sekmedeysek: alt sayfadan sekmenin
 * kendi sayfasına dönülür, sayfanın kendisindeysek liste en üste kayar.
 */
internal fun NavController.selectTab(dest: Dest, chrome: ChromeState) {
    if (currentDestination?.route == dest.route) chrome.scrollToTop() else openTab(dest.route)
}
