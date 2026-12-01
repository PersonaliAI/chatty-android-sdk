package com.personaliai.chatty

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import javax.crypto.KeyGenerator

/**
 * Tests consolidated local storage (`chatty_sdk_prefs`), pluggable storage overrides,
 * AES-256-GCM encrypted credential storage, and legacy message migration.
 */
@RunWith(RobolectricTestRunner::class)
class ChattySessionTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @After
    fun tearDown() {
        ChattySession.storageProvider = null
    }

    @Test
    fun `getOrCreateSessionId creates and persists a new id`() {
        val id = ChattySession.getOrCreateSessionId(context, "bot-1")
        assertTrue(id.startsWith("v-"))

        val prefs = context.getSharedPreferences("chatty_sdk_prefs", Context.MODE_PRIVATE)
        assertEquals(id, prefs.getString("chatty_sid_bot-1_app", null))
    }

    @Test
    fun `getOrCreateSessionId returns the same id on repeated calls`() {
        val first = ChattySession.getOrCreateSessionId(context, "bot-1")
        val second = ChattySession.getOrCreateSessionId(context, "bot-1")
        assertEquals(first, second)
    }

    @Test
    fun `different botId or hostKey get independent session ids`() {
        val botA = ChattySession.getOrCreateSessionId(context, "bot-a")
        val botB = ChattySession.getOrCreateSessionId(context, "bot-b")
        val hostKeyed = ChattySession.getOrCreateSessionId(context, "bot-a", hostKey = "widget")

        assertNotEquals(botA, botB)
        assertNotEquals(botA, hostKeyed)
    }

    @Test
    fun `newSession overwrites the previously stored id`() {
        val original = ChattySession.getOrCreateSessionId(context, "bot-1")
        val fresh = ChattySession.newSession(context, "bot-1")

        assertNotEquals(original, fresh)
        assertEquals(fresh, ChattySession.getOrCreateSessionId(context, "bot-1"))
    }

    @Test
    fun `session ids are unique UUID-derived strings without dashes`() {
        val id = ChattySession.newSession(context, "bot-1")
        assertTrue(id.matches(Regex("^v-[0-9a-f]{32}$")))
    }

    @Test
    fun `save get and clear visitor credentials round-trip cleanly`() {
        val identity = ChattyVisitorIdentity(
            sessionId = "ci-session-99",
            visitorToken = "secret-visitor-token-123",
            expiresAt = "2026-12-31T00:00:00Z",
            identityVerified = true,
        )

        ChattySession.saveVisitorCredentials(context, "bot-cred", "app", identity)
        val loaded = ChattySession.getVisitorCredentials(context, "bot-cred", "app")

        assertNotNull(loaded)
        assertEquals("ci-session-99", loaded!!.sessionId)
        assertEquals("secret-visitor-token-123", loaded.visitorToken)
        assertEquals("2026-12-31T00:00:00Z", loaded.expiresAt)
        assertTrue(loaded.identityVerified)

        ChattySession.clearVisitorCredentials(context, "bot-cred", "app")
        assertNull(ChattySession.getVisitorCredentials(context, "bot-cred", "app"))
    }

    @Test
    fun `pluggable storageProvider intercepts session and credential persistence`() {
        val backing = mutableMapOf<String, String>()
        val customStorage = object : ChattyStorage {
            override fun getString(key: String): String? = backing[key]
            override fun putString(key: String, value: String) { backing[key] = value }
            override fun remove(key: String) { backing.remove(key) }
        }
        ChattySession.storageProvider = { customStorage }

        val id = ChattySession.getOrCreateSessionId(context, "bot-custom")
        assertEquals(id, backing["chatty_sid_bot-custom_app"])
    }

    @Test
    fun `KeystoreEncryptedChattyStorage encrypts values with AES-256-GCM and reads legacy plaintext`() {
        val backing = mutableMapOf<String, String>()
        val delegate = object : ChattyStorage {
            override fun getString(key: String): String? = backing[key]
            override fun putString(key: String, value: String) { backing[key] = value }
            override fun remove(key: String) { backing.remove(key) }
        }
        val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
        val secretKey = keyGen.generateKey()
        val encrypted = KeystoreEncryptedChattyStorage(delegate) { secretKey }

        encrypted.putString("cred_key", "top-secret-visitor-token")
        val rawStored = backing["cred_key"]!!
        assertTrue(rawStored.startsWith(KeystoreEncryptedChattyStorage.PREFIX_V1))
        assertFalse(rawStored.contains("top-secret-visitor-token"))
        assertEquals("top-secret-visitor-token", encrypted.getString("cred_key"))

        // Tampered ciphertext returns null instead of throwing
        backing["cred_key"] = KeystoreEncryptedChattyStorage.PREFIX_V1 + "AAAA_not_valid_gcm"
        assertNull(encrypted.getString("cred_key"))

        // Backward-compatible legacy plaintext entry is still readable
        backing["legacy_key"] = """{"session_id":"ci-old","visitor_token":"old-tok"}"""
        assertEquals("""{"session_id":"ci-old","visitor_token":"old-tok"}""", encrypted.getString("legacy_key"))
    }

    @Test
    fun `loadMessagesJson migrates legacy chatty_prefs into consolidated chatty_sdk_prefs`() {
        val legacyPrefs = context.getSharedPreferences("chatty_prefs", Context.MODE_PRIVATE)
        val key = "chatty_msgs_bot-migrate_app"
        legacyPrefs.edit().putString(key, """[{"id":"1","role":"USER","text":"hi"}]""").commit()

        val loaded = ChattySession.loadMessagesJson(context, "bot-migrate", "app")
        assertEquals("""[{"id":"1","role":"USER","text":"hi"}]""", loaded)

        // Consolidated into chatty_sdk_prefs and removed from legacy file
        val consolidated = context.getSharedPreferences(ChattySession.PREFS_NAME, Context.MODE_PRIVATE)
        assertEquals("""[{"id":"1","role":"USER","text":"hi"}]""", consolidated.getString(key, null))
        assertNull(legacyPrefs.getString(key, null))
    }
}
