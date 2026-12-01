package com.personaliai.chatty

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end ViewModel tests against MockWebServer verifying:
 * - credentialed identity bootstrapping (`ci-*` session + `X-Chatty-Visitor`),
 * - SSE streaming persisting once on completion rather than per token,
 * - non-streaming fallback without `sending = false` race,
 * - human agent role mapping (`sender == "human"` -> `ChattyRole.AGENT`),
 * - `identify()`, `logout()`, and `registerPushToken()`.
 */
@RunWith(RobolectricTestRunner::class)
class ChattyViewModelTest {

    private lateinit var server: MockWebServer
    private lateinit var app: Application

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        app = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        ChattySession.storageProvider = null
        server.shutdown()
    }

    private fun awaitCondition(timeoutMs: Long = 5000, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
            if (predicate()) return
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Condition not met within ${timeoutMs}ms", predicate())
    }

    private class CountingStorage : ChattyStorage {
        private val map = mutableMapOf<String, String>()
        val messageWriteCount = AtomicInteger(0)

        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) {
            map[key] = value
            if (key.startsWith("chatty_msgs_")) {
                messageWriteCount.incrementAndGet()
            }
        }
        override fun remove(key: String) {
            map.remove(key)
        }
    }

    @Test
    fun `sendTextStream persists once after multi-token SSE stream and resets sending`() {
        server.enqueue(MockResponse().setBody("""{"name":"Demo","welcome_message":"Welcome!"}"""))
        server.enqueue(MockResponse().setBody("""{"session_id":"ci-vm-1","visitor_token":"tok-vm-1"}"""))
        val sse = buildString {
            append("data: {\"type\":\"token\",\"text\":\"One \"}\n\n")
            append("data: {\"type\":\"token\",\"text\":\"Two \"}\n\n")
            append("data: {\"type\":\"token\",\"text\":\"Three\"}\n\n")
            append("data: {\"type\":\"done\",\"reply\":\"One Two Three\"}\n\n")
        }
        server.enqueue(MockResponse().setBody(sse))

        val storage = CountingStorage()
        val vm = ChattyViewModel(
            application = app,
            botId = "bot-stream",
            baseUrl = server.url("/").toString().trimEnd('/'),
            pollIntervalMs = 60_000L,
            storage = storage,
        )

        awaitCondition { vm.state.value.ready }
        assertEquals("ci-vm-1", vm.currentSessionId)
        val writesBeforeSend = storage.messageWriteCount.get()

        vm.sendTextStream("Count to three")

        awaitCondition { !vm.state.value.sending && vm.state.value.messages.any { it.text == "One Two Three" } }

        val writesDuringStream = storage.messageWriteCount.get() - writesBeforeSend
        // Exactly 2 message writes: once when user message is appended, once when SSE completes (NOT per token!)
        assertEquals(2, writesDuringStream)
        assertFalse(vm.state.value.sending)
    }

    @Test
    fun `sendTextStream falls back to non-streaming chat without sending race`() {
        server.enqueue(MockResponse().setBody("""{"name":"Demo"}"""))
        server.enqueue(MockResponse().setBody("""{"session_id":"ci-fb-1","visitor_token":"tok-fb-1"}"""))
        // Stream fails with 500 -> triggers fallback to /api/widget/chat
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setBody("""{"reply":"Fallback answer","session_id":"ci-fb-1","ai_paused":false}"""))

        val storage = CountingStorage()
        val vm = ChattyViewModel(
            application = app,
            botId = "bot-fb",
            baseUrl = server.url("/").toString().trimEnd('/'),
            pollIntervalMs = 60_000L,
            storage = storage,
        )

        awaitCondition { vm.state.value.ready }
        vm.sendTextStream("Hello")

        awaitCondition { !vm.state.value.sending && vm.state.value.messages.any { it.text == "Fallback answer" } }
        assertFalse(vm.state.value.sending)
        assertEquals("Fallback answer", vm.state.value.messages.last().text)
    }

    @Test
    fun `polling maps sender human to ChattyRole AGENT`() {
        server.enqueue(MockResponse().setBody("""{"name":"Demo"}"""))
        server.enqueue(MockResponse().setBody("""{"session_id":"ci-poll-1","visitor_token":"tok-poll-1"}"""))
        server.enqueue(
            MockResponse().setBody(
                """{"messages":[{"content":"Hi, human agent here","created_at":"2026-11-30T12:00:00Z","sender":"human"}],"ai_paused":true}""",
            ),
        )

        val storage = CountingStorage()
        val vm = ChattyViewModel(
            application = app,
            botId = "bot-poll",
            baseUrl = server.url("/").toString().trimEnd('/'),
            pollIntervalMs = 50L,
            storage = storage,
        )

        awaitCondition { vm.state.value.messages.any { it.text == "Hi, human agent here" } }
        val agentMsg = vm.state.value.messages.first { it.text == "Hi, human agent here" }
        assertEquals(ChattyRole.AGENT, agentMsg.role)
        assertTrue(vm.state.value.aiPaused)
    }

    @Test
    fun `identify registerPushToken and logout update credentials and call backend endpoints`() {
        server.enqueue(MockResponse().setBody("""{"name":"Demo"}"""))
        server.enqueue(MockResponse().setBody("""{"session_id":"ci-anon-1","visitor_token":"tok-anon-1"}"""))
        // identify
        server.enqueue(MockResponse().setBody("""{"session_id":"ci-user-1","visitor_token":"tok-user-1","identity_verified":true}"""))
        // registerPushToken
        server.enqueue(MockResponse().setBody("""{"registered":true,"id":"push-1"}"""))
        // logout + fresh anonymous identity
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        server.enqueue(MockResponse().setBody("""{"session_id":"ci-anon-2","visitor_token":"tok-anon-2"}"""))

        val storage = CountingStorage()
        val vm = ChattyViewModel(
            application = app,
            botId = "bot-auth",
            baseUrl = server.url("/").toString().trimEnd('/'),
            pollIntervalMs = 60_000L,
            storage = storage,
        )

        awaitCondition { vm.state.value.ready }
        assertEquals("ci-anon-1", vm.currentSessionId)

        val identifyResult = AtomicReference<Result<ChattyVisitorIdentity>?>(null)
        vm.identify("signed-jwt-token") { identifyResult.set(it) }
        awaitCondition { identifyResult.get() != null }
        assertTrue(identifyResult.get()!!.isSuccess)
        assertEquals("ci-user-1", vm.currentSessionId)

        val pushResult = AtomicReference<Result<ChattyPushRegistrationResponse>?>(null)
        vm.registerPushToken(token = "fcm-tok-1", deviceId = "dev-9") { pushResult.set(it) }
        awaitCondition { pushResult.get() != null }
        assertTrue(pushResult.get()!!.isSuccess)
        assertEquals("push-1", pushResult.get()!!.getOrNull()?.id)

        val logoutResult = AtomicReference<Result<Unit>?>(null)
        vm.logout { logoutResult.set(it) }
        awaitCondition { logoutResult.get() != null }
        assertTrue(logoutResult.get()!!.isSuccess)
        assertEquals("ci-anon-2", vm.currentSessionId)

        // Verify recorded HTTP requests
        val themeReq = server.takeRequest()
        assertTrue(themeReq.path!!.startsWith("/api/widget/theme"))
        val initIdReq = server.takeRequest()
        assertEquals("/api/widget/identity", initIdReq.path)
        val identifyReq = server.takeRequest()
        assertEquals("/api/widget/identity", identifyReq.path)
        assertEquals("signed-jwt-token", JSONObject(identifyReq.body.readUtf8()).getString("identity_token"))
        val pushReq = server.takeRequest()
        assertEquals("/api/widget/notifications/register", pushReq.path)
        assertEquals("tok-user-1", pushReq.getHeader("X-Chatty-Visitor"))
        val logoutReq = server.takeRequest()
        assertEquals("/api/widget/identity/logout", logoutReq.path)
        assertEquals("tok-user-1", logoutReq.getHeader("X-Chatty-Visitor"))
    }
}
