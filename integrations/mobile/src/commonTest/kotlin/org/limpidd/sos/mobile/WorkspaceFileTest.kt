package org.limpidd.sos.mobile

import androidx.compose.ui.text.LinkAnnotation
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class WorkspaceFileTest {
    @Test fun onlyLiveLinksOpenOnTap() {
        val source = "**[Voir le paysage](./crepuscule-sos.png)**"
        val taps = mutableListOf<String>()
        val text = inlineText(source) { taps.add(it.path) }
        assertEquals("Voir le paysage", text.text)
        assertTrue(taps.isEmpty())
        val link = assertIs<LinkAnnotation.Clickable>(text.getLinkAnnotations(0, text.length).single().item)
        link.linkInteractionListener!!.onClick(link)
        assertEquals(listOf("crepuscule-sos.png"), taps)
        val history = inlineText(source)
        assertTrue(history.getLinkAnnotations(0, history.length).isEmpty())
        val image = inlineText("![](dir/a%20b.SVG)") { taps.add(it.path) }
        assertEquals("a b.SVG", image.text)
        assertEquals(1, image.getLinkAnnotations(0, image.length).size)
    }

    @Test fun rejectsNonWorkspacePaths() {
        for (path in listOf("/a.jpg", "../a.png", "x/%2e%2e/a.gif", "https://example.com/a.png", "file:a.png",
            "a%00.webp", "a\\b.avif", "a.exe", "a.png?x=.png", "../report.pdf", "a%3Ab.html")) assertNull(workspacePreviewPath(path), path)
        for (path in listOf("report.PDF", "a.txt", "dir/test.html", "app.kt", "test.md")) assertEquals(path, workspacePreviewPath(path))
    }

    @Test fun gfmTableAndNestedStyles() {
        val source = "| Header | More |\n|---|---:|\n| a \\| b | **[test](report.pdf)** |\n|short|"
        val table = tableData(MarkdownCache().parse(source).children.first(), source)
        assertEquals(listOf("short"), table.rows.last())
        assertEquals("a | b", table.rows[1][0])
        assertEquals(androidx.compose.ui.text.style.TextAlign.End, table.align[1])
        val text = inlineText("***nested*** ~~removed~~ `code` snake_case_here")
        assertEquals("nested removed code snake_case_here", text.text)
        assertTrue(text.spanStyles.size >= 4)
    }

    private fun chunk(data: String, inode: Int = 1, size: Int = 4) = obj("type" to "workspace.file_chunk",
        "device" to 2, "inode" to inode, "mtime" to 123, "size" to size, "data" to data)

    @Test fun joinsStableChunksOnly() = runTest {
        val bytes = loadWorkspaceFile { offset ->
            when (offset) {
                0 -> chunk("YWJj")
                3 -> chunk("ZA==")
                else -> error("Wrong offset")
            }
        }
        assertEquals("abcd", bytes.decodeToString())
        assertFailsWith<IllegalArgumentException> { loadWorkspaceFile { if (it == 0) chunk("YWJj") else chunk("ZA==", inode = 3) } }
        assertFailsWith<IllegalArgumentException> { loadWorkspaceFile { chunk("", size = 10_485_761) } }
        assertFailsWith<IllegalArgumentException> { loadWorkspaceFile { chunk("") } }
        assertFailsWith<IllegalArgumentException> { loadWorkspaceFile { chunk("YWJj", size = 1) } }
    }
}
