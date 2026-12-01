package com.personaliai.chatty

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Unit tests for JSON (de)serialization and null safety in ChattyApi.kt.
 *
 * Runs under Robolectric because org.json.* classes are stubbed under the plain
 * android.jar unit-test classpath.
 */
@RunWith(RobolectricTestRunner::class)
class ChattyApiModelsTest {

    // ---- optNullableString / JSON null safety ------------------------

    @Test
    fun `optNullableString returns null for missing keys and explicit JSON null`() {
        val json = JSONObject("""{"present":"ok","explicit_null":null}""")

        assertEquals("ok", json.optNullableString("present"))
        assertNull(json.optNullableString("explicit_null"))
        assertNull(json.optNullableString("missing"))
    }

    @Test
    fun `theme fromJson maps explicit JSON null fields to Kotlin null rather than literal null string`() {
        val json = JSONObject(
            """
            {
              "name": null,
              "primary_color": null,
              "widget_style": null,
              "logo_url": null,
              "welcome_message": null,
              "send_button_style": null,
              "teaser_message": null,
              "avatar_icon": null,
              "avatar_url": null,
              "color_scheme": {
                "header": {"bg": null, "text": "#111111", "icon": null}
              }
            }
            """.trimIndent(),
        )

        val theme = ChattyTheme.fromJson(json)

        assertNull(theme.name)
        assertNull(theme.primaryColor)
        assertNull(theme.widgetStyle)
        assertNull(theme.logoUrl)
        assertNull(theme.welcomeMessage)
        assertNull(theme.sendButtonStyle)
        assertNull(theme.teaserMessage)
        assertNull(theme.avatarIcon)
        assertNull(theme.avatarUrl)
        assertNull(theme.colorScheme?.header?.bg)
        assertEquals("#111111", theme.colorScheme?.header?.text)
        assertNull(theme.colorScheme?.header?.icon)
    }

    // ---- ChattyTheme -------------------------------------------------

    @Test
    fun `theme fromJson parses all fields`() {
        val json = JSONObject().apply {
            put("name", "Acme Support")
            put("primary_color", "#ff0000")
            put("widget_style", "minimal:#fff:bubble")
            put("logo_url", "https://example.com/logo.png")
            put("welcome_message", "Hi there!")
            put("send_button_style", "arrow")
            put("conversation_starters", JSONArray(listOf("Pricing?", "Support")))
            put("teaser_message", "Need help?")
            put("avatar_icon", "robot")
            put("avatar_url", "https://example.com/avatar.png")
        }

        val theme = ChattyTheme.fromJson(json)

        assertEquals("Acme Support", theme.name)
        assertEquals("#ff0000", theme.primaryColor)
        assertEquals("minimal:#fff:bubble", theme.widgetStyle)
        assertEquals("https://example.com/logo.png", theme.logoUrl)
        assertEquals("Hi there!", theme.welcomeMessage)
        assertEquals("arrow", theme.sendButtonStyle)
        assertEquals(listOf("Pricing?", "Support"), theme.conversationStarters)
        assertEquals("Need help?", theme.teaserMessage)
        assertEquals("robot", theme.avatarIcon)
        assertEquals("https://example.com/avatar.png", theme.avatarUrl)
    }

    @Test
    fun `theme fromJson defaults missing fields to null-safe values`() {
        val theme = ChattyTheme.fromJson(JSONObject())

        assertNull(theme.name)
        assertNull(theme.primaryColor)
        assertNull(theme.widgetStyle)
        assertNull(theme.logoUrl)
        assertNull(theme.welcomeMessage)
        assertTrue(theme.conversationStarters.isEmpty())
    }

    @Test
    fun `theme fromJson tolerates empty conversation_starters array`() {
        val json = JSONObject().put("conversation_starters", JSONArray())
        val theme = ChattyTheme.fromJson(json)
        assertTrue(theme.conversationStarters.isEmpty())
    }

    // ---- ChattyChatResponse -------------------------------------------

