package org.limpidd.sos.mobile

import kotlinx.coroutines.async
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ConversationImagesTest {
    private val markdown = MarkdownCache()
    private val pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII="

    @Test fun runsUseRenderedLinksAndBreakAtWordsAndDocuments() {
        val source = "Before **[one](./one.png)** ![two](dir/two%20shots.jpg) ![](three.GIF) after [four](four.webp) " +
            "[report](report.pdf) [five](five.avif) `[code](hidden.png)` raw.jpg [outside](../private.png) " +
            "[url](https://example.org/a.png) ![svg](unsafe.svg)"
        val opened = mutableListOf<WorkspaceLink>()
        val rendered = inlineText(source) { opened += it }
        val runs = rendered.mediaRuns()
        assertEquals(listOf(listOf("one", "two", "three.GIF"), listOf("four"), listOf("five")),
            runs.map { run -> run.links.map { it.label } })
        assertEquals("Before ", rendered.text.take(runs.first().start))
        assertEquals(" after ", rendered.text.substring(runs[0].end, runs[1].start))
        assertEquals(" report ", rendered.text.substring(runs[1].end, runs[2].start))
        assertTrue(opened.isEmpty())
        val second = runs.first().links[1].link
        second.linkInteractionListener!!.onClick(second)
        assertEquals("dir/two shots.jpg", opened.single().path)
        assertEquals(markdown.workspaceLinks(source)[1], opened.single())
        assertTrue(inlineText(source).mediaRuns().isEmpty())
    }

    @Test fun standaloneParagraphsAndBulletsStackWithoutScanningCodeOrMergingText() {
        for (marker in listOf("", "- ", "1. ")) {
            val source = listOf("[One](a.png)", "![Two](b.jpg)", "[Three](c.png)", "Text", "[Four](d.png)",
                "[PDF](report.pdf)", "[Five](e.png)", "`[code](x.png)`").joinToString(if (marker.isEmpty()) "\n\n" else "\n") { marker + it }
            val root = markdown.parse(source)
            val nodes = if (marker.isEmpty()) root.children else root.children.first().children
            val groups = imageGroups(nodes, source) { text, offset -> inlineText(text, offset) {} }
            assertEquals(listOf("One", "Two", "Three"), groups.values.flatten().map { it.label }, source)
        }
        assertTrue(markdown.workspaceLinks("```\n[one](a.png) [two](b.png)\n```").isEmpty())
    }

    @Test fun userOnlyAttachmentsAndMixedFilesRetainOrderAndSessionScope() = runTest {
        fun image(id: String, name: String) = obj("id" to id, "name" to name, "mime" to "image/png")
        val images = listOf(image("a", "../a.png"), image("b", "test.html"), image("c", "c.png"))
        val user = obj("role" to "user", "id" to "user", "images" to images)
        val rows = project(listOf(user,
            obj("role" to "activity", "id" to "activity", "desktopImages" to listOf("screen"), "images" to images),
            textRecord("reply", "assistant", "[report](r.pdf) ![photo](photo.jpg)"),
            textRecord("next", "user", "Next"), textRecord("outside", "assistant", "[outside](outside.jpg)")))
        val calls = mutableListOf<String>()
        val bytes = byteArrayOf(1, 2)
        val files = ConversationFiles({ _, _ -> error("Not on tap") }, { calls += it.id; yield(); bytes })
        val opened = assertNotNull(rows.turnSelection("user", 1, markdown, workspace = files::file,
            screenshot = { error("Not on tap") }, attachment = files::image))
        assertEquals(1, opened.index)
        assertEquals(listOf("a.png", "test.html.png", "c.png", "Desktop screenshot.png", "r.pdf", "photo.jpg"), opened.files.map { it.name })
        assertTrue(calls.isEmpty())
        val second = (rows.first() as MessageRow).userImages()[1]
        files.retain(second)
        val pending = async { files.image(second) }
        yield()
        assertSame(bytes, opened.files[1].load())
        assertSame(bytes, pending.await())
        assertSame(bytes, opened.files[1].load())
        assertEquals(listOf("b"), calls)
        files.release(second)
        opened.files[1].load()
        assertEquals(listOf("b", "b"), calls)
        for (role in listOf("tool", "system", "assistant")) {
            assertTrue(MessageRow("tool", "", obj("role" to role, "id" to "tool", "images" to images)).userImages().isEmpty())
        }
        assertNull(rows.turnSelection("user", 1, markdown, workspace = files::file))
    }

    @Test fun exportedWorkspaceImagesOnlyAppearInTheStackWhenTheScreenshotFails() {
        val user = obj("role" to "user", "id" to "u", "images" to listOf(obj("id" to "p", "mime" to "image/png", "name" to "photo.png")))
        val shot = obj("role" to "activity", "id" to "a", "desktopImages" to listOf("shared"), "desktopSavePaths" to listOf("shot.png"))
        val source = "[Screenshot](shot.png)\n\n[One](one.png)\n\n![Two](two.png)\n\n[Demo](demo.mp4)\n\n[Report](file.pdf)"
        val rows = project(listOf(user, shot, textRecord("answer", "assistant", source)))
        for (missing in listOf(emptySet(), setOf("shared"))) {
            var opened: WorkspaceLink? = null
            val exports = rows.turnExports(rows.lastIndex, missing)
            val cards = imageGroups(markdown.parse(source).children, source) { text, offset ->
                markdownInline(text, offset, formulas(text), exports = exports) { opened = it }
            }.values.flatten()
            val names = listOf("One", "Two")
            assertEquals(if (missing.isEmpty()) names else listOf("Screenshot") + names, cards.map { it.label })
            val link = cards.last().link
            link.linkInteractionListener!!.onClick(link)
            val viewer = assertNotNull(rows.turnSelection("answer:0", assertNotNull(opened).offset, markdown,
                workspace = { error("Not on tap") }, screenshot = { error("Not on tap") },
                unavailable = missing, attachment = { error("Not on tap") }, video = { error("Not on tap") }))
            val screenshot = if (missing.isEmpty()) "Desktop screenshot.png" else "shot.png"
            assertEquals(listOf("photo.png", screenshot, "one.png", "two.png", "demo.mp4", "file.pdf"), viewer.files.map { it.name })
            assertNotNull(viewer.files[4].video)
            assertEquals(3, viewer.index)
        }
    }

    @Test fun rejectedRepliesNeverBecomePreviews() {
        val image = UserImage("u", "id", "photo.png", "image/png")
        fun reply(message: String = "u", id: String = "id", mime: String = "image/png", data: String = pixel) =
            obj("type" to "message.image", "sessionId" to "s", "messageId" to message,
                "image" to obj("id" to id, "mime" to mime, "data" to data))
        assertTrue(image.bytes("s", reply()).isRasterImage())
        assertFailsWith<IllegalArgumentException> { image.bytes("other", reply()) }
        for (response in listOf(reply(message = "other"), reply(id = "other"), reply(mime = "image/svg+xml"),
            reply(data = "PHN2Zz48L3N2Zz4="), reply(data = "invalid!"))) {
            assertFailsWith<IllegalArgumentException> { image.bytes("s", response) }
        }
        assertFalse("<svg><script>alert()</script></svg>".encodeToByteArray().isRasterImage())
        val live = MobileState(Endpoints(), connected = true, session = obj("id" to "s"))
        assertFalse(live.copy(session = obj("id" to "s", "frozen" to true)).canPreviewWorkspaceFiles)
        assertFalse(live.copy(info = obj("active_implementation_id" to "impl")).canPreviewWorkspaceFiles)
        assertFalse(live.copy(connecting = true).canPreviewWorkspaceFiles)
    }
}
