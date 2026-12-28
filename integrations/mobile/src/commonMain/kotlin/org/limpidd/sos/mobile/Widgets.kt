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
import androidx.compose.foundation.progressSemantics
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
import androidx.compose.ui.draw.clip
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
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.MarkdownTokenTypes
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
internal val ButtonSurface = Color(0xFF282F39)
internal val CompactShape = RoundedCornerShape(10.dp)
internal val SelectedSurface = Color(0xFF343A41)

internal val SosColors = darkColorScheme(
    primary = Color(0xFFE6EDF3), onPrimary = Ink, primaryContainer = Slate, onPrimaryContainer = Color(0xFFE6EDF3),
    secondary = Sky, secondaryContainer = Color(0xFF233952), onSecondaryContainer = Sky,
    tertiary = Sand, background = Color(0xFF181B1B), surface = Color(0xFF181B1B), surfaceVariant = Slate,
    surfaceContainer = Slate, surfaceContainerHigh = Slate, surfaceContainerHighest = Control,
    onSurface = Color(0xFFE6EDF3), onSurfaceVariant = Color(0xFFB2BFCC), error = SlopModeColor, onError = Ink,
    errorContainer = Color(0xFF421F2C), onErrorContainer = Color(0xFFFFD8E0), outline = Color(0xFF8595A5),
)

internal fun decisionColor(approved: Boolean) = if (approved) SaneModeColor else SlopModeColor

@Composable
internal fun decisionButtonColors(approved: Boolean) = ButtonDefaults.buttonColors(
    containerColor = if (approved) SaneModeColor else Ink,
    contentColor = if (approved) Ink else SlopModeColor,
)

// Small verdict labels need a darker backing than Slate, especially on selected rows.
internal fun Modifier.verdictContrast(color: Color) =
    if (color == SlopModeColor || color == SaneModeColor) background(Ink) else this

internal fun verdictSuffix(text: String, label: String, color: Color?) = buildAnnotatedString {
    append(text)
    if (color != null && text.endsWith(label)) addStyle(SpanStyle(color = color, background = Ink), text.length - label.length, text.length)
}

@Composable
internal fun Panel(modifier: Modifier = Modifier, color: Color = Slate, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = CompactShape, color = color) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
internal fun SecondaryButton(label: String, enabled: Boolean, icon: ChatIcon? = null, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled, shape = CompactShape, modifier = Modifier.heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        colors = ButtonDefaults.buttonColors(containerColor = ButtonSurface, contentColor = MaterialTheme.colorScheme.onSurface)) {
        if (icon != null) {
            icon.Draw(LocalContentColor.current)
            Spacer(Modifier.width(8.dp))
        }
        Text(label)
    }
}

@Composable
internal fun SelectionButton(selecting: Boolean, enabled: Boolean, modifier: Modifier = Modifier, click: () -> Unit) {
    val color = MaterialTheme.colorScheme.onSurface
    TextButton(onClick = click, enabled = enabled, shape = CompactShape, modifier = modifier.heightIn(min = 48.dp),
        colors = ButtonDefaults.textButtonColors(containerColor = if (selecting) Color.Transparent else color.copy(alpha = .08f), contentColor = color)) {
        Text(if (selecting) "Cancel" else "Select")
    }
}

@Composable
internal fun SelectionMark(checked: Boolean, selectable: Boolean) {
    if (selectable) Checkbox(checked, null, Modifier.size(20.dp),
        colors = CheckboxDefaults.colors(checkedColor = MaterialTheme.colorScheme.onSurface, checkmarkColor = Slate))
    else ChatIcon.Lock.Draw(MaterialTheme.colorScheme.onSurfaceVariant, Modifier.size(20.dp))
}

@Composable
internal fun DeleteButton(label: String, enabled: Boolean, click: () -> Unit) {
    IconButton(onClick = click, enabled = enabled, modifier = Modifier.size(48.dp).clip(CompactShape)
        .background(SlopModeColor.copy(alpha = .14f)).semantics { contentDescription = label },
        colors = IconButtonDefaults.iconButtonColors(contentColor = SlopModeColor)) { TrashIcon() }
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
                   keyboardActions: KeyboardActions = KeyboardActions.Default, visualTransformation: VisualTransformation = VisualTransformation.None) {
    TextField(value, change, modifier.fillMaxWidth().then(if (search) Modifier.semantics { contentDescription = label } else Modifier),
        label = if (search) null else ({ Text(label) }), placeholder = if (search) ({ Muted(label) }) else null,
        enabled = enabled, isError = isError, singleLine = lines == 1, minLines = lines,
        shape = CompactShape,
        colors = colors, keyboardActions = keyboardActions,
        visualTransformation = if (secret) PasswordVisualTransformation() else visualTransformation,
        keyboardOptions = if (secret) KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false) else keyboardOptions)
}

