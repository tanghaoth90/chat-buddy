package dev.oral.peer

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GlossaryStoreTest {
    @get:Rule val files = TemporaryFolder()

    private fun store() = GlossaryStore(files.root)

    @Test fun addedEntrySurvivesReopen() {
        val s = store()
        assertTrue(s.add("drop off", "take someone to a place", "session-1"))
        val reopened = GlossaryStore(files.root)
        assertEquals(1, reopened.all().size)
        assertEquals("drop off", reopened.all().first().phrase)
        assertEquals("session-1", reopened.all().first().sessionId)
    }

    @Test fun duplicateIsIgnoredAndNormalizesCasePunctuation() {
        val s = store()
        assertTrue(s.add("Drop off.", "", "s1"))
        assertFalse(s.add("drop off", "", "s1"))
        assertTrue(s.contains("drop off!"))
        assertEquals(1, s.all().size)
    }

    @Test fun sampleIsStablePerSessionAndRespectsLimit() {
        val s = store()
        repeat(30) { s.add("expression number $it", "", "s$it") }
        val first = s.sample("session-A", limit = 10)
        val again = s.sample("session-A", limit = 10)
        val other = s.sample("session-B", limit = 10)
        assertEquals(10, first.size)
        assertEquals(first, again)
        assertNotEquals(first, other)
        assertEquals(first.toSet(), s.sample("session-A").take(10).toSet())
    }

    @Test fun emptyStoreReturnsNoSample() {
        assertTrue(store().sample("session-X").isEmpty())
    }
}
