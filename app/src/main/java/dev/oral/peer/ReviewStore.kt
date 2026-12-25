package dev.oral.peer

import android.util.AtomicFile
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class SavedReview(val body: String, val createdAt: Long)

internal class ReviewStore(dataDir: File) {
    private val dir = File(dataDir, "reviews")

    private fun timestamp() = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).apply { isLenient = false }

    fun latest(sessionId: String): SavedReview? {
        val name = Regex("review-(?:${Regex.escape(sessionId)}|${Regex.escape(sessionId.take(8))})-([0-9]{8}-[0-9]{6}-[0-9]{3})\\.md")
        return dir.listFiles().orEmpty().mapNotNull { file ->
            val stamp = name.matchEntire(file.name)?.groupValues?.get(1) ?: return@mapNotNull null
            stamp to file
        }.sortedByDescending { it.first }.firstNotNullOfOrNull { (stamp, file) ->
            runCatching {
                val text = reviewDisplayBody(file.readText().substringAfter("\n\n", ""))
                if (text.isBlank()) null else SavedReview(text, timestamp().parse(stamp)?.time ?: file.lastModified())
            }.getOrNull()
        }
    }

    fun save(sessionId: String, title: String, body: String): SavedReview {
        check(dir.isDirectory || dir.mkdirs()) { "Cannot create review directory" }
        val now = System.currentTimeMillis()
        val file = AtomicFile(File(dir, "review-$sessionId-${timestamp().format(Date(now))}.md"))
        val out = file.startWrite()
        try {
            out.write("# $title\n\n$body".toByteArray(Charsets.UTF_8))
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        return SavedReview(body, now)
    }
}
