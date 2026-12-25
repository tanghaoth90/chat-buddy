package dev.oral.peer

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Random
import java.util.UUID

internal data class GlossaryEntry(
    val id: String,
    val phrase: String,
    val context: String,
    val createdAt: Long,
    val sessionId: String?,
)

// User-approved expressions only (e.g. saved from a reply by long press). The app never
// auto-extracts words from raw chat; entries here are meant as optional hints in the next chat.
internal class GlossaryStore(dataDir: File) {
    private val file = File(dataDir, "glossary.json")
    private val maxStored = 200

    fun all(): List<GlossaryEntry> = load()

    // Returns false when the same expression is already saved or the text is blank.
    fun add(text: String, context: String, sessionId: String?): Boolean {
        val phrase = text.trim().replace(Regex("\\s+"), " ")
        if (phrase.isEmpty()) return false
        val entries = load().toMutableList()
        val normalized = normalize(phrase)
        if (entries.any { normalize(it.phrase) == normalized }) return false
        val now = System.currentTimeMillis()
        entries.add(
            GlossaryEntry(
                UUID.randomUUID().toString(),
                phrase.take(100),
                context.trim().take(240),
                now,
                sessionId,
            ),
        )
        persist(entries.sortedByDescending { it.createdAt }.take(maxStored))
        return true
    }

    fun contains(text: String): Boolean {
        val normalized = normalize(text)
        return load().any { normalize(it.phrase) == normalized }
    }

    // One fixed sample per session: the same session keeps the same set and order across
    // reloads; a new session reseeds. Keeping the list stable for the whole chat lets the
    // system-prompt prefix stay warm in the KV cache instead of drifting every turn.
    fun sample(sessionId: String, limit: Int = 24): List<GlossaryEntry> {
        val entries = load()
        if (entries.isEmpty()) return emptyList()
        val seed = UUID.nameUUIDFromBytes("glossary-$sessionId".toByteArray()).mostSignificantBits
        return entries.shuffled(Random(seed)).take(limit)
    }

    private fun normalize(text: String) =
        text.trim().lowercase().replace(Regex("[^a-z0-9'\\- ]"), "")

    private fun load(): List<GlossaryEntry> = runCatching {
        if (!file.exists()) return emptyList()
        val arr = JSONObject(file.readText()).optJSONArray("entries") ?: return emptyList()
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            GlossaryEntry(
                o.getString("id"),
                o.getString("phrase"),
                o.optString("context"),
                o.getLong("createdAt"),
                o.optString("sessionId").takeIf { it.isNotBlank() },
            )
        }.sortedByDescending { it.createdAt }
    }.getOrDefault(emptyList())

    private fun persist(entries: List<GlossaryEntry>) {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(JSONObject().apply {
                put("id", e.id)
                put("phrase", e.phrase)
                put("context", e.context)
                put("createdAt", e.createdAt)
                e.sessionId?.let { put("sessionId", it) }
            })
        }
        val payload = JSONObject().put("entries", arr).toString().toByteArray(Charsets.UTF_8)
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(payload)
        if (!tmp.renameTo(file)) {
            file.writeBytes(payload)
            tmp.delete()
        }
    }
}
