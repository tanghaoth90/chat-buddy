package dev.oral.peer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioProgressTest {
    @Test
    fun estimatesMixedChineseAndEnglishSpeechDuration() {
        val seconds = AudioProgress.estimatedSpeechSeconds("我们先聊 daily routine，然后再说英文。")
        assertTrue(seconds > 2.0)
        assertTrue(seconds < 8.0)
    }

    @Test
    fun progressIsBoundedBeforeSynthesisCompletes() {
        assertEquals(0f, AudioProgress.fraction("Hello there.", 0, 16_000), 0.0001f)
        val text = "This is a reasonably long spoken reply with several words in it."
        val early = AudioProgress.fraction(text, 16_000, 16_000) // 0.5s of PCM
        assertTrue(early in 0.03f..0.97f)
        assertEquals(0.97f, AudioProgress.fraction(text, 3_200_000, 16_000), 0.0001f)
    }

    @Test
    fun decodedAudioSourceOverridesHistoricalCloudFlagForBubbleColor() {
        val staleLocal = Turn("assistant", "Hi", cloudTts = true)
        assertFalse(showsCloudBubble(staleLocal, actualLocalAudio = true))
        val actualCloud = Turn("assistant", "Hi", cloudTts = false)
        assertTrue(showsCloudBubble(actualCloud, actualLocalAudio = false))
        assertTrue(showsCloudBubble(Turn("assistant", "Hi", cloudTts = true)))
        assertFalse(showsCloudBubble(Turn("user", "Hi", cloudTts = true)))
    }
}
