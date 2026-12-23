package net.atom.dpibypass

import android.app.Application
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.Signature
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.atom.dpibypass.update.*
import net.atom.dpibypass.update.UpdateState.Phase
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class UpdateTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val server = MockWebServer()
    private val source by lazy {
        UpdateSource(server.url("/api").toString(), server.url("/latest").toString()) { listOf(OkHttpClient()) }
    }
    private val real = javaClass.getResource("/github-releases.json")!!.readText()
    private val apk = ByteArray(300_000) { it.toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }

    @Before fun start() {
        server.start()
        context.getSharedPreferences("update", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After fun stop() = server.shutdown()

    private fun release(size: Long = apk.size.toLong(), hash: String? = sha) =
        Release(Version(9, 0, 0), listOf("Yeni şey"), server.url("/a.apk").toString(), size, hash)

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
        assertEquals(64, r.sha256!!.length)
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
        assertNull(ok.sha256)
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

    @Test fun downloadKeepsOnlyAnIntactFile() = runBlocking {
        val target = File(context.cacheDir, "t/a.apk")
        fun body(bytes: ByteArray) = MockResponse().setBody(Buffer().write(bytes))
        val seen = mutableListOf<Float>()
        server.enqueue(body(apk))
        source.download(release(), target) { seen += it }
        assertArrayEquals(apk, target.readBytes())
        assertEquals(1f, seen.last())
        target.delete()
        for (bad in listOf(release(hash = "0".repeat(64)), release(size = 5))) {
            server.enqueue(body(apk))
            try {
                source.download(bad, target) {}
                fail("bozuk dosya kabul edildi")
            } catch (_: IOException) {
            }
            assertEquals(emptyList<String>(), target.parentFile!!.list()!!.toList())
        }
    }

    // ---- akış ----

    private class FakeInstaller(context: Context) : UpdateInstaller(context) {
        var allowed = true
        var problem: String? = null
        val installed = mutableListOf<File>()
        override fun problem(apk: File) = problem
        override fun canInstall() = allowed
        override fun install(apk: File) { installed += apk }
    }

    private val installer = FakeInstaller(context)
    private fun center() = UpdateCenter(context, source, installer, Version(2, 7, 0), true, CoroutineScope(Dispatchers.IO))

    private fun list(version: String = "9.0.0") = MockResponse().setBody(
        """[{"tag_name":"v$version","body":"* Yeni şey by @a in https://x/1","assets":[{"browser_download_url":"https://github.com/${Releases.REPO}/releases/download/v$version/a.apk","size":1}]}]""",
    )

    private fun UpdateCenter.await(phase: Phase) = runBlocking {
        withTimeout(5000) { while (state.value.phase != phase) delay(10) }
    }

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

    @Test fun downloadsAsksPermissionThenInstalls() {
        val c = withRelease(release())
        installer.allowed = false
        server.enqueue(MockResponse().setBody(Buffer().write(apk)))
        c.downloadAndInstall()
        c.await(Phase.NeedsPermission)
        assertEquals(0, installer.installed.size)
        // İzin verilmeden dönülürse bekler, verilince yeniden indirmeden kurar.
        c.onResume()
        assertEquals(Phase.NeedsPermission, c.state.value.phase)
        installer.allowed = true
        c.onResume()
        c.await(Phase.Installing)
        runBlocking { withTimeout(5000) { while (installer.installed.isEmpty()) delay(10) } }
        assertArrayEquals(apk, installer.installed.single().readBytes())
        assertEquals(1, server.requestCount)
        // Kullanıcı vazgeçti: hata yok, düğme "Kur"a döner.
        c.installFailed(UpdateReceiver.reason(PackageInstaller.STATUS_FAILURE_ABORTED))
        assertEquals(Phase.Ready, c.state.value.phase)
        assertNull(c.state.value.error)
    }

    @Test fun badDownloadOrWrongSignatureShowsWhy() {
        val c = withRelease(release(hash = "0".repeat(64)))
        server.enqueue(MockResponse().setBody(Buffer().write(apk)))
        c.downloadAndInstall()
        runBlocking { withTimeout(5000) { while (c.state.value.error == null) delay(10) } }
        assertEquals(Phase.Idle, c.state.value.phase)

        val d = withRelease(release())
        installer.problem = "imza farklı"
        server.enqueue(MockResponse().setBody(Buffer().write(apk)))
        d.downloadAndInstall()
        runBlocking { withTimeout(5000) { while (d.state.value.error == null) delay(10) } }
        assertEquals("imza farklı", d.state.value.error)
        assertEquals(0, installer.installed.size)
    }

    @Test fun finishedUpdateIsForgotten() {
        val c = withRelease(release())
        assertFalse(c.finishUpdate { fail("güncellemeyi biz başlatmadık") })
        assertNull(c.state.value.release)
        assertNull(center().state.value.release)
    }

    @Test fun realInstallerRejectsSomethingThatIsNotAnApk() {
        val junk = File(context.cacheDir, "x.apk").apply { writeBytes(apk) }
        assertNotNull(UpdateInstaller(context).problem(junk))
    }

    @Test fun onlyANewerApkWithOurSignatureIsAccepted() {
        val pm = shadowOf(context.packageManager)
        val ours = Signature("aa11")
        @Suppress("DEPRECATION")
        fun info(name: String, code: Long, signature: Signature) = PackageInfo().apply {
            packageName = name
            longVersionCode = code
            signatures = arrayOf(signature)
        }
        pm.installPackage(info(context.packageName, 20700, ours).apply { applicationInfo = context.applicationInfo })
        fun problem(new: PackageInfo): String? {
            val file = File(context.cacheDir, "n${new.hashCode()}.apk").apply { writeBytes(apk) }
            pm.setPackageArchiveInfo(file.path, new)
            return UpdateInstaller(context).problem(file)
        }
        assertNull(problem(info(context.packageName, 20800, ours)))
        assertTrue("yeni değil" in problem(info(context.packageName, 20700, ours))!!)
        assertTrue("imza" in problem(info(context.packageName, 20800, Signature("bb22")))!!)
        assertNotNull(problem(info("com.baska", 20800, ours)))
    }
}
