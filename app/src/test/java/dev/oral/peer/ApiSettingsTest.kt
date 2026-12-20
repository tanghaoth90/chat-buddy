package dev.oral.peer

import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ApiSettingsTest {
    private val voice = "fake-voice-key-for-testing"
    private val ark = "fake-ark-key-for-testing"
    private val deepseek = "fake-deepseek-key-for-testing"
    private fun legacy() = ApiSettings(JSONObject().put("voice", voice).put("ark", ark).put("unrelated", "keep"))

    @Test fun legacyKeysAreReadWithoutMigrationAndArkRemainsDefault() {
        val settings = legacy()
        assertEquals(LlmSource.ARK, settings.source)
        assertEquals(ark, settings.key(ApiCredential.ARK))
        assertEquals(voice, settings.key(ApiCredential.VOICE))
        assertEquals("", settings.key(ApiCredential.DEEPSEEK))
    }

    @Test fun oneCredentialEditKeepsOtherCredentialsAndDoesNotSwitchSources() {
        val original = legacy()
        val updated = original.withKey(ApiCredential.DEEPSEEK, " $deepseek ")
        assertEquals("", original.key(ApiCredential.DEEPSEEK))
        val newVoice = "another-fake-voice-key"
        val newArk = "another-fake-ark-key"
        val voiceChanged = updated.withKey(ApiCredential.VOICE, newVoice)
        assertEquals(ark, voiceChanged.key(ApiCredential.ARK))
        assertEquals(deepseek, voiceChanged.key(ApiCredential.DEEPSEEK))
        val settings = voiceChanged.withKey(ApiCredential.ARK, newArk)
        assertEquals(newVoice, settings.key(ApiCredential.VOICE))
        assertEquals(newArk, settings.key(ApiCredential.ARK))
        assertEquals(deepseek, settings.key(ApiCredential.DEEPSEEK))
        assertEquals(LlmSource.ARK, settings.source)
        assertEquals("keep", JSONObject(settings.encode().decodeToString()).getString("unrelated"))
    }

    @Test fun switchRequiresDestinationKeyAndNeverErasesAnyCredential() {
        assertThrows(IllegalArgumentException::class.java) { legacy().withSource(LlmSource.DEEPSEEK) }
        val settings = legacy().withKey(ApiCredential.DEEPSEEK, deepseek)
        val switched = settings.withSource(LlmSource.DEEPSEEK)
        val restored = ApiSettings(JSONObject(switched.encode().decodeToString()))
        assertEquals(LlmSource.DEEPSEEK, restored.source)
        assertEquals(LlmSource.ARK, restored.withSource(LlmSource.ARK).source)
        for (credential in ApiCredential.entries) assertEquals(settings.key(credential), restored.key(credential))
    }

    @Test fun blankAccidentalCharacterAndWhitespaceCannotReplaceKey() {
        val settings = legacy()
        for (invalid in listOf("", "  ", "x", "not an actual API Key")) {
            assertThrows(IllegalArgumentException::class.java) { settings.withKey(ApiCredential.ARK, invalid) }
        }
        assertEquals(ark, settings.key(ApiCredential.ARK))
    }

    @Test fun chatAndReviewRequestsUseTheirSelectedEndpointModelAndCredential() {
        val settings = legacy().withKey(ApiCredential.DEEPSEEK, deepseek)
        for ((source, host, model, key) in listOf(
            listOf("ARK", "ark.cn-beijing.volces.com", "deepseek-v4-1-flash-261214", ark),
            listOf("DEEPSEEK", "api.deepseek.com", "deepseek-flash", deepseek),
        )) {
            val selected = settings.withSource(LlmSource.valueOf(source))
            for (stream in listOf(true, false)) {
                val provider = selected.source
                val req = provider.chatRequest(selected.key(provider.credential), JSONArray(), stream, 160)
                assertEquals(host, req.url.host)
                assertTrue(req.url.encodedPath.endsWith("/chat/completions"))
                assertEquals("Bearer $key", req.header("Authorization"))
                val body = JSONObject(Buffer().apply { req.body!!.writeTo(this) }.readUtf8())
                assertEquals(model, body.getString("model"))
                assertEquals(stream, body.getBoolean("stream"))
                assertEquals("disabled", body.getJSONObject("thinking").getString("type"))
            }
        }
    }
}
