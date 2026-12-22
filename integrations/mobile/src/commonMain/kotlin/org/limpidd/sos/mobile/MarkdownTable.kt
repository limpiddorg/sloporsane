package org.limpidd.sos.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes

internal data class TableData(val rows: List<List<String>>, val align: List<TextAlign>, val offsets: List<List<Int>>) {
    val sourceOnly get() = align.size > 32
}

internal fun tableData(node: ASTNode, source: String): TableData {
    fun ASTNode.raw() = source.substring(startOffset, endOffset).trim()
    val align = node.children.first { it.type == GFMTokenTypes.TABLE_SEPARATOR }.raw().trim('|').split('|').map {
        val rule = it.trim()
        when {
            !rule.endsWith(':') -> TextAlign.Start
            rule.startsWith(':') -> TextAlign.Center
            else -> TextAlign.End
        }
    }
    val cells = node.children.filter { it.type == GFMElementTypes.HEADER || it.type == GFMElementTypes.ROW }.map { row ->
        row.children.filter { it.type == GFMTokenTypes.CELL }.take(align.size)
    }
    return TableData(cells.map { row -> row.map { it.raw().replace("\\|", "|") } }, align,
        cells.map { row -> row.map { it.startOffset } })
}

@Composable
internal fun MarkdownTable(node: ASTNode, source: String, openFile: ((WorkspaceLink) -> Unit)?) {
    val data = remember(node, source) { tableData(node, source) }
    // Avoid unbounded Compose layout constraints for pathological wide tables.
    if (data.sourceOnly) {
        CodeBlock(source.substring(node.startOffset, node.endOffset), "Table source")
        return
    }
    var expanded by remember { mutableStateOf(false) }
    Column {
        TableGrid(data, openFile, false)
        TextButton(onClick = { expanded = true }) { Text("Expand table") }
    }
    if (expanded) Dialog({ expanded = false }, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(12.dp)) {
                TextButton(onClick = { expanded = false }) { Text("Close") }
                TableGrid(data, openFile, true)
            }
        }
    }
}

@Composable
private fun TableGrid(data: TableData, openFile: ((WorkspaceLink) -> Unit)?, expanded: Boolean) {
    val measure = rememberTextMeasurer()
    val density = LocalDensity.current
    val body = MaterialTheme.typography.bodyMedium
    val heading = body.copy(fontWeight = FontWeight.SemiBold)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val available = maxWidth
        // Size each column once, keeping a single horizontal scroll position for all rows.
        val widths = remember(data, available, density, heading) {
            val natural = data.align.indices.map { column ->
                val sample = data.rows.asSequence().take(50).maxOf { row ->
                    measure.measure(row.getOrNull(column).orEmpty().take(100), heading, softWrap = false).size.width
                }
                (with(density) { sample.toDp() } + 24.dp).coerceIn(72.dp, (available * .75f).coerceIn(120.dp, 360.dp))
            }
            val total = natural.reduce { a, b -> a + b }
            // Wrap modest overflows rather than requiring a swipe for a few extra pixels.
            if (total > available && total <= available * 1.35f) natural.map { it * (available / total) }
            else natural
        }
        SelectionContainer {
            val scroll = Modifier.horizontalScroll(rememberScrollState()).width(widths.reduce { a, b -> a + b })
            val row: @Composable (Int) -> Unit = { index ->
                val style = if (index == 0) heading else body
                Row(Modifier.fillMaxWidth().then(if (index == 0) Modifier.background(Slate) else Modifier)) {
                    data.rows[index].forEachIndexed { column, value ->
                        Box(Modifier.width(widths[column]).padding(horizontal = 10.dp, vertical = 7.dp),
                            propagateMinConstraints = true) {
                            MarkdownText(value, data.offsets[index][column], openFile, style.copy(textAlign = data.align[column]))
                        }
                    }
                }
                HorizontalDivider()
            }
            if (expanded || data.rows.size > 40) {
                LazyColumn(scroll.heightIn(max = if (expanded) maxHeight else 420.dp)) {
                    items(data.rows.size) { row(it) }
                }
            } else Column(scroll) { data.rows.indices.forEach { row(it) } }
        }
    }
}