    @Test
    fun `chatResponse fromJson parses all fields`() {
        val json = JSONObject().apply {
            put("reply", "Sure, I can help.")
            put("session_id", "sess-123")
            put("ai_paused", true)
            put("file_url", "https://example.com/file.pdf")
            put("file_type", "application/pdf")
        }

        val res = ChattyChatResponse.fromJson(json)

        assertEquals("Sure, I can help.", res.reply)
        assertEquals("sess-123", res.sessionId)
        assertTrue(res.aiPaused)
        assertEquals("https://example.com/file.pdf", res.fileUrl)
        assertEquals("application/pdf", res.fileType)
    }

    @Test
    fun `chatResponse fromJson handles missing and explicit JSON null fields`() {
        val empty = ChattyChatResponse.fromJson(JSONObject())
        assertEquals("", empty.reply)
        assertEquals("", empty.sessionId)
        assertFalse(empty.aiPaused)
        assertNull(empty.fileUrl)
        assertNull(empty.fileType)

        val explicitNulls = ChattyChatResponse.fromJson(
            JSONObject("""{"reply":null,"session_id":null,"file_url":null,"file_type":null}"""),
        )
        assertEquals("", explicitNulls.reply)
        assertEquals("", explicitNulls.sessionId)
        assertNull(explicitNulls.fileUrl)
        assertNull(explicitNulls.fileType)
    }

    // ---- ChattyPollResponse --------------------------------------------

    @Test
    fun `pollResponse fromJson parses messages in order`() {
        val messages = JSONArray().apply {
            put(JSONObject().put("content", "hello").put("created_at", "2026-01-01T00:00:00Z").put("sender", "bot"))
            put(JSONObject().put("content", "human here").put("created_at", "2026-01-01T00:01:00Z").put("sender", "human"))
        }
        val json = JSONObject().put("messages", messages).put("ai_paused", true)

        val res = ChattyPollResponse.fromJson(json)

        assertEquals(2, res.messages.size)
        assertEquals("hello", res.messages[0].content)
        assertEquals("bot", res.messages[0].sender)
        assertEquals("human", res.messages[1].sender)
        assertTrue(res.aiPaused)
    }

    @Test
    fun `pollResponse fromJson handles missing messages array`() {
        val res = ChattyPollResponse.fromJson(JSONObject())
        assertTrue(res.messages.isEmpty())
        assertFalse(res.aiPaused)
    }

    // ---- Identity / Voice / Push models --------------------------------

    @Test
    fun `visitorIdentity fromJson parses credential fields and handles null expires_at`() {
        val id = ChattyVisitorIdentity.fromJson(
            JSONObject("""{"session_id":"ci-abc","visitor_token":"tok-123","expires_at":null,"identity_verified":true}"""),
        )
        assertEquals("ci-abc", id.sessionId)
        assertEquals("tok-123", id.visitorToken)
        assertNull(id.expiresAt)
        assertTrue(id.identityVerified)
    }

    @Test
    fun `voiceConfig fromJson parses fields and defaults safely`() {
        val cfg = ChattyVoiceConfig.fromJson(
            JSONObject("""{"enabled":true,"mode":"realtime","welcome_message":null,"stt_language":"fr-FR","max_duration_minutes":10}"""),
        )
        assertTrue(cfg.enabled)
        assertEquals("realtime", cfg.mode)
        assertNull(cfg.welcomeMessage)
        assertEquals("fr-FR", cfg.sttLanguage)
        assertEquals(10, cfg.maxDurationMinutes)
    }

    @Test
    fun `pushRegistrationResponse fromJson handles explicit null id`() {
        val res = ChattyPushRegistrationResponse.fromJson(JSONObject("""{"registered":true,"id":null}"""))
        assertTrue(res.registered)
        assertNull(res.id)
    }

    // ---- Exceptions -----------------------------------------------------

    @Test
    fun `rate limit exception carries a descriptive message`() {
        val ex = ChattyRateLimitException()
        assertTrue(ex.message!!.contains("rate limit"))
    }

    @Test
    fun `domain not allowed exception mentions 403`() {
        val ex = ChattyDomainNotAllowedException()
        assertTrue(ex.message!!.contains("403"))
    }

    @Test
    fun `stream exception carries error detail`() {
        val ex = ChattyStreamException("model timeout")
        assertTrue(ex.message!!.contains("model timeout"))
    }
}
