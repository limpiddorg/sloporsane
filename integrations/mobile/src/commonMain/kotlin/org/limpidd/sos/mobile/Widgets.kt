@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package org.limpidd.sos.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser

internal val Sand = Color(0xFFE9C46A)
internal val Mint = Color(0xFF8AD4A1)
internal val Rose = Color(0xFFEBA4BB)
internal val Sky = Color(0xFF9BC8FF)
internal val Depth = Color(0xFF277BE3)
internal val Coral = Color(0xFFF4A38A)
internal val Lagoon = Color(0xFF81D8D0)
internal val Slate = Color(0xFF242A31)
internal val Ink = Color(0xFF101215)
internal val SaneModeColor = Color(0xFF05B07D)
internal val SlopModeColor = Color(0xFFF51D53)
internal val WorkspaceBottom = Color(0xFF222626)
internal val Control = Color(0xFF303A48)
internal val CompactShape = RoundedCornerShape(10.dp)
internal val SelectedSurface = Color(0xFF343A41)

internal val SosColors = darkColorScheme(
    primary = Color(0xFFE6EDF3), onPrimary = Ink, primaryContainer = Slate, onPrimaryContainer = Color(0xFFE6EDF3),
    secondary = Sky, secondaryContainer = Color(0xFF233952), onSecondaryContainer = Sky,
    tertiary = Sand, background = Color(0xFF181B1B), surface = Color(0xFF181B1B), surfaceVariant = Slate,
    surfaceContainer = Slate, surfaceContainerHigh = Slate, surfaceContainerHighest = Control,
    onSurface = Color(0xFFE6EDF3), onSurfaceVariant = Color(0xFFB2BFCC), error = Rose,
    errorContainer = Color(0xFF421F2C), onErrorContainer = Color(0xFFFFD8E0), outline = Color(0xFF8595A5),
)

@Composable
internal fun Panel(modifier: Modifier = Modifier, color: Color = Slate, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = CompactShape, color = color) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
internal fun Section(title: String, subtitle: String = "") {
    Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
    if (subtitle.isNotBlank()) Muted(subtitle)
}

@Composable
internal fun Muted(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun LeadingEllipsisText(text: String, modifier: Modifier = Modifier, style: TextStyle = LocalTextStyle.current,
                                 color: Color = Color.Unspecified) {
    // Compose's Skia backend renders StartEllipsis as EndEllipsis in this version.
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier) {
        val width = constraints.maxWidth
        val visible = remember(text, width, style, measurer) {
            val singleLine = text.replace('\n', ' ').replace('\r', ' ')
            leadingEllipsis(singleLine) { candidate ->
                !measurer.measure(candidate, style = style, softWrap = false, maxLines = 1,
                    constraints = Constraints(maxWidth = width)).hasVisualOverflow
            }
        }
        Text(visible, Modifier.clearAndSetSemantics { this.text = AnnotatedString(text) },
            color = color, style = style, maxLines = 1, softWrap = false)
    }
}

internal fun leadingEllipsis(text: String, fits: (String) -> Boolean): String {
    if (fits(text) || text.isEmpty()) return text

    fun suffix(start: Int): String {
        val boundary = if (start < text.length && text[start].isLowSurrogate()) start + 1 else start
        return "…" + text.substring(boundary)
    }

    var low = 1
    var high = text.length
    while (low < high) {
        val mid = low + (high - low) / 2
        if (fits(suffix(mid))) high = mid else low = mid + 1
    }
    return suffix(low)
}

@Composable
internal fun ScreenColumn(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().verticalScrollCompat().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

@Composable
internal fun Modifier.verticalScrollCompat() = verticalScroll(rememberScrollState())

@Composable
internal fun FlowActions(content: @Composable () -> Unit) = FlowRow(
    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp),
) { content() }

@Composable
internal fun Field(label: String, value: String, change: (String) -> Unit, secret: Boolean = false, lines: Int = 1,
                   modifier: Modifier = Modifier, search: Boolean = false, enabled: Boolean = true, isError: Boolean = false,
                   keyboardOptions: KeyboardOptions = KeyboardOptions.Default, colors: TextFieldColors = fieldColors(),
                   keyboardActions: KeyboardActions = KeyboardActions.Default) {
    TextField(value, change, modifier.fillMaxWidth().then(if (search) Modifier.semantics { contentDescription = label } else Modifier),
        label = if (search) null else ({ Text(label) }), placeholder = if (search) ({ Muted(label) }) else null,
        enabled = enabled, isError = isError, singleLine = lines == 1, minLines = lines,
        shape = if (lines == 1) RoundedCornerShape(50) else RoundedCornerShape(20.dp),
        colors = colors, keyboardActions = keyboardActions,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = if (secret) KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false) else keyboardOptions)
}

