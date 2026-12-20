package dev.oral.peer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Mp3FramingTest {

    private val frameHeader = byteArrayOf(0xFF.toByte(), 0xF3.toByte(), 0x88.toByte(), 0xC4.toByte())

    private fun synchsafe(value: Int): ByteArray = byteArrayOf(
        ((value shr 21) and 0x7f).toByte(),
        ((value shr 14) and 0x7f).toByte(),
        ((value shr 7) and 0x7f).toByte(),
        (value and 0x7f).toByte(),
    )

    private fun id3Tag(payloadSize: Int): ByteArray {
        val tag = ByteArray(10 + payloadSize)
        tag[0] = 'I'.code.toByte(); tag[1] = 'D'.code.toByte(); tag[2] = '3'.code.toByte()
        tag[3] = 0x04; tag[4] = 0x00; tag[5] = 0x00
        val size = synchsafe(payloadSize)
        System.arraycopy(size, 0, tag, 6, 4)
        for (i in 10 until tag.size) tag[i] = 0x11
        return tag
    }

    @Test
    fun stripsCompleteId3TagBeforeFrames() {
        val payload = ByteArray(35) { 0x11 }
        val chunk = id3Tag(35) + frameHeader + payload
        val (playable, carry) = Mp3Framing.sanitize(chunk, ByteArray(0))
        assertArrayEquals(frameHeader + payload, playable)
        assertEquals(0, carry.size)
    }

    @Test
    fun plainFrameChunksPassThrough() {
        val chunk = frameHeader + ByteArray(284)
        val (playable, carry) = Mp3Framing.sanitize(chunk, ByteArray(0))
        assertArrayEquals(chunk, playable)
        assertEquals(0, carry.size)
        assertFalse(Mp3Framing.isId3Header(chunk, 0))
    }

    @Test
    fun tagSplitAcrossChunksIsBufferedThenReleased() {
        val tag = id3Tag(35)
        val frames = frameHeader + ByteArray(100)
        val cut = 20 // Tag alone is 45 bytes; first chunk lands mid-tag.
        val first = tag.copyOfRange(0, cut)
        val second = tag.copyOfRange(cut, tag.size) + frames

        val (playable1, carry1) = Mp3Framing.sanitize(first, ByteArray(0))
        assertEquals(0, playable1.size)
        assertEquals(cut, carry1.size)

        val (playable2, carry2) = Mp3Framing.sanitize(second, carry1)
        assertArrayEquals(frames, playable2)
        assertEquals(0, carry2.size)
    }

    @Test
    fun repeatedBatchesEachLoseTheirOwnTag() {
        val frames1 = frameHeader + ByteArray(50)
        val frames2 = frameHeader + ByteArray(60)
        val batch1 = id3Tag(35) + frames1
        val batch2 = id3Tag(35) + frames2

        val (out1, carry1) = Mp3Framing.sanitize(batch1, ByteArray(0))
        assertArrayEquals(frames1, out1)
        assertTrue(carry1.isEmpty())
        val (out2, carry2) = Mp3Framing.sanitize(batch2, carry1)
        assertArrayEquals(frames2, out2)
        assertTrue(carry2.isEmpty())
    }
}
