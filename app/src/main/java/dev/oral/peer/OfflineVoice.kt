package dev.oral.peer

import android.util.Log
import com.k2fsa.sherpa.onnx.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

/**
 * Sherpa's JNI looks up the specialized Function1 method invoke([F)Ljava/lang/Integer; directly.
 * A Kotlin lambda literal is desugared by D8 into a class that only keeps the erased
 * invoke(Object)Object bridge, which triggers NoSuchMethodError and aborts the process on the
 * first audio callback. A named class keeps the primitive-array override in the dex.
 */
private class TtsProgressCallback(private val job: Job) : (FloatArray) -> Int {
    override fun invoke(samples: FloatArray): Int = if (job.isActive) 1 else 0
}

internal class OfflineVoice(private val models: VoiceModels) {
    private val asrLock = Mutex()
    private val ttsLock = Mutex()
    private var tts: OfflineTts? = null
    private var ttsDir: String? = null

    // Each generate() call carries ~1.5s fixed overhead, so larger groups materially lower
    // aggregate RTF (measured 96-char clips ~0.98). First clip still renders alone for TTFB.
    private val ttsGroupChars = 180

    suspend fun transcribe(frames: ReceiveChannel<ByteArray>, partial: suspend (String) -> Unit): String =
        withContext(Dispatchers.Default) {
            asrLock.withLock {
                val dir = models.requireReady(VoicePack.ASR)
                val recognizer = OnlineRecognizer(config = OnlineRecognizerConfig(
                    modelConfig = OnlineModelConfig(
                        transducer = OnlineTransducerModelConfig(
                            File(dir, ASR_ENCODER).path, File(dir, ASR_DECODER).path, File(dir, ASR_JOINER).path,
                        ),
                        tokens = File(dir, "tokens.txt").path, numThreads = 2, modelType = "zipformer",
                    ),
                    enableEndpoint = false, // Holding the button, not a pause, decides when the turn ends.
                ))
                try {
                    val stream = recognizer.createStream()
                    try {
                        var count = 0
                        var previous = ""
                        fun decode() {
                            while (recognizer.isReady(stream)) {
                                ensureActive()
                                recognizer.decode(stream)
                            }
                        }
                        for (frame in frames) {
                            ensureActive()
                            val pcm = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val samples = FloatArray(pcm.remaining()) { pcm.get() / 32768f }
                            count += samples.size
                            stream.acceptWaveform(samples, 16_000)
                            decode()
                            val result = recognizer.getResult(stream).text.trim()
                            if (result.isNotEmpty() && result != previous) { previous = result; partial(result) }
                        }
                        if (count < 4_800) throw StageError("录音不足 0.3 秒，按住再说一次")
                        stream.acceptWaveform(FloatArray(8_000), 16_000)
                        stream.inputFinished()
                        decode()
                        recognizer.getResult(stream).text.trim()
                    } finally { stream.release() }
                } finally { recognizer.release() }
            }
        }

    suspend fun synthesize(sentences: ReceiveChannel<String>, pcm: suspend (ByteArray, Int) -> Unit) =
        synthesize(sentences, pcm, null)

    suspend fun synthesize(
        sentences: ReceiveChannel<String>,
        pcm: suspend (ByteArray, Int) -> Unit,
        mayPreheat: (suspend () -> Boolean)?,
    ): Unit = withContext(Dispatchers.Default) {
            val first = sentences.receiveCatching().getOrThrow() ?: return@withContext
            ttsLock.withLock {
                if (mayPreheat?.invoke() == false) throw PreheatYielded()
                val dir = models.requireReady(VoicePack.TTS).absolutePath
                val initStart = System.nanoTime()
                var handle = tts
                if (handle == null || ttsDir != dir) {
                    // The native handle supports repeated generate() calls and is expensive to
                    // build (model load ~1.1s), so keep it resident for the process lifetime.
                    handle?.release()
                    handle = OfflineTts(config = OfflineTtsConfig(model = OfflineTtsModelConfig(
                        kokoro = OfflineTtsKokoroModelConfig(model = File(dir, "model.int8.onnx").path,
                            voices = File(dir, "voices.bin").path, tokens = File(dir, "tokens.txt").path,
                            dataDir = File(dir, "espeak-ng-data").path, lang = "en-us"),
                        numThreads = 3, debug = false, provider = "cpu",
                    )))
                    tts = handle; ttsDir = dir
                    Log.i("OralTts", "native handle init=${(System.nanoTime() - initStart) / 1_000_000} ms " +
                        "rate=${handle.sampleRate()} threads=3 cores=${Runtime.getRuntime().availableProcessors()} provider=cpu")
                } else {
                    Log.i("OralTts", "native handle reused after ${(System.nanoTime() - initStart) / 1_000_000} ms")
                }
                // Pipeline: the producer keeps synthesising group N+1 on Default while the
                // consumer is still blocked playing group N through AudioTrack. The single
                // native handle is only touched by the producer and guarded by ttsLock.
                data class Clip(val bytes: ByteArray, val rate: Int)
                coroutineScope {
                    val clips = Channel<Clip>(capacity = 4)
                    val producer = launch {
                        val callback = TtsProgressCallback(coroutineContext[Job]!!)
                        var clipIndex = 0
                        try {
                            suspend fun render(text: String): Clip {
                                // Never cancel an already-running native clip solely for priority.
                                // Recheck before the next one so the interactive turn gets the lock.
                                if (mayPreheat?.invoke() == false) throw PreheatYielded()
                                val started = System.nanoTime()
                                val audio = handle.generateWithCallback(
                                    text, sid = 0, speed = 0.95f, callback,
                                )
                                val genMs = (System.nanoTime() - started) / 1_000_000
                                if (audio.samples.isEmpty()) throw StageError("端侧朗读没有生成音频（当前为英文音色）")
                                val audioMs = audio.samples.size * 1000L / audio.sampleRate
                                Log.i("OralTts", "clip #${clipIndex++} chars=${text.length} " +
                                    "gen=${genMs}ms audio=${audioMs}ms rtf=${"%.2f".format(genMs.toDouble() / audioMs)}")
                                val bytes = ByteBuffer.allocate(audio.samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                                for (sample in audio.samples) bytes.putShort((sample.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
                                return Clip(bytes.array(), audio.sampleRate)
                            }
                            // First clip: briefly wait for more text so a short reply isn't paid
                            // in two tiny calls (each generate() has ~1.5s fixed overhead, which
                            // causes multi-second silences after a one-word opener like "Sure").
                            // Cap the added first-audio wait at 350ms.
                            val firstGroup = StringBuilder(first)
                            withTimeoutOrNull(350) {
                                while (firstGroup.length < 60) {
                                    val extra = sentences.receiveCatching().getOrThrow() ?: break
                                    firstGroup.append(' ').append(extra)
                                }
                            }
                            clips.send(render(firstGroup.toString()))
                            while (true) {
                                val seed = sentences.receiveCatching().getOrNull() ?: break
                                val group = StringBuilder(seed)
                                // Drain sentences already buffered by the LLM stream to amortise
                                // the fixed per-call overhead into longer, more efficient clips.
                                while (group.length < ttsGroupChars) {
                                    val extra = sentences.tryReceive().getOrNull() ?: break
                                    group.append(' ').append(extra)
                                }
                                clips.send(render(group.toString()))
                            }
                        } finally {
                            clips.close()
                        }
                    }
                    for (clip in clips) {
                        ensureActive()
                        pcm(clip.bytes, clip.rate)
                    }
                    producer.join() // Surface any synthesis exception to the caller.
                }
            }
        }
}
