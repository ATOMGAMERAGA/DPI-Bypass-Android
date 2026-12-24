package net.atom.dpibypass.update

import org.json.JSONArray
import org.json.JSONObject

/** `2.7.0` biçimindeki sürüm; `v` öneki ve `-debug` gibi ekler yok sayılır. */
data class Version(val major: Int, val minor: Int, val patch: Int) : Comparable<Version> {
    override fun compareTo(other: Version): Int =
        compareValuesBy(this, other, Version::major, Version::minor, Version::patch)

    override fun toString(): String = "$major.$minor.$patch"

    companion object {
        private val PATTERN = Regex("""^v?(\d{1,4})\.(\d{1,4})(?:\.(\d{1,4}))?(?:[-+].*)?$""")

        fun parse(text: String): Version? = PATTERN.find(text.trim())?.destructured?.let { (a, b, c) ->
            Version(a.toInt(), b.toInt(), c.ifEmpty { "0" }.toInt())
        }
    }
}

/** Kurulabilecek yeni sürüm. */
data class Release(
    val version: Version,
    /** Kurulu sürümden bu yana eklenenler, kısa maddeler hâlinde. */
    val notes: List<String>,
    val apkUrl: String,
    /** Bilinmiyorsa 0. */
    val sizeBytes: Long = 0,
    /** GitHub'ın bildirdiği SHA-256; bilinmiyorsa null (imza denetimi yine yapılır). */
    val sha256: String? = null,
) {
    fun toJson(): String = JSONObject()
        .put("version", version.toString()).put("notes", JSONArray(notes))
        .put("url", apkUrl).put("size", sizeBytes).put("sha256", sha256 ?: "")
        .toString()

    companion object {
        fun fromJson(text: String): Release? = runCatching {
            val o = JSONObject(text)
            val notes = o.getJSONArray("notes")
            Release(
                version = Version.parse(o.getString("version"))!!,
                notes = List(notes.length()) { notes.getString(it) },
                apkUrl = o.getString("url"),
                sizeBytes = o.getLong("size"),
                sha256 = o.getString("sha256").ifEmpty { null },
            )
        }.getOrNull()
    }
}

object Releases {
    const val REPO = "ATOMGAMERAGA/DPI-Bypass-Android"
    const val PAGE = "https://github.com/$REPO/releases/latest"
    private const val DOWNLOADS = "https://github.com/$REPO/releases/download/"
    private const val MAX_NOTES = 8

    /**
     * GitHub'ın sürüm listesinden, kurulu sürümden yeni olan en büyük sürüm. Arada
     * atlanan sürümlerin notları da eklenir: kullanıcı ne kaçırdığını görür.
     */
    fun newest(json: String, installed: Version): Release? {
        val list = JSONArray(json)
        val newer = (0 until list.length()).map(list::getJSONObject)
            .filter { !it.optBoolean("draft") && !it.optBoolean("prerelease") }
            .mapNotNull { r -> Version.parse(r.optString("tag_name"))?.let { it to r } }
            .filter { (version, r) -> version > installed && apk(r) != null }
            .sortedByDescending { it.first }
        val (version, latest) = newer.firstOrNull() ?: return null
        val asset = apk(latest) ?: return null
        return Release(
            version = version,
            notes = newer.flatMap { (_, r) -> notes(if (r.isNull("body")) "" else r.optString("body")) }.distinct().take(MAX_NOTES),
            apkUrl = asset.getString("browser_download_url"),
            sizeBytes = asset.optLong("size"),
            sha256 = asset.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")?.lowercase(),
        )
    }

    /** Yalnız bu deponun yayın sayfasındaki .apk kabul edilir. */
    private fun apk(release: JSONObject): JSONObject? {
        val assets = release.optJSONArray("assets") ?: return null
        return (0 until assets.length()).map(assets::getJSONObject).firstOrNull {
            val url = it.optString("browser_download_url")
            url.startsWith(DOWNLOADS, ignoreCase = true) && url.endsWith(".apk")
        }
    }

    /** API yanıt vermediğinde kullanılan, yayın düzeninden türetilmiş kayıt. */
    fun fromTag(tag: String): Release? = Version.parse(tag)?.let {
        Release(it, emptyList(), "$DOWNLOADS${"v$it"}/DPIBypass-$it.apk")
    }

    private val LIST_MARK = Regex("""^\s*(?:[-*•]|\d+[.)])\s+""")
    private val PR_TAIL = Regex("""\s+by @\S+ in https?://\S+\s*$""")
    private val LINK = Regex("""\[([^\]]+)]\([^)]*\)""")
    /** Parantez dışındaki virgül ve noktalı virgül. */
    private val OUTER_COMMA = Regex("""[,;]\s+(?![^(]*\))""")
    private val LABEL = Regex("""^(yenilikler|yeni|düzeltmeler|performans|iyileştirmeler)\s*:\s*""", RegexOption.IGNORE_CASE)

    /** Sürüm notunu kısa maddelere çevirir: başlıklar, bağlantılar ve otomatik ekler atılır. */
    fun notes(body: String): List<String> {
        val lines = body.replace("\r", "").substringBefore("## New Contributors").lines().map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith("#") && "Full Changelog" !in it && !it.startsWith("<!--") && !it.startsWith("---") }
        val listed = lines.filter { LIST_MARK.containsMatchIn(it) }
        // Madde yoksa düz yazıdır: cümleler madde olur.
        val items = listed.ifEmpty { lines.flatMap { it.split(Regex("""(?<=[.!])\s+(?=\p{Lu})""")) } }
            // "Yenilikler: a, b, c" tek uzun madde değil, üç maddedir.
            .flatMap { if (LABEL.containsMatchIn(it)) it.replace(LABEL, "").split(OUTER_COMMA) else listOf(it) }
        return items.map { raw ->
            raw.replace(LIST_MARK, "").replace(PR_TAIL, "").replace(LINK, "$1")
                .replace("**", "").replace("`", "").trim().trimEnd('.')
                .replaceFirstChar { c -> if (c == 'i') "İ" else c.uppercase() }
        }.filter { it.isNotEmpty() }
    }
}
