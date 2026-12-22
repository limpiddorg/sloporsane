package org.limpidd.sos.mobile

import androidx.compose.ui.text.LinkAnnotation
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

class TurnFilesTest {
    private val markdown = MarkdownCache()
    private fun screenshot(data: String) = ImageAsset("Desktop screenshot.png", "image/png", data, 1)

    @Test fun exactOccurrenceAmongMixedTurnFilesWithoutLoadingNeighbours() = runTest {
        val user = textRecord("u", "user", "[user](private.md)")
        val activity = obj("id" to "activity", "role" to "activity", "count" to 2, "desktopImages" to listOf("a", "b"))
        val reply = "[first](docs/book.pdf) ![photo](photo.jpg) [again](docs/book.pdf)"
        val tool = obj("id" to "tool", "role" to "tool", "content" to listOf(
            obj("type" to "tool_result", "callId" to "one", "metadata" to obj("desktop_image" to "c"), "output" to "[hidden](hidden.md)"),
            obj("type" to "tool_result", "callId" to "two", "isError" to true, "metadata" to obj("desktop_image" to "error"))))
        val rows = project(listOf(textRecord("previous", "assistant", "[older](older.md)"), user, activity,
            textRecord("progress", "assistant", reply), textRecord("steer_1", "user", "More"), tool,
            textRecord("result", "assistant", "[end](index.html)"), textRecord("next", "user", "New"),
            textRecord("outside", "assistant", "[later](later.md)")))
        val loads = mutableListOf<String>()
        fun select(key: String, position: Int, preview: ImageAsset? = null) = assertNotNull(rows.turnSelection(
            key, position, markdown, workspace = { loads.add(it); it.encodeToByteArray() },
            screenshot = { loads.add(it); screenshot("Yw==") }, preview = preview))
        var tapped: WorkspaceLink? = null
        val rendered = inlineText(reply) { tapped = it }
        val link = assertIs<LinkAnnotation.Clickable>(rendered.getLinkAnnotations(0, rendered.length).last().item)
        link.linkInteractionListener!!.onClick(link)
        val files = select("progress:0", assertNotNull(tapped).offset)
        assertEquals(4, files.index)
        val png = "Desktop screenshot.png"
        assertEquals(listOf(png, png, "book.pdf", "photo.jpg", "book.pdf", png, "index.html"), files.files.map { it.name })
        assertTrue(loads.isEmpty())
        assertEquals("docs/book.pdf", files.files[files.index].load().decodeToString())
        assertEquals("c", files.files[5].load().decodeToString())
        val image = select("activity", 1, screenshot("Yg=="))
        assertEquals(1, image.index)
        assertEquals("b", image.files[image.index].load().decodeToString())
        assertEquals(listOf("docs/book.pdf", "c"), loads)
    }

    @Test fun onlyLinksRenderedInAssistantMarkdownAreCounted() {
        val source = """
            # [Heading](heading.png)

            - **[One](a%20b.md)** and `[inline](no.txt)`
            - [external](https://example.com/a.png) [unsafe](../outside.pdf) [unsupported](app.exe)

            ```
            [code](no.md)
            ```

            > [Question](q.kt)

            | First | Second |
            |---|---|
            | [book](b.pdf) | [book](b.pdf) |

            \([math](hidden.txt)\) [end](end.txt)
        """.trimIndent()
        val links = markdown.workspaceLinks(source)
        assertEquals(listOf("heading.png", "a b.md", "q.kt", "b.pdf", "b.pdf", "end.txt"), links.map { it.path })
        assertEquals(links.map { it.offset }.distinct().sorted(), links.map { it.offset })
        val hidden = textRecord("hidden", "assistant", "[hidden](hidden.md)")
        val rows = project(listOf(JsonObject(hidden + obj("recap" to true)),
            JsonObject(hidden + obj("id" to "compact", "compaction" to emptyRecord)), textRecord("reply", "assistant", source)))
        val selection = assertNotNull(rows.turnSelection("reply:0", links[4].offset, markdown, workspace = { error("Not on tap") }))
        assertEquals(4, selection.index)
        assertEquals(links.size, selection.files.size)
    }

    @Test fun isolatedSourcesStaySingleAndLiveWorkspaceChecksAreRequired() {
        val rows = project(listOf(obj("id" to "activity", "role" to "activity", "desktopImages" to listOf("shared")),
            textRecord("reply", "assistant", "[single](single.txt)")))
        val image = assertNotNull(rows.turnSelection("activity", 0, markdown, screenshot = { error("Not on tap") }))
        assertEquals("Desktop screenshot.png", image.files.single().name)
        val child = assertNotNull(rows.turnSelection("reply:0", 0, markdown, workspace = { error("Not on tap") }))
        assertEquals("single.txt", child.files.single().name)
        assertNull(rows.turnSelection("reply:0", 0, markdown, screenshot = { error("Not on tap") }))
        assertNull(rows.turnSelection("unloaded", 0, markdown, workspace = { error("Not on tap") }))
        val live = MobileState(Endpoints(), connected = true, session = obj("id" to "s"))
        assertTrue(live.canPreviewWorkspaceFiles)
        for (blocked in listOf(live.copy(session = emptyRecord), live.copy(connected = false), live.copy(historyBusy = true),
            live.copy(restoring = true), live.copy(info = obj("implementation_archive" to true)),
            live.copy(info = obj("implementation_view" to true)))) assertFalse(blocked.canPreviewWorkspaceFiles)
    }
}
