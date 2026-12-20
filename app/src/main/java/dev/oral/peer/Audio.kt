package dev.oral.peer

import android.annotation.SuppressLint
import android.media.*
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

private const val RATE = 16000
private const val FRAME_SIZE = 3200 // 100 ms, signed little-endian PCM16 mono
private const val MAX_BUFFER_BYTES = 1_920_000L // 60 s of mono PCM16, kept for recognition retries

// Pure-JVM ring of the captured utterance so a failed cloud recognition can be replayed without
// asking the user to speak again. Frames are copied: the recorder reuses one scratch buffer.
internal class FrameBuffer(private val maxBytes: Long = MAX_BUFFER_BYTES) {
    private val frames = mutableListOf<ByteArray>()
    private var total = 0L

    @Synchronized fun add(frame: ByteArray, length: Int = frame.size) {
        if (length <= 0) return
        if (total + length <= maxBytes) {
            frames.add(frame.copyOf(length))
            total += length.toLong()
        }
    }

    @Synchronized fun replay(): List<ByteArray> = frames.map { it.copyOf() }
    @Synchronized fun frameCount(): Int = frames.size
    @Synchronized fun bufferedBytes(): Long = total
}

internal class Mic {
    val frames = Channel<ByteArray>(120) // at most 12 s of queued audio during ASR handshake
    private val buffer = FrameBuffer()
    @Volatile private var releasingAt = Long.MAX_VALUE

    // A fresh, already-closed channel over the buffered utterance for retrying recognition after
    // the live channel has been consumed.
    fun replay(): Channel<ByteArray> = Channel<ByteArray>(Channel.UNLIMITED).apply {
        buffer.replay().forEach { trySend(it) }
        close()
    }
    fun bufferedBytes(): Long = buffer.bufferedBytes()

    fun releaseSoon() { releasingAt = SystemClock.elapsedRealtime() + 120 }

    @SuppressLint("MissingPermission") // Activity checks permission before creating a turn.
    suspend fun capture() = withContext(Dispatchers.IO) {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw StageError("此设备不支持 16 kHz 单声道录音")
        val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 2, FRAME_SIZE * 2))
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw StageError("麦克风初始化失败")
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw StageError("麦克风未开始录音")
            val buf = ByteArray(FRAME_SIZE)
            val end = SystemClock.elapsedRealtime() + 60_000
            while (isActive && SystemClock.elapsedRealtime() < minOf(releasingAt, end)) {
                val count = recorder.read(buf, 0, buf.size)
                if (count < 0) throw StageError("麦克风读取失败（$count）")
                if (count > 0) {
                    buffer.add(buf, count)
                    if (frames.trySend(buf.copyOf(count)).isFailure) throw StageError("ASR 建连太慢，录音缓冲区已满")
                }
            }
            ensureActive()
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
            frames.close()
        }
    }
}

// One track per reply; nonblocking writes allow the stop button to pause/flush it immediately.
internal class PcmSpeaker(private val sampleRate: Int = RATE) : AutoCloseable {
    private val lock = Any()
    private val track: AudioTrack
    private var stopped = false
    private var submitted = 0L
    // Non-blocking write returns 0 while the track buffer is full; every 8 ms poll spent waiting
    // is producer/underrun pressure and shows up as gaps at sentence boundaries.
    private var underrunPolls = 0
    private var underrunWaitMs = 0L

    init {
        val min = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw StageError("设备不支持 PCM 播放")
        // Half a second of PCM (16-bit mono => bytes per second is sampleRate*2): absorbs
        // producer jitter at sentence boundaries so a momentarily slow clip cannot underrun.
        val bufferBytes = maxOf(min, sampleRate)
        track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(bufferBytes).setTransferMode(AudioTrack.MODE_STREAM).build()
        Log.i("OralAudio", "PcmSpeaker rate=$sampleRate minBuffer=$min trackBuffer=$bufferBytes")
        if (track.state != AudioTrack.STATE_INITIALIZED) { track.release(); throw StageError("播放初始化失败") }
        try { track.play() } catch (e: Exception) { track.release(); throw e }
    }

    suspend fun write(pcm: ByteArray) {
        if (pcm.size % 2 != 0) throw StageError("收到非完整的 PCM 采样")
        var offset = 0
        while (offset < pcm.size) {
            currentCoroutineContext().ensureActive()
            val n = synchronized(lock) {
                if (stopped) throw CancellationException()
                track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                    .also { if (it > 0) submitted += it / 2 }
            }
            if (n < 0) throw StageError("音频播放写入失败（$n）")
            if (n == 0) { underrunPolls++; underrunWaitMs += 8; delay(8) } else offset += n
        }
    }

    suspend fun drain() {
        withTimeout(4_000) {
            while (synchronized(lock) { !stopped && Integer.toUnsignedLong(track.playbackHeadPosition) < submitted }) delay(20)
        }
    }

    override fun close() = synchronized(lock) {
        if (!stopped) {
            stopped = true
            Log.i("OralAudio", "close samples=$submitted underrunPolls=$underrunPolls " +
                "underrunWait=${underrunWaitMs}ms trackUnderruns=${runCatching { track.underrunCount }.getOrDefault(-1)}")
            runCatching { track.pause(); track.flush() }
            track.release()
        }
    }
}

internal class SentenceBuffer {
    private val remaining = StringBuilder()
    // Split only after the punctuation is followed by whitespace so decimals don't split in mid-number.
    private val boundary = Regex("[!?。！？]|\\.(?=\\s)")
    fun push(delta: String, emit: (String) -> Unit) {
        remaining.append(delta)
        while (true) {
            val match = boundary.find(remaining) ?: return
            val end = match.range.last + 1
            remaining.substring(0, end).trim().takeIf(String::isNotEmpty)?.let(emit)
            remaining.delete(0, end)
        }
    }
    fun finish(emit: (String) -> Unit) {
        remaining.toString().trim().takeIf(String::isNotEmpty)?.let(emit)
        remaining.clear()
    }
}
