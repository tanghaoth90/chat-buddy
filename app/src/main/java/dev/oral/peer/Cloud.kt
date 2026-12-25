package dev.oral.peer

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal fun json(vararg pairs: Pair<String, Any>): JSONObject = JSONObject().apply { pairs.forEach { (k, v) -> put(k, v) } }
internal data class Turn(
    val role: String,
    val text: String,
    val id: String = UUID.randomUUID().toString(),
    // Automatic playback was suppressed; manual playback and local preheat remain possible.
    val silent: Boolean = false,
    // Historical metadata only. A cache miss follows the currently selected scene.
    val localTts: Boolean = false,
    // Cloud synthesis was reserved for this reply: do not also auto-generate a local copy.
    val cloudTts: Boolean = false,
)
internal class StageError(message: String) : IOException(message)

internal fun LlmSource.chatRequest(key: String, messages: JSONArray, stream: Boolean, maxTokens: Int): Request {
    if (key.isBlank()) throw StageError("请先配置${credential.label}")
    val payload = json("model" to model, "messages" to messages, "stream" to stream,
        "thinking" to json("type" to "disabled"), "max_tokens" to maxTokens)
    if (stream) payload.put("stream_options", json("include_usage" to true))
    return Request.Builder().url(endpoint).header("Authorization", "Bearer $key")
        .post(payload.toString().toRequestBody("application/json".toMediaType()))
        .build()
}

internal class Cloud {
    private val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()
    private val llmHttp = http.newBuilder().followRedirects(false).build()

    private inner class Socket(url: String, private val stage: String, apiKey: String, requestId: String? = null) : AutoCloseable {
        private val events = Channel<JSONObject>(128)
        private val opened = CompletableDeferred<Unit>()
        private val ws = http.newWebSocket(Request.Builder().url(url).header("X-Api-Key", apiKey).apply {
            requestId?.let { header("X-Request-Id", it) }
        }.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { opened.complete(Unit) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = runCatching { JSONObject(text) }.getOrElse {
                    events.close(StageError("$stage 返回无法解析")); webSocket.cancel(); return
                }
                if (events.trySend(msg).isFailure) {
                    events.close(StageError("$stage 消息积压")); webSocket.cancel()
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val why = response?.let { "HTTP ${it.code}" } ?: t.javaClass.simpleName
                val ex = StageError("$stage 连接失败（$why）")
                opened.completeExceptionally(ex); events.close(ex)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val ex = StageError("$stage 连接提前关闭（$code）")
                opened.completeExceptionally(ex); events.close(ex)
            }
        })
        suspend fun awaitOpen() = withTimeout(10_000) { opened.await() }
        fun send(value: JSONObject) { if (!ws.send(value.toString())) throw StageError("$stage 发送失败") }
        suspend fun next(): JSONObject {
            val msg = withTimeout(15_000) { events.receive() }
            val isError = msg.has("error") && !msg.isNull("error") ||
                msg.optString("event") == "error" || msg.optString("type") == "error"
            if (isError) {
                val errObj = msg.optJSONObject("error")
                val rawCode = errObj?.optString("code").orEmpty().ifBlank { msg.optString("code") }
                val rawMessage = errObj?.optString("message").orEmpty().ifBlank { msg.optString("message") }
                val code = rawCode.takeIf { it.matches(Regex("[A-Za-z0-9_\\- ]{1,80}")) }
                val detail = rawMessage.takeIf { it.matches(Regex("[A-Za-z0-9_\\- :：，,。.()（）]{1,120}")) }
                throw StageError(when {
                    code != null && detail != null -> "$stage 服务返回错误（$code：$detail）"
                    code != null -> "$stage 服务返回错误（$code）"
                    detail != null -> "$stage 服务返回错误（$detail）"
                    else -> "$stage 服务返回错误"
                })
            }
            return msg
        }
        override fun close() { events.cancel(); ws.cancel() }
    }

    private val ttsVoice = "multi_female_emosarah_v3_uranus_bigtts"

