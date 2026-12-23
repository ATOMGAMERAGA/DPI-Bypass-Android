package net.atom.dpibypass

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescriptionExactly
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import net.atom.dpibypass.data.SettingsRepository
import net.atom.dpibypass.data.ThemePref
import net.atom.dpibypass.ui.MainActivity
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Uygulamanın kendisi (MainActivity) her ekran boyunda açılır, dock ile bütün
 * sekmeler gezilir ve çizilir. Çıktı: app/build/outputs/app-screenshots
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class AppScreensTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val out = File("build/outputs/app-screenshots").apply { mkdirs() }

    private fun app(name: String, theme: ThemePref, fontScale: Float = 1f, use: (shot: (String) -> Unit) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Application>()
        RuntimeEnvironment.setFontScale(fontScale)
        runBlocking {
            SettingsRepository(context).run { setOnboardingDone(true); setTheme(theme) }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            use { step ->
                compose.waitForIdle()
                scenario.onActivity { a ->
                    val bitmap = renderHardware(a.window.decorView)
                    File(out, "$name-$step.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
            }
        }
    }

    private fun tab(label: String) = compose.onNode(hasContentDescriptionExactly(label))

    private fun tour(name: String, theme: ThemePref, fontScale: Float = 1f) = app(name, theme, fontScale) { shot ->
        for (label in listOf("Durum", "Sosyal Erişim", "Strateji", "Uygulamalar", "Ayarlar")) {
            tab(label).performClick()
            tab(label).assertIsSelected()
            shot(label.lowercase().replace(" ", "-").replace("ş", "s"))
        }
    }

    @Test @Config(qualifiers = "w360dp-h760dp-xhdpi") fun phoneLight() = tour("360-acik", ThemePref.Light)
    @Test @Config(qualifiers = "w411dp-h891dp-xhdpi") fun phoneDark() = tour("411-koyu", ThemePref.Dark)
    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi") fun smallPhoneLargeText() = tour("320-buyuk-yazi", ThemePref.Light, 1.3f)
    @Test @Config(qualifiers = "w800dp-h1100dp-hdpi") fun tablet() = tour("tablet", ThemePref.Dark)

    @Test @Config(qualifiers = "w360dp-h760dp-xhdpi")
    fun dockFollowsScrollTouchAndDrag() = app("dock", ThemePref.Dark) { shot ->
        tab("Ayarlar").performClick()
        compose.onNodeWithTag("dock").assertExists()
        compose.waitForIdle()
        scrollPage()
        shot("toplanmis")
        // Seçili sekmeye yeniden dokunmak sayfayı başa alır, dock açılır.
        tab("Ayarlar").performClick()
        shot("basa-dondu")

        compose.mainClock.autoAdvance = false
        tab("Sosyal Erişim").performClick()
        for (i in 1..6) {
            compose.mainClock.advanceTimeBy(64)
            shot("yolda-$i")
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        tab("Sosyal Erişim").assertIsSelected()

        compose.onNodeWithTag("dock").performTouchInput { down(center.copy(x = width * 0.3f)); moveBy(Offset(width * 0.1f, 0f)); moveBy(Offset(width * 0.3f, 0f)) }
        shot("tutulu")
        compose.onNodeWithTag("dock").performTouchInput { up() }
        compose.waitForIdle()
        tab("Uygulamalar").assertIsSelected()
    }

    private fun scrollPage() {
        compose.onNodeWithTag("dock").performTouchInput {
            swipeUp(startY = -300f, endY = -900f, durationMillis = 300)
        }
    }
}
