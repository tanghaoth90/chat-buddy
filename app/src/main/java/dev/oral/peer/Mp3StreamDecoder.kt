package dev.oral.peer

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import java.io.IOException

/**
 * Streaming MP3 -> PCM16 decoder backed by the platform MediaCodec. The cloud TTS service
 * emits MP3 frame chunks over WebSocket; every flush batch starts with its own ID3v2 tag,
 * which the platform software decoder rejects as corrupt input, so each tag is stripped via
 * [Mp3Framing] before bytes reach the codec. Feed chunks in arrival order and play/save the
 * returned little-endian PCM chunks exactly like the old uncompressed path. All calls must
 * be confined to one thread (the caller uses a single-threaded dispatcher).
 */
internal class Mp3StreamDecoder(private val sampleRate: Int = 16_000) {
    private val codec = MediaCodec.createDecoderByType(MIME)
    private val info = MediaCodec.BufferInfo()
    private var started = false
    private var frameIndex = 0L

    // A tag may (in theory) straddle a WebSocket chunk boundary; hold its unfinished bytes.
    private var pending = ByteArray(0)

    private fun startOnce() {
        if (started) return
        val format = MediaFormat().apply {
            setString(MediaFormat.KEY_MIME, MIME)
            setInteger(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
            setInteger(MediaFormat.KEY_CHANNEL_COUNT, 1)
        }
        codec.configure(format, null, null, 0)
        codec.start()
        started = true
    }

    fun feed(mpeg: ByteArray): List<ByteArray> {
        startOnce()
        val startsTag = pending.isEmpty() && mpeg.size >= 3 && Mp3Framing.isId3Header(mpeg, 0)
        val (playable, carried) = Mp3Framing.sanitize(mpeg, pending)
        pending = carried
        if (playable.isEmpty()) return emptyList()
        if (startsTag) Log.i("OralTTS", "Stripped ID3v2 tag before queuing MP3 frames")

        val pcm = mutableListOf<ByteArray>()
        var offset = 0
        // A WebSocket chunk can exceed the codec input buffer capacity; queue it in slices.
        while (offset < playable.size) {
            var input: Int
            var attempts = 0
            while (true) {
                input = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                if (input >= 0) break
                pcm += drain(waitForEndOfStream = false) // Free output buffers, then retry.
                if (++attempts > MAX_DRAIN_ATTEMPTS) throw IOException("MP3 decoder is not accepting input")
            }
            val buffer = codec.getInputBuffer(input) ?: throw IOException("MP3 decoder lost an input buffer")
            val length = minOf(buffer.capacity(), playable.size - offset)
            buffer.clear()
            buffer.put(playable, offset, length)
            codec.queueInputBuffer(input, 0, length, frameIndex * FRAME_DURATION_US, 0)
            offset += length
            pcm += drain(waitForEndOfStream = false)
        }
        frameIndex++
        return pcm
    }

    fun finish(): List<ByteArray> {
        if (!started) return emptyList()
        val pcm = drain(waitForEndOfStream = false).toMutableList()
        var attempts = 0
        while (true) {
            val input = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
            if (input >= 0) {
                codec.queueInputBuffer(input, 0, 0, frameIndex * FRAME_DURATION_US, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                break
            }
            if (++attempts > MAX_DRAIN_ATTEMPTS) throw IOException("MP3 decoder refused end-of-stream")
        }
        pcm += drain(waitForEndOfStream = true)
        codec.stop()
        codec.release()
        return pcm
    }

    private fun drain(waitForEndOfStream: Boolean): List<ByteArray> {
        val pcm = mutableListOf<ByteArray>()
        while (true) {
            val output = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
            when {
                output >= 0 -> {
                    val buffer = codec.getOutputBuffer(output) ?: continue
                    val chunk = ByteArray(info.size)
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    buffer.get(chunk) // MediaCodec PCM16 is already native little-endian, matching AudioTrack.
                    codec.releaseOutputBuffer(output, false)
                    if (info.size > 0) pcm.add(chunk)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return pcm
                }
                output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val rate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (rate != sampleRate) throw IOException("Unexpected MP3 decode rate $rate != $sampleRate")
                }
                !waitForEndOfStream -> return pcm // INFO_TRY_AGAIN_LATER: nothing else buffered right now.
            }
        }
    }

    private companion object {
        const val MIME = "audio/mpeg"
        const val DEQUEUE_TIMEOUT_US = 10_000L
        const val FRAME_DURATION_US = 26_122L // Dummy presentation timestamps; playback ignores them.
        const val MAX_DRAIN_ATTEMPTS = 100
    }
}

/**
 * Pure byte-level ID3v2 handling for TTS flush batches, kept free of Android APIs so it can
 * be unit tested on the JVM. Each batch begins with a 10-byte ID3v2 header whose size field
 * is a 28-bit synchsafe integer, followed by that many tag bytes and then MP3 frames.
 */
internal object Mp3Framing {
    private const val HEADER_SIZE = 10

    fun isId3Header(data: ByteArray, offset: Int): Boolean =
        offset + 2 < data.size &&
            data[offset] == 'I'.code.toByte() &&
            data[offset + 1] == 'D'.code.toByte() &&
            data[offset + 2] == '3'.code.toByte()

    /**
     * Combines [incoming] with any [carried]-over bytes from the previous chunk and returns
     * playable MP3 bytes plus the new carry (non-empty only while an ID3 tag is still
     * arriving). Non-ID3 chunks pass through untouched.
     */
    fun sanitize(incoming: ByteArray, carried: ByteArray): Pair<ByteArray, ByteArray> {
        val combined = if (carried.isEmpty()) incoming else carried + incoming
        if (!isId3Header(combined, 0)) return combined to ByteArray(0)
        if (combined.size < HEADER_SIZE) return ByteArray(0) to combined
        val tagSize = ((combined[6].toInt() and 0x7f) shl 21) or
            ((combined[7].toInt() and 0x7f) shl 14) or
            ((combined[8].toInt() and 0x7f) shl 7) or
            (combined[9].toInt() and 0x7f)
        val tagEnd = HEADER_SIZE + tagSize
        if (combined.size < tagEnd + 2) return ByteArray(0) to combined // Wait for the rest of the tag.
        return combined.copyOfRange(tagEnd, combined.size) to ByteArray(0)
    }
}
