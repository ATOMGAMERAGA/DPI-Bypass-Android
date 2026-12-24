package net.atom.dpibypass.util

import java.text.Normalizer

private val MARKS = Regex("\\p{Mn}+")

/**
 * Arama ve sıralama için sadeleştirilmiş metin: küçük harf, aksansız, "ı" = "i".
 * "İşCep" "iş", "is" ya da "İŞ" yazınca da bulunur. Eskiden "İ" küçültülünce iki
 * karaktere dönüştüğü için adı İ ile başlayan uygulamalar aramada hiç çıkmıyordu.
 */
fun String.searchKey(): String =
    Normalizer.normalize(trim().lowercase(), Normalizer.Form.NFD).replace(MARKS, "").replace('ı', 'i')
