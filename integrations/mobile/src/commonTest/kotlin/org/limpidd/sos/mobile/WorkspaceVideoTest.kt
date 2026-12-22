package org.limpidd.sos.mobile

import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.test.*

class WorkspaceVideoTest {
    private fun chunk(data: String, size: Int = 8, inode: Int = 1) = obj("type" to "workspace.file_chunk",
        "device" to 2, "inode" to inode, "mtime" to 123, "size" to size, "data" to Base64.encode(data.encodeToByteArray()))

    @Test fun onlyOrdinaryLiveWorkspaceVideoLinksBecomePosters() {
        val text = "Before **[Play *demo*](./out/demo%201.MP4)** after [](d/b.webm) [pdf](doc.pdf)"
        val rendered = inlineText(text) {}
        val videos = rendered.mediaRuns().map { assertNotNull(it.video) }
        assertEquals(listOf("Play demo", "b.webm"), videos.map { it.label })
        assertEquals(listOf("out/demo 1.MP4", "d/b.webm"), videos.map { it.link.tag })
        assertTrue(inlineText(text).mediaRuns().isEmpty())
        val invalid = "[external](https://site.test/a.mp4) [file](file:///a.mp4) [absolute](/a.webm) [encoded](%2e%2e/a.mp4) " +
            "[fragment](a.mp4#x) [query](a.webm?x) [unsupported](a.mov) ![image](a.mp4) `[code](x.webm)`"
        assertTrue(inlineText(invalid) {}.mediaRuns().isEmpty())
        assertTrue(MarkdownCache().workspaceLinks(invalid).isEmpty())
        val nested = "[![Demo](cover.png)](video.mp4) [![label](private.webm)](https://example.com)"
        assertEquals(listOf("video.mp4"), MarkdownCache().workspaceLinks(nested).map { it.path })
        assertNotNull(inlineText(nested) {}.mediaRuns().single().video)
        assertEquals("0:09", videoDuration(9_200))
        assertEquals("0:01", videoDuration(300))
        assertEquals("1:00", videoDuration(59_600))
    }

    @Test fun exactTurnPositionAndNoEagerFiles() = runTest {
        val text = "[a](out/a.mp4) ![photo](photo.jpg) [again](out/a.mp4) [last](b.webm)"
        val rows = project(listOf(textRecord("user", "user", "[none](a.mp4)"),
            obj("id" to "activity", "role" to "activity", "desktopImages" to listOf("shared")),
            textRecord("reply", "assistant", text), textRecord("other", "user", "next"),
            textRecord("later", "assistant", "[later](later.mp4)")))
        var tapped: WorkspaceLink? = null
        val runs = inlineText(text) { tapped = it }.mediaRuns()
        assertEquals(listOf("a", "photo", "again", "last"), runs.map { it.links.single().label })
        val link = assertNotNull(runs[2].video).link
        link.linkInteractionListener!!.onClick(link)
        val reads = mutableListOf<Pair<String, Int>>()
        val files = ConversationFiles({ path, offset -> reads.add(path to offset); chunk("abcd") }, { error("Attachment read") })
        val selection = assertNotNull(rows.turnSelection("reply:0", assertNotNull(tapped).offset, MarkdownCache(),
            workspace = { error("Full file read") }, screenshot = { error("Screenshot read") }, video = { files.video(it) }))
        assertEquals(3, selection.index)
        assertEquals(listOf("Desktop screenshot.png", "a.mp4", "photo.jpg", "a.mp4", "b.webm"), selection.files.map { it.name })
        assertTrue(reads.isEmpty())
        assertNull(selection.files[2].video)
        val video = assertNotNull(selection.files[selection.index].video).invoke()
        assertEquals("video/mp4", video.mime)
        assertEquals(listOf("out/a.mp4" to 0), reads)
    }

    @Test fun randomReadsReuseBlocksAndDownloadOnlyOnDemand() = runTest {
        val reads = mutableListOf<Int>()
        val video = WorkspaceVideo.open("out/demo.WEBM") { offset ->
            reads += offset
            chunk("abcdefgh".drop(offset).take(4))
        }
        assertEquals("video/webm", video.mime)
        assertEquals(8L, video.size)
        assertEquals("bc", video.read(1, 2).decodeToString())
        assertEquals("gh", video.read(6, Int.MAX_VALUE).decodeToString())
        assertEquals("h", video.read(7, 42).decodeToString())
        assertEquals("abcd", video.read(0, 100).decodeToString())
        assertTrue(video.read(8, 2).isEmpty())
        assertFailsWith<IllegalArgumentException> { video.read(-1, 4) }
        assertEquals(listOf(0, 6), reads)
        assertEquals("abcdefgh", video.download().decodeToString())
        assertEquals(listOf(0, 6, 4), reads)
    }

    @Test fun boundedPostersAndStableIdentityAcrossSeeks() = runTest {
        val reads = mutableListOf<Int>()
        val poster = WorkspaceVideo.open("v.mp4", thumbnail = true) { reads += it; chunk("a") }
        poster.read(7, 1)
        poster.read(4, 1)
        assertFailsWith<IllegalStateException> { poster.read(2, 1) }
        assertEquals(listOf(0, 7, 4), reads)
        val changed = WorkspaceVideo.open("v.mp4") { chunk("abcd", inode = it + 1) }
        assertFailsWith<IllegalArgumentException> { changed.read(4, 4) }
        assertFailsWith<IllegalArgumentException> { changed.download() }
        for (invalid in listOf(chunk("", 0), chunk("abc", 10_485_761), chunk("a", 0), chunk("", 5), emptyRecord)) {
            assertFailsWith<IllegalArgumentException> { WorkspaceVideo.open("v.mp4") { invalid } }
        }
    }

    @Test fun targetsFollowTheAttachedLiveWorkspaceOnly() {
        val state = MobileState(Endpoints(), connected = true, session = obj("id" to "s"), info = obj("workspace" to "/one"))
        val target = assertNotNull(state.workspaceTarget)
        for (blocked in listOf(state.copy(session = obj("id" to "s", "frozen" to true)), state.copy(connecting = true),
            state.copy(info = obj("active_implementation_id" to "i")), state.copy(info = obj("implementation_archive" to true)),
            state.copy(connected = false), state.copy(historyBusy = true))) assertNull(blocked.workspaceTarget)
        assertNotEquals(target, state.copy(info = obj("workspace" to "/two")).workspaceTarget)
        assertNotEquals(target, state.copy(session = obj("id" to "other")).workspaceTarget)
        assertNotEquals(target, state.copy(detailsEpoch = 5).workspaceTarget)
    }
}
