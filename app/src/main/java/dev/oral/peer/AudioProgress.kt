package dev.oral.peer

import kotlin.math.max

// Streaming TTS does not expose the total duration before synthesis finishes. The ring therefore
// uses a conservative speaking-rate estimate from the full reply text; it is UI feedback, not an
// exact progress percentage.
internal object AudioProgress {
    private val cjk = Regex("[\\u4e00-\\u9fff]")
    private val wordSeparator = Regex("[^A-Za-z0-9']+")
    private val pause = Regex("[,.!?;:，。！？；：、]")

    fun estimatedSpeechSeconds(text: String): Double {
        val cjkChars = cjk.findAll(text).count()
        val withoutCjk = text.replace(cjk, " ")
        val words = withoutCjk.split(wordSeparator).count { it.isNotBlank() }
        val pauses = pause.findAll(text).count()
        return cjkChars / 4.1 + words / 2.65 + pauses * 0.10
    }

    fun fraction(text: String, pcmBytes: Int, sampleRate: Int): Float {
        if (pcmBytes <= 0 || sampleRate <= 0) return 0f
        val seconds = estimatedSpeechSeconds(text).coerceAtLeast(0.35)
        val minimumBytes = (sampleRate * 2 * 0.35).toInt()
        val expectedBytes = max((seconds * sampleRate * 2).toInt(), minimumBytes)
        return (pcmBytes.toFloat() / expectedBytes).coerceIn(0.03f, 0.97f)
    }
}

internal fun showsCloudBubble(turn: Turn, actualLocalAudio: Boolean? = null): Boolean {
    if (turn.role != "assistant") return false
    // A decoded cache header is stronger evidence than the historical reservation flag.
    return actualLocalAudio?.let { !it } ?: turn.cloudTts
}
