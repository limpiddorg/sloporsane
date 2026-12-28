package org.limpidd.sos.mobile

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties

internal val reviewSettings = mapOf("/connect" to Screen.PROVIDERS, "/mcps" to Screen.MCPS,
    "/model" to Screen.MODELS, "/permissions" to Screen.PERMISSIONS)

// Match the entire token, even with the caret in the middle. Skip paths and URLs.
private val reference = Regex("""(?<![\w./\\-])(?<!\w:)/[\w-]*(?![\w/\\-]|\.\w)""")

private fun TextFieldValue.commandAtCursor(): IntRange? {
    if (!selection.collapsed) return null
    val start = text.lastIndexOf('/', selection.end - 1)
    if (start < 0) return null
    return reference.matchAt(text, start)?.range?.takeIf { it.last + 1 >= selection.end }
}

internal class CommandCatalog(private val skills: List<Record>, private val native: Set<String> = nativeCommands) {
    val hints = skills.associate { "/${it.str("name")}" to it.str("argument-hint") } - nativeCommands
    private val names = hints.keys.sorted() + native.sorted()

    fun suggestions(input: TextFieldValue): List<String> {
        val token = input.commandAtCursor() ?: return emptyList()
        val prefix = input.text.substring(token.first, input.selection.end)
        val first = input.text.take(token.first).isBlank()
        return names.filter { it.startsWith(prefix) && it != prefix && (first || it in hints) }
    }

    // Only the rendered text has the hint. Taps in it place the caret at the real end.
    fun transformation(showHint: Boolean, hintColor: Color) = VisualTransformation { original ->
        val text = original.text
        if ('/' !in text) return@VisualTransformation draftQuotes.filter(original)
        val hint = if (showHint && text.trimStart().startsWith('/')) {
            val chain = leadingSkills(text, skills)
            if (chain.isNotEmpty() && text.dropSkillPrefix(chain).isEmpty()) hints[chain.last()].orEmpty() else ""
        } else ""
        val marked = buildAnnotatedString {
            append(original)
            for (match in reference.findAll(text)) {
                val color = when {
                    match.value in hints -> Mint
                    match.value in native && text.take(match.range.first).isBlank() -> Lagoon
                    else -> continue
                }
                addStyle(SpanStyle(color = color), match.range.first, match.range.last + 1)
            }
            addQuotes(text, unfinished = true)
            if (hint.isNotEmpty()) withStyle(SpanStyle(color = hintColor)) {
                append(" $hint") // Leave a gap after the caret, even after an inserted space.
            }
        }
        TransformedText(marked, if (hint.isEmpty()) OffsetMapping.Identity else object : OffsetMapping {
            override fun originalToTransformed(offset: Int) = offset
            override fun transformedToOriginal(offset: Int) = offset.coerceAtMost(text.length)
        })
    }
}

@Composable
internal fun CommandCatalog?.draftColors(input: TextFieldValue, focused: Boolean): VisualTransformation {
    val showHint = focused && input.selection.start == input.text.length && input.selection.collapsed
    val hintColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .8f)
    return remember(this, showHint, hintColor) { this?.transformation(showHint, hintColor) ?: draftQuotes }
}

internal fun TextFieldValue.insertCommand(name: String): TextFieldValue {
    val token = commandAtCursor() ?: return this
    val tail = text.drop(token.last + 1).removePrefix(" ")
    val prefix = text.take(token.first) + name + " "
    return TextFieldValue(prefix + tail, TextRange(prefix.length))
}

private object AboveDraft : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection,
                                   popupContentSize: IntSize) = IntOffset(anchorBounds.left, anchorBounds.top - popupContentSize.height)
}

@Composable
internal fun CommandSuggestions(input: TextFieldValue, catalog: CommandCatalog, onInsert: (TextFieldValue) -> Unit) {
    val options = remember(input, catalog) { catalog.suggestions(input) }
    var dismissed by remember(input.text, input.selection) { mutableStateOf(false) }
    if (options.isEmpty() || dismissed) return
    val density = LocalDensity.current
    var width by remember { mutableStateOf(0.dp) }
    var available by remember { mutableStateOf(0.dp) }
    // Measure above the input, not the whole display: the keyboard and review dialog can both constrain it.
    Box(Modifier.fillMaxWidth().onGloballyPositioned { anchor ->
        with(density) {
            width = anchor.size.width.toDp()
            available = anchor.positionInWindow().y.toDp() - 12.dp
        }
    }) {
        if (width > 0.dp && available >= 54.dp) {
            Popup(AboveDraft, onDismissRequest = { dismissed = true }, properties = PopupProperties(focusable = false)) {
                val ink = MaterialTheme.colorScheme.onSurface
                Surface(Modifier.width(width).heightIn(max = minOf(286.dp, available)).padding(bottom = 6.dp),
                    shape = CompactShape, color = Slate, border = BorderStroke(1.dp, ink.copy(alpha = .18f)), shadowElevation = 6.dp) {
                    key(options) {
                        val list = rememberLazyListState()
                        // Indicate more results even when exactly six rows fit above the keyboard.
                        LazyColumn(Modifier.padding(5.dp).drawWithContent {
                            drawContent()
                            if (!list.canScrollForward && !list.canScrollBackward) return@drawWithContent
                            val layout = list.layoutInfo
                            val first = layout.visibleItemsInfo.firstOrNull() ?: return@drawWithContent
                            val last = layout.visibleItemsInfo.last()
                            val scale = size.height / layout.totalItemsCount
                            val top = (first.index - first.offset.toFloat() / first.size) * scale
                            val bottom = (last.index + (size.height - last.offset) / last.size) * scale
                            val bar = 3.dp.toPx()
                            drawRoundRect(ink.copy(alpha = .22f), Offset(size.width - bar, top), Size(bar, bottom - top), CornerRadius(bar))
                        }, state = list) {
                            itemsIndexed(options, key = { _, name -> name }) { index, name ->
                                val hint = catalog.hints[name]
                                if (hint == null && index > 0 && options[index - 1] in catalog.hints) {
                                    HorizontalDivider(Modifier.padding(horizontal = 12.dp, vertical = 3.dp), color = ink.copy(alpha = .1f))
                                }
                                CommandRow(name, hint) { onInsert(input.insertCommand(name)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CommandRow(name: String, hint: String?, insert: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clickable(role = Role.Button, onClick = insert).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (hint != null) {
            val secondary = MaterialTheme.colorScheme.onSurfaceVariant
            val caption = MaterialTheme.typography.bodySmall
            Text(buildAnnotatedString {
                withStyle(SpanStyle(color = Mint, fontWeight = FontWeight.Medium)) { append(name) }
                if (hint.isNotEmpty()) withStyle(SpanStyle(color = secondary, fontSize = caption.fontSize)) { append("  $hint") }
            }, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("Skill", color = Mint, fontWeight = FontWeight.Bold, style = caption)
        } else {
            Text(name, color = Lagoon, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