@Composable
internal fun fieldColors() = TextFieldDefaults.colors(focusedContainerColor = Control, unfocusedContainerColor = Control,
    disabledContainerColor = WorkspaceBottom, errorContainerColor = Ink,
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
internal fun Confirm(title: String, text: String, accept: String, close: () -> Unit,
                     approval: Boolean = false, run: () -> Unit) {
    val colors = if (approval) decisionButtonColors(approved = true) else ButtonDefaults.buttonColors()
    AlertDialog(onDismissRequest = close, title = { Text(title) }, text = { Text(text) },
        confirmButton = { Button(onClick = { close(); run() }, colors = colors) { Text(accept) } },
        dismissButton = { TextButton(onClick = close) { Text("Cancel") } })
}

@Composable
internal fun Failure(text: String, close: (() -> Unit)? = null) {
    if (text.isBlank()) return
    Surface(color = Ink, shape = CompactShape, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            SelectionContainer(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text(text, style = MaterialTheme.typography.bodySmall, color = SlopModeColor, fontWeight = FontWeight.Bold)
            }
            if (close != null) TextButton(onClick = close) { Text("Dismiss") }
        }
    }
}

@Composable
internal fun Progress(label: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
                      modifier: Modifier = Modifier.size(32.dp, 24.dp)) {
    LoadingBuoy(color, modifier.progressSemantics().semantics { contentDescription = label })
}

@Composable
internal fun Copy(text: String, label: String = "Copy") {
    @Suppress("DEPRECATION") val clipboard = LocalClipboardManager.current
    var copied by remember(text) { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1_400); copied = false } }
    IconButton(onClick = { clipboard.setText(AnnotatedString(text)); copied = true }, enabled = text.isNotEmpty(),
        modifier = Modifier.semantics { contentDescription = if (copied) "Copied" else label },
        colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)) {
        if (copied) ChatIcon.Check.Draw(Mint) else ChatIcon.Copy.Draw(LocalContentColor.current)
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
internal fun CodeBlock(text: String, language: String = "", diff: Boolean = false, numbered: Boolean = false, plain: Boolean = false) {
    if (text.isEmpty()) return
    val typography = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, lineHeight = 19.sp)
    Surface(color = Ink, shape = RoundedCornerShape(10.dp)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Muted(language.ifEmpty { if (diff) "Diff" else "Text" }, Modifier.weight(1f)); Copy(text)
            }
            val lines = remember(text) { text.lines() }
            if (numbered || lines.size > 80) {
                SelectionContainer {
                    CodeViewport(if (numbered) null else 370.dp) {
                        items(lines.size) { index ->
                            val line = lines[index]
                            Row {
                                if (numbered) Text("${(index + 1).toString().padStart(lines.size.toString().length)}  ", style = typography, color = SosColors.onSurfaceVariant)
                                Text(remember(line, diff, plain) { codeLine(line, diff, plain) }, style = typography, softWrap = false)
                            }
                        }
                    }
                }
            } else {
                val code = remember(text, diff, plain) { buildAnnotatedString { lines.forEachIndexed { index, line -> if (index > 0) append('\n'); append(codeLine(line, diff, plain)) } } }
                SelectionContainer { Text(code, Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 10.dp), style = typography, softWrap = false) }
            }
        }
    }
}

@Composable
internal fun CodeViewport(height: Dp?, state: LazyListState = rememberLazyListState(), content: LazyListScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Measure the visible rows together. Per-row scrollers would each clamp the shared offset to their own width.
        LazyColumn(Modifier.height(height ?: maxHeight).horizontalScroll(rememberScrollState()).widthIn(min = maxWidth), state = state, content = content)
    }
}

