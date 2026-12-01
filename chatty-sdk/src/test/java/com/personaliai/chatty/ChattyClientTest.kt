package com.personaliai.chatty

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONException
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.util.TimeZone

/**
 * Exercises ChattyClient's real OkHttp request/response path against a local
 * MockWebServer instance — covers URL encoding, credentialed identity +
 * X-Chatty-Visitor headers, real backend SSE wire format (plus legacy fallback),
 * push registration, LiveKit voice endpoints, feedback/CSAT, and error paths.
 */
@RunWith(RobolectricTestRunner::class)
class ChattyClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: ChattyClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = ChattyClient(botId = "bot-42", baseUrl = server.url("/").toString().trimEnd('/'), host = "example.com")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getTheme sends GET with bot_id query param and parses response`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"name":"Acme","welcome_message":"hi"}"""))

        val theme = client.getTheme()

        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertTrue(recorded.path!!.startsWith("/api/widget/theme?bot_id=bot-42"))
        assertEquals("bot-42", recorded.requestUrl?.queryParameter("bot_id"))
        assertEquals("Acme", theme.name)
        assertEquals("hi", theme.welcomeMessage)
    }

    @Test
    fun `sendMessage posts JSON body with bot_id session_id text and host`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"reply":"hello back","session_id":"s1"}"""))

        val res = client.sendMessage("s1", "hi there", "Asia/Colombo")

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/api/widget/chat", recorded.path)
        val sentBody = JSONObject(recorded.body.readUtf8())
        assertEquals("bot-42", sentBody.getString("bot_id"))
        assertEquals("s1", sentBody.getString("session_id"))
        assertEquals("hi there", sentBody.getString("text"))
        assertEquals("Asia/Colombo", sentBody.getString("visitor_timezone"))
        assertEquals("example.com", sentBody.getString("host"))
        assertEquals("hello back", res.reply)
    }

    @Test
    fun `sendMessage omits host field when host is null`() = runBlocking {
        val noHostClient = ChattyClient(botId = "bot-42", baseUrl = server.url("/").toString().trimEnd('/'), host = null)
        server.enqueue(MockResponse().setBody("""{"reply":"ok","session_id":"s1"}"""))

        noHostClient.sendMessage("s1", "hi", "UTC")

        val recorded = server.takeRequest()
        val sentBody = JSONObject(recorded.body.readUtf8())
        assertTrue(!sentBody.has("host"))
    }

    @Test
    fun `poll builds URL with properly encoded bot_id session_id and after params`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"messages":[],"ai_paused":false}"""))

        client.poll("s1&inject=1", "2026-01-01T00:00:00+05:30")

        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/api/widget/poll", recorded.requestUrl?.encodedPath)
        assertEquals("bot-42", recorded.requestUrl?.queryParameter("bot_id"))
        assertEquals("s1&inject=1", recorded.requestUrl?.queryParameter("session_id"))
        assertEquals("2026-01-01T00:00:00+05:30", recorded.requestUrl?.queryParameter("after"))
        assertNull(recorded.requestUrl?.queryParameter("inject"))
    }

    // ---- Credentialed Identity & X-Chatty-Visitor Header ----------------

    @Test
    fun `ensureIdentity fetches ci session and attaches X-Chatty-Visitor to subsequent widget calls`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"session_id":"ci-12345","visitor_token":"tok_abc_43chars","expires_at":"2026-12-31T00:00:00Z","identity_verified":false}""",
            ),
        )
        server.enqueue(MockResponse().setBody("""{"reply":"hi","session_id":"ci-12345"}"""))
        server.enqueue(MockResponse().setBody("""{"messages":[],"ai_paused":false}"""))

        val identity = client.ensureIdentity()
        assertEquals("ci-12345", identity.sessionId)
        assertEquals("tok_abc_43chars", identity.visitorToken)
        assertEquals("tok_abc_43chars", client.visitorToken)
        assertEquals("ci-12345", client.credentialedSessionId)

        val idReq = server.takeRequest()
        assertEquals("POST", idReq.method)
        assertEquals("/api/widget/identity", idReq.path)
        val idBody = JSONObject(idReq.body.readUtf8())
        assertEquals("bot-42", idBody.getString("bot_id"))
        assertFalse(idBody.has("identity_token"))

        // Subsequent calls carry X-Chatty-Visitor
        client.sendMessage(identity.sessionId, "hello")
        val chatReq = server.takeRequest()
        assertEquals("tok_abc_43chars", chatReq.getHeader("X-Chatty-Visitor"))

        client.poll(identity.sessionId, "2026-01-01T00:00:00Z")
        val pollReq = server.takeRequest()
        assertEquals("tok_abc_43chars", pollReq.getHeader("X-Chatty-Visitor"))
    }

    @Test
    fun `identify sends identity_token and logout revokes and clears local token`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"session_id":"ci-verified-1","visitor_token":"tok_verified_1","expires_at":"2026-12-01T00:00:00Z","identity_verified":true}""",
            ),
        )
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        server.enqueue(MockResponse().setBody("""{"name":"Acme"}"""))

        val verified = client.identify("eyJhbGciOiJIUzI1NiJ9.payload.sig")
        assertTrue(verified.identityVerified)
        assertEquals("ci-verified-1", verified.sessionId)

        val identifyReq = server.takeRequest()
        assertEquals("/api/widget/identity", identifyReq.path)
        val identifyBody = JSONObject(identifyReq.body.readUtf8())
        assertEquals("bot-42", identifyBody.getString("bot_id"))
        assertEquals("eyJhbGciOiJIUzI1NiJ9.payload.sig", identifyBody.getString("identity_token"))

        val loggedOut = client.logout()
        assertTrue(loggedOut)
        assertNull(client.visitorToken)
        assertNull(client.credentialedSessionId)

        val logoutReq = server.takeRequest()
        assertEquals("POST", logoutReq.method)
        assertEquals("/api/widget/identity/logout", logoutReq.path)
        assertEquals("tok_verified_1", logoutReq.getHeader("X-Chatty-Visitor"))
        assertEquals("bot-42", JSONObject(logoutReq.body.readUtf8()).getString("bot_id"))

        // Subsequent request has no X-Chatty-Visitor header after logout
        client.getTheme()
        val afterLogoutReq = server.takeRequest()
        assertNull(afterLogoutReq.getHeader("X-Chatty-Visitor"))
    }

    // ---- Push Token Registration ----------------------------------------

    @Test
    fun `registerPushToken posts to notifications register endpoint with android platform and deviceId`() = runBlocking {
        client.setVisitorCredentials("ci-push-1", "tok-push-1")
        server.enqueue(MockResponse().setBody("""{"registered":true,"id":"sub-99"}"""))

        val res = client.registerPushToken(token = "fcm-token-xyz", platform = "android", deviceId = "device-abc")

        assertTrue(res.registered)
        assertEquals("sub-99", res.id)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/api/widget/notifications/register", recorded.path)
        assertEquals("tok-push-1", recorded.getHeader("X-Chatty-Visitor"))
        val body = JSONObject(recorded.body.readUtf8())
        assertEquals("bot-42", body.getString("bot_id"))
        assertEquals("ci-push-1", body.getString("session_id"))
        assertEquals("fcm-token-xyz", body.getString("subscription_id"))
        assertEquals("device-abc", body.getString("external_id"))
        assertEquals("android", body.getString("platform"))
        assertEquals("push", body.getString("channel"))
        assertEquals("device-abc", body.getJSONObject("metadata").getString("device_id"))
    }

    // ---- Voice, Feedback & CSAT Endpoints -------------------------------

    @Test
    fun `createVoiceToken sends roomNonce voiceLanguage and system default timezone`() = runBlocking {
        client.setVisitorCredentials("ci-voice-1", "tok-voice-1")
        server.enqueue(
            MockResponse().setBody(
                """{"serverUrl":"wss://lk.example.com","participantToken":"jwt-lk","roomName":"chatty-bot-42-ci-voice-1-nonce1234","participantName":"Alex"}""",
            ),
        )

        val token = client.createVoiceToken(
            sessionId = "ci-voice-1",
            participantName = "Alex",
            roomNonce = "nonce1234",
            voiceLanguage = "es-ES",
        )

        assertEquals("wss://lk.example.com", token.serverUrl)
        assertEquals("jwt-lk", token.participantToken)
        assertEquals("Alex", token.participantName)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/api/widget/voice/token", recorded.path)
        assertEquals("tok-voice-1", recorded.getHeader("X-Chatty-Visitor"))
        val body = JSONObject(recorded.body.readUtf8())
        assertEquals("bot-42", body.getString("bot_id"))
        assertEquals("ci-voice-1", body.getString("session_id"))
        assertEquals("Alex", body.getString("participant_name"))
        assertEquals(TimeZone.getDefault().id, body.getString("visitor_timezone"))
        assertEquals("nonce1234", body.getString("room_nonce"))
        assertEquals("es-ES", body.getString("voice_language"))
    }

    @Test
    fun `getVoiceConfig keepaliveVoice and resetVoiceSession hit widget voice endpoints`() = runBlocking {
        client.setVisitorCredentials("ci-voice-2", "tok-voice-2")
        server.enqueue(MockResponse().setBody("""{"enabled":true,"mode":"pipeline","visualizer":"wave","stt_language":"en-US","max_duration_minutes":15}"""))
        server.enqueue(MockResponse().setBody("""{"status":"ok"}"""))
        server.enqueue(MockResponse().setBody("""{"success":true,"session_id":"ci-voice-2","reset":true}"""))

        val config = client.getVoiceConfig()
        assertTrue(config.enabled)
        assertEquals("pipeline", config.mode)

        val cfgReq = server.takeRequest()
        assertEquals("GET", cfgReq.method)
        assertEquals("/api/widget/voice/config", cfgReq.requestUrl?.encodedPath)
        assertEquals("bot-42", cfgReq.requestUrl?.queryParameter("bot_id"))
        assertEquals("tok-voice-2", cfgReq.getHeader("X-Chatty-Visitor"))

        assertTrue(client.keepaliveVoice())
        val kaReq = server.takeRequest()
        assertEquals("POST", kaReq.method)
        assertEquals("/api/widget/voice/keepalive", kaReq.path)
        assertEquals("tok-voice-2", kaReq.getHeader("X-Chatty-Visitor"))

        assertTrue(client.resetVoiceSession())
        val resetReq = server.takeRequest()
        assertEquals("POST", resetReq.method)
        assertEquals("/api/widget/voice/reset", resetReq.path)
        assertEquals("tok-voice-2", resetReq.getHeader("X-Chatty-Visitor"))
        val resetBody = JSONObject(resetReq.body.readUtf8())
        assertEquals("bot-42", resetBody.getString("bot_id"))
        assertEquals("ci-voice-2", resetBody.getString("session_id"))
    }

    @Test
    fun `submitFeedback and submitCsat post validated payloads`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))

        assertTrue(client.submitFeedback("ci-1", "up"))
        val fbReq = server.takeRequest()
        assertEquals("/api/widget/feedback", fbReq.path)
        val fbBody = JSONObject(fbReq.body.readUtf8())
        assertEquals("bot-42", fbBody.getString("bot_id"))
        assertEquals("ci-1", fbBody.getString("session_id"))
        assertEquals("up", fbBody.getString("rating"))

        assertTrue(client.submitCsat("ci-1", 5, "Great help"))
        val csatReq = server.takeRequest()
        assertEquals("/api/widget/csat", csatReq.path)
        val csatBody = JSONObject(csatReq.body.readUtf8())
        assertEquals(5, csatBody.getInt("rating"))
        assertEquals("Great help", csatBody.getString("comment"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `submitFeedback rejects invalid rating`() = runBlocking {
        client.submitFeedback("ci-1", "meh")
        Unit
    }

    @Test(expected = IllegalArgumentException::class)
    fun `submitCsat rejects out of range rating`() = runBlocking {
        client.submitCsat("ci-1", 6)
        Unit
    }

    // ---- Real Backend SSE Streaming Wire Format -------------------------

    @Test
    fun `sendMessageStream parses real backend type token and done events`() = runBlocking {
        client.setVisitorCredentials("ci-stream-1", "tok-stream-1")
        val sse = buildString {
            append(": ping\n\n")
            append("data: {\"type\":\"token\",\"text\":\"Hel\"}\n\n")
            append("data: {\"type\":\"token\",\"text\":\"lo!\"}\n\n")
            append("data: {\"type\":\"done\",\"reply\":\"Hello!\"}\n\n")
            append("data: {\"type\":\"token\",\"text\":\"ignored after done\"}\n\n")
        }
        server.enqueue(MockResponse().setBody(sse))

        val tokens = mutableListOf<String>()
        var doneReply: String? = null
        val result = client.sendMessageStream(
            sessionId = "ci-stream-1",
            text = "hi",
            onDone = { doneReply = it },
        ) { tokens.add(it) }

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/api/widget/chat/stream", recorded.path)
        assertEquals("tok-stream-1", recorded.getHeader("X-Chatty-Visitor"))
        assertEquals(listOf("Hel", "lo!"), tokens)
        assertEquals("Hello!", doneReply)
        assertEquals("Hello!", result.reply)
        assertFalse(result.aiPaused)
    }

    @Test
    fun `sendMessageStream handles paused event emitted after done`() = runBlocking {
        val sse = buildString {
            append("data: {\"type\":\"token\",\"text\":\"Routing to a human.\"}\n\n")
            append("data: {\"type\":\"done\",\"reply\":\"Routing to a human.\"}\n\n")
            append("data: {\"type\":\"paused\"}\n\n")
        }
        server.enqueue(MockResponse().setBody(sse))

        var pausedCalled = false
        val tokens = mutableListOf<String>()
        val result = client.sendMessageStream(
            sessionId = "ci-1",
            text = "talk to human",
            onPaused = { pausedCalled = true },
        ) { tokens.add(it) }

        assertTrue(pausedCalled)
        assertTrue(result.aiPaused)
        assertEquals(listOf("Routing to a human."), tokens)
        assertEquals("Routing to a human.", result.reply)
    }

    @Test
    fun `sendMessageStream throws ChattyStreamException on backend error event`() {
        val sse = buildString {
            append("data: {\"type\":\"token\",\"text\":\"partial\"}\n\n")
            append("data: {\"type\":\"error\",\"detail\":\"The assistant connection was interrupted.\"}\n\n")
        }
        server.enqueue(MockResponse().setBody(sse))

        val tokens = mutableListOf<String>()
        try {
            runBlocking {
                client.sendMessageStream("ci-1", "hi") { tokens.add(it) }
            }
            fail("expected ChattyStreamException")
        } catch (e: ChattyStreamException) {
            assertTrue(e.message!!.contains("interrupted"))
            assertEquals(listOf("partial"), tokens)
        }
    }

    @Test
    fun `sendMessageStream preserves backward compatibility with legacy token and done format`() = runBlocking {
        val sse = buildString {
            append("data: {\"token\":\"Hel\"}\n")
            append("data: {\"token\":\"lo\"}\n")
            append("data: {\"done\":true}\n")
            append("data: {\"token\":\"never seen\"}\n")
        }
        server.enqueue(MockResponse().setBody(sse))

        val tokens = mutableListOf<String>()
        val result = client.sendMessageStream("s1", "hi") { tokens.add(it) }

        assertEquals(listOf("Hel", "lo"), tokens)
        assertEquals("Hello", result.reply)
    }

    @Test
    fun `sendMessageStream 429 throws ChattyRateLimitException before reading body`() {
        server.enqueue(MockResponse().setResponseCode(429))

        try {
            runBlocking { client.sendMessageStream("s1", "hi") { } }
            fail("expected ChattyRateLimitException")
        } catch (_: ChattyRateLimitException) {
            // expected
        }
    }

    // ---- Standard HTTP error paths --------------------------------------

    @Test
    fun `429 response throws ChattyRateLimitException`() {
        server.enqueue(MockResponse().setResponseCode(429))

        val ex = try {
            runBlocking { client.sendMessage("s1", "hi") }
            null
        } catch (e: ChattyRateLimitException) {
            e
        }
        assertTrue(ex is ChattyRateLimitException)
    }

    @Test
    fun `403 response throws ChattyDomainNotAllowedException`() {
        server.enqueue(MockResponse().setResponseCode(403))

        val ex = try {
            runBlocking { client.sendMessage("s1", "hi") }
            null
        } catch (e: ChattyDomainNotAllowedException) {
            e
        }
        assertTrue(ex is ChattyDomainNotAllowedException)
    }

    @Test
    fun `500 response throws IOException with status code in message`() {
        server.enqueue(MockResponse().setResponseCode(500))

        try {
            runBlocking { client.sendMessage("s1", "hi") }
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("500"))
        }
    }

    @Test
    fun `malformed JSON body surfaces as a JSONException`() {
        server.enqueue(MockResponse().setBody("not json"))

        try {
            runBlocking { client.getTheme() }
            fail("expected JSONException")
        } catch (_: JSONException) {
            // expected — execute() does not swallow parse failures
        }
    }

    @Test
    fun `empty body defaults to empty JSON object`() = runBlocking {
        server.enqueue(MockResponse().setBody(""))

        val theme = client.getTheme()

        assertEquals(null, theme.name)
    }
}