@Composable
internal fun fieldColors() = TextFieldDefaults.colors(focusedContainerColor = WorkspaceBottom, unfocusedContainerColor = WorkspaceBottom,
    disabledContainerColor = WorkspaceBottom, errorContainerColor = WorkspaceBottom,
    focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
    disabledIndicatorColor = Color.Transparent, errorIndicatorColor = Color.Transparent)

@Composable
internal fun Folding(title: String, caption: String = "", enabled: Boolean = true, color: Color = MaterialTheme.colorScheme.onSurface,
                     initial: Boolean = false, compact: Boolean = false, header: (@Composable RowScope.() -> Unit)? = null,
                     content: @Composable ColumnScope.() -> Unit) {
    var expanded by remember { mutableStateOf(initial) }
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min = if (compact) ActivityEntryHeight else 46.dp)
            .clickable(enabled = enabled, role = Role.Button) { expanded = !expanded }
            .padding(vertical = if (compact) 0.dp else 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp)) {
            if (enabled && compact) Chevron(color, if (expanded) 0f else -90f)
            if (header != null) header() else Column(Modifier.weight(1f)) {
                Text(title, color = color, style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium)
                if (caption.isNotBlank()) Muted(caption)
            }
            if (enabled && !compact) Chevron(color, if (expanded) 180f else 0f)
        }
        if (expanded) Column(Modifier.fillMaxWidth().then(if (compact) Modifier.activityBody() else Modifier.padding(bottom = 8.dp)),
            verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 8.dp), content = content)
    }
}

@Composable
internal fun Confirm(title: String, text: String, accept: String, close: () -> Unit, run: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text(title) }, text = { Text(text) },
        confirmButton = { Button(onClick = { close(); run() }) { Text(accept) } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}

@Composable
internal fun Failure(text: String, close: (() -> Unit)? = null) {
    if (text.isBlank()) return
    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            SelectionContainer(Modifier.weight(1f).padding(vertical = 8.dp)) { Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer) }
            if (close != null) TextButton(onClick = close) { Text("Dismiss") }
        }
    }
}

@Composable
internal fun Progress(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        Text(text, style = MaterialTheme.typography.bodySmall, color = Lagoon)
    }
}

@Composable
internal fun Copy(text: String, label: String = "Copy") {
    @Suppress("DEPRECATION") val clipboard = LocalClipboardManager.current
    var copied by remember(text) { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1_400); copied = false } }
    IconButton(onClick = { clipboard.setText(AnnotatedString(text)); copied = true }, enabled = text.isNotEmpty(),
        modifier = Modifier.semantics { contentDescription = if (copied) "Copied" else label },
        colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)) {
        if (copied) ChatIcon.Check.Draw(SaneModeColor) else ChatIcon.Copy.Draw(LocalContentColor.current)
    }
}

@Composable
internal fun OpenLink(url: String, label: String = "Open in browser") {
    val uri = LocalUriHandler.current
    var error by remember(url) { mutableStateOf("") }
    if (safeLink(url)) TextButton(onClick = { runCatching { uri.openUri(url) }.onFailure { error = "Could not open this link." } }) { Text(label) }
    Failure(error)
}

private fun safeLink(url: String) = (url.startsWith("https://", true) || url.startsWith("http://", true)) && url.none { it.isISOControl() }

@Composable
internal fun CodeBlock(text: String, language: String = "", diff: Boolean = false) {
    if (text.isEmpty()) return
    val typography = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, lineHeight = 19.sp)
    Surface(color = Ink, shape = RoundedCornerShape(10.dp)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Muted(language.ifEmpty { if (diff) "Diff" else "Text" }, Modifier.weight(1f)); Copy(text)
            }
            val lines = remember(text) { text.lines() }
            if (lines.size > 80) {
                CodeViewport(370.dp) {
                    items(lines) { line ->
                        Text(remember(line, diff) { codeLine(line, diff) }, style = typography, softWrap = false)
                    }
                }
            } else {
                val code = remember(text, diff) { buildAnnotatedString { lines.forEachIndexed { index, line -> if (index > 0) append('\n'); append(codeLine(line, diff)) } } }
                SelectionContainer { Text(code, Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 10.dp), style = typography, softWrap = false) }
            }
        }
    }
}

