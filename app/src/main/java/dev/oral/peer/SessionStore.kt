package dev.oral.peer

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

// High enough that normal sessions keep a stable, nested prefix for server-side prompt caching.
// Eviction only trims the head in unusually long sessions, which breaks cache nesting by design.
internal const val SESSION_TURN_LIMIT = 400

internal data class SessionMeta(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val preview: String,
)

internal class ChatSession(
    var id: String,
    var title: String,
    var createdAt: Long,
    var updatedAt: Long,
    val turns: MutableList<Turn> = mutableListOf(),
    val glossaryHints: List<String> = emptyList(),
)

// One small JSON file per conversation. The prototype has few sessions, so scanning the
// directory keeps the model explicit and avoids bringing in a database dependency for the spike.
internal class SessionStore(dataDir: File, private val writeSession: (File, String) -> Unit = ::writeSessionAtomically) {
    private val dir = File(dataDir, "sessions").apply { mkdirs() }
    private val legacy = File(dataDir, "turns.json")
    private val timeLabel = SimpleDateFormat("MM-dd HH:mm", Locale.ROOT)

    private fun file(id: String) = File(dir, "$id.json")

    fun migrateLegacy() {
        val existing = dir.listFiles { _, name -> name.endsWith(".json") }
        if (!legacy.exists() || existing?.isNotEmpty() == true) return
        runCatching {
            val rows = JSONArray(legacy.readText())
            val turns = mutableListOf<Turn>()
            repeat(rows.length()) {
                val item = rows.getJSONObject(it)
                turns.add(readTurn(item, "legacy", it))
            }
            val now = System.currentTimeMillis()
            save(ChatSession(UUID.randomUUID().toString(), defaultTitle(turns, now), now, now, turns))
            legacy.renameTo(File(legacy.parentFile, "turns.migrated.json"))
        }
    }

    fun list(): List<SessionMeta> =
        dir.listFiles { _, name -> name.endsWith(".json") }
            ?.mapNotNull(::readMeta)
            ?.sortedByDescending { it.updatedAt }
            ?: emptyList()

    private fun readMeta(file: File): SessionMeta? = runCatching {
        val obj = JSONObject(file.readText())
        val turns = obj.optJSONArray("turns")
        val count = turns?.length() ?: 0
        val last = if (count > 0) turns?.optJSONObject(count - 1) else null
        val text = last?.optString("text").orEmpty().replace(Regex("\\s+"), " ").trim().take(140)
        SessionMeta(
            obj.getString("id"),
            obj.getString("title"),
            obj.getLong("createdAt"),
            obj.getLong("updatedAt"),
            if (text.isBlank()) "还没有消息" else "${if (last?.optString("role") == "user") "你" else "搭子"}：$text",
        )
    }.getOrNull()

    fun load(id: String): ChatSession {
        val obj = JSONObject(file(id).readText())
        val turns = mutableListOf<Turn>()
        val rows = obj.getJSONArray("turns")
        repeat(rows.length()) {
            val item = rows.getJSONObject(it)
            turns.add(readTurn(item, id, it))
        }
        return ChatSession(
            obj.getString("id"),
            obj.getString("title"),
            obj.getLong("createdAt"),
            obj.getLong("updatedAt"),
            turns,
            obj.optJSONArray("glossaryHints")?.let { hints -> List(hints.length()) { hints.getString(it) } }.orEmpty(),
        )
    }

    fun create(glossaryHints: List<String>): ChatSession {
        val now = System.currentTimeMillis()
        return ChatSession(UUID.randomUUID().toString(), "新会话 ${timeLabel.format(Date(now))}", now, now,
            glossaryHints = glossaryHints.toList()).also(::save)
    }

    fun save(session: ChatSession) {
        session.updatedAt = System.currentTimeMillis()
        val rows = JSONArray()
        session.turns.forEach {
            val row = json("role" to it.role, "text" to it.text, "id" to it.id)
            if (it.silent) row.put("silent", true)
            if (it.localTts) row.put("localTts", true)
            if (it.role == "assistant") row.put("cloudTts", it.cloudTts)
            rows.put(row)
        }
        val obj = json(
            "id" to session.id,
            "title" to session.title,
            "createdAt" to session.createdAt,
            "updatedAt" to session.updatedAt,
            "turns" to rows,
            "glossaryHints" to JSONArray(session.glossaryHints),
        )
        writeSession(file(session.id), obj.toString())
    }

    companion object {
        private fun writeSessionAtomically(path: File, text: String) {
            val file = AtomicFile(path)
            val out = file.startWrite()
            try {
                out.write(text.toByteArray(Charsets.UTF_8))
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
        }

        internal fun readTurn(row: JSONObject, sessionId: String, index: Int): Turn {
            val role = row.getString("role")
            val text = row.getString("text")
            val id = row.optString("id").takeIf { it.isNotBlank() && !row.isNull("id") }
                ?: UUID.nameUUIDFromBytes("$sessionId\u0000$index\u0000$role\u0000$text".toByteArray(Charsets.UTF_8)).toString()
            return Turn(
                role, text, id,
                row.optBoolean("silent", false),
                row.optBoolean("localTts", false),
                row.optBoolean("cloudTts", role == "assistant" && !row.optBoolean("silent", false) && !row.optBoolean("localTts", false)),
            )
        }

        fun defaultTitle(turns: List<Turn>, now: Long): String {
            val firstUser = turns.firstOrNull { it.role == "user" }?.text?.replace('\n', ' ')?.trim()
            if (!firstUser.isNullOrBlank()) return firstUser.take(18)
            return "新会话 ${SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(Date(now))}"
        }
    }
}