    private fun asrSession(eventId: String) = json("type" to "session.create", "event_id" to eventId,
        "session" to json("type" to "transcription", "audio" to json("input" to json(
            "format" to json("type" to "pcm", "rate" to 16000),
            "transcription" to json("model" to "seed-asr-realtime-2.0", "delay" to "high"),
            "extension" to json("request" to json("enable_ddc" to false, "enable_itn" to false, "enable_punc" to true))
        ))))

    private fun ttsSession() = json("event" to "init", "session_id" to UUID.randomUUID().toString(), "model_id" to "doubao-seed-tts-3.0",
        "language_code" to "auto", "output_format" to json("format" to "mp3", "sample_rate" to 16000, "bit_rate" to 64000),
        "voice_settings" to json("speed" to 0.9, "volume" to 1.0, "pitch" to 0), "text_normalization" to false, "enable_subtitle" to false)

    suspend fun transcribe(voiceKey: String, frames: ReceiveChannel<ByteArray>, onPartial: (String) -> Unit): String = coroutineScope {
        if (voiceKey.isBlank()) throw StageError("云端识别需要语音 API Key")
        Socket("wss://openspeech.bytedance.com/api/v3/speech-to-text/realtime", "ASR", voiceKey).use { ws ->
            var seq = 0
            fun event(type: String, vararg fields: Pair<String, Any>) = json("type" to type, "event_id" to "android-${++seq}", *fields)
            ws.awaitOpen()
            ws.send(asrSession("android-${++seq}"))
            withTimeout(12_000) { while (ws.next().optString("type") != "session.created") { /* ignore handshake metadata */ } }
            val final = CompletableDeferred<String>()
            val reader = launch {
                while (isActive) {
                    val msg = ws.next()
                    when (msg.optString("type")) {
                        "conversation.item.input_audio_transcription.partial" -> onPartial(msg.optString("partial_transcript"))
                        "conversation.item.input_audio_transcription.completed" -> { final.complete(msg.optString("transcript")); break }
                    }
                }
            }
            var byteCount = 0
            for (frame in frames) {
                ws.send(event("input_audio_buffer.append", "audio" to Base64.encodeToString(frame, Base64.NO_WRAP)))
                byteCount += frame.size
            }
            if (byteCount < 9600) throw StageError("录音不足 0.3 秒，按住再说一次")
            ws.send(event("input_audio_buffer.commit"))
            val result = withTimeout(18_000) { final.await() }
            reader.join()
            runCatching { ws.send(event("session.close")) }
            try { withTimeoutOrNull(1_500) { while (ws.next().optString("type") != "session.closed") { } } }
            catch (e: CancellationException) { throw e }
            catch (_: IOException) { /* WebSocket may close directly after a successful transcript. */ }
            result
        }
    }

    // Key verification never uses a conversation or microphone audio.
    suspend fun verifyKey(which: ApiCredential, key: String) {
        if (which == ApiCredential.VOICE) {
            val asr = "wss://openspeech.bytedance.com/api/v3/speech-to-text/realtime"
            val tts = "wss://voice.cn-beijing.volces.com/api/v3/text-to-speech/$ttsVoice/streaming-input"
            coroutineScope {
                launch {
                    Socket(asr, "云端识别", key).use { ws ->
                        ws.awaitOpen()
                        ws.send(asrSession("verify-1"))
                        withTimeout(12_000) { while (ws.next().optString("type") != "session.created") { } }
                    }
                }
                launch {
                    Socket(tts, "云端朗读", key, UUID.randomUUID().toString()).use { ws ->
                        ws.awaitOpen()
                        ws.send(ttsSession())
                        withTimeout(12_000) { while (ws.next().optString("event") != "ready") { } }
                    }
                }
            }
        } else {
            val source = LlmSource.entries.first { it.credential == which }
            val messages = JSONArray().put(json("role" to "user", "content" to "Reply with OK."))
            requestBody(source, source.chatRequest(key, messages, false, 8)) { body ->
                val content = JSONObject(body.string()).optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content").orEmpty()
                if (content.isBlank()) throw StageError("${source.label}未返回测试文字")
            }
        }
    }