@Composable
internal fun CodeViewport(height: Dp, state: LazyListState = rememberLazyListState(), content: LazyListScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Measure the visible rows together. Per-row scrollers would each clamp the shared offset to their own width.
        LazyColumn(Modifier.height(height).horizontalScroll(rememberScrollState()).widthIn(min = maxWidth), state = state, content = content)
    }
}

private val codeToken = Regex("\"(?:[^\"\\\\]|\\\\.)*\"|'(?:[^'\\\\]|\\\\.)*'|//[^\\n]*|^\\s*#.*|\\b(?:fun|val|var|def|class|const|let|return|if|else|when|for|while|import|from|true|false|null|None|public|private|void|int|auto|using)\\b|\\b[0-9]+(?:\\.[0-9]+)?\\b")
internal fun codeLine(line: String, diff: Boolean): AnnotatedString = buildAnnotatedString {
    val fill = when {
        !diff -> Color.Unspecified
        line.startsWith("+++") || line.startsWith("---") -> Color(0xFF28374C)
        line.startsWith('+') -> Color(0xFF17362B)
        line.startsWith('-') -> Color(0xFF41202B)
        line.startsWith("@@") -> Color(0xFF233952)
        else -> Color.Unspecified
    }
    withStyle(SpanStyle(background = fill)) {
        var offset = 0
        codeToken.findAll(line).forEach { match ->
            append(line.substring(offset, match.range.first))
            val color = when {
                match.value.startsWith('"') || match.value.startsWith('\'') -> Mint
                match.value.trimStart().startsWith('#') || match.value.startsWith("//") -> SosColors.onSurfaceVariant
                match.value.firstOrNull()?.isDigit() == true -> Sand
                else -> Lagoon
            }
            withStyle(SpanStyle(color = color)) { append(match.value) }
            offset = match.range.last + 1
        }
        append(line.substring(offset)); if (line.isEmpty()) append(' ')
    }
}

internal const val LinkOrCode = "!?\\[([^\\]]*)]\\(([^\\s)]+)(?: \\\"[^\\\"]*\\\")?\\)|`([^`]+)`"
private val inlineMd = Regex("$LinkOrCode|\\*\\*([^*]+)\\*\\*|__([^_]+)__|\\*([^*]+)\\*|_([^_]+)_|~~([^~]+)~~")

internal fun inlineText(text: String, openImage: ((String) -> Unit)? = null): AnnotatedString = buildAnnotatedString {
    var start = 0
    inlineMd.findAll(text).forEach { match ->
        append(text.substring(start, match.range.first))
        val group = match.groupValues
        when {
            group[2].isNotEmpty() -> {
                val style = TextLinkStyles(style = SpanStyle(color = SosColors.onSurface, textDecoration = TextDecoration.Underline))
                val path = workspaceImagePath(group[2])
                when {
                    safeLink(group[2]) -> withLink(LinkAnnotation.Url(group[2], style)) { append(group[1]) }
                    path != null && openImage != null -> withLink(LinkAnnotation.Clickable(path, style) { openImage(path) }) {
                        append(group[1].ifBlank { path.substringAfterLast('/') })
                    }
                    else -> append(group[1])
                }
            }
            group[3].isNotEmpty() -> withStyle(SpanStyle(background = Color(0xFF111313), fontFamily = FontFamily.Monospace)) { append(group[3]) }
            group[4].isNotEmpty() || group[5].isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                append(inlineText(group[4].ifEmpty { group[5] }, openImage))
            }
            group[6].isNotEmpty() || group[7].isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(group[6].ifEmpty { group[7] }) }
            group[8].isNotEmpty() -> withStyle(SpanStyle(textDecoration = androidx.compose.ui.text.style.TextDecoration.LineThrough)) { append(group[8]) }
        }
        start = match.range.last + 1
    }
    append(text.substring(start))
}

