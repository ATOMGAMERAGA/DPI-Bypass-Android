package net.atom.dpibypass

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import net.atom.dpibypass.data.ThemePref
import net.atom.dpibypass.ui.AppViewModel
import net.atom.dpibypass.ui.theme.DpiBypassTheme
import net.atom.dpibypass.ui.vpn.VpnConflictDialog
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** "Başka VPN açık" penceresi: düğmelerin sonuncuları pencerenin dışında kalıyordu. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class VpnConflictDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun check(fontScale: Float) {
        RuntimeEnvironment.setFontScale(fontScale)
        var dismissed = false
        compose.setContent {
            DpiBypassTheme(themePref = ThemePref.Light) {
                VpnConflictDialog(AppViewModel.VpnConflict(emptyList(), false), {}, {}, { dismissed = true }, {})
            }
        }
        val setup = compose.onNodeWithTag("vpn-conflict-setup").assertIsDisplayed().getBoundsInRoot()
        val anyway = compose.onNodeWithTag("vpn-conflict-anyway").assertIsDisplayed().getBoundsInRoot()
        assertTrue("düğmeler arasında boşluk: $setup $anyway", anyway.top - setup.bottom < 16.dp)
        compose.onNodeWithText("Bir daha sorma, bağlan").assertIsDisplayed()
        val cancel = compose.onNodeWithTag("vpn-conflict-cancel").assertIsDisplayed().getBoundsInRoot()
        assertTrue("sıkışmış düğme: $cancel", cancel.bottom - cancel.top >= 36.dp)
        compose.onNodeWithTag("vpn-conflict-cancel").performClick()
        assertTrue(dismissed)
    }

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi") fun phone() = check(1f)
    @Test @Config(qualifiers = "w320dp-h568dp-xhdpi") fun smallPhoneLargeText() = check(1.3f)
}
