package net.atom.dpibypass

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import net.atom.dpibypass.data.ConnectionState
import net.atom.dpibypass.update.*
import net.atom.dpibypass.vpn.VpnState
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class UpdateTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val server = MockWebServer()
    private val source by lazy {
        UpdateSource(server.url("/api").toString(), server.url("/latest").toString()) { listOf(OkHttpClient()) }
    }
    private val real = javaClass.getResource("/github-releases.json")!!.readText()

    @Before fun start() {
        server.start()
        context.getSharedPreferences("update", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun stop() = server.shutdown()

    private fun release() = Release(Version(9, 0, 0), listOf("Yeni şey"), "https://github.com/x.apk", 24_000_000)

    // ---- sürüm ve notlar ----

    @Test fun versions() {
        assertEquals(Version(2, 7, 0), Version.parse("v2.7.0"))
        assertEquals(Version(2, 7, 0), Version.parse("2.7.0-debug"))
        assertTrue(Version.parse("2.10.0")!! > Version.parse("2.9.9")!!)
        assertNull(Version.parse("nightly"))
    }

    @Test fun realReleaseListGivesShortNotes() {
        val r = Releases.newest(real, Version(2, 6, 0))!!
        assertEquals("2.7.0", r.version.toString())
        assertEquals(
            listOf("DPI motoru Rust'ta, sıvı cam dock ve arayüz düzeltmeleri", "Derleme: Maven Central istek sınırına takılınca düşme"),
            r.notes,
        )
        assertTrue(r.apkUrl.endsWith("/v2.7.0/DPIBypass-2.7.0.apk"))
        assertNull(Releases.newest(real, Version(2, 7, 0)))
        // Atlanan sürümlerin notları da gelir; uzun cümle maddelere ayrılır.
        val skipped = Releases.newest(real, Version(2, 4, 1))!!.notes
        assertTrue(skipped.toString(), "Sosyal Erişim Engeli Aşma Özelliği Geldi" in skipped)
        assertTrue(skipped.toString(), "Adım adım bağlantı sorunu rehberi (Alpha)" in skipped)
        assertTrue(skipped.none { "http" in it || "**" in it || it.length > 140 })
        assertEquals(r, Release.fromJson(r.toJson()))
    }

    @Test fun foreignOrMissingApkIsIgnored() {
        fun list(url: String) = """[{"tag_name":"v9.0.0","body":null,"assets":[{"browser_download_url":"$url","size":1}]}]"""
        assertNull(Releases.newest(list("https://evil.example/DPIBypass-9.0.0.apk"), Version(1, 0, 0)))
        assertNull(Releases.newest("""[{"tag_name":"v9.0.0","body":"","assets":[]}]""", Version(1, 0, 0)))
        val ok = Releases.newest(list("https://github.com/${Releases.REPO}/releases/download/v9.0.0/a.apk"), Version(1, 0, 0))!!
        assertEquals(emptyList<String>(), ok.notes)
    }

    // ---- ağ ----

    @Test fun rateLimitedApiFallsBackToTheReleasePage() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://github.com/x/y/releases/tag/v9.1.0"))
        assertEquals("9.1.0", source.newest(Version(2, 7, 0))!!.version.toString())
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://github.com/x/y/releases/tag/v2.7.0"))
        assertNull(source.newest(Version(2, 7, 0)))
    }

    // ---- akış ----

    private fun center() = UpdateCenter(context, source, Version(2, 7, 0), true, CoroutineScope(Dispatchers.IO))

    private fun list(version: String = "9.0.0") = MockResponse().setBody(
        """[{"tag_name":"v$version","body":"* Yeni şey by @a in https://x/1","assets":[{"browser_download_url":"https://github.com/${Releases.REPO}/releases/download/v$version/a.apk","size":1}]}]""",
    )

    @Test fun laterClosesTheWindowButKeepsTheButton() = runBlocking {
        val c = center()
        server.enqueue(list())
        c.checkQuietly(now = 10_000_000_000)
        assertTrue(c.state.value.ask)
        assertEquals(listOf("Yeni şey"), c.state.value.release!!.notes)
        c.later()
        assertFalse(c.state.value.ask)
        assertNotNull(c.state.value.release)
        // Aralık dolmadan yeniden sorulmaz; dolunca aynı sürüm pencereyi açmaz, yeni sürüm açar.
        c.checkQuietly(now = 10_000_000_001)
        assertEquals(1, server.requestCount)
        server.enqueue(list())
        c.checkQuietly(now = 10_000_000_000 + UpdateCenter.CHECK_INTERVAL_MS)
        assertFalse(c.state.value.ask)
        server.enqueue(list("9.0.1"))
        c.checkQuietly(now = 10_000_000_000 + 2 * UpdateCenter.CHECK_INTERVAL_MS)
        assertTrue(c.state.value.ask)
        // Uygulama yeniden açılınca internet olmadan da görünür.
        assertEquals("9.0.1", center().state.value.release!!.version.toString())
    }

    @Test fun failedCheckIsQuietUnlessAsked() = runBlocking {
        val c = center()
        server.shutdown()
        c.check(manual = false)
        assertNull(c.state.value.error)
        c.check(manual = true)
        assertNotNull(c.state.value.error)
        assertFalse(c.state.value.checking)
    }

    private fun withRelease(r: Release): UpdateCenter {
        context.getSharedPreferences("update", Context.MODE_PRIVATE).edit().putString("release", r.toJson()).commit()
        return center()
    }

    @Test fun openingTheDownloadClosesTheWindowAndRemembersTheConnection() {
        try {
            VpnState.update(ConnectionState.Connected, null)
            val c = withRelease(release())
            assertTrue(c.state.value.ask)
            c.downloadOpened()
            assertFalse(c.state.value.ask)
            assertNotNull(c.state.value.release)
            var ours = false
            assertTrue(c.finishUpdate { ours = true })
            assertTrue(ours)
            VpnState.update(ConnectionState.Disconnected, null)
            val d = withRelease(release())
            d.downloadOpened()
            assertFalse(d.finishUpdate())
        } finally {
            VpnState.update(ConnectionState.Disconnected, null)
        }
    }

    @Test fun missingBrowserIsExplained() {
        val c = withRelease(release())
        c.downloadNotOpened()
        assertNotNull(c.state.value.error)
        assertNotNull(c.state.value.release)
    }

    /** Play Protect bu izinleri taşıyan mağaza dışı APK'ları zararlı sayabiliyor. */
    @Test fun appCannotInstallPackages() {
        val asked = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions!!.toList()
        assertTrue("android.permission.INTERNET" in asked)
        for (p in listOf("REQUEST_INSTALL_PACKAGES", "UPDATE_PACKAGES_WITHOUT_USER_ACTION")) assertFalse(p, "android.permission.$p" in asked)
    }

    @Test fun finishedUpdateIsForgotten() {
        val c = withRelease(release())
        assertFalse(c.finishUpdate { fail("güncellemeyi biz başlatmadık") })
        assertNull(c.state.value.release)
        assertNull(center().state.value.release)
    }
}
