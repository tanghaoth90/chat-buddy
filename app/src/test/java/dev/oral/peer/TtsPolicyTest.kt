package dev.oral.peer

import org.junit.Assert.*
import org.junit.Test

class TtsPolicyTest {
    @Test fun onlyUnmutedFluentSynthesizesInTheCloud() {
        assertEquals(SpeechRoute.CLOUD, TtsScene.FLUENT.route(false))
        assertEquals(SpeechRoute.LOCAL, TtsScene.DAILY.route(false))
        for (scene in TtsScene.entries) {
            assertEquals(SpeechRoute.SILENT, scene.route(true))
            assertEquals(SpeechRoute.LOCAL, scene.route(true, manual = true))
        }
        assertEquals(SpeechRoute.CLOUD, TtsScene.FLUENT.route(false, manual = true))
    }

    @Test fun migrationDoesNotTreatAnAbsentEnginePreferenceAsCloud() {
        assertEquals(TtsScene.DAILY, TtsScene.resolve(null, null))
        assertEquals(TtsScene.DAILY, TtsScene.resolve(null, true))
        assertEquals(TtsScene.FLUENT, TtsScene.resolve(null, false))
        assertEquals(TtsScene.DAILY, TtsScene.resolve("daily", false))
    }

    @Test fun preheatPausesBelowTwentyAndWhenInvisibleOrInPowerSaver() {
        assertTrue(canPreheat(true, true, false, 20))
        assertFalse(canPreheat(true, true, false, 19))
        assertFalse(canPreheat(true, true, true, 100))
        assertFalse(canPreheat(false, true, false, 90))
        assertFalse(canPreheat(true, false, false, 90))
    }

    private fun key(i: Int, session: String = "s") = PreheatTarget(session, "$i")
    private fun PreheatPlan.ids() = pending.map { it.target.turnId.toInt() }

    @Test fun onlyLatestFiveAssistantRepliesCanBeAutomaticallyQueued() {
        val initial = (1..8).fold(PreheatPlan()) { plan, i -> plan.advance(key(i)) }
        assertEquals(listOf(8, 7, 6, 5, 4), initial.ids())
        val withCloud = initial.advance(null).advance(null)
        assertEquals(listOf(8, 7, 6), withCloud.ids())
        assertTrue((1..5).fold(withCloud) { plan, _ -> plan.advance(null) }.pending.isEmpty())
    }

    @Test fun adjacentAssistantsArePrioritizedWithoutCrossingSessionsOrKeepingOlderReviewWindows() {
        val initial = (6..10).fold(PreheatPlan()) { plan, i -> plan.advance(key(i)) }
        val promoted = initial.promote(key(4), listOf(key(3), key(5), key(2), key(3), key(6), key(11, "other")))
        assertEquals(listOf(3, 5, 2, 6, 10), promoted.ids())
        assertEquals(listOf(12, 10), promoted.promote(key(6), listOf(key(12))).ids())
    }

    @Test fun neighborhoodCountsAssistantRepliesNotInterleavedUserMessages() {
        val turns = (1..8).flatMap { listOf(Turn("user", "ignored"), Turn("assistant", "中文可以", id = "$it")) }
        assertEquals(listOf("3", "5", "2", "6"), nearbyReplies(turns, "4").map { it.id })
        assertEquals(listOf("2", "3"), nearbyReplies(turns, "1").map { it.id })
    }
}
