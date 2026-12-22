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

    @Test fun threeSharedExportsHaveOnlyTheirScreenshotEntriesLiveAndOnResume() = runTest {
        val ids = listOf("a", "b", "c")
        val paths = listOf("shots/one.png", "shots/two here.png", "shots/three%20.png")
        val live = obj("id" to "tool", "role" to "tool", "content" to ids.mapIndexed { index, id ->
            obj("type" to "tool_result", "callId" to id,
                "metadata" to obj("desktop_image" to id, "desktop_save_path" to paths[index]))
        })
        val saved = obj("id" to "group", "role" to "activity", "desktopImages" to ids, "desktopSavePaths" to paths)
        val text = "Compare [one](./shots/one.png), ![two](shots/two%20here.png) and **[three](shots/three%2520.png)**."
        val reply = textRecord("reply", "assistant", text)
        for (activity in listOf(live, saved)) {
            val rows = project(listOf(activity, textRecord("steer_1", "user", "More"), reply))
            val exports = rows.turnExports(rows.lastIndex)
            assertEquals(paths.toSet(), exports)
            val rendered = inlineText(text, exports = exports) { fail("Not a workspace action") }
            assertEquals("Compare one, two and three.", rendered.text)
            assertTrue(rendered.getLinkAnnotations(0, rendered.length).isEmpty())
            assertTrue(markdown.workspaceLinks(text, exports).isEmpty())
            assertEquals(text, (rows.last() as MessageRow).text)
            val loads = mutableListOf<String>()
            fun select(key: String, position: Int) = rows.turnSelection(key, position, markdown,
                workspace = { fail("Unexpected workspace read: $it") }, screenshot = { id ->
                    loads.add(id)
                    screenshot(listOf("YQ==", "Yg==", "Yw==")[ids.indexOf(id)])
                })
            for (index in ids.indices) {
                val selection = assertNotNull(select(rows.first().key, index))
                assertEquals(index, selection.index)
                assertEquals(3, selection.files.size)
                assertEquals(index, loads.size)
                assertEquals(ids[index], selection.files[index].load().decodeToString())
            }
            assertEquals(ids, loads)
            for (link in markdown.workspaceLinks(text)) assertNull(select("reply:0", link.offset))
            val unavailable = setOf("b")
            val fallback = markdown.workspaceLinks(text, rows.turnExports(rows.lastIndex, unavailable)).single()
            assertEquals(paths[1], fallback.path)
            val selection = assertNotNull(rows.turnSelection("reply:0", fallback.offset, markdown,
                workspace = { it.encodeToByteArray() }, screenshot = { fail("Not a thumbnail tap") }, unavailable = unavailable))
            assertEquals(2, selection.index)
            assertEquals(3, selection.files.size)
            assertEquals(paths[1], selection.files[selection.index].load().decodeToString())
        }
    }

    @Test fun collapsedExportsUseOriginalPositionsBeforeFilteringAndDeduplicatingIds() {
        val saved = obj("role" to "activity", "desktopImages" to listOf("a", "", false, "a", "b", "c", "d"),
            "desktopSavePaths" to listOf("", "invalid.png", "invalid.png", "a.png", "b.png", ""))
        val rows = project(listOf(saved))
        assertEquals(listOf("a", "b", "c", "d"), (rows.single() as ActivityRow).desktopImages().toList())
        assertEquals(setOf("a.png", "b.png"), rows.turnExports(0))
        assertEquals(setOf("b.png"), rows.turnExports(0, setOf("a")))
        assertEquals(setOf("a.png"), rows.turnExports(0, setOf("b")))
    }

    @Test fun malformedOrNonPngExportsNeverSuppressLinks() {
        val paths = listOf("x.jpg", "x.PNG", "x.pdf", "../x.png", "/x.png", "x.png?d=.png", false, null)
        val saved = obj("role" to "activity", "desktopImages" to paths.indices.map { "id$it" }, "desktopSavePaths" to paths)
        val live = obj("role" to "tool", "content" to paths.mapIndexed { index, path ->
            obj("type" to "tool_result", "callId" to "call$index",
                "metadata" to obj("desktop_image" to "id$index", "desktop_save_path" to path))
        })
        for (activity in listOf(live, saved)) assertTrue(project(listOf(activity)).turnExports(0).isEmpty())
    }

    @Test fun onlySuccessfulSameTurnImageExportsWithAPreviewSuppressLinks() {
        val activity = obj("id" to "group", "role" to "activity", "desktopImages" to listOf("shared", "saved"),
            "desktopSavePaths" to listOf("", "./shots/a.png", "orphan.png"))
        val tool = obj("role" to "tool", "content" to listOf(
            obj("type" to "tool_result", "callId" to "bad", "isError" to true,
                "metadata" to obj("desktop_image" to "failed", "desktop_save_path" to "bad.png")),
            obj("type" to "tool_result", "callId" to "private", "metadata" to obj("desktop_save_path" to "private.png")),
            obj("type" to "tool_result", "callId" to "old", "metadata" to obj("desktop_image" to "legacy"))))
        val source = "[same](shots/a.png) [again](shots/a.png) ![other](other/a.png) [upper](shots/A.png) " +
            "[report](report.pdf) [bad](bad.png) [private](private.png) [old](legacy.png) [web](https://example.com/shots/a.png)"
        val rows = project(listOf(textRecord("progress", "assistant", source), activity, tool,
            textRecord("next", "user", "New"), textRecord("later", "assistant", "[available](shots/a.png)")))
        val exports = rows.turnExports(0)
        assertEquals(setOf("shots/a.png"), exports)
        val links = markdown.workspaceLinks(source, exports)
        assertEquals(listOf("other/a.png", "shots/A.png", "report.pdf", "bad.png", "private.png", "legacy.png"), links.map { it.path })
        val rendered = inlineText(source, exports = exports) {}
        assertIs<LinkAnnotation.Url>(rendered.getLinkAnnotations(0, rendered.length).last().item)
        val file: suspend (String) -> ByteArray = { fail("Not on tap") }
        val image: suspend (String) -> ImageAsset = { fail("Not on tap") }
        val mixed = assertNotNull(rows.turnSelection("progress:0", links[2].offset, markdown, workspace = file, screenshot = image))
        assertEquals(2, mixed.index)
        assertEquals(links.size + 3, mixed.files.size)
        val later = assertNotNull(rows.turnSelection("later:0", 0, markdown, workspace = file, screenshot = image))
        assertEquals("a.png", later.files.single().name)
        val child = assertNotNull(rows.turnSelection("progress:0", 0, markdown, workspace = file))
        assertEquals(links.size + 2, child.files.size)
        val fallback = assertNotNull(rows.turnSelection("progress:0", 0, markdown, workspace = file, screenshot = image,
            unavailable = setOf("saved")))
        assertEquals("a.png", fallback.files.first().name)
        assertEquals(links.size + 4, fallback.files.size)
        assertTrue(project(listOf(obj("role" to "activity", "desktopSavePaths" to listOf("orphan.png")))).turnExports(0).isEmpty())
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
