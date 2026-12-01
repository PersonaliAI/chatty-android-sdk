package com.personaliai.chatty

import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Security unit tests covering WebView fail-closed URL navigation, origin matching,
 * Markdown URL scheme validation, and the named R8-safe JS bridge.
 */
@RunWith(RobolectricTestRunner::class)
class ChattySecurityTest {

    // ---- WebView URL navigation fail-closed classifier ------------------

    @Test
    fun `allows https embed host and localhost http inside WebView`() {
        assertEquals(
            ChattyWebViewNavAction.ALLOW_IN_WEBVIEW,
            chattyClassifyWebViewUrl(Uri.parse("https://chatty.personaliai.com/embed/bot-1"), "chatty.personaliai.com"),
        )
        assertEquals(
            ChattyWebViewNavAction.ALLOW_IN_WEBVIEW,
            chattyClassifyWebViewUrl(Uri.parse("http://localhost:3000/embed/bot-1"), "localhost"),
        )
        assertEquals(
            ChattyWebViewNavAction.ALLOW_IN_WEBVIEW,
            chattyClassifyWebViewUrl(Uri.parse("http://127.0.0.1:8080/embed/bot-1"), "127.0.0.1"),
        )
    }

    @Test
    fun `does not keep cleartext http on non-localhost embedHost inside privileged WebView`() {
        assertEquals(
            ChattyWebViewNavAction.OPEN_EXTERNALLY,
            chattyClassifyWebViewUrl(Uri.parse("http://chatty.personaliai.com/embed/bot-1"), "chatty.personaliai.com"),
        )
    }

    @Test
    fun `opens external http https mailto and tel links externally`() {
        assertEquals(
            ChattyWebViewNavAction.OPEN_EXTERNALLY,
            chattyClassifyWebViewUrl(Uri.parse("https://docs.example.com/help"), "chatty.personaliai.com"),
        )
        assertEquals(
            ChattyWebViewNavAction.OPEN_EXTERNALLY,
            chattyClassifyWebViewUrl(Uri.parse("http://example.com"), "chatty.personaliai.com"),
        )
        assertEquals(
            ChattyWebViewNavAction.OPEN_EXTERNALLY,
            chattyClassifyWebViewUrl(Uri.parse("mailto:support@example.com"), "chatty.personaliai.com"),
        )
        assertEquals(
            ChattyWebViewNavAction.OPEN_EXTERNALLY,
            chattyClassifyWebViewUrl(Uri.parse("tel:+15551234567"), "chatty.personaliai.com"),
        )
    }

    @Test
    fun `blocks all dangerous unknown and null schemes (fail closed)`() {
        val blockedUrls = listOf(
            "file:///etc/passwd",
            "javascript:alert(1)",
            "JAVASCRIPT:void(0)",
            "content://com.example.provider/secrets",
            "data:text/html,<script>alert(1)</script>",
            "intent://scan/#Intent;scheme=zxing;package=com.google.zxing.client.android;end",
            "sms:+15551234567",
            "blob:https://chatty.personaliai.com/1234",
            "//chatty.personaliai.com/relative",
            "about:blank",
        )

        blockedUrls.forEach { raw ->
            assertEquals(
                "Expected BLOCK for $raw",
                ChattyWebViewNavAction.BLOCK,
                chattyClassifyWebViewUrl(Uri.parse(raw), "chatty.personaliai.com"),
            )
        }
        assertEquals(
            ChattyWebViewNavAction.BLOCK,
            chattyClassifyWebViewUrl(null, "chatty.personaliai.com"),
        )
    }

    // ---- Origin extraction & permission origin verification -------------

    @Test
    fun `extractOrigin normalizes scheme host and default ports`() {
        assertEquals("https://chatty.personaliai.com", chattyExtractOrigin("https://chatty.personaliai.com/embed/b1?x=1"))
        assertEquals("https://chatty.personaliai.com", chattyExtractOrigin("https://chatty.personaliai.com:443/"))
        assertEquals("http://localhost:3000", chattyExtractOrigin("http://localhost:3000/embed/b1"))
        assertEquals("http://localhost", chattyExtractOrigin("http://localhost:80/embed/b1"))
        assertNull(chattyExtractOrigin("javascript:alert(1)"))
        assertNull(chattyExtractOrigin("file:///index.html"))
        assertNull(chattyExtractOrigin(null))
    }

