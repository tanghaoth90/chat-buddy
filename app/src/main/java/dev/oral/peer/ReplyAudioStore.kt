package dev.oral.peer

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

private const val CLIP_LIMIT = 3_200_000 // About 67 seconds at 24 kHz PCM16 mono.
private const val LEGACY_HEADER_BYTES = 13L // OPC1 + rate + length + original, before engine tagging
private const val HEADER_BYTES = 14L // Adds one engine byte: 0 cloud, 1 on-device
private const val PCM_MAGIC = 0x4f504331 // OPC1, legacy 13-byte header without engine byte
private const val PCM_MAGIC_V2 = 0x4f504332 // OPC2, 14-byte header with cloud/local engine byte
private val clipName = Regex("[0-9]{19}-[0-9a-f-]{36}\\.pcm")
private val uuidName = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private fun validPcm(rate: Int, size: Int) = rate in 8_000..48_000 && size in 2..CLIP_LIMIT && size % 2 == 0

// Cache bounds. Re-synthesis costs TTS quota, so clips are not aged out: only a generous
// total-size cap and an entry-count safety net evict the oldest clips. A 1-2 sentence
// PCM reply is roughly 0.3-0.5 MB, so 512 MB holds well over a thousand replies.
internal const val REPLY_CACHE_MAX_AGE_MS = Long.MAX_VALUE // Time-based eviction is available via tests/config but off by default.
internal const val REPLY_CACHE_MAX_ENTRIES = 1000
internal const val REPLY_CACHE_MAX_TOTAL_BYTES = 512L * 1024 * 1024

internal data class ReplyAudio(
    val rate: Int,
    val pcm: ByteArray,
    val original: Boolean = true,
    // true = synthesised on-device (Kokoro); false = cloud TTS. Legacy clips default to cloud.
    val local: Boolean = false,
)

// Tees playback into a bounded buffer. A mixed-rate or oversized stream is not cacheable.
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

    // Called only once the entire synthesis and playback finished successfully.
    fun complete(original: Boolean = true, local: Boolean = false): ReplyAudio? =
        samples?.takeIf { validPcm(rate, it.size()) }
            ?.let { ReplyAudio(rate, it.toByteArray(), original, local) }
}

internal class ReplyAudioStore(
    filesDir: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxAgeMs: Long = REPLY_CACHE_MAX_AGE_MS,
    private val maxEntries: Int = REPLY_CACHE_MAX_ENTRIES,
    private val maxTotalBytes: Long = REPLY_CACHE_MAX_TOTAL_BYTES,
) {
    private val folder = File(filesDir, "reply-audio")
    private val stage get() = File(folder, ".incoming")
    private fun slots() = folder.listFiles { file -> file.isFile && clipName.matches(file.name) }
        .orEmpty().sortedByDescending { it.name }
    private fun slot(id: String) = slots().firstOrNull { it.name.endsWith("-$id.pcm") }
    private fun timestamp(file: File) = file.name.substringBefore('-').toLongOrNull() ?: 0L

    // Drop clips older than the TTL, then excess entries, then the oldest clips until the
    // total size fits. Replaying never bumps recency, so eviction always follows real arrival.
    @Synchronized fun prune() {
        if (!folder.isDirectory) return
        val all = slots()
        val fresh = all.filter { now() - timestamp(it) < maxAgeMs }
        (all - fresh.toSet()).forEach { it.delete() }
        val byNewest = fresh.sortedByDescending(::timestamp)
        byNewest.drop(maxEntries).forEach { it.delete() }
        val kept = byNewest.take(maxEntries)
        var total = kept.sumOf { it.length() }
        for (file in kept.reversed()) {
            if (total <= maxTotalBytes) break
            total -= file.length()
            file.delete()
        }
    }

    // Record *new replies* only, even when synthesis is interrupted. Replaying an
    // earlier message never displaces a recent one or changes its recency.
    @Synchronized fun remember(id: String) {
        if (!uuidName.matches(id)) return
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Cannot prepare reply audio cache")
        val recent = slots()
        if (recent.any { it.name.endsWith("-$id.pcm") }) return
        val latest = recent.firstOrNull()?.name?.substringBefore('-')?.toLongOrNull() ?: 0L
        val next = maxOf(now(), latest + 1).toString().padStart(19, '0')
        if (File(folder, "$next-$id.pcm").createNewFile()) prune()
        stage.delete() // A crashed write can leave this one temp file behind.
    }

    @Synchronized fun read(id: String): ReplyAudio? {
        val file = slot(id) ?: return null
        if (file.length() !in (LEGACY_HEADER_BYTES + 2)..(HEADER_BYTES + CLIP_LIMIT)) return null
        return try {
            DataInputStream(file.inputStream().buffered()).use { input ->
                val magic = input.readInt()
                val rate = input.readInt()
                val length = input.readInt()
                val original = input.readBoolean()
                if (!validPcm(rate, length)) return null
                // OPC1 clips end here (13-byte header, all cloud-era); OPC2 adds one engine byte
                // and requires an exact size match so a truncated v2 clip cannot masquerade as v1.
                val local = when (magic) {
                    PCM_MAGIC -> {
                        if (file.length() != LEGACY_HEADER_BYTES + length) return null
                        false
                    }
                    PCM_MAGIC_V2 -> {
                        if (file.length() != HEADER_BYTES + length) return null
                        input.readBoolean()
                    }
                    else -> return null
                }
                ReplyAudio(rate, ByteArray(length).also(input::readFully), original, local)
            }
        } catch (_: IOException) { null }
    }

    @Synchronized fun save(id: String, clip: ReplyAudio) {
        if (!validPcm(clip.rate, clip.pcm.size)) return
        val file = slot(id) ?: return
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
        prune()
    }
}
