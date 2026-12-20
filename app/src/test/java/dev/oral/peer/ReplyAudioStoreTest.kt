package dev.oral.peer

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class ReplyAudioStoreTest {
    @get:Rule val files = TemporaryFolder()
    private fun id() = UUID.randomUUID().toString()
    private val bytes = byteArrayOf(1, 2, 3, 4)

    @Test fun savedOriginalSurvivesReopenWithItsSampleRate() {
        val store = ReplyAudioStore(files.root)
        val cloud = id(); val local = id()
        store.remember(cloud); store.save(cloud, ReplyAudio(16_000, bytes))
        store.remember(local); store.save(local, ReplyAudio(24_000, bytes.reversedArray()))
        val reopened = ReplyAudioStore(files.root)
        assertEquals(16_000, reopened.read(cloud)?.rate)
        assertEquals(24_000, reopened.read(local)?.rate)
        assertArrayEquals(bytes, reopened.read(cloud)?.pcm)
        assertArrayEquals(bytes.reversedArray(), reopened.read(local)?.pcm)
    }

    @Test fun newestTenRepliesIncludeInterruptedSlotsAndReadsDontChangeRecency() {
        val store = ReplyAudioStore(files.root, maxEntries = 10)
        val ids = List(11) { id() }
        ids.take(10).forEach { store.remember(it); store.save(it, ReplyAudio(16_000, bytes)) }
        assertNotNull(store.read(ids.first()))
        store.remember(ids.last()) // Interrupted: no complete clip.
        assertNull(store.read(ids.last()))
        assertNull(store.read(ids.first()))
        store.save(ids.first(), ReplyAudio(24_000, bytes)) // An old replay cannot displace a newer reply.
        assertNull(store.read(ids.first()))
        assertNotNull(store.read(ids[1]))
        store.save(ids.last(), ReplyAudio(24_000, bytes, original = false)) // A successful recent replay repairs a miss.
        assertEquals(24_000, store.read(ids.last())?.rate)
        assertEquals(false, store.read(ids.last())?.original)
        assertEquals(true, store.read(ids[1])?.original)
        assertEquals(10, File(files.root, "reply-audio").listFiles()!!.size)
    }

    @Test fun truncatedOrUnknownClipIsACacheMiss() {
        val store = ReplyAudioStore(files.root)
        val id = id()
        store.remember(id)
        store.save(id, ReplyAudio(16_000, bytes))
        val clip = File(files.root, "reply-audio").listFiles()!!.single()
        clip.writeBytes(clip.readBytes().dropLast(1).toByteArray())
        assertNull(store.read(id))
        assertNull(store.read(id()))
    }

    @Test fun captureKeepsOriginalPcmButRejectsIncompatibleOrOversizedClips() {
        val capture = ReplyAudioCapture()
        assertNull(capture.complete())
        capture.append(bytes, 24_000)
        capture.append(bytes, 24_000)
        assertArrayEquals(bytes + bytes, capture.complete()?.pcm)
        capture.append(bytes, 16_000)
        assertNull(capture.complete())
        val oversized = ReplyAudioCapture().apply { append(ByteArray(3_200_000), 24_000); append(bytes, 24_000) }
        assertNull(oversized.complete())
    }

    @Test fun clipsOlderThanTheTtlArePrunedOnTheNextWrite() {
        var tick = 1_000_000L
        val store = ReplyAudioStore(files.root, now = { tick }, maxAgeMs = 60_000)
        val old = id(); val fresh = id()
        store.remember(old); store.save(old, ReplyAudio(16_000, bytes))
        tick += 61_000
        store.remember(fresh); store.save(fresh, ReplyAudio(16_000, bytes))
        assertNull(store.read(old))
        assertNotNull(store.read(fresh))
    }

    @Test fun oldestClipsAreEvictedWhenTotalBytesExceedTheCap() {
        val store = ReplyAudioStore(files.root, maxAgeMs = Long.MAX_VALUE, maxTotalBytes = 40)
        val ids = List(3) { id() } // Each file is 14 header bytes + 4 PCM bytes = 18.
        ids.forEach { store.remember(it); store.save(it, ReplyAudio(16_000, bytes)) }
        assertNull(store.read(ids[0]))
        assertNotNull(store.read(ids[1]))
        assertNotNull(store.read(ids[2]))
    }

    @Test fun silentFlagIsPersistedAndDefaultsToFalse() {
        val legacy = JSONObject().put("role", "assistant").put("text", "Hi")
        assertFalse(SessionStore.readTurn(legacy, "s", 0).silent)
        val row = json("role" to "assistant", "text" to "Hi", "id" to id()).apply { put("silent", true) }
        assertTrue(SessionStore.readTurn(row, "s", 0).silent)
    }

    @Test fun localTtsFlagIsPersistedAndDefaultsToCloud() {
        val legacy = JSONObject().put("role", "assistant").put("text", "Hi")
        assertFalse(SessionStore.readTurn(legacy, "s", 0).localTts)
        val local = json("role" to "assistant", "text" to "Hi", "id" to id()).apply { put("localTts", true) }
        assertTrue(SessionStore.readTurn(local, "s", 0).localTts)
    }

    @Test fun clipEngineTagRoundTripsAndLegacyHeadersDefaultToCloud() {
        val store = ReplyAudioStore(files.root)
        val cloud = id(); val local = id()
        store.remember(cloud); store.save(cloud, ReplyAudio(16_000, bytes))
        store.remember(local); store.save(local, ReplyAudio(16_000, bytes, local = true))
        val reopened = ReplyAudioStore(files.root)
        assertFalse(reopened.read(cloud)!!.local)
        assertTrue(reopened.read(local)!!.local)

        // Hand-crafted v1 clip: 13-byte header without the engine byte reads as cloud-era.
        val legacyId = id()
        val legacyFile = File(files.root, "reply-audio/0000000000000000001-$legacyId.pcm")
        java.io.DataOutputStream(legacyFile.outputStream()).use {
            it.writeInt(0x4f504331); it.writeInt(16_000); it.writeInt(bytes.size); it.writeBoolean(true); it.write(bytes)
        }
        val legacyClip = reopened.read(legacyId)
        assertNotNull(legacyClip)
        assertFalse(legacyClip!!.local)
        assertTrue(legacyClip.original)
        assertArrayEquals(bytes, legacyClip.pcm)
    }

    @Test fun oldMessagesWithoutAnIdHaveStableDistinctReplayKeys() {
        val legacy = JSONObject().put("role", "assistant").put("text", "Hello!")
        val first = SessionStore.readTurn(legacy, "session-a", 2)
        assertEquals(first, SessionStore.readTurn(legacy, "session-a", 2))
        assertNotEquals(first.id, SessionStore.readTurn(legacy, "session-a", 3).id)
        assertNotEquals(first.id, SessionStore.readTurn(legacy, "session-b", 2).id)
        legacy.put("id", first.id)
        assertEquals(first.id, SessionStore.readTurn(legacy, "session-a", 1).id)
    }
}
