package dev.oral.peer

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

internal const val PREHEAT_LIMIT = 5
internal class PreheatYielded : Exception()
internal data class PreheatTarget(val sessionId: String, val turnId: String)
internal data class PendingAudio(val target: PreheatTarget, val seq: Long = 0, val neighbor: Int? = null)

internal fun nearbyReplies(turns: List<Turn>, turnId: String): List<Turn> {
    val replies = turns.filter { it.role == "assistant" }
    val index = replies.indexOfFirst { it.id == turnId }
    if (index < 0) return emptyList()
    return listOf(-1, 1, -2, 2).mapNotNull { replies.getOrNull(index + it) }
}

internal data class PreheatPlan(val seq: Long = 0, val pending: List<PendingAudio> = emptyList()) {
    private fun ordered(latest: Long, items: List<PendingAudio>): PreheatPlan = PreheatPlan(latest,
        items.filter { it.neighbor != null || (it.seq > 0 && latest - it.seq < PREHEAT_LIMIT) }
            .sortedWith(compareBy<PendingAudio> { it.neighbor ?: Int.MAX_VALUE }.thenByDescending { it.seq })
            .take(PREHEAT_LIMIT),
    )

    // Every new assistant reply advances the window, even when it used cloud or already has audio.
    fun advance(target: PreheatTarget?): PreheatPlan {
        val next = seq + 1
        val items = if (target == null) pending else pending.filterNot { it.target == target } + PendingAudio(target, next)
        return ordered(next, items)
    }

    // Only the latest explicit review window gets priority. The clicked reply itself is foreground work.
    fun promote(clicked: PreheatTarget, neighbors: List<PreheatTarget>): PreheatPlan {
        val recent = pending.filterNot { it.target == clicked }.associateBy { it.target }.toMutableMap()
        recent.replaceAll { _, item -> item.copy(neighbor = null) }
        neighbors.filter { it != clicked && it.sessionId == clicked.sessionId }.distinct().take(4).forEachIndexed { rank, key ->
            recent[key] = PendingAudio(key, recent[key]?.seq ?: 0, rank)
        }
        return ordered(seq, recent.values.toList())
    }
}

internal class PreheatQueue(filesDir: File) {
    private val disk = AtomicFile(File(filesDir, "preheat.json"))
    private var state: PreheatPlan? = null

    private fun get(): PreheatPlan {
        state?.let { return it }
        val loaded = try {
            val obj = JSONObject(disk.readFully().toString(Charsets.UTF_8))
            val array = obj.getJSONArray("pending")
            PreheatPlan(obj.getLong("seq"), (0 until minOf(array.length(), PREHEAT_LIMIT)).map { index ->
                val item = array.getJSONObject(index)
                PendingAudio(PreheatTarget(item.getString("sessionId"), item.getString("turnId")),
                    item.getLong("seq"), item.optInt("neighbor", -1).takeIf { it in 0..3 })
            })
        } catch (_: FileNotFoundException) { PreheatPlan() }
          catch (_: org.json.JSONException) { PreheatPlan() }
        state = loaded
        return loaded
    }

    private fun update(next: PreheatPlan) {
        if (next == get()) return
        val items = JSONArray()
        next.pending.forEach {
            items.put(json("sessionId" to it.target.sessionId, "turnId" to it.target.turnId, "seq" to it.seq)
                .apply { it.neighbor?.let { rank -> put("neighbor", rank) } })
        }
        val encoded = json("seq" to next.seq, "pending" to items).toString().toByteArray(Charsets.UTF_8)
        state = next
        val out = disk.startWrite()
        try {
            out.write(encoded)
            disk.finishWrite(out)
        } catch (e: Exception) {
            disk.failWrite(out)
            throw e
        }
    }

    @Synchronized fun advance(target: PreheatTarget?) = update(get().advance(target))
    @Synchronized fun promote(clicked: PreheatTarget, neighbors: List<PreheatTarget>) = update(get().promote(clicked, neighbors))
    @Synchronized fun first(): PreheatTarget? = get().pending.firstOrNull()?.target
    @Synchronized fun complete(target: PreheatTarget) = update(get().let { plan ->
        plan.copy(pending = plan.pending.filterNot { it.target == target })
    })
}
