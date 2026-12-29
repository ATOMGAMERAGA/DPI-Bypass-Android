package net.atom.dpibypass.util

import java.net.IDN

/** Kullanıcının elle yazdığı alan adı listesi. */
object HostList {
    private val SEPARATORS = Regex("[\\s,;]+")

    /**
     * Virgül, noktalı virgül, boşluk ya da satırla ayrılmış adları okur. Tarayıcıdan
     * kopyalanan adres de olur: `https://www.site.com/sayfa` → `www.site.com`. Eskiden
     * böyle bir satır olduğu gibi soruluyor, hiç çözülmediği için her yöntem eksik
     * görünüyordu.
     */
    fun parse(raw: String): List<String> = raw.split(SEPARATORS).mapNotNull(::host).distinct()

    private fun host(raw: String): String? {
        val name = raw.trim().substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
            .substringAfterLast('@').substringBefore(':').removePrefix("*.").trim('.')
        val ascii = runCatching { IDN.toASCII(name) }.getOrNull()?.lowercase() ?: return null
        return ascii.takeIf { it.isNotEmpty() && it.all { c -> c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '.' || c == '_' } }
    }
}
