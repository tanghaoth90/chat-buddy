package dev.oral.peer

import org.junit.Assert.*
import org.junit.Test

class FrameBufferTest {
    @Test fun replayReturnsIndependentCopiesOfEveryFrame() {
        val buffer = FrameBuffer(maxBytes = 100)
        val scratch = ByteArray(4)
        "abcd".toByteArray().forEachIndexed { i, c ->
            scratch[0] = c
            buffer.add(scratch)
            // Mutating the reused scratch buffer must not change what was buffered.
            scratch.fill(0)
            assertEquals(i + 1, buffer.frameCount())
        }
        val first = buffer.replay()
        assertEquals(4, first.size)
        assertEquals("abcd", String(first.map { it[0] }.toByteArray()))

        // Mutating a replayed frame must not corrupt the stored utterance or a second replay.
        first[0].fill(0)
        val second = buffer.replay()
        assertEquals('a'.code.toByte(), second[0][0])
    }

    @Test fun framesBeyondTheCapAreDroppedButEarlierAudioStaysIntact() {
        val buffer = FrameBuffer(maxBytes = 10)
        repeat(4) { n -> buffer.add(ByteArray(4) { (n + 1).toByte() }) }
        val replay = buffer.replay()
        assertEquals(2, replay.size)
        assertArrayEquals(ByteArray(4) { 1 }, replay[0])
        assertArrayEquals(ByteArray(4) { 2 }, replay[1])
    }

    @Test fun emptyAndZeroLengthFramesAreIgnored() {
        val buffer = FrameBuffer()
        buffer.add(ByteArray(0))
        assertEquals(0, buffer.frameCount())
        assertTrue(buffer.replay().isEmpty())
    }
}