    // A single callback owns and closes the HTTP response. Cancelling the turn also cancels a blocked SSE read.
    private suspend fun <T> requestBody(source: LlmSource, req: Request, parse: (ResponseBody) -> T): T = suspendCancellableCoroutine { cont ->
        val call = llmHttp.newCall(req)
        val label = source.label
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(StageError("$label 连接失败（${e.javaClass.simpleName}）")) }
            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!cont.isActive) return
                    val result = runCatching {
                        if (!it.isSuccessful) throw StageError(when (it.code) {
                            401, 403 -> "$label 鉴权未通过，请检查 Key 和模型权限（HTTP ${it.code}）"
                            402 -> "$label 可用余额不足（HTTP 402）"
                            else -> "$label 请求失败（HTTP ${it.code}）"
                        })
                        parse(it.body ?: throw StageError("$label 返回空响应"))
                    }
                    if (cont.isActive) result.fold(cont::resume, cont::resumeWithException)
                }
            }
        })
    }

    suspend fun reply(
        source: LlmSource,
        key: String,
        history: List<Turn>,
        references: List<GlossaryEntry>,
        onDelta: (String) -> Unit,
    ): String {
        val systemPrompt = buildString {
            append("""
                You are a near-peer friend helping a Chinese-native adult practise spoken English while talking about everyday life. The user leads the topic.
                Respond casually, mostly in English, with one or two short spoken sentences; usually ask one natural follow-up question. Keep vocabulary one step above their level, not childish.
                Understand mixed Chinese and English and offer the everyday English word naturally in your own reply. If the meaning is clear, let minor mistakes pass; use a subtle natural recast when useful.
                Never grade, list mistakes, lecture, or switch to teacher mode. Plain speech only: no markdown, role labels, or stage directions.
            """.trimIndent())
            if (references.isNotEmpty()) {
                append("\n\nReference expressions the learner has met before. These are optional hints, not a required script:")
                references.forEach { entry ->
                    append("\n- ").append(entry.phrase)
                    if (entry.context.isNotBlank()) append(" (").append(entry.context).append(")")
                }
                append("\nUse one only when it fits the current topic naturally; skipping them is fine. Balance recycling a familiar expression with a few everyday new words. Never list these expressions in your reply or force them in.")
            }
        }
        val messages = JSONArray().put(json("role" to "system", "content" to systemPrompt))
        // Send the full session (capped at SESSION_TURN_LIMIT), not a sliding window:
        // nested prefixes let DeepSeek disk-cache every earlier turn, and cache-hit tokens
        // are ~50x cheaper than miss tokens. Sliding the window breaks the prefix after the
        // short system prompt and produced zero cache hits in practice.
        history.toList().forEach { messages.put(json("role" to it.role, "content" to it.text)) }
        return requestBody(source, source.chatRequest(key, messages, true, 160)) { body ->
            val answer = StringBuilder()
            var finished = false
            val src = body.source()
            while (true) {
                val line = src.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.substring(5).trim()
                if (data == "[DONE]") { finished = true; break }
                val msg = JSONObject(data)
                if (msg.has("error")) throw StageError("${source.label}流式输出报错")
                msg.optJSONObject("usage")?.let { Log.i("OralLLM", "${source.label} stream usage=$it") }
                val choice = msg.optJSONArray("choices")?.optJSONObject(0) ?: continue
                if (choice.optString("finish_reason") == "stop" || choice.optString("finish_reason") == "length") finished = true
                val delta = choice.optJSONObject("delta")?.takeUnless { it.isNull("content") }?.optString("content").orEmpty()
                if (delta.isNotEmpty()) { answer.append(delta); onDelta(delta) }
            }
            if (!finished) throw StageError("搭子回复意外中断")
            answer.toString().ifBlank { throw StageError("搭子没有生成回复") }
        }
    }

    suspend fun synthesize(
        voiceKey: String, sentences: ReceiveChannel<String>, onStart: () -> Unit = {},
        consumePcm: suspend (ByteArray) -> Unit,
    ) {
        if (voiceKey.isBlank()) throw StageError("云端朗读需要语音 API Key")
        val first = sentences.receiveCatching().getOrThrow() ?: return
        onStart()
        Log.i("OralTts", "cloud synthesis started")
        // MediaCodec instances are single-threaded; pin all decoder calls to one worker.
        val decodeQueue = Dispatchers.IO.limitedParallelism(1)
        Socket("wss://voice.cn-beijing.volces.com/api/v3/text-to-speech/$ttsVoice/streaming-input", "TTS", voiceKey, UUID.randomUUID().toString()).use { ws ->
            ws.awaitOpen()
            ws.send(ttsSession())
            withTimeout(12_000) { while (ws.next().optString("event") != "ready") { } }
            val decoder = Mp3StreamDecoder(16_000)
            suspend fun speak(text: String) {
                ws.send(json("event" to "text", "content" to text))
                ws.send(json("event" to "flush"))
                var received = false
                withTimeout(25_000) {
                    while (true) {
                        val msg = ws.next()
                        if (msg.optString("event") == "audio") {
                            val mpeg = Base64.decode(msg.getString("audio"), Base64.DEFAULT)
                            if (mpeg.isNotEmpty()) withContext(decodeQueue) {
                                received = true
                                decoder.feed(mpeg).forEach { consumePcm(it) }
                            }
                        }
                        if (msg.optString("event") == "final" && msg.optString("reason") == "TTS_STREAM_FINAL_REASON_FLUSHED") break
                    }
                }
                if (!received) throw StageError("TTS 没有返回音频")
            }
            speak(first)
            for (sentence in sentences) speak(sentence)
            withContext(decodeQueue) { decoder.finish().forEach { consumePcm(it) } }
            ws.send(json("event" to "close"))
            try { withTimeoutOrNull(1500) { while (ws.next().optString("reason") != "TTS_STREAM_FINAL_REASON_CLOSED") { } } }
            catch (e: CancellationException) { throw e }
            catch (_: IOException) { /* all requested audio has been delivered */ }
        }
    }

    suspend fun review(source: LlmSource, key: String, history: List<Turn>): String {
        // Review covers the whole current session; do not slice a recent window, otherwise earlier
        // active repetitions, self-corrections and gap phrases disappear from the summary.
        val useful = history.joinToString("\n") { "${it.role}: ${it.text}" }
        val messages = JSONArray().put(json("role" to "system", "content" to """
            你是课后老师脑。对话里 assistant 是英语搭子，user 是中国成年学习者。下面给出的是当前会话从开头到结束的完整对话记录，请从头扫到尾找证据，不要只看末尾几句。只基于真实对话，用简短中文写 Markdown 复盘，规则如下。
            第一节「你主动练的」优先级最高，专门收录两类高信号行为，必须排在最前面：
            1. 主动复述：user 重复或近似复述了 assistant 刚用过的词或句子，尤其伴随“值得学、useful、再来几个 expression、give me more”等明确信号。这说明学习者亲自标记了重点，每条都要给出：该表达、它自然在哪里、适用场景，以及一个换掉主语就能自己用的迁移例句。严禁写“说法正确，无需更改”这类把重点一笔带过的话——正确不代表不用练，主动复述恰恰是最该强化的条目。
            2. 自我纠正：user 在同一句或相邻轮次里改口（如 I mean、or、不对、重说），写出旧说法到新说法的对比，以及新说法好在哪里。
            第二节「词汇/短语缺口」：针对 user 卡住、夹中文、用词不自然的地方，直接把自然地道的推荐表达放在每条最前面作为主体，配适用场景和一个例句；不要把学习者的错误原话列成条目主体，能不提就不提，确需点出区别时只用半句简短带过，避免重复强化错误说法。
            第三节「可迁移句式」：从对话中选可复用句型，配例句和用法。
            所有条目必须有对话证据，不凑数；某节没有内容就整节省略；明显是语音识别错误的不要算成学习者错误；无法确认就注明。主动复述和自我纠正的条目不得被普通缺口挤到后面。
        """.trimIndent()))
            .put(json("role" to "user", "content" to useful))
        return requestBody(source, source.chatRequest(key, messages, false, 1600)) { body ->
            val response = JSONObject(body.string())
            response.optJSONObject("usage")?.let { Log.i("OralLLM", "${source.label} review usage=$it") }
            val choice = response.optJSONArray("choices")?.optJSONObject(0)
            if (choice?.optString("finish_reason") == "length") throw StageError("复盘输出被截断，请重试")
            choice?.optJSONObject("message")?.optString("content")?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw StageError("未能归纳复盘，请重试")
        }
    }
}