    @Test
    fun `originsMatch verifies exact scheme host and port equality`() {
        assertTrue(chattyOriginsMatch("https://chatty.personaliai.com/", "https://chatty.personaliai.com/embed/bot"))
        assertTrue(chattyOriginsMatch("http://localhost:3000/", "http://localhost:3000/embed/bot"))
        assertFalse(chattyOriginsMatch("http://chatty.personaliai.com/", "https://chatty.personaliai.com/embed/bot"))
        assertFalse(chattyOriginsMatch("https://evil.com/", "https://chatty.personaliai.com/embed/bot"))
        assertFalse(chattyOriginsMatch("https://chatty.personaliai.com:8443/", "https://chatty.personaliai.com/embed/bot"))
        assertFalse(chattyOriginsMatch(null, "https://chatty.personaliai.com"))
    }

    // ---- Markdown link URL scheme validation ----------------------------

    @Test
    fun `markdown URL validator allows only https http and mailto`() {
        assertTrue(chattyIsSafeMarkdownUrl("https://personaliai.com/docs"))
        assertTrue(chattyIsSafeMarkdownUrl("http://example.com"))
        assertTrue(chattyIsSafeMarkdownUrl("mailto:help@personaliai.com"))
        assertTrue(chattyIsSafeMarkdownUrl("  HTTPS://EXAMPLE.COM  "))

        assertFalse(chattyIsSafeMarkdownUrl("javascript:alert(1)"))
        assertFalse(chattyIsSafeMarkdownUrl("file:///etc/passwd"))
        assertFalse(chattyIsSafeMarkdownUrl("content://com.example/data"))
        assertFalse(chattyIsSafeMarkdownUrl("data:text/html,hi"))
        assertFalse(chattyIsSafeMarkdownUrl("intent://foo#Intent;end"))
        assertFalse(chattyIsSafeMarkdownUrl("tel:+123456"))
        assertFalse(chattyIsSafeMarkdownUrl(""))
        assertFalse(chattyIsSafeMarkdownUrl(null))
    }

    // ---- Named ChattyAndroidJsBridge ------------------------------------

    @Test
    fun `ChattyAndroidJsBridge dispatches bridge events and handles null botName safely`() {
        var readyCount = 0
        var messageCount = 0
        var closeCount = 0
        val notifBotNames = mutableListOf<String?>()

        val bridge = ChattyAndroidJsBridge(
            mainHandler = Handler(Looper.getMainLooper()),
            onReady = { readyCount++ },
            onMessage = { messageCount++ },
            onClose = { closeCount++ },
            onRequestNotificationPermission = { notifBotNames.add(it) },
        )

        bridge.postMessage("""{"type":"chatty:ready"}""")
        bridge.postMessage("""{"type":"chatty:message"}""")
        bridge.postMessage("""{"type":"chatty:close"}""")
        bridge.postMessage("""{"type":"chatty-request-notification","botName":"Acme Bot"}""")
        bridge.postMessage("""{"type":"chatty-request-notification","botName":null}""")
        bridge.postMessage("not valid json")

        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, readyCount)
        assertEquals(1, messageCount)
        assertEquals(1, closeCount)
        assertEquals(listOf("Acme Bot", null), notifBotNames)
    }

    @Test
    fun `BRIDGE_SHIM_JS dispatches inbound MessageEvent with window location origin and fakeParent source`() {
        assertTrue(BRIDGE_SHIM_JS.contains("window.__chattyDeliver"))
        assertTrue(BRIDGE_SHIM_JS.contains("origin: window.location.origin"))
        assertTrue(BRIDGE_SHIM_JS.contains("source: fakeParent"))
    }
}
