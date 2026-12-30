package net.atom.dpibypass

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.text.TextLayoutResult
import org.junit.Assert.assertTrue

/** Ekrandaki her yazı sığmalı: sonu "…" ile kesilen ya da sözcüğün ortasından bölünen yazı hatadır. */
fun ComposeTestRule.assertTextFits(screen: String) = assertNoProblems(textProblems(screen))

fun assertNoProblems(problems: List<String>) =
    assertTrue("error: düzen: " + problems.joinToString(" | "), problems.isEmpty())

fun ComposeTestRule.textProblems(screen: String): List<String> {
    waitForIdle()
    return onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true)
        .fetchSemanticsNodes()
        .mapNotNull { node ->
            val out = mutableListOf<TextLayoutResult>()
            node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(out)
            out.firstOrNull()?.let(::problem)
        }.distinct().map { "$screen: $it" }
}

private fun problem(r: TextLayoutResult): String? {
    val text = r.layoutInput.text.text
    // Adres, paket adı ve motor argümanı örnekleri her yerden bölünebilir.
    if ("://" in text || "--" in text || (' ' !in text && '.' in text)) return null
    if ((0 until r.lineCount).any(r::isLineEllipsized)) return "KESİK \"$text\""
    for (line in 0 until r.lineCount - 1) {
        val end = r.getLineEnd(line)
        if (end in 1 until text.length && text[end - 1].isLetter() && text[end].isLetter()) return "BÖLÜNMÜŞ \"$text\""
    }
    return null
}
