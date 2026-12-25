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
        store.save(cloud, ReplyAudio(16_000, bytes))
        store.save(local, ReplyAudio(24_000, bytes.reversedArray()))
        val reopened = ReplyAudioStore(files.root)
        assertEquals(16_000, reopened.read(cloud)?.rate)
        assertEquals(24_000, reopened.read(local)?.rate)
        assertArrayEquals(bytes, reopened.read(cloud)?.pcm)
        assertArrayEquals(bytes.reversedArray(), reopened.read(local)?.pcm)
    }

    @Test fun replayRefreshesLruAcrossReopenWithoutAffectingOtherPool() {
        val store = ReplyAudioStore(files.root, cloudQuota = AudioQuota(2, 100), localQuota = AudioQuota(1, 100))
        val (a, b, c, local, nextLocal) = List(5) { id() }
        listOf(a, b).forEach { store.save(it, ReplyAudio(16_000, bytes)) }
        store.save(local, ReplyAudio(24_000, bytes, local = true))
        assertNotNull(store.read(a))
        val reopened = ReplyAudioStore(files.root, cloudQuota = AudioQuota(2, 100), localQuota = AudioQuota(1, 100))
        reopened.save(c, ReplyAudio(16_000, bytes))
        assertNull(reopened.read(b))
        assertNotNull(reopened.read(a))
        assertNotNull(reopened.read(local))
        reopened.save(nextLocal, ReplyAudio(24_000, bytes, local = true))
        assertNull(reopened.read(local))
        assertTrue(reopened.contains(a))
        assertTrue(reopened.contains(c))
    }

    @Test fun firstCompleteClipWinsEvenWhenAnotherEngineTriesToSave() {
        val store = ReplyAudioStore(files.root)
        val key = id()
        store.save(key, ReplyAudio(24_000, bytes, original = false, local = true))
        store.save(key, ReplyAudio(16_000, bytes.reversedArray()))
        val kept = store.read(key)!!
        assertTrue(kept.local)
        assertFalse(kept.original)
        assertArrayEquals(bytes, kept.pcm)
        assertEquals(1, File(files.root, "reply-audio").listFiles()!!.size)
    }

    @Test fun badgeSourcesComeFromCompleteClipsWithoutTouchingLru() {
        val store = ReplyAudioStore(files.root, localQuota = AudioQuota(1, 100))
        val cloud = id(); val local = id(); val missing = id(); val nextLocal = id()
        store.save(cloud, ReplyAudio(16_000, bytes))
        store.save(local, ReplyAudio(24_000, bytes, local = true))
        val dir = File(files.root, "reply-audio")
        val stamps = dir.listFiles()!!.associate { it.name to it.lastModified() }
        val reopened = ReplyAudioStore(files.root, localQuota = AudioQuota(1, 100))
        assertEquals(mapOf(cloud to CachedAudio.CLOUD, local to CachedAudio.LOCAL),
            reopened.cachedSources(setOf(cloud, local, missing)))
        assertEquals(stamps, dir.listFiles()!!.associate { it.name to it.lastModified() })
        reopened.save(nextLocal, ReplyAudio(24_000, bytes, local = true))
        assertEquals(mapOf(cloud to CachedAudio.CLOUD), reopened.cachedSources(setOf(cloud, local)))
        dir.listFiles()!!.first { it.name.endsWith("$cloud.pcm") }.writeBytes(bytes)
        assertTrue(reopened.cachedSources(setOf(cloud, local)).isEmpty())
    }

    @Test fun truncatedOrUnknownClipIsACacheMiss() {
        val store = ReplyAudioStore(files.root)
        val id = id()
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

    @Test fun oldEmptySlotsDontCountAndByteCapIsPerPool() {
        val store = ReplyAudioStore(files.root, cloudQuota = AudioQuota(10, 40), localQuota = AudioQuota(10, 18))
        val ids = List(3) { id() } // 14 header bytes + 4 PCM bytes per clip.
        val local = id()
        store.save(local, ReplyAudio(16_000, bytes, local = true))
        val empty = File(files.root, "reply-audio/0000000000000000001-${id()}.pcm")
        empty.createNewFile()
        ids.forEach { store.save(it, ReplyAudio(16_000, bytes)) }
        assertFalse(empty.exists())
        assertNull(store.read(ids[0]))
        assertNotNull(store.read(ids[1]))
        assertNotNull(store.read(ids[2]))
        assertNotNull(store.read(local))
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
        assertTrue(SessionStore.readTurn(legacy, "s", 0).cloudTts)
        assertFalse(SessionStore.readTurn(JSONObject(legacy.toString()).put("cloudTts", false), "s", 0).cloudTts)
        val local = json("role" to "assistant", "text" to "Hi", "id" to id()).apply { put("localTts", true) }
        assertTrue(SessionStore.readTurn(local, "s", 0).localTts)
        assertFalse(SessionStore.readTurn(local, "s", 0).cloudTts)
    }

    @Test fun clipEngineTagRoundTripsAndLegacyHeadersDefaultToCloud() {
        val store = ReplyAudioStore(files.root)
        val cloud = id(); val local = id()
        store.save(cloud, ReplyAudio(16_000, bytes))
        store.save(local, ReplyAudio(16_000, bytes, local = true))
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
