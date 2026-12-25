package net.atom.dpibypass.dns

import java.io.ByteArrayOutputStream
import java.net.IDN
import java.net.InetAddress

/** DNS iletisi (RFC 1035): tek soruluk sorgu kurar, yanıttaki adresleri okur. */
object DnsMessage {
    const val A = 1
    const val AAAA = 28

    /** @return sorgu baytları; [host] geçerli bir ad değilse null. */
    fun query(host: String, type: Int): ByteArray? {
        val name = runCatching { IDN.toASCII(host.trim().trimEnd('.')) }.getOrNull() ?: return null
        val labels = name.split('.')
        if (name.length !in 1..253 || labels.any { it.length !in 1..63 }) return null
        val out = ByteArrayOutputStream(name.length + 18)
        // Kimlik 0 (RFC 8484 önerisi: yanıt önbelleğe alınabilsin), özyineleme istenir, 1 soru.
        out.write(byteArrayOf(0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        for (label in labels) {
            out.write(label.length)
            out.write(label.toByteArray(Charsets.US_ASCII))
        }
        out.write(byteArrayOf(0, 0, type.toByte(), 0, 1))
        return out.toByteArray()
    }

    /** Yanıttaki [type] türü adresler; bozuk ya da kesik iletide o ana dek okunanlar. */
    fun addresses(message: ByteArray, type: Int): List<String> {
        fun u8(i: Int) = message.getOrNull(i)?.toInt()?.and(0xff)
        fun u16(i: Int): Int? = u8(i)?.let { hi -> u8(i + 1)?.let { lo -> hi shl 8 or lo } }

        /** Addan sonraki konum; sıkıştırma göstergesi (üst iki bit 1) adı bitirir. */
        fun skipName(from: Int): Int? {
            var i = from
            while (true) {
                val n = u8(i) ?: return null
                when {
                    n == 0 -> return i + 1
                    n and 0xc0 == 0xc0 -> return i + 2
                    n and 0xc0 != 0 -> return null
                }
                i += n + 1
            }
        }

        val size = if (type == A) 4 else 16
        val found = mutableListOf<String>()
        var at = 12
        repeat(u16(4) ?: return found) { at = (skipName(at) ?: return found) + 4 }
        repeat(u16(6) ?: return found) {
            val record = skipName(at) ?: return found
            val length = u16(record + 8) ?: return found
            val data = record + 10
            if (data + length > message.size) return found
            if (u16(record) == type && length == size) {
                InetAddress.getByAddress(message.copyOfRange(data, data + size)).hostAddress?.let(found::add)
            }
            at = data + length
        }
        return found
    }
}
