package org.limpidd.sos.mobile

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.Density
import com.agog.mathdisplay.parse.MTLineStyle
import com.agog.mathdisplay.parse.MTMathListBuilder
import com.agog.mathdisplay.parse.MTParseError
import com.agog.mathdisplay.render.MTTypesetter
import com.agog.mathdisplay.utils.MTFontManager
import io.github.darriousliu.katex.core.MTMathView
import io.github.darriousliu.katex.core.MathItem

internal data class Formula(val range: IntRange, val latex: String, val display: Boolean)

// Match links, code and escaped characters first so their contents stay literal.
private val mathStart = Regex("$LinkOrCode|\\\\.|\\$\\$?")

internal fun formulas(text: String): List<Formula> = buildList {
    if ('$' !in text && '\\' !in text) return@buildList
    var offset = 0
    while (offset < text.length) {
        val match = mathStart.find(text, offset) ?: break
        offset = match.range.last + 1
        val close = when (match.value) {
            "\\(" -> "\\)"
            "\\[" -> "\\]"
            "$", "$$" -> match.value
            else -> continue
        }
        val display = close == "$$" || close == "\\]"
        if (close == "$" && text.getOrNull(offset)?.isWhitespace() == true) continue
        var end = offset
        while (end <= text.length - close.length && end - offset <= 4096) {
            if ((!display && text[end] == '\n') || text[end] == '`') break
            if (text.startsWith(close, end)) {
                if (close == "$" && (text[end - 1].isWhitespace() || text.getOrNull(end + 1)?.isDigit() == true)) break
                val latex = text.substring(offset, end).trim()
                if (latex.isNotEmpty()) {
                    offset = end + close.length
                    add(Formula(match.range.first until offset, latex, display))
                }
                break
            }
            end += if (text[end] == '\\') 2 else 1
        }
    }
}

private fun Formula.typeset(size: Float): MathItem? = runCatching {
    val list = MTMathListBuilder.buildFromString(latex, MTParseError()) ?: return null
    val style = if (display) MTLineStyle.KMTLineStyleDisplay else MTLineStyle.KMTLineStyleText
    val line = MTTypesetter.createLineForMathList(list, MTFontManager.latinModernFontWithSize(size), style)
    if (line.width <= 0f) return null
    MathItem(line, line.width + 1, line.ascent + line.descent + 1, latex)
}.getOrNull()

internal fun markdownInline(text: String, offset: Int, math: List<Formula>, files: MutableList<WorkspaceLink>? = null,
                            exports: Set<String> = emptySet(),
                            openFile: ((WorkspaceLink) -> Unit)? = null) =
    if (math.isEmpty()) inlineText(text, offset, files, exports, openFile) else buildAnnotatedString {
        var start = 0
        math.forEachIndexed { index, formula ->
            append(inlineText(text.substring(start, formula.range.first), offset + start, files, exports, openFile))
            if (formula.display && length > 0 && text[formula.range.first - 1] != '\n') append('\n')
            // A Compose placeholder cannot span paragraph boundaries.
            appendInlineContent(index.toString(), text.substring(formula.range).replace('\n', ' '))
            start = formula.range.last + 1
            if (formula.display && start < text.length && text[start] != '\n') append('\n')
        }
        append(inlineText(text.substring(start), offset + start, files, exports, openFile))
    }

@Composable
internal fun MarkdownText(text: String, offset: Int, openFile: WorkspaceLinks?, style: TextStyle = LocalTextStyle.current,
                          color: Color = LocalContentColor.current) {
    val math = remember(text) { formulas(text) }
    // Keep the original source for selection, accessibility and failed parses.
    val annotated = remember(text, offset, openFile) {
        markdownInline(text, offset, math, exports = openFile?.exports.orEmpty(), openFile = openFile?.open)
    }
    val files = if (openFile != null) LocalConversationFiles.current else null
    val runs = remember(annotated, files) { if (files == null) emptyList() else annotated.mediaRuns() }
    if (files == null || runs.isEmpty()) InlineContent(annotated, math, color, style)
    else Column {
        var start = 0
        for (run in runs) {
            val before = annotated.subSequence(start, run.start)
            if (before.isNotBlank()) InlineContent(before, math, color, style)
            val video = run.video
            if (video != null) ConversationVideo(files, video.link, video.label) else LinkedImages(files, run.links)
            start = run.end
        }
        val rest = annotated.subSequence(start, annotated.length)
        if (rest.isNotBlank()) InlineContent(rest, math, color, style)
    }
}

@Composable
private fun InlineContent(annotated: AnnotatedString, math: List<Formula>, color: Color, style: TextStyle) {
    if (math.isEmpty()) {
        Text(annotated, color = color, style = style)
        return
    }
    val density = LocalDensity.current
    val items = remember(math, density, style.fontSize) {
        val size = with(density) { style.fontSize.toPx() }
        math.map { it.typeset(size) }
    }
    BoxWithConstraints {
        val content = remember(items, constraints.maxWidth, color, density) {
            buildMap {
                items.forEachIndexed { index, item ->
                    if (item != null) put(index.toString(), density.mathContent(item, math[index].display, constraints.maxWidth, color))
                }
            }
        }
        Text(annotated, color = color, style = style, inlineContent = content)
    }
}

private fun Density.mathContent(item: MathItem, display: Boolean, maxWidth: Int, color: Color): InlineTextContent {
    val width = if (display && maxWidth != Int.MAX_VALUE) maxWidth.toFloat() else minOf(item.width, maxWidth.toFloat())
    return InlineTextContent(Placeholder(width.toSp(), item.height.toSp(), PlaceholderVerticalAlign.TextCenter)) {
        Box(Modifier.fillMaxSize().horizontalScroll(rememberScrollState()), contentAlignment = Alignment.Center) {
            MTMathView(item, textColor = color)
        }
    }
}
