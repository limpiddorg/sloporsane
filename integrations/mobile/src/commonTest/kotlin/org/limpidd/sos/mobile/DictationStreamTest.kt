package org.limpidd.sos.mobile

import kotlinx.coroutines.test.runTest
import kotlin.test.*

class DictationStreamTest {
    @Test fun nemotronFeedsOnlyNewSamplesAndReplacesThePreviewWithFinalText() = runTest {
        val pcm = ShortArray(16_000) { it.toShort() }
        val shown = mutableListOf<Transcript>()
        var sent = 0
        val stream = NemotronStream(pcm, { audio, final ->
            assertContentEquals(pcm.copyOfRange(sent, sent + audio.size), audio)
            sent += audio.size
            if (final) "Bonjour !" else "Bonjour"
        }, shown::add)
        stream.update(5_119)
        assertEquals(0, sent)
        stream.update(5_120)
        stream.update(5_120)
        assertEquals(5_120, sent)
        assertEquals("Bonjour !", stream.update(pcm.size, final = true))
        assertEquals(pcm.size, sent)
        assertEquals(listOf(Transcript(tentative = "Bonjour"), Transcript("Bonjour !")), shown)
    }

    @Test fun fiveMinuteRecordingPreviewsPastOneMinuteAndFlushesTheTailOnce() = runTest {
        assertEquals(300_000L, MaxRecordingMillis)
        assertEquals(4_800_000, MaxRecordingSamples)
        val pcm = ShortArray(MaxRecordingSamples) { it.toShort() }
        var sent = 0
        var finished = false
        val shown = mutableListOf<Transcript>()
        val stream = NemotronStream(pcm, { audio, final ->
            assertFalse(finished)
            assertEquals(if (final) 2_560 else 5_120, audio.size)
            assertContentEquals(pcm.copyOfRange(sent, sent + audio.size), audio)
            sent += audio.size
            finished = final
            when {
                final -> "last phrase"
                sent > 60 * VoiceSampleRate -> "still listening"
                else -> "first minute"
            }
        }, shown::add)

        stream.update(61 * VoiceSampleRate)
        assertEquals(Transcript(tentative = "still listening"), shown.last())
        stream.update(pcm.size)
        assertFalse(finished)
        assertEquals("last phrase", stream.update(pcm.size, final = true))
        assertEquals(pcm.size, sent)
        assertEquals(Transcript(confirmed = "last phrase"), shown.last())
    }

    @Test fun nemotronFlushesOnAnExactBoundary() = runTest {
        val calls = mutableListOf<Pair<Int, Boolean>>()
        val stream = NemotronStream(ShortArray(10_240), { audio, final -> calls += audio.size to final; "" }) {}
        stream.update(10_240, final = true)
        assertEquals(listOf(5_120 to false, 5_120 to false, 0 to true), calls)
    }
}
