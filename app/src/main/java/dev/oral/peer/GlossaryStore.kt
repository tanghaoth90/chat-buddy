package dev.oral.peer

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.Locale
import kotlin.random.Random

// Store expressions only, not the evidence quotes or chat transcript used to select them.
internal class GlossaryStore(dataDir: File) {
    private val file = File(dataDir, "glossary.json")

    fun all(): List<String> = synchronized(lock) { load() }

    fun merge(expressions: List<String>): Int {
        val phrases = expressions.map { normalizeExpressionSpacing(it) }.filter {
            it.length <= GLOSSARY_EXPRESSION_LIMIT && it.any(Char::isLetterOrDigit)
        }
        if (phrases.isEmpty()) return 0
        return synchronized(lock) {
            val entries = load()
            val seen = entries.mapTo(mutableSetOf(), ::key)
            val added = phrases.filter { seen.add(key(it)) }
            if (added.isNotEmpty()) persist(entries + added)
            added.size
        }
    }

    fun sample(limit: Int = 24, random: Random = Random.Default): List<String> =
        all().distinctBy(::key).shuffled(random).take(limit)

    private fun key(text: String) = normalizeExpressionSpacing(text).replace('’', '\'').trimEnd('.', '!', '?')
        .trimEnd().lowercase(Locale.ROOT)

    private fun load(): List<String> {
        // Existing 0.10.4 entries have extra metadata; the only field we need is phrase.
        // Let unreadable or malformed files fail instead of treating them as an empty glossary.
        val payload = try {
            String(Files.readAllBytes(file.toPath()), Charsets.UTF_8)
        } catch (_: java.nio.file.NoSuchFileException) {
            return emptyList()
        }
        val arr = JSONObject(payload).getJSONArray("entries")
        return List(arr.length()) { arr.getJSONObject(it).getString("phrase") }
    }

    private fun persist(entries: List<String>) {
        val arr = JSONArray()
        entries.forEach { arr.put(JSONObject().put("phrase", it)) }
        val payload = JSONObject().put("entries", arr).toString().toByteArray(Charsets.UTF_8)
        val temp = File.createTempFile("glossary-", ".tmp", file.parentFile)
        try {
            temp.outputStream().use { out -> out.write(payload); out.fd.sync() }
            Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE)
        } finally { temp.delete() }
    }

    companion object {
        // One Android app process. Share the lock across activity/store instances as well as IO jobs.
        private val lock = Any()
    }
}
