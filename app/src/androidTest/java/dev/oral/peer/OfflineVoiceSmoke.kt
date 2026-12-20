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
                check(pieces in 1..2)
                timings += "TTS: ${SystemClock.elapsedRealtime() - start} ms, $pieces clips, $rate Hz, ${total * 500 / rate} ms audio"
                fun shortReply() = Channel<String>(1).apply { trySend("Hi, 你好!"); close() }
                val staged = ReplyAudioCapture()
                engine.synthesize(shortReply()) { pcm, sampleRate -> staged.append(pcm, sampleRate) }
                check(staged.complete(original = false, local = true)?.pcm?.isNotEmpty() == true)
                val many = Channel<String>(3).apply { repeat(3) { trySend("This is a longer sentence to leave more than one group for the preheat engine.") }; close() }
                var starts = 0
                val yielded = runCatching { engine.synthesize(many, { _, _ -> }) { ++starts <= 2 } }.exceptionOrNull()
                check(yielded is PreheatYielded) { "Expected preheat to yield before the next clip: $yielded" }
                timings += "Single mixed-language clip and next-clip priority gate OK"
                val dir = java.nio.file.Files.createTempDirectory(targetContext.cacheDir.toPath(), "preheat-smoke").toFile()
                try {
                    val queue = PreheatQueue(dir)
                    (1..8).forEach { queue.advance(PreheatTarget("smoke", "$it")) }
                    val reopened = PreheatQueue(dir)
                    for (i in 8 downTo 4) {
                        val target = PreheatTarget("smoke", "$i")
                        check(reopened.first() == target)
                        reopened.complete(target)
                    }
                    check(PreheatQueue(dir).first() == null)
                    timings += "Bounded preheat persistence and reopen OK"
                } finally { dir.deleteRecursively() }
                result.putString("stream", "\n${timings.joinToString("\n")}\n")
            }
            finish(Activity.RESULT_OK, result)
        } catch (t: Throwable) {
            result.putString("stream", "\nFAILED: ${t.stackTraceToString()}\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}
