package dev.oral.peer

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class GlossaryStoreTest {
    @get:Rule val files = TemporaryFolder()

    private fun store() = GlossaryStore(files.root)

    @Test fun readsLegacyEntriesAndSavesOnlySelectedText() {
        File(files.root, "glossary.json").writeText("""{"entries":[{"phrase":"drop off","context":"old context","sessionId":"s1"}]}""")
        val s = store()
        assertEquals(GlossaryResult.ADDED, s.add("I’ll   swing by later."))
        assertEquals(listOf("drop off", "I’ll swing by later."), store().all())
        assertFalse(File(files.root, "glossary.json").readText().contains("old context"))
    }

    @Test fun duplicateAndInvalidTextDoNotChangeTheStore() {
        val s = store()
        assertEquals(GlossaryResult.ADDED, s.add("Drop off."))
        assertEquals(GlossaryResult.DUPLICATE, s.add(" drop off! "))
        assertEquals(GlossaryResult.INVALID, s.add("..."))
        assertEquals(GlossaryResult.INVALID, s.add("a".repeat(GLOSSARY_EXPRESSION_LIMIT + 1)))
        assertEquals(listOf("Drop off."), s.all())
    }

    @Test fun independentConcurrentWritersKeepAllDistinctEntriesAndDeduplicate() {
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val work = (0 until 80).map { i ->
                pool.submit<GlossaryResult> {
                    start.await()
                    store().add("phrase ${i % 40}")
                }
            }
            start.countDown()
            assertEquals(40, work.count { it.get(15, TimeUnit.SECONDS) == GlossaryResult.ADDED })
            assertEquals((0 until 40).map { "phrase $it" }.toSet(), store().all().toSet())
        } finally { pool.shutdownNow() }
    }

    @Test fun unreadableDataIsNotSilentlyOverwritten() {
        val file = File(files.root, "glossary.json")
        file.writeText("{broken")
        assertTrue(runCatching { store().add("new expression") }.isFailure)
        assertEquals("{broken", file.readText())
    }

    @Test fun newSessionFreezesSampleAcrossAddsSavesAndReopen() {
        val glossary = store()
        val data = SessionStore(files.root, writeSession = { file, text -> file.writeText(text) })
        repeat(30) { glossary.add("expression number $it") }
        val sample = glossary.sample(random = Random(2))
        val first = data.create(sample)
        assertEquals(24, first.glossaryHints.size)
        glossary.add("new expression")
        data.save(first)
        assertEquals(sample, SessionStore(files.root).load(first.id).glossaryHints)
        assertNotEquals(sample, glossary.sample(random = Random(3)))
    }

    @Test fun legacySessionDoesNotDrawHintsFromNewAdditions() {
        val dir = files.newFolder("sessions")
        File(dir, "legacy.json").writeText("""{"id":"legacy","title":"old","createdAt":0,"updatedAt":0,"turns":[]}""")
        val glossary = store()
        assertTrue(glossary.sample().isEmpty())
        glossary.add("new expression")
        assertTrue(SessionStore(files.root).load("legacy").glossaryHints.isEmpty())
        assertEquals(listOf("new expression"), glossary.sample())
    }
}
