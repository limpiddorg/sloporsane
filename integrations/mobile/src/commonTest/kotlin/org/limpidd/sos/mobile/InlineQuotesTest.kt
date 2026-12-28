package org.limpidd.sos.mobile

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import kotlin.test.*

class InlineQuotesTest {
    private val catalog = CommandCatalog(listOf(obj("name" to "check")))
    private val transform = catalog.transformation(true, Color.Gray)
    private fun draft(text: String) = transform.filter(AnnotatedString(text)).text
    private fun sent(text: String) = MessageRow("u", text, textRecord("u", "user", text)).userText()
    private fun AnnotatedString.sand() = spanStyles.filter { it.item.color == Sand }.map { text.substring(it.start, it.end) }

    @Test
    fun typingColorsFromOpeningThroughClosingWithoutMovingTheCaret() {
        val phrase = "Avant \"bonjour\" après"
        for (end in 0..phrase.length) {
            val text = phrase.take(end)
            val result = transform.filter(AnnotatedString(text))
            assertEquals(text, result.text.text)
            val expected = if (end > 6) listOf(text.substring(6, minOf(end, 15))) else emptyList()
            assertEquals(expected, result.text.sand())
            for (offset in 0..end) {
                assertEquals(offset, result.offsetMapping.originalToTransformed(offset))
                assertEquals(offset, result.offsetMapping.transformedToOriginal(offset))
            }
        }
        assertEquals(listOf("\"bonjour\""), sent(phrase).sand())
        assertEquals(listOf("'note"), draftQuotes.filter(AnnotatedString("Literal 'note")).text.sand())
    }

    @Test
    fun matchesOnlyStraightPairsAndSkipsEscapesAndContractions() {
        val text = """L'utilisateur don't x"word 2'unit _"id \"escaped \'ignored “non” "say \"hi\"" et 'c'est prêt' ou 'a\'b'."""
        val expected = listOf("\"say \\\"hi\\\"\"", "'c'est prêt'", "'a\\'b'")
        assertEquals(expected, draft(text).sand())
        assertEquals(expected, sent(text).sand())
        assertEquals(emptyList(), draft("é\"word ²'word 𐐀'word").sand())
    }

    @Test
    fun unclosedDraftsStopAtEachLineAndNeverCarryIntoHistory() {
        val text = "\"draft\r\nnot quoted\n'open\nnext \"yes\" then 'again"
        assertEquals(listOf("\"draft", "'open", "\"yes\"", "'again"), draft(text).sand())
        assertEquals(listOf("\"yes\""), sent(text).sand())
        assertEquals(listOf("\"draft", "\"yes\""), draft("\"draft\u2028> \"yes\"").sand())
    }

    @Test
    fun oneBackgroundSpansTheWholeWrappedQuoteWithoutMaskingOtherStyles() {
        val passage = "\"${"words ".repeat(50)}end\""
        val text = "/check\n> Before $passage after\nplain"
        val original = AnnotatedString(text, SpanStyle(fontWeight = FontWeight.Bold))
        val draft = transform.filter(original).text
        assertEquals(text, draft.text)
        assertEquals(FontWeight.Bold, draft.spanStyles.first().item.fontWeight)
        val record = obj("metadata" to obj("invoked_skills" to listOf("check")))
        for (rendered in listOf(draft, MessageRow("u", text, record).userText())) {
            assertEquals(text, rendered.text)
            val block = rendered.spanStyles.single { it.item.background != Color.Unspecified }
            assertEquals(rendered.text.indexOf('\n') + 1, block.start)
            assertEquals(rendered.text.lastIndexOf('\n'), block.end)
            assertEquals(listOf(passage), rendered.sand())
            assertEquals(6, rendered.spanStyles.single { it.item.color == Mint }.end)
        }
    }

    @Test
    fun labelsCannotOpenOrCloseQuotes() {
        val text = Draft("[Image • 'file.png] then 'note' and \"see [Image • \"a.png] here\"",
            listOf(DocumentAsset("a'b\".txt", "Read 'this'", 11))).messageText()
        val expected = listOf("'note'", "\"see [Image • \"a.png] here\"", "'this'")
        assertEquals(expected, draft(text).sand())
        assertEquals(expected, sent(text).sand())
    }
}
