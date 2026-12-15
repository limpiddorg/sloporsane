package org.limpidd.sos.mobile

internal const val VoiceSampleRate = 16_000
internal const val MaxRecordingSamples = VoiceSampleRate * 60

internal data class Transcript(val confirmed: String = "", val tentative: String = "") {
    val text get() = "$confirmed $tentative".trim()
}

// Native streaming keeps its encoder state. Feed only new samples, including
// any backlog during model loading, and flush even on an exact block boundary.
internal class NemotronStream(
    private val pcm: ShortArray,
    private val feed: suspend (audio: ShortArray, final: Boolean) -> String,
    private val show: (Transcript) -> Unit,
) {
    private var sent = 0
    private var text = ""

    suspend fun update(size: Int, final: Boolean = false): String {
        val block = VoiceSampleRate * 320 / 1000
        while (size - sent >= block) {
            val next = feed(pcm.copyOfRange(sent, sent + block), false).trim()
            sent += block
            if (next != text) {
                text = next
                show(Transcript(tentative = text))
            }
        }
        if (final) {
            text = feed(pcm.copyOfRange(sent, size), true).trim()
            show(Transcript(confirmed = text))
        }
        return text
    }
}
