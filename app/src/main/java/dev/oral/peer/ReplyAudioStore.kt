package dev.oral.peer

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

private const val CLIP_LIMIT = 3_200_000
private const val LEGACY_HEADER_BYTES = 13L
private const val HEADER_BYTES = 14L
private const val PCM_MAGIC = 0x4f504331
private const val PCM_MAGIC_V2 = 0x4f504332
private val uuidName = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val clipName = Regex("[0-9]{19}-(${uuidName.pattern})\\.pcm")
private fun validPcm(rate: Int, size: Int) = rate in 8_000..48_000 && size in 2..CLIP_LIMIT && size % 2 == 0

internal data class ReplyAudio(
    val rate: Int,
    val pcm: ByteArray,
    val original: Boolean = true,
    val local: Boolean = false,
)

internal class ReplyAudioCapture {
    private var samples: ByteArrayOutputStream? = ByteArrayOutputStream()
    private var rate = 0

    fun append(pcm: ByteArray, sampleRate: Int) {
        val output = samples ?: return
        if (pcm.isEmpty()) return
        if (!validPcm(sampleRate, pcm.size) || pcm.size > CLIP_LIMIT - output.size() || (rate != 0 && rate != sampleRate)) {
            samples = null
            return
        }
        rate = sampleRate
        output.write(pcm)
    }

    // Only publish complete audio. No cache entry for interrupted or oversized synthesis.
    fun complete(original: Boolean = true, local: Boolean = false): ReplyAudio? =
        samples?.takeIf { validPcm(rate, it.size()) }
            ?.let { ReplyAudio(rate, it.toByteArray(), original, local) }
}

internal data class AudioQuota(val entries: Int, val bytes: Long)

internal class ReplyAudioStore(
    filesDir: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val cloudQuota: AudioQuota = AudioQuota(600, 300L * 1024 * 1024),
    private val localQuota: AudioQuota = AudioQuota(400, 100L * 1024 * 1024),
) {
    private val folder = File(filesDir, "reply-audio")
    private val stage get() = File(folder, ".incoming")
    private var lastAccess = 0L
    private fun slots() = folder.listFiles { file -> file.isFile && clipName.matches(file.name) }.orEmpty()
    private fun slot(id: String) = if (!uuidName.matches(id)) null else slots().firstOrNull { it.name.endsWith("-$id.pcm") }

    private data class Header(val rate: Int, val length: Int, val original: Boolean, val local: Boolean)
    private fun header(file: File, input: DataInputStream): Header? {
        val magic = input.readInt()
        val rate = input.readInt()
        val length = input.readInt()
        val original = input.readBoolean()
        if (!validPcm(rate, length)) return null
        val local = when (magic) {
            PCM_MAGIC -> if (file.length() == LEGACY_HEADER_BYTES + length) false else return null
            PCM_MAGIC_V2 -> if (file.length() == HEADER_BYTES + length) input.readBoolean() else return null
            else -> return null
        }
        return Header(rate, length, original, local)
    }

    private fun inspect(file: File): Header? = try {
        if (file.length() < LEGACY_HEADER_BYTES + 2) null
        else DataInputStream(file.inputStream()).use { header(file, it) }
    } catch (_: IOException) { null }

    private fun touch(file: File) {
        if (lastAccess == 0L) lastAccess = slots().maxOfOrNull { it.lastModified() } ?: 0L
        lastAccess = maxOf(now(), lastAccess + 1)
        file.setLastModified(lastAccess)
    }

    // File mtime tracks accesses across launches; format and paths remain backward compatible.
    @Synchronized fun prune() {
        if (!folder.isDirectory) return
        stage.delete()
        val pools = slots().mapNotNull { file ->
            val info = inspect(file)
            if (info == null) { file.delete(); null } else file to info.local
        }.groupBy({ it.second }, { it.first })
        for ((local, files) in pools) {
            val quota = if (local) localQuota else cloudQuota
            val oldestFirst = files.sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
            var bytes = files.sumOf { it.length() }
            var count = files.size
            for (file in oldestFirst) {
                if (count <= quota.entries && bytes <= quota.bytes) break
                val size = file.length()
                if (file.delete()) { count--; bytes -= size }
            }
        }
    }

    @Synchronized fun contains(id: String): Boolean = slot(id)?.let(::inspect) != null

    // Header-only inspection: badge refresh never loads PCM or promotes LRU entries.
    @Synchronized fun cachedSources(ids: Set<String>): Map<String, CachedAudio> =
        if (ids.isEmpty()) emptyMap() else slots().mapNotNull { file ->
            val id = file.name.removeSuffix(".pcm").substringAfter('-')
            if (id !in ids) null else inspect(file)?.let { id to CachedAudio.fromLocal(it.local) }
        }.toMap()

    @Synchronized fun read(id: String): ReplyAudio? {
        val file = slot(id) ?: return null
        return try {
            DataInputStream(file.inputStream().buffered()).use { input ->
                val info = header(file, input) ?: return null
                ReplyAudio(info.rate, ByteArray(info.length).also(input::readFully), info.original, info.local)
                    .also { touch(file) }
            }
        } catch (_: IOException) { null }
    }

    @Synchronized fun save(id: String, clip: ReplyAudio) {
        if (!uuidName.matches(id) || !validPcm(clip.rate, clip.pcm.size)) return
        val quota = if (clip.local) localQuota else cloudQuota
        if (quota.entries < 1 || clip.pcm.size + HEADER_BYTES > quota.bytes) return
        val existing = slot(id)
        if (existing != null && inspect(existing) != null) return // First complete clip wins.
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Cannot prepare reply audio cache")
        val file = existing ?: File(folder, "${now().coerceAtLeast(0).toString().padStart(19, '0')}-$id.pcm")
        try {
            DataOutputStream(stage.outputStream().buffered()).use { output ->
                output.writeInt(PCM_MAGIC_V2)
                output.writeInt(clip.rate)
                output.writeInt(clip.pcm.size)
                output.writeBoolean(clip.original)
                output.writeBoolean(clip.local)
                output.write(clip.pcm)
            }
            if (!stage.renameTo(file)) throw IOException("Cannot publish reply audio")
        } finally { stage.delete() }
        touch(file)
        prune()
    }
}
