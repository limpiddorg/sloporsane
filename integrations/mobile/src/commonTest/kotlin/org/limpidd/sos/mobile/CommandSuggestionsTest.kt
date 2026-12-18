package org.limpidd.sos.mobile

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlin.test.*

class CommandSuggestionsTest {
    private val skills = listOf(
        obj("name" to "release"), obj("name" to "new", "argument-hint" to "reserved"),
        obj("name" to "check-api", "argument-hint" to "<dir> [note]"),
    )
    private val catalog = CommandCatalog(skills)
    private fun draft(text: String, cursor: Int = text.length) = TextFieldValue(text, TextRange(cursor))

    @Test
    fun skillsComeFirstAndCannotShadowNativeOrUnavailableCommands() {
        val names = listOf("/check-api", "/release")
        assertEquals(names + nativeCommands.sorted(), catalog.suggestions(draft("/")))
        assertEquals(names, catalog.suggestions(draft("See /")))
        assertEquals(listOf("/release", "/recap", "/redo", "/resume"), catalog.suggestions(draft("/re")))
        assertTrue(catalog.suggestions(draft("/release")).isEmpty())
        assertFalse("/new" in catalog.hints)
        val review = CommandCatalog(skills, reviewSettings.keys)
        assertEquals(names + listOf("/connect", "/mcps", "/model", "/permissions"), review.suggestions(draft("/")))
        assertTrue(review.transformation(true, Color.Gray).filter(AnnotatedString("/new")).text.spanStyles.isEmpty())
    }

    @Test
    fun completionReplacesOnlyTheCurrentTokenAndKeepsTheCaretBeforeTheSuffix() {
        val prose = draft("Use /ch-old later", "Use /ch".length)
        assertEquals(listOf("/check-api"), catalog.suggestions(prose))
        val inserted = prose.insertCommand("/check-api")
        assertEquals(draft("Use /check-api later", "Use /check-api ".length), inserted)
        assertTrue(skillChain(inserted.text, skills).isEmpty())
        assertEquals(draft("/release /check-api "), draft("/release /ch").insertCommand("/check-api"))
        assertTrue(catalog.suggestions(TextFieldValue("/ch", TextRange(1, 3))).isEmpty())
        for (text in listOf("src/ch", "https://ch", "C:/ch", "/ch\n")) {
            assertTrue(catalog.suggestions(draft(text)).isEmpty(), text)
        }
        assertTrue(catalog.suggestions(draft("/ch/file", 3)).isEmpty())
    }

    @Test
    fun colorsReferencesButNotArgumentsOrPaths() {
        val transform = catalog.transformation(true, Color.Gray)
        val text = "/btw use /release, not /new /unknown /release.js /release/src https://release"
        val result = transform.filter(AnnotatedString(text)).text
        assertEquals(text, result.text)
        assertEquals(listOf("/btw" to Lagoon, "/release" to Mint), result.spanStyles.map {
            text.substring(it.start, it.end) to it.item.color
        })
    }

    @Test
    fun hintIsLiteralAndOutsideTheEditableText() {
        val transform = catalog.transformation(true, Color.Gray)
        val chain = "/release /check-api "
        val result = transform.filter(AnnotatedString(chain))
        assertEquals("$chain <dir> [note]", result.text.text)
        assertEquals(Color.Gray, result.text.spanStyles.last().item.color)
        for (i in 0..chain.length) assertEquals(i, result.offsetMapping.originalToTransformed(i))
        for (i in 0..result.text.length) assertEquals(minOf(i, chain.length), result.offsetMapping.transformedToOriginal(i))
        assertEquals(chain, catalog.transformation(false, Color.Gray).filter(AnnotatedString(chain)).text.text)
        for (text in listOf(chain + "src", "Use /check-api", "/check-api /release", "/check-api ".repeat(7))) {
            assertEquals(text, transform.filter(AnnotatedString(text)).text.text)
        }
    }
}
