package net.atom.dpibypass

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescriptionExactly
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import net.atom.dpibypass.data.ActiveProfile
import net.atom.dpibypass.data.ConnectionState
import net.atom.dpibypass.data.SettingsRepository
import net.atom.dpibypass.data.ThemePref
import net.atom.dpibypass.ui.MainActivity
import net.atom.dpibypass.update.Release
import net.atom.dpibypass.update.UpdateCenter
import net.atom.dpibypass.update.Version
import net.atom.dpibypass.vpn.VpnState
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.lifecycle.ViewModelProvider
import net.atom.dpibypass.ui.AppViewModel
import net.atom.dpibypass.data.OperationMode
import net.atom.dpibypass.strategy.StrategyPool
import net.atom.dpibypass.vpn.EngineChoice
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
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

    private val repo get() = SettingsRepository(ApplicationProvider.getApplicationContext<Application>())
    private var scenario: ActivityScenario<MainActivity>? = null
    private val out = File("build/outputs/app-screenshots").apply { mkdirs() }

    private fun app(name: String, theme: ThemePref, fontScale: Float = 1f, onboarded: Boolean = true, use: (shot: (String) -> Unit) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Application>()
        RuntimeEnvironment.setFontScale(fontScale)
        runBlocking {
            SettingsRepository(context).run { setOnboardingDone(onboarded); setTheme(theme) }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            this.scenario = scenario
            use { step ->
                compose.waitForIdle()
                scenario.onActivity { a ->
                    val bitmap = renderHardware(a.window.decorView)
                    File(out, "$name-$step.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
            }
        }
    }

    /** `waitUntil` Robolectric'te ana iş parçacığını çalıştırmaz; DataStore'un yanıtı hiç işlenmezdi. */
    private fun await(condition: () -> Boolean) {
        repeat(200) {
            compose.waitForIdle()
            if (condition()) return
            Thread.sleep(25)
        }
        throw AssertionError("Beklenen durum oluşmadı")
    }

    private fun tab(label: String) = compose.onNode(hasContentDescriptionExactly(label))

    private fun tour(name: String, theme: ThemePref, fontScale: Float = 1f) = app(name, theme, fontScale) { shot ->
        val problems = mutableListOf<String>()
        for (label in listOf("Durum", "Strateji", "Uygulamalar", "Ayarlar")) {
            tab(label).performClick()
            tab(label).assertIsSelected()
            assertNoSocialAccess()
            problems += compose.textProblems("$name/$label")
            shot(label.lowercase().replace(" ", "-").replace("ş", "s"))
        }
        assertNoProblems(problems)
    }

    /** Sosyal Erişim'in kodu durur ama hiçbir sayfadan görünmez, açılamaz. */
    private fun assertNoSocialAccess() = compose.onAllNodes(
        hasText("sosyal", substring = true, ignoreCase = true) or
            hasContentDescription("sosyal", substring = true, ignoreCase = true) or
            hasText("e-devlet doğrulaması", substring = true, ignoreCase = true),
    ).assertCountEquals(0)

    /** VPN Tüneli eskiden Sosyal Erişim'in altındaydı; artık Uygulamalar'dan açılır. */
    @Test @Config(qualifiers = "w411dp-h891dp-xhdpi")
    fun vpnTunnelStaysReachableWithoutSocialAccess() = app("vpn", ThemePref.Dark) { shot ->
        tab("Uygulamalar").performClick()
        compose.onNodeWithText("Windscribe / Proton VPN ile birlikte kullan").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Başka VPN açıkken uyar").assertExists()
        tab("Uygulamalar").assertIsSelected()
        assertNoSocialAccess()
        shot("tunel")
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
        tab("Strateji").performClick()
        for (i in 1..6) {
            compose.mainClock.advanceTimeBy(64)
            shot("yolda-$i")
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        tab("Strateji").assertIsSelected()

        compose.onNodeWithTag("dock").performTouchInput { down(center.copy(x = width * 0.3f)); moveBy(Offset(width * 0.1f, 0f)); moveBy(Offset(width * 0.3f, 0f)) }
        shot("tutulu")
        compose.onNodeWithTag("dock").performTouchInput { up() }
        compose.waitForIdle()
        tab("Uygulamalar").assertIsSelected()
    }

    @Test @Config(qualifiers = "w360dp-h760dp-xhdpi")
    fun updateIsOfferedAndStaysReachable() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val release = Release(
            Version(99, 0, 0), listOf("Uygulama içi güncelleme", "Halka bağlanınca kendini çiziyor", "Düşük ping ayarı"),
            "https://github.com/x.apk", 24_396_277,
        )
        context.getSharedPreferences("update", 0).edit().clear().putString("release", release.toJson()).commit()
        // ViewModel fabrikası ilk testin Application'ını saklar; merkez bu testinkiyle kurulur.
        UpdateCenter.replaceForTest(UpdateCenter(context))
        app("guncelleme", ThemePref.Dark) { shot ->
            await { compose.onAllNodesWithTag("update-dialog").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Düşük ping ayarı").assertExists()
            renderHardware(ShadowDialog.getLatestDialog().window!!.decorView).let { b ->
                File(out, "guncelleme-pencere.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            compose.onNodeWithTag("update-later").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("update-dialog").assertDoesNotExist()
            compose.onNodeWithTag("update-banner").assertExists()
            shot("dugme")
            compose.onNodeWithTag("update-banner").performClick()
            compose.onNodeWithTag("update-install").assertExists()
        }
        context.getSharedPreferences("update", 0).edit().clear().commit()
        UpdateCenter.replaceForTest(null)
    }

    @Test @Config(qualifiers = "w360dp-h760dp-xhdpi")
    fun helpPageAndReducedMotion() {
        runBlocking { repo.setReduceMotion(true) }
        app("yardim", ThemePref.Light) { shot ->
            tab("Ayarlar").performClick()
            compose.onNodeWithText("Bir sorun mu var?").performClick()
            compose.onNodeWithTag("health-run").assertExists()
            shot("sayfa")
            // Alttaki düğmeye kaydırılır ki satır dock'un altında kalmasın.
            compose.onNodeWithTag("speed-run").performScrollTo()
            compose.onNodeWithTag("low-latency").performClick()
            await { runBlocking { repo.settings.first().lowLatency } }
            shot("hiz")
            compose.onNodeWithTag("help-back").performClick()
            tab("Ayarlar").assertIsSelected()
        }
        runBlocking { repo.run { setReduceMotion(false); setLowLatency(false) } }
    }

    /** Bağlanma anı: halka tepeden çizilir, dalgalar yayılır. */
    @Test @Config(qualifiers = "w360dp-h760dp-xhdpi")
    fun connectingDrawsTheRing() = app("halka", ThemePref.Dark) { shot ->
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        VpnState.update(ConnectionState.Connected, null)
        for (i in 1..6) {
            compose.mainClock.advanceTimeBy(260)
            shot("$i")
        }
        VpnState.update(ConnectionState.Disconnected, null)
        compose.mainClock.autoAdvance = true
    }

    /** Harf harf hızlı yazılan DNS adresi eksiksiz kalır ve kaydedilir; sayfadan hemen çıkılsa da. */
    @Test @Config(qualifiers = "w360dp-h760dp-xhdpi")
    fun fastTypingIsNotLost() = app("yazma", ThemePref.Light) { _ ->
        tab("Ayarlar").performClick()
        val field = compose.onNodeWithTag("custom-dns")
        field.performScrollTo()
        val text = "https://dns.example.com/dns-query"
        for (c in text) field.performTextInput(c.toString())
        field.assertTextContains(text)
        tab("Durum").performClick()
        await { runBlocking { repo.settings.first().customDohUrl } == text }
        tab("Ayarlar").performClick()
        compose.onNodeWithTag("custom-dns").assertTextContains(text)
        runBlocking { repo.setCustomDohUrl("") }
        await { compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isEmpty() }
    }

    /** Serbest argüman açıkken hazır strateji seçilince seçilen gerçekten geçerli olur. */
    @Test @Config(qualifiers = "w411dp-h891dp-xhdpi")
    fun choosingAPresetLeavesCustomArguments() {
        runBlocking { repo.run { setOperationMode(OperationMode.Manual); setAdvancedArgs("--split 2"); setAdvancedEnabled(true) } }
        app("strateji", ThemePref.Dark) { _ ->
            tab("Strateji").performClick()
            val preset = StrategyPool.all[1]
            compose.onNodeWithText(preset.name).performScrollTo().performClick()
            await { runBlocking { EngineChoice.from(repo.settings.first()) } == EngineChoice.Preset(preset.id) }
        }
        runBlocking { repo.run { setOperationMode(OperationMode.Auto); setAdvancedArgs(""); setSelectedStrategy("P1") } }
    }

    /** Güncelleme denetimi Ayarlar'ın başındadır: kaydırmadan görünür. */
    @Test @Config(qualifiers = "w360dp-h760dp-xhdpi")
    fun updateCheckIsAtTheTopOfSettings() = app("guncelleme-denetimi", ThemePref.Light) { shot ->
        repeat(4) { scrollPage(); compose.waitForIdle() }
        compose.onNodeWithText("İnternet hızınızı artırabilir").assertIsDisplayed()
        shot("durum-alt")
        tab("Ayarlar").performClick()
        compose.onNodeWithText("Güncellemeleri kontrol et").assertIsDisplayed()
    }

    /** Ana ekranın bütün durumları dar ekranda, büyük yazıyla da okunur. */
    @Test @Config(qualifiers = "w320dp-h640dp-xhdpi")
    fun everyHomeStateFits() = app("durumlar", ThemePref.Dark, 1.3f) { shot ->
        val profile = ActiveProfile("P2", "Örnek", "Turkcell Superonline", 134, coverage = "4/6 hedef")
        for (state in ConnectionState.entries) {
            VpnState.update(state, profile.takeIf { state == ConnectionState.Connected })
            compose.assertTextFits("durum/$state")
            shot(state.name.lowercase())
            if (state == ConnectionState.Connected) compose.onNodeWithText("Kontrol edilen 6 siteden 4 tanesi açılıyor").assertExists()
        }
        VpnState.update(ConnectionState.Disconnected, null)
    }

    /** VPN izni verilmeyince ekran susmaz. */
    @Test @Config(qualifiers = "w360dp-h760dp-xhdpi")
    fun deniedVpnPermissionIsExplained() = app("izin", ThemePref.Light) { shot ->
        compose.onNodeWithText("VPN izni verilmedi", substring = true).assertDoesNotExist()
        scenario!!.onActivity { ViewModelProvider(it)[AppViewModel::class.java].onVpnPermissionResult(false) }
        compose.waitForIdle()
        compose.onNodeWithText("VPN izni verilmedi", substring = true).assertExists()
        shot("yok")
    }

    /** Sihirbaz: yatay telefonda ve büyük yazıda da düğmelere ulaşılır, geri tuşu önceki adıma döner. */
    @Test @Config(qualifiers = "w640dp-h320dp-land-xhdpi")
    fun wizardFitsLandscapeWithLargeText() = app("sihirbaz", ThemePref.Light, 1.5f, onboarded = false) { shot ->
        await { compose.onAllNodesWithText("Kuruluma başla").fetchSemanticsNodes().isNotEmpty() }
        shot("1")
        compose.onNodeWithText("Kuruluma başla").performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Şimdi değil").performScrollTo().assertIsDisplayed()
        shot("2")
        scenario!!.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithText("Kuruluma başla").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Şimdi değil").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Başla").performScrollTo().performClick()
        await { runBlocking { repo.settings.first().onboardingDone } }
    }

    @Test @Config(qualifiers = "w640dp-h360dp-land-xhdpi") fun landscapePhone() = tour("yatay", ThemePref.Dark)
    @Test @Config(qualifiers = "w360dp-h760dp-xhdpi") fun hugeText() = tour("360-dev-yazi", ThemePref.Dark, 2f)

    private fun scrollPage() {
        compose.onNodeWithTag("dock").performTouchInput {
            swipeUp(startY = -300f, endY = -900f, durationMillis = 300)
        }
    }
}
