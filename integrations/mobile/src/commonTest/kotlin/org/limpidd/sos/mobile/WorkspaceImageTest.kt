package org.limpidd.sos.mobile

import androidx.compose.ui.text.LinkAnnotation
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class WorkspaceImageTest {
    @Test fun onlyLiveLinksOpenOnTap() {
        val source = "**[Voir le paysage](./crepuscule-sos.png)**"
        val taps = mutableListOf<String>()
        val text = inlineText(source) { taps.add(it) }
        assertEquals("Voir le paysage", text.text)
        assertTrue(taps.isEmpty())
        val link = assertIs<LinkAnnotation.Clickable>(text.getLinkAnnotations(0, text.length).single().item)
        link.linkInteractionListener!!.onClick(link)
        assertEquals(listOf("crepuscule-sos.png"), taps)
        val history = inlineText(source)
        assertTrue(history.getLinkAnnotations(0, history.length).isEmpty())
        val image = inlineText("![](dir/a%20b.SVG)") { taps.add(it) }
        assertEquals("a b.SVG", image.text)
        assertEquals(1, image.getLinkAnnotations(0, image.length).size)
    }

    @Test fun rejectsNonWorkspacePaths() {
        for (path in listOf("/a.jpg", "../a.png", "x/%2e%2e/a.gif", "https://example.com/a.png", "file:a.png",
            "a%00.webp", "a\\b.avif", "a.txt", "a.png?x=.png")) assertNull(workspaceImagePath(path), path)
    }

    private fun chunk(data: String, inode: Int = 1, size: Int = 4) = obj("type" to "workspace.file_chunk",
        "device" to 2, "inode" to inode, "mtime" to 123, "size" to size, "data" to data)

    @Test fun joinsStableChunksOnly() = runTest {
        val bytes = loadWorkspaceImage { offset ->
            when (offset) {
                0 -> chunk("YWJj")
                3 -> chunk("ZA==")
                else -> error("Wrong offset")
            }
        }
        assertEquals("abcd", bytes.decodeToString())
        assertFailsWith<IllegalArgumentException> { loadWorkspaceImage { if (it == 0) chunk("YWJj") else chunk("ZA==", inode = 3) } }
        assertFailsWith<IllegalArgumentException> { loadWorkspaceImage { chunk("", size = 10_485_761) } }
        assertFailsWith<IllegalArgumentException> { loadWorkspaceImage { chunk("") } }
        assertFailsWith<IllegalArgumentException> { loadWorkspaceImage { chunk("YWJj", size = 1) } }
    }
}
