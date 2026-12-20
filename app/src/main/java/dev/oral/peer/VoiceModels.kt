package dev.oral.peer

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal enum class VoicePack(val folder: String, val label: String, val size: String) {
    ASR("zipformer-zh-en-v1", "端侧识别", "约 198 MB"),
    TTS("kokoro-en-v1", "端侧朗读", "约 103 MB 下载 / 158 MB 安装"),
}

internal const val ASR_ENCODER = "encoder-epoch-99-avg-1.int8.onnx"
internal const val ASR_DECODER = "decoder-epoch-99-avg-1.int8.onnx"
internal const val ASR_JOINER = "joiner-epoch-99-avg-1.int8.onnx"

internal class VoiceModels(filesDir: File) {
    private val root = File(filesDir, "voice-models")
    private val installLock = Mutex()
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS).callTimeout(15, TimeUnit.MINUTES).build()

    private data class Asset(val name: String, val size: Long, val sha: String)
    private val asr = listOf(
        Asset(ASR_ENCODER, 181895032, "8fa764187a261844f859d7143ebaa563af5d10adfece4c18a8f414c88cba2a9b"),
        Asset(ASR_DECODER, 13091040, "1a70c593d71e53f023f5f55b0b4cfff5055abb786ee3992e5f63dc2e273cc4fa"),
        Asset(ASR_JOINER, 3228404, "1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0"),
        Asset("tokens.txt", 56317, "a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3"),
    )
    private val tts = Asset("model.tar.bz2", 103248205, "c9f0dd393615805b0bab050c340834d5e684e732aec91c0e860cd30e982c08bd")

    private fun filesReady(pack: VoicePack, dir: File): Boolean = when (pack) {
        VoicePack.ASR -> asr.all { File(dir, it.name).length() == it.size }
        VoicePack.TTS -> File(dir, "model.int8.onnx").length() == 134186977L && File(dir, "voices.bin").length() == 5755904L &&
            File(dir, "tokens.txt").length() == 1078L && File(dir, "espeak-ng-data/phontab").isFile
    }

    fun ready(pack: VoicePack): Boolean {
        val dir = File(root, pack.folder)
        return File(dir, ".ready").isFile && filesReady(pack, dir)
    }

    fun requireReady(pack: VoicePack): File {
        if (!ready(pack)) throw StageError("请先在「配置 → 语音引擎」准备${pack.label}模型")
        return File(root, pack.folder)
    }

    suspend fun install(pack: VoicePack, progress: (String) -> Unit) = installLock.withLock {
        withContext(Dispatchers.IO) {
            if (ready(pack)) return@withContext
            if (!root.mkdirs() && !root.isDirectory) throw StageError("无法创建语音模型目录")
            val needed = if (pack == VoicePack.ASR) 220_000_000L else 290_000_000L
            if (root.usableSpace < needed) throw StageError("手机空间不足，无法准备${pack.label}模型")
            val stage = File(root, ".${pack.folder}.download")
            stage.deleteRecursively()
            if (!stage.mkdir()) throw StageError("无法准备临时模型目录")
            try {
                if (pack == VoicePack.ASR) {
                    val base = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/"
                    var downloaded = 0L
                    val total = asr.sumOf { it.size }
                    for (asset in asr) {
                        download(base + asset.name + "?download=true", File(stage, asset.name), asset) {
                            progress("${pack.label}下载中 · ${(downloaded + it) * 100 / total}%")
                        }
                        downloaded += asset.size
                    }
                } else {
                    val archive = File(stage, tts.name)
                    download("https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-en-v0_19.tar.bz2", archive, tts) {
                        progress("${pack.label}下载中 · ${it * 100 / tts.size}%")
                    }
                    progress("正在解压端侧朗读模型…")
                    unpackTts(archive, stage)
                    archive.delete()
                }
                ensureActive()
                if (!filesReady(pack, stage)) throw StageError("模型文件不完整")
                File(stage, ".ready").writeText("verified\n")
                val target = File(root, pack.folder)
                if (target.exists() && !target.deleteRecursively()) throw StageError("无法替换不完整的模型")
                if (!stage.renameTo(target)) throw StageError("无法保存模型")
            } finally { stage.deleteRecursively() }
        }
    }

    private suspend fun download(url: String, dest: File, asset: Asset, progress: (Long) -> Unit) = coroutineScope {
        val call = http.newCall(Request.Builder().url(url).build())
        val abort = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { call.cancel() } }
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            call.execute().use { response ->
                if (!response.isSuccessful) throw StageError("模型下载失败（HTTP ${response.code}）")
                val body = response.body ?: throw StageError("模型下载返回空内容")
                var last = -1L
                body.byteStream().use { input -> dest.outputStream().buffered().use { out ->
                    copyBounded(input, out, asset.size, digest) {
                        val pct = it * 100 / asset.size
                        if (pct != last) { last = pct; progress(it) }
                    }
                } }
            }
            if (dest.length() != asset.size || digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } != asset.sha) {
                throw StageError("模型校验失败，请重试")
            }
        } finally { abort.cancel() }
    }

    private suspend fun unpackTts(archive: File, stage: File) {
        val prefix = "kokoro-int8-en-v0_19/"
        val rootPath = stage.canonicalPath + File.separator
        var total = 0L
        TarArchiveInputStream(BZip2CompressorInputStream(archive.inputStream().buffered())).use { tar ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val entry = tar.nextEntry ?: break
                if (entry.name == prefix || entry.name == prefix.dropLast(1)) continue
                if (!entry.name.startsWith(prefix)) throw StageError("模型归档目录不符合预期")
                val output = File(stage, entry.name.removePrefix(prefix))
                if (!output.canonicalPath.startsWith(rootPath) || entry.isSymbolicLink || entry.isLink) throw StageError("模型归档路径无效")
                if (entry.isDirectory) { output.mkdirs(); continue }
                if (!entry.isFile || entry.size < 0 || entry.size > 180_000_000L - total) throw StageError("模型归档大小或文件类型无效")
                total += entry.size
                output.parentFile?.mkdirs()
                output.outputStream().buffered().use { copyBounded(tar, it, entry.size) }
                if (output.length() != entry.size) throw StageError("模型归档未完整解压")
            }
        }
    }

    private suspend fun copyBounded(input: InputStream, out: OutputStream, limit: Long,
                                    digest: MessageDigest? = null, progress: (Long) -> Unit = {}) {
        val buffer = ByteArray(65536)
        var bytes = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buffer)
            if (n < 0) return
            bytes += n
            if (bytes > limit) throw StageError("模型文件超过预期大小")
            out.write(buffer, 0, n); digest?.update(buffer, 0, n); progress(bytes)
        }
    }
}
