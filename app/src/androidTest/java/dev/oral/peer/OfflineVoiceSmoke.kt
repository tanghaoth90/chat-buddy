package dev.oral.peer

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File

/** Runs only from the separate debug test APK; never uses real conversations or API keys. */
class OfflineVoiceSmoke : Instrumentation() {
    private var installOnly: VoicePack? = null
    private var ttsOnly: Boolean = false

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        installOnly = arguments?.getString("install")?.let(VoicePack::valueOf)
        ttsOnly = arguments?.getString("ttsOnly") == "1"
        start()
    }

    override fun onStart() {
        val result = Bundle()
        val started = SystemClock.elapsedRealtime()
        try {
            val models = VoiceModels(targetContext.filesDir)
            val engine = OfflineVoice(models)
            runBlocking {
                val pack = installOnly
                if (pack != null) {
                    models.install(pack) { }
                    check(models.ready(pack))
                    result.putString("stream", "\n${pack.name} download/verify/install OK in ${SystemClock.elapsedRealtime() - started} ms\n")
                    return@runBlocking
                }
                val timings = mutableListOf<String>()
                if (!ttsOnly) for (i in 0..1) {
                    val start = SystemClock.elapsedRealtime()
                    val frames = Channel<ByteArray>(4)
                    val producer = launch {
                        File(targetContext.cacheDir, "offline-smoke-$i.pcm").inputStream().use { f ->
                            val buffer = ByteArray(3200)
                            while (true) {
                                val n = f.read(buffer)
                                if (n < 0) break
                                frames.send(buffer.copyOf(n))
                            }
                        }
                        frames.close()
                    }
                    var partials = 0
                    val text = engine.transcribe(frames) { partials++ }
                    producer.join()
                    val hasLatin = text.any { it in 'a'..'z' || it in 'A'..'Z' }
                    val hasHan = text.any { it in '\u4e00'..'\u9fff' }
                    check(text.isNotBlank() && partials > 0) { "Sample $i returned no transcript/partials" }
                    timings += "ASR[$i]: ${SystemClock.elapsedRealtime() - start} ms, partials=$partials, latin=$hasLatin, han=$hasHan; $text"
                }
                val start = SystemClock.elapsedRealtime()
                val sentences = Channel<String>(2).apply {
                    trySend("Hey, that's cool! What did you do today?"); trySend("I would love to hear about it."); close()
                }
                var pieces = 0
                var total = 0
                var rate = 0
                engine.synthesize(sentences) { pcm, sampleRate ->
                    check(sampleRate in 16_000..48_000 && pcm.size > sampleRate / 5 && pcm.any { it != 0.toByte() })
                    check(rate == 0 || sampleRate == rate)
                    rate = sampleRate
                    total += pcm.size
                    pieces++
                }
                check(pieces == 2)
                timings += "TTS: ${SystemClock.elapsedRealtime() - start} ms, $pieces sentences, $rate Hz, ${total * 500 / rate} ms audio"
                result.putString("stream", "\n${timings.joinToString("\n")}\n")
            }
            finish(Activity.RESULT_OK, result)
        } catch (t: Throwable) {
            result.putString("stream", "\nFAILED: ${t.stackTraceToString()}\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}
