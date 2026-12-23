package org.limpidd.sos.mobile

import android.graphics.BitmapFactory
import android.util.Base64
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.view.descendants
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class AndroidVideoTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun chunk(data: ByteArray, size: Int = data.size) = obj("type" to "workspace.file_chunk",
        "device" to 1, "inode" to 2, "mtime" to 123, "size" to size, "data" to Base64.encodeToString(data, Base64.NO_WRAP))

    @Test fun seeksAndCancelsOutstandingNativeReads() = runBlocking {
        val pending = CompletableDeferred<Unit>()
        val video = WorkspaceVideo.open("test.mp4") { offset ->
            when (offset) {
                0 -> chunk(byteArrayOf(1, 2), 100)
                99 -> chunk(byteArrayOf(3), 100)
                20 -> { pending.complete(Unit); awaitCancellation() }
                else -> error("Unexpected position")
            }
        }
        val input = VideoDataSource(video)
        val buffer = ByteArray(3)
        assertEquals(1, input.readAt(99, buffer, 1, 2))
        assertEquals(1, input.readAt(0, buffer, 0, 1))
        assertArrayEquals(byteArrayOf(1, 3, 0), buffer)
        assertEquals(-1, input.readAt(100, buffer, 0, 1))
        val read = async(Dispatchers.IO) { runCatching { input.readAt(20, buffer, 0, 2) } }
        try { withTimeout(5_000) { pending.await() } } finally { input.close() }
        assertTrue(withTimeout(5_000) { read.await() }.exceptionOrNull() is IOException)
    }

    @Test fun extractsFrameAndDurationFromWorkspaceMp4() = runBlocking {
        val video = WorkspaceVideo.open("test.mp4", thumbnail = true) { chunk(Base64.decode(Mp4, Base64.DEFAULT)) }
        val poster = videoThumbnail(video)
        assertEquals(2_000L, poster.durationMs)
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(poster.bytes, 0, poster.bytes.size))
        assertTrue(bitmap.width in 1..320 && bitmap.height in 1..320)
    }

    @Test fun validationOutputPlaysWorkspaceMp4AndReleasesItOnClose() {
        val context = ValidationContext("Check", emptyList(), FlowContextOutput("Build", "[Demo](artifacts/demo.mp4)", "success"))
        val files = ConversationFiles(workspace = { path, offset ->
            assertEquals("artifacts/demo.mp4", path)
            assertEquals(0, offset)
            chunk(Base64.decode(Mp4, Base64.DEFAULT))
        }, attachment = { error("Not an attachment") })
        val markdown = MarkdownCache()
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme { ValidationHistory(context, markdown) { files } }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("0:02").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Demo").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Mute").fetchSemanticsNodes().isNotEmpty() }
        // The file viewer is a dialog with its own view hierarchy.
        val root = compose.onNodeWithText("Mute").fetchSemanticsNode().root as ViewGroup
        val view = compose.runOnIdle { root.descendants.filterIsInstance<PlayerView>().single() }
        compose.runOnIdle { view.player!!.play() }
        compose.waitUntil(10_000) { compose.runOnIdle { (view.player?.currentPosition ?: 0L) > 0L } }
        compose.onNodeWithContentDescription("Close file viewer").performClick()
        compose.runOnIdle { assertNull(view.player) }
        compose.onNodeWithText("Model Output").assertIsDisplayed()
    }

    @Test fun unsupportedVideoReportsAnError() {
        val video = runBlocking { WorkspaceVideo.open("broken.mp4") { chunk("Not a video".toByteArray()) } }
        val error = mutableStateOf("")
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme { VideoPlayer(video) { error.value = it } }
            }
        }
        compose.waitUntil(10_000) { error.value.isNotEmpty() }
        assertTrue(error.value, error.value.contains("unsupported"))
    }

    @Test fun webmUsesTheNativePlayerAndReleasesItOnClose() {
        val video = runBlocking { WorkspaceVideo.open("test.webm") { chunk(Base64.decode(Webm, Base64.DEFAULT)) } }
        val open = mutableStateOf(true)
        val error = mutableStateOf("")
        compose.runOnIdle {
            compose.activity.setContent {
                SosTheme { if (open.value) VideoPlayer(video) { error.value = it } }
            }
        }
        compose.waitForIdle()
        val view = compose.runOnIdle {
            (compose.activity.window.decorView as ViewGroup).descendants.filterIsInstance<PlayerView>().single()
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle { view.player?.playbackState == Player.STATE_READY || error.value.isNotEmpty() }
        }
        compose.runOnIdle {
            assertEquals("", error.value)
            assertEquals(10_000L, view.player!!.seekForwardIncrement)
        }
        compose.onNodeWithText("Mute").performClick()
        compose.onNodeWithText("Unmute").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(0f, view.player!!.volume, 0f)
            open.value = false
        }
        compose.runOnIdle { assertNull(view.player) }
    }

    // Two seconds of solid red, generated locally with FFmpeg (64x64, 1 fps, H.264 and VP8).
    private val Mp4 = """
AAAAIGZ0eXBpc29tAAACAGlzb21pc28yYXZjMW1wNDEAAAAIZnJlZQAAADZtZGF0AAAAIGWIhAW8RigADDXHAAE6GOAANg0n
JyddddddddddddeAAAAABkGaOAr4RgAAAwdtb292AAAAbG12aGQAAAAAAAAAAAAAAAAAAAPoAAAH0AABAAABAAAAAAAAAAAA
AAAAAQAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAACAAACVnRy
YWsAAABcdGtoZAAAAAMAAAAAAAAAAAAAAAEAAAAAAAAH0AAAAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAEAAAAA
AAAAAAAAAAAAAEAAAAAAQAAAAEAAAAAAACRlZHRzAAAAHGVsc3QAAAAAAAAAAQAAB9AAAAAAAAEAAAAAAc5tZGlhAAAAIG1k
aGQAAAAAAAAAAAAAAAAAAEAAAACAAFXEAAAAAAAtaGRscgAAAAAAAAAAdmlkZQAAAAAAAAAAAAAAAFZpZGVvSGFuZGxlcgAA
AAF5bWluZgAAABR2bWhkAAAAAQAAAAAAAAAAAAAAJGRpbmYAAAAcZHJlZgAAAAAAAAABAAAADHVybCAAAAABAAABOXN0YmwA
AAC5c3RzZAAAAAAAAAABAAAAqWF2YzEAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAAAQABAAEgAAABIAAAAAAAAAAEMTGF2YyBs
aWJ4MjY0AAAAAAAAAAAAAAAAAAAAAAAAAAAY//8AAAAvYXZjQwFCwAr/4QAXZ0LACtkEJsBEAAADAAQAAAMACDxImSABAAVo
y4PLIAAAABBwYXNwAAAAAQAAAAEAAAAUYnRydAAAAAAAAAC4AAAAuAAAABhzdHRzAAAAAAAAAAEAAAACAABAAAAAABRzdHNz
AAAAAAAAAAEAAAABAAAAHHN0c2MAAAAAAAAAAQAAAAEAAAACAAAAAQAAABxzdHN6AAAAAAAAAAAAAAACAAAAJAAAAAoAAAAU
c3RjbwAAAAAAAAABAAAAMAAAAD11ZHRhAAAANW1ldGEAAAAAAAAAIWhkbHIAAAAAAAAAAG1kaXJhcHBsAAAAAAAAAAAAAAAA
CGlsc3Q=
"""
    private val Webm = """
GkXfo59ChoEBQveBAULygQRC84EIQoKEd2VibUKHgQJChYECGFOAZwEAAAAAAAH8EU2bdLpNu4tTq4QVSalmU6yBoU27i1Or
hBZUrmtTrIHGTbuMU6uEElTDZ1OsggEMTbuMU6uEHFO7a1OsggHm7AEAAAAAAABZAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAVSalmoCrX
sYMPQkBNgIRMYXZmV0GETGF2ZkSJiECfQAAAAAAAFlSua8GuAQAAAAAAADjXgQFzxYgAAAAAAAAAAZyBACK1nIN1bmSIgQCG
hVZfVlA4g4EBI+ODhDuaygDgibCBQLqBQJqBAhJUw2fQc3PNY8CLY8WIAAAAAAAAAAFnyJhFo4dFTkNPREVSRIeLTGF2YyBs
aWJ2cHhnyKFFo4hEVVJBVElPTkSHkzAwOjAwOjAyLjAwMDAwMDAwMAAfQ7Z1QH/ngQCjxIEAAIDQAwCdASpAAEAAAEcIhYWI
mYSIAgICdaoD+AP6AgcaT8gtSEwBVjAA/v1u8//kb+PnRv/I4//8Sp7jieP//EaAo7SBA+gAcQIABRCsABgMUUqS25RwEPuo
W9UVAP7tTd/xpjz8D0A73/9b+S/t/Jf3AfzD1qAAHFO7a5G7j7OBALeK94EB8YIBYfCBAw==
"""
}