private val codeToken = Regex("\"(?:[^\"\\\\]|\\\\.)*\"|'(?:[^'\\\\]|\\\\.)*'|//[^\\n]*|^\\s*#.*|\\b(?:fun|val|var|def|class|const|let|return|if|else|when|for|while|import|from|true|false|null|None|public|private|void|int|auto|using)\\b|\\b[0-9]+(?:\\.[0-9]+)?\\b")
internal fun codeLine(line: String, diff: Boolean, plain: Boolean = false): AnnotatedString = buildAnnotatedString {
    if (plain) {
        append(line)
        return@buildAnnotatedString
    }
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
private val inlineParser by lazy { MarkdownParser(GFMFlavourDescriptor()) }

internal data class WorkspaceLink(val path: String, val offset: Int)
internal class WorkspaceLinks(val exports: Set<String> = emptySet(), val open: (WorkspaceLink) -> Unit)

internal fun inlineText(text: String, offset: Int = 0, files: MutableList<WorkspaceLink>? = null,
                        exports: Set<String> = emptySet(),
                        openFile: ((WorkspaceLink) -> Unit)? = null): AnnotatedString = buildAnnotatedString {
    fun ASTNode.raw() = text.substring(startOffset, endOffset)
    fun render(node: ASTNode, depth: Int) {
        if (depth > 32) { append(node.raw()); return }
        fun children(trim: Int) {
            for (child in node.children) if (child.startOffset >= node.startOffset + trim && child.endOffset <= node.endOffset - trim)
                render(child, depth + 1)
        }
        when (node.type) {
            MarkdownElementTypes.IMAGE -> node.children.firstOrNull { it.type == MarkdownElementTypes.INLINE_LINK }
                ?.let { render(it, depth + 1) } ?: append(node.raw())
            MarkdownElementTypes.INLINE_LINK, MarkdownElementTypes.AUTOLINK, GFMTokenTypes.GFM_AUTOLINK -> {
                val target = (node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_DESTINATION }?.raw() ?: node.raw()).removeSurrounding("<", ">")
                val label = node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_TEXT }
                fun title(destination: String = target) {
                    if (label == null) append(target)
                    else if (label.raw().length == 2) append(destination.substringAfterLast('/'))
                    else render(label, depth + 1)
                }
                val style = TextLinkStyles(style = SpanStyle(color = SosColors.onSurface, textDecoration = TextDecoration.Underline))
                val path = workspacePreviewPath(target)
                when {
                    // A nested image is its enclosing link's label, never a second file or automatic read.
                    generateSequence(node.parent) { it.parent }.any { it.type == MarkdownElementTypes.LINK_TEXT } -> title()
                    path?.isVideoPath() == true && node.parent?.type == MarkdownElementTypes.IMAGE -> title()
                    safeLink(target) -> withLink(LinkAnnotation.Url(target, style)) { title() }
                    path != null && path in exports -> title(path)
                    path != null && (openFile != null || files != null) -> {
                        val file = WorkspaceLink(path, offset + node.startOffset)
                        files?.add(file)
                        withLink(LinkAnnotation.Clickable(path, style) { openFile?.invoke(file) }) { title(path) }
                    }
                    else -> title()
                }
            }
            MarkdownElementTypes.LINK_TEXT -> children(1)
            MarkdownElementTypes.STRONG -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { children(2) }
            MarkdownElementTypes.EMPH -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { children(1) }
            GFMElementTypes.STRIKETHROUGH -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { children(2) }
            MarkdownElementTypes.CODE_SPAN -> withStyle(SpanStyle(background = Ink, fontFamily = FontFamily.Monospace)) {
                append(node.raw().removeSurrounding(node.children.first().raw()))
            }
            MarkdownElementTypes.PARAGRAPH -> children(0)
            else -> append(node.raw())
        }
    }
    if (text.none { it in "*~_`[<:\\" }) { append(text); return@buildAnnotatedString }
    val tree = runCatching { inlineParser.parseInline(MarkdownElementTypes.PARAGRAPH, text, 0, text.length) }.getOrNull()
    if (tree == null) append(text) else render(tree, 0)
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
internal fun Markdown(text: String, cache: MarkdownCache? = null, openFile: WorkspaceLinks? = null) {
    val ast = remember(text, cache) { runCatching { (cache ?: MarkdownCache()).parse(text) }.getOrNull() }
    if (ast == null) SelectionContainer { Text(text) }
    else Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        MarkdownChildren(ast.children, text, openFile) { _, child -> MarkdownBlock(child, text, openFile) }
    }
}

@Composable
private fun MarkdownChildren(nodes: List<ASTNode>, source: String, openFile: WorkspaceLinks?,
                             content: @Composable (Int, ASTNode) -> Unit) {
    val files = if (openFile != null) LocalConversationFiles.current else null
    val groups = remember(nodes, source, openFile, files) {
        if (files == null || nodes.size < 2 || '[' !in source) emptyMap() else imageGroups(nodes, source) { text, offset ->
            markdownInline(text, offset, formulas(text), exports = openFile?.exports.orEmpty(), openFile = openFile?.open)
        }
    }
    nodes.forEachIndexed { index, node ->
        val links = groups[index]
        if (files == null || links == null) content(index, node)
        else if (links.isNotEmpty()) LinkedImages(files, links)
    }
}

private val ASTNode.heading get() = type.toString().contains("ATX_") || type.toString().contains("SETEXT_")

private fun ASTNode.inlineSource(text: String) = when {
    heading -> text.trimStart('#', ' ').substringBefore('\n')
    type == MarkdownElementTypes.BLOCK_QUOTE -> text.lines().joinToString("\n") { it.trimStart().removePrefix(">").trimStart() }
    else -> text
}

