package org.limpidd.sos.mobile

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

// Consume escaped characters and attachment labels as units, never as delimiters.
private val quoteTokens = Regex(
    """\\.|\[(?:Image|Path|Pasted text) • [^\]\r\n\u2028\u2029]*\]|^Attached document "(?:[^"\\\r\n\u2028\u2029]|\\.)*":$|["'\r\n\u2028\u2029]""",
    RegexOption.MULTILINE,
)
private val quoteLines = Regex("""^>(?: .*)?$""", RegexOption.MULTILINE)
private val alphanumeric = Regex("""[\p{L}\p{N}]""")

internal fun AnnotatedString.Builder.addQuotes(text: String, unfinished: Boolean = false) {
    // Cover the whole logical line across visual wraps, leaving the editor selection visible.
    for (line in quoteLines.findAll(text)) {
        val background = if (unfinished) Ink.copy(alpha = .6f) else Ink
        addStyle(SpanStyle(background = background), line.range.first, line.range.last + 1)
    }
    var opening = -1
    for (match in quoteTokens.findAll(text)) {
        val quote = match.value.singleOrNull() ?: continue
        val index = match.range.first
        if (quote != '"' && quote != '\'') {
            if (unfinished && opening >= 0) addStyle(SpanStyle(color = Sand), opening, index)
            opening = -1
            continue
        }
        // Compose offsets are UTF-16, but a word character can occupy two code units.
        val previous = index - if (text.getOrNull(index - 1)?.isLowSurrogate() == true) 2 else 1
        val afterWord = previous >= 0 && (text[previous] == '_' || alphanumeric.matchesAt(text, previous))
        if (opening < 0) {
            if (!afterWord) opening = index
        } else if (quote == text[opening]) {
            if (quote == '\'' && afterWord && alphanumeric.matchesAt(text, index + 1)) continue
            addStyle(SpanStyle(color = Sand), opening, index + 1)
            opening = -1
        }
    }
    if (unfinished && opening >= 0) addStyle(SpanStyle(color = Sand), opening, text.length)
}

internal val draftQuotes = VisualTransformation { original ->
    val text = original.text
    val marked = buildAnnotatedString {
        append(original)
        addQuotes(text, unfinished = true)
    }
    TransformedText(marked, OffsetMapping.Identity)
}

internal fun MessageRow.userText() = userText(text, record.obj("metadata").words("invoked_skills"))

internal fun userText(text: String, skills: List<String> = emptyList()) = buildAnnotatedString {
    append(text)
    var cursor = 0
    for (skill in skills) {
        while (cursor < text.length && text[cursor].isWhitespace()) cursor++
        val token = "/$skill"
        if (!text.startsWith(token, cursor)) break
        addStyle(SpanStyle(color = Mint), cursor, cursor + token.length)
        cursor += token.length
    }
    addQuotes(text)
}
