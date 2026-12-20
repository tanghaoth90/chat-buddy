package dev.oral.peer

import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

internal enum class ApiCredential(val field: String, val label: String) {
    VOICE("voice", "云端语音 API Key"),
    ARK("ark", "方舟 API Key"),
    DEEPSEEK("deepseek", "DeepSeek API Key"),
}

internal enum class LlmSource(
    val label: String,
    val endpoint: String,
    val model: String,
    val credential: ApiCredential,
) {
    ARK("方舟", "https://ark.cn-beijing.volces.com/api/v3/chat/completions", "deepseek-v4-1-flash-261214", ApiCredential.ARK),
    DEEPSEEK("DeepSeek 官方", "https://api.deepseek.com/chat/completions", "deepseek-flash", ApiCredential.DEEPSEEK),
}

internal class ApiSettings(private val data: JSONObject = JSONObject()) {
    val source: LlmSource get() = LlmSource.entries.firstOrNull { it.name == data.optString("llmSource") } ?: LlmSource.ARK
    fun key(which: ApiCredential): String = (data.opt(which.field) as? String).orEmpty().trim()
    fun withKey(which: ApiCredential, value: String): ApiSettings {
        val key = value.trim()
        require(key.length in 16..1024 && key.all { it in '!'..'~' })
        return ApiSettings(copy().put(which.field, key))
    }
    fun withSource(value: LlmSource): ApiSettings {
        require(key(value.credential).isNotBlank())
        return ApiSettings(copy().put("llmSource", value.name))
    }
    private fun copy() = JSONObject(data.toString())
    fun encode(): ByteArray = data.toString().toByteArray(Charsets.UTF_8)
}

internal class ApiSettingsStore(dataDir: File) {
    private val file = AtomicFile(File(dataDir, "keys.json"))

    fun load(): ApiSettings = try {
        ApiSettings(JSONObject(file.readFully().toString(Charsets.UTF_8)))
    } catch (e: FileNotFoundException) {
        if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) throw e
        ApiSettings()
    }

    fun save(settings: ApiSettings) {
        val bytes = settings.encode()
        val out = file.startWrite()
        try {
            out.write(bytes)
            out.fd.sync()
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        if (!file.readFully().contentEquals(bytes)) throw java.io.IOException("Settings were not saved")
    }
}