private const val MarkdownCacheSize = 16
private const val MarkdownCacheTextLimit = 16_384

// LazyColumn disposes off-screen messages. Keep a bounded, discussion-local cache for scrollback.
internal class MarkdownCache {
    private val trees = linkedMapOf<String, ASTNode>()
    private val parser by lazy { MarkdownParser(GFMFlavourDescriptor()) }

    fun parse(text: String): ASTNode {
        // MarkdownBlock only reads block boundaries. inlineText already handles the spans and links.
        val tree = trees.remove(text) ?: parser.blocks(text)
        if (text.length <= MarkdownCacheTextLimit) store(text, tree)
        return tree
    }

    // Keep the cache on the UI thread. A separate parser prepares unseen messages between frames.
    suspend fun prefetch(texts: Sequence<String>) {
        val background by lazy { MarkdownParser(GFMFlavourDescriptor()) }
        for (text in texts.filter { it.length <= MarkdownCacheTextLimit }.distinct().take(MarkdownCacheSize)) {
            if (text in trees) continue
            val tree = withContext(Dispatchers.Default) { runCatching { background.blocks(text) }.getOrNull() } ?: continue
            if (text !in trees) store(text, tree)
        }
    }

    private fun MarkdownParser.blocks(text: String) = parse(MarkdownElementTypes.MARKDOWN_FILE, text, parseInlines = false)

    private fun store(text: String, tree: ASTNode) {
        if (trees.size >= MarkdownCacheSize) trees.remove(trees.keys.first())
        trees[text] = tree
    }
}

@Composable
internal fun Markdown(text: String, cache: MarkdownCache? = null, openImage: ((String) -> Unit)? = null) {
    val ast = remember(text, cache) { runCatching { (cache ?: MarkdownCache()).parse(text) }.getOrNull() }
    if (ast == null) SelectionContainer { Text(text) }
    else Column(verticalArrangement = Arrangement.spacedBy(7.dp)) { ast.children.forEach { MarkdownBlock(it, text, openImage) } }
}

@Composable
private fun MarkdownBlock(node: ASTNode, source: String, openImage: ((String) -> Unit)?) {
    val text = remember(node, source) { source.substring(node.startOffset, node.endOffset).trimEnd() }
    if (text.isBlank()) return
    when (node.type) {
        MarkdownElementTypes.CODE_FENCE -> {
            val first = text.substringBefore('\n')
            val delimiter = first.trimStart().takeWhile { it == '`' || it == '~' }
            val body = text.substringAfter('\n', "").lines().let { if (it.lastOrNull()?.trim()?.startsWith(delimiter) == true) it.dropLast(1) else it }
            val language = first.trimStart().removePrefix(delimiter).trim()
            CodeBlock(body.joinToString("\n"), language, diff = language == "diff")
        }
        MarkdownElementTypes.CODE_BLOCK -> CodeBlock(text.lines().joinToString("\n") { it.removePrefix("    ") })
        else -> when {
            node.type.toString().contains("ATX_") || node.type.toString().contains("SETEXT_") ->
                SelectionContainer { MarkdownText(text.trimStart('#', ' ').substringBefore('\n'), openImage,
                    color = if (text.startsWith("###")) SosColors.onSurfaceVariant else SosColors.onSurface, style = MaterialTheme.typography.titleMedium) }
            node.type == MarkdownElementTypes.BLOCK_QUOTE -> Panel(color = Ink) {
                MarkdownText(text.lines().joinToString("\n") { it.trimStart().removePrefix(">").trimStart() }, openImage,
                    color = SosColors.onSurfaceVariant)
            }
            node.type == MarkdownElementTypes.LINK_DEFINITION -> Unit
            node.type.toString().contains("HORIZONTAL_RULE") -> HorizontalDivider()
            node.type.toString().contains("TABLE") -> CodeBlock(text, "Table")
            else -> SelectionContainer { MarkdownText(text, openImage, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

internal class LoadState<T> {
    var value by mutableStateOf<T?>(null)
    var error by mutableStateOf("")
    var busy by mutableStateOf(false)
        private set

    suspend fun run(block: suspend () -> T) {
        if (busy) return
        busy = true; error = ""
        try { value = block() } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "The request could not be completed." }
        finally { busy = false }
    }
}