private const val MaxMarkdownDepth = 12

// Match the rendered blocks, including lazy table cells, without composing off-screen rows.
internal fun MarkdownCache.workspaceLinks(source: String, exports: Set<String> = emptySet()): List<WorkspaceLink> = buildList {
    if ('[' !in source) return@buildList
    val root = runCatching { parse(source) }.getOrNull() ?: return@buildList
    fun collect(text: String, offset: Int) {
        if ('[' in text) markdownInline(text, offset, formulas(text), files = this, exports = exports)
    }
    fun visit(node: ASTNode, depth: Int) {
        if (depth > MaxMarkdownDepth) return
        when (node.type) {
            MarkdownElementTypes.CODE_FENCE, MarkdownElementTypes.CODE_BLOCK, MarkdownElementTypes.LINK_DEFINITION -> Unit
            MarkdownElementTypes.UNORDERED_LIST, MarkdownElementTypes.ORDERED_LIST ->
                node.children.filter { it.type == MarkdownElementTypes.LIST_ITEM }.forEach { entry ->
                    entry.children.forEach { visit(it, depth + 1) }
                }
            GFMElementTypes.TABLE -> {
                val data = tableData(node, source)
                if (!data.sourceOnly) data.rows.forEachIndexed { row, values ->
                    values.forEachIndexed { column, text -> collect(text, data.offsets[row][column]) }
                }
            }
            else -> collect(node.inlineSource(source.substring(node.startOffset, node.endOffset).trimEnd()), node.startOffset)
        }
    }
    root.children.forEach { visit(it, 0) }
}

@Composable
internal fun MarkdownBlock(node: ASTNode, source: String, openFile: WorkspaceLinks?, depth: Int = 0) {
    val text = remember(node, source) { source.substring(node.startOffset, node.endOffset).trimEnd() }
    if (text.isBlank()) return
    if (depth > MaxMarkdownDepth) { Text(text); return }
    when (node.type) {
        GFMElementTypes.TABLE -> MarkdownTable(node, source, openFile)
        MarkdownElementTypes.UNORDERED_LIST, MarkdownElementTypes.ORDERED_LIST -> {
            val entries = node.children.filter { it.type == MarkdownElementTypes.LIST_ITEM }
            val start = text.trimStart().takeWhile { it.isDigit() }.toIntOrNull() ?: 1
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                MarkdownChildren(entries, source, openFile.takeIf { depth < MaxMarkdownDepth }) { index, entry ->
                    val check = entry.children.firstOrNull { it.type == GFMTokenTypes.CHECK_BOX }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        when {
                            check != null -> Checkbox(source[check.startOffset + 1] != ' ', null, Modifier.size(20.dp))
                            node.type == MarkdownElementTypes.ORDERED_LIST -> Text("${start + index}.", style = MaterialTheme.typography.bodyMedium)
                            else -> Text("•", style = MaterialTheme.typography.bodyMedium)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            entry.children.filterNot { it.type == MarkdownTokenTypes.LIST_BULLET || it.type == MarkdownTokenTypes.LIST_NUMBER || it == check }
                                .forEach { MarkdownBlock(it, source, openFile, depth + 1) }
                        }
                    }
                }
            }
        }
        MarkdownElementTypes.CODE_FENCE -> {
            val first = text.substringBefore('\n')
            val delimiter = first.trimStart().takeWhile { it == '`' || it == '~' }
            val body = text.substringAfter('\n', "").lines().let { if (it.lastOrNull()?.trim()?.startsWith(delimiter) == true) it.dropLast(1) else it }
            val language = first.trimStart().removePrefix(delimiter).trim()
            CodeBlock(body.joinToString("\n"), language, diff = language == "diff")
        }
        MarkdownElementTypes.CODE_BLOCK -> CodeBlock(text.lines().joinToString("\n") { it.removePrefix("    ") })
        else -> when {
            node.heading ->
                SelectionContainer { MarkdownText(node.inlineSource(text), node.startOffset, openFile,
                    color = if (text.startsWith("###")) SosColors.onSurfaceVariant else SosColors.onSurface, style = MaterialTheme.typography.titleMedium) }
            node.type == MarkdownElementTypes.BLOCK_QUOTE -> Panel(color = Ink) {
                MarkdownText(node.inlineSource(text), node.startOffset, openFile,
                    color = SosColors.onSurfaceVariant)
            }
            node.type == MarkdownElementTypes.LINK_DEFINITION -> Unit
            node.type.toString().contains("HORIZONTAL_RULE") -> HorizontalDivider()
            else -> SelectionContainer { MarkdownText(text, node.startOffset, openFile, style = MaterialTheme.typography.bodyMedium) }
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
