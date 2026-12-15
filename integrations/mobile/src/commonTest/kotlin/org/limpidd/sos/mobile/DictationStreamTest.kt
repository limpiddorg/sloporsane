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

    @Test fun nemotronFlushesOnAnExactBoundary() = runTest {
        val calls = mutableListOf<Pair<Int, Boolean>>()
        val stream = NemotronStream(ShortArray(10_240), { audio, final -> calls += audio.size to final; "" }) {}
        stream.update(10_240, final = true)
        assertEquals(listOf(5_120 to false, 5_120 to false, 0 to true), calls)
    }
}
