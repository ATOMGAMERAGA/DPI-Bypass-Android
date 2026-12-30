package net.atom.dpibypass

import android.app.Application
import android.content.pm.PackageManager
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescriptionExactly
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import net.atom.dpibypass.data.SettingsRepository
import net.atom.dpibypass.ui.MainActivity
import net.atom.dpibypass.update.Release
import net.atom.dpibypass.update.Version
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Google Play sürümü: güncellemeden hiç söz etmez ve Play'in ayrıca incelediği izinleri istemez. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h760dp-xhdpi")
class PlayVersionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private fun assertNoUpdateUi() {
        compose.waitForIdle()
        for (tag in listOf("update-dialog", "update-banner", "update-check")) compose.onAllNodes(hasTestTag(tag)).assertCountEquals(0)
        for (text in listOf("güncelle", "yeni sürüm", "GitHub")) {
            compose.onAllNodes(hasText(text, substring = true, ignoreCase = true)).assertCountEquals(0)
        }
    }

    /** Normal sürümden kalmış "yeni sürüm" kaydı bile gösterilmez. */
    @Test fun neverMentionsUpdates() {
        val release = Release(Version(99, 0, 0), listOf("Yenilik"), "https://github.com/x.apk", 1)
        context.getSharedPreferences("update", 0).edit().putString("release", release.toJson()).commit()
        runBlocking { SettingsRepository(context).setOnboardingDone(true) }
        ActivityScenario.launch(MainActivity::class.java).use {
            assertNoUpdateUi()
            compose.onNode(hasContentDescriptionExactly("Ayarlar")).performClick()
            assertNoUpdateUi()
        }
    }

    @Test fun asksForNoRestrictedPermission() {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        val asked = info.requestedPermissions.orEmpty().toSet()
        for (name in listOf(
            "REQUEST_INSTALL_PACKAGES", "UPDATE_PACKAGES_WITHOUT_USER_ACTION",
            "QUERY_ALL_PACKAGES", "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
        )) assertFalse(name, "android.permission.$name" in asked)
        assertEquals(36, context.applicationInfo.targetSdkVersion)
    }
}
