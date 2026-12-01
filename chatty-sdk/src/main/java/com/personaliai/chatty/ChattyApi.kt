package com.personaliai.chatty

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

const val CHATTY_DEFAULT_BASE_URL = "https://api.chatty.personaliai.com"

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
internal const val CHATTY_VISITOR_HEADER = "X-Chatty-Visitor"

/**
 * Safely reads an optional string property from [JSONObject].
 *
 * Android's `org.json.JSONObject.optString(key, null)` returns the literal string `"null"` when
 * the key is present with a JSON `null` value (`JSONObject.NULL`). Always checking `!has(key) || isNull(key)`
 * guarantees JSON `null` maps to Kotlin `null`.
 */
internal fun JSONObject.optNullableString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return optString(key)
}

/** One section's optional bg/text/icon hex overrides — mirrors SectionColorsInput
 * in bots_api.py / WidgetColorScheme in chatty/src/lib/color-contrast.ts. */
data class ChattySectionColors(
    val bg: String? = null,
    val text: String? = null,
    val icon: String? = null,
) {
    companion object {
        fun fromJson(json: JSONObject?): ChattySectionColors? {
            if (json == null) return null
            return ChattySectionColors(
                bg = json.optNullableString("bg"),
                text = json.optNullableString("text"),
                icon = json.optNullableString("icon"),
            )
        }
    }
}

/** Per-element color overrides set via the dashboard's widget customizer (or the MCP
 * `customize_widget_styling` tool) — mirrors WidgetColorScheme in
 * chatty/src/lib/color-contrast.ts and buildColorSchemeCss's !important rules exactly:
 * when a section's bg+text are both set, it silently wins over the design preset's own
 * colors, same as on web. */
data class ChattyColorScheme(
    val header: ChattySectionColors? = null,
    val botBubble: ChattySectionColors? = null,
    val userBubble: ChattySectionColors? = null,
    val inputBar: ChattySectionColors? = null,
    val sendBtn: ChattySectionColors? = null,
    val launcher: ChattySectionColors? = null,
) {
    companion object {
        fun fromJson(json: JSONObject?): ChattyColorScheme? {
            if (json == null) return null
            return ChattyColorScheme(
                header = ChattySectionColors.fromJson(json.optJSONObject("header")),
                botBubble = ChattySectionColors.fromJson(json.optJSONObject("botBubble")),
                userBubble = ChattySectionColors.fromJson(json.optJSONObject("userBubble")),
                inputBar = ChattySectionColors.fromJson(json.optJSONObject("inputBar")),
                sendBtn = ChattySectionColors.fromJson(json.optJSONObject("sendBtn")),
                launcher = ChattySectionColors.fromJson(json.optJSONObject("launcher")),
            )
        }
    }
}

data class ChattyTheme(
    val name: String? = null,
    val primaryColor: String? = null,
    val widgetStyle: String? = null,
    val logoUrl: String? = null,
    val welcomeMessage: String? = null,
    val sendButtonStyle: String? = null,
    val conversationStarters: List<String> = emptyList(),
    val teaserMessage: String? = null,
    val avatarIcon: String? = null,
    val avatarUrl: String? = null,
    val colorScheme: ChattyColorScheme? = null,
    /** Shows a small "AI"/"Human agent" label above assistant/agent bubbles —
     * mirrors web's showSenderTag in EmbedClient.tsx. */
    val showSenderTag: Boolean = false,
    /** Paid-plan white-label flag; hides the "Powered by Chatty" footer when true. */
    val hideBranding: Boolean = false,
    val voiceEnabled: Boolean = false,
) {
    companion object {
        fun fromJson(json: JSONObject): ChattyTheme {
            val starters = mutableListOf<String>()
            json.optJSONArray("conversation_starters")?.let { arr ->
                for (i in 0 until arr.length()) {
                    if (!arr.isNull(i)) {
                        starters.add(arr.optString(i))
                    }
                }
            }
            return ChattyTheme(
                name = json.optNullableString("name"),
                primaryColor = json.optNullableString("primary_color"),
                widgetStyle = json.optNullableString("widget_style"),
                logoUrl = json.optNullableString("logo_url"),
                welcomeMessage = json.optNullableString("welcome_message"),
                sendButtonStyle = json.optNullableString("send_button_style"),
                conversationStarters = starters,
                teaserMessage = json.optNullableString("teaser_message"),
                avatarIcon = json.optNullableString("avatar_icon"),
                avatarUrl = json.optNullableString("avatar_url"),
                colorScheme = ChattyColorScheme.fromJson(json.optJSONObject("color_scheme")),
                showSenderTag = json.optBoolean("show_sender_tag", false),
                hideBranding = json.optBoolean("hide_branding", false),
                voiceEnabled = json.optBoolean("voice_enabled", false),
            )
        }
    }
}

data class ChattyVisitorIdentity(
    val sessionId: String,
    val visitorToken: String,
    val expiresAt: String? = null,
    val identityVerified: Boolean = false,
) {
    companion object {
        fun fromJson(json: JSONObject): ChattyVisitorIdentity = ChattyVisitorIdentity(
            sessionId = json.optNullableString("session_id") ?: "",
            visitorToken = json.optNullableString("visitor_token") ?: "",
            expiresAt = json.optNullableString("expires_at"),
            identityVerified = json.optBoolean("identity_verified", false),
        )
    }
}

data class ChattyPushRegistrationResponse(
    val registered: Boolean,
    val id: String? = null,
) {
    companion object {
        fun fromJson(json: JSONObject): ChattyPushRegistrationResponse = ChattyPushRegistrationResponse(
            registered = json.optBoolean("registered", true),
            id = json.optNullableString("id"),
        )
    }
}

data class ChattyVoiceConfig(
    val enabled: Boolean = false,
    val mode: String = "pipeline",
    val welcomeMessage: String? = null,
    val expressionEnabled: Boolean = true,
    val visualizer: String = "wave",
    val agentName: String = "chatty-voice-agent",
    val sttLanguage: String = "en-US",
    val maxDurationMinutes: Int = 15,
) {
    companion object {
        fun fromJson(json: JSONObject): ChattyVoiceConfig = ChattyVoiceConfig(
            enabled = json.optBoolean("enabled", false),
            mode = json.optNullableString("mode") ?: "pipeline",
            welcomeMessage = json.optNullableString("welcome_message"),
            expressionEnabled = json.optBoolean("expression_enabled", true),
            visualizer = json.optNullableString("visualizer") ?: "wave",
            agentName = json.optNullableString("agent_name") ?: "chatty-voice-agent",
            sttLanguage = json.optNullableString("stt_language") ?: "en-US",
            maxDurationMinutes = json.optInt("max_duration_minutes", 15),
        )
    }
}

data class ChattyVoiceToken(
    val serverUrl: String,
    val participantToken: String,
    val roomName: String,
    val participantName: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = ChattyVoiceToken(
            serverUrl = json.optNullableString("serverUrl") ?: "",
            participantToken = json.optNullableString("participantToken") ?: "",
            roomName = json.optNullableString("roomName") ?: "",
            participantName = json.optNullableString("participantName") ?: "",
        )
    }
}

data class ChattyStreamResult(
    val reply: String,
    val aiPaused: Boolean = false,
)

data class ChattyChatResponse(
    val reply: String,
    val sessionId: String,
    val aiPaused: Boolean = false,
    val fileUrl: String? = null,
    val fileType: String? = null,
) {
    companion object {
        fun fromJson(json: JSONObject): ChattyChatResponse = ChattyChatResponse(
            reply = json.optNullableString("reply") ?: "",
            sessionId = json.optNullableString("session_id") ?: "",
            aiPaused = json.optBoolean("ai_paused", false),
            fileUrl = json.optNullableString("file_url"),
            fileType = json.optNullableString("file_type"),
        )
    }
}

data class ChattyPollMessage(
    val content: String,
    val createdAt: String,
    val sender: String,
    val senderName: String? = null,
    val senderAvatar: String? = null,
)

data class ChattyPollResponse(val messages: List<ChattyPollMessage>, val aiPaused: Boolean) {
    companion object {
        fun fromJson(json: JSONObject): ChattyPollResponse {
            val arr = json.optJSONArray("messages") ?: JSONArray()
            val msgs = (0 until arr.length()).map { i ->
                val m = arr.getJSONObject(i)
                ChattyPollMessage(
                    content = m.optNullableString("content") ?: "",
                    createdAt = m.optNullableString("created_at") ?: "",
                    sender = m.optNullableString("sender") ?: "",
                    senderName = m.optNullableString("sender_name"),
                    senderAvatar = m.optNullableString("sender_avatar"),
                )
            }
            return ChattyPollResponse(msgs, json.optBoolean("ai_paused", false))
        }
    }
}

// The backend can't cryptographically verify a native app's identity the way
// it verifies a browser's Referer for the web widget, so a bot with
// allowed_domains configured always rate-limits mobile SDK traffic at the
// stricter "unverified" tier (5 msgs/120s per bot+IP) rather than the normal
// tier (30 msgs/60s) — it does NOT reject on a mismatched `host`. The `host`
// field this client sends is advisory only; the backend doesn't trust it.
class ChattyRateLimitException : IOException("Chatty: rate limit exceeded — 30 msgs/60s normally, or 5 msgs/120s per bot+IP if allowed_domains is set (mobile traffic always gets this stricter tier)")

// Kept for forward-compatibility and session-ownership 403 responses.
class ChattyDomainNotAllowedException : IOException("Chatty: request rejected (403)")

class ChattyStreamException(detail: String) : IOException("Chatty stream error: $detail")

/**
 * HTTP client for the Chatty widget API (`/api/widget/` routes).
 *
 * Supports credentialed visitor sessions (`POST /api/widget/identity` -> `ci-*` `session_id` +
 * `visitor_token` sent via `X-Chatty-Visitor` header on all widget requests), SSE token streaming,
 * media uploads, voice LiveKit tokens/config/keepalive/reset, push registration, feedback, and CSAT.
 */
class ChattyClient(
    private val botId: String,
    private val baseUrl: String = CHATTY_DEFAULT_BASE_URL,
    private val host: String? = null,
    initialVisitorToken: String? = null,
) {
    private val normalizedBaseUrl: String = baseUrl.trimEnd('/')

    @Volatile
    var visitorToken: String? = initialVisitorToken
        private set

    @Volatile
    var credentialedSessionId: String? = null
        private set

    // Default OkHttpClient() timeouts are 10s connect/read/write — far too short for this
    // API. A chat reply can involve RAG retrieval, a scheduling tool-calling round trip
    // (availability check, booking, notification side effects), and model-fallback
    // retries before the first byte comes back.
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()

    /** Restores previously persisted visitor credentials (e.g., from encrypted local storage). */
    fun setVisitorCredentials(sessionId: String?, visitorToken: String?) {
        this.credentialedSessionId = sessionId?.takeIf { it.isNotBlank() }
        this.visitorToken = visitorToken?.takeIf { it.isNotBlank() }
    }

    private fun buildUrl(path: String, queryParams: Map<String, String?> = emptyMap()): HttpUrl {
        val base = "$normalizedBaseUrl$path".toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid Chatty baseUrl: $baseUrl")
        val builder = base.newBuilder()
        queryParams.forEach { (key, value) ->
            if (value != null) {
                builder.addQueryParameter(key, value)
            }
        }
        return builder.build()
    }

    private fun newRequestBuilder(url: HttpUrl): Request.Builder {
        val builder = Request.Builder().url(url)
        visitorToken?.takeIf { it.isNotBlank() }?.let { token ->
            builder.header(CHATTY_VISITOR_HEADER, token)
        }
        return builder
    }

    /**
     * Exchanges for or refreshes a credentialed visitor session (`ci-*` `session_id` + `visitor_token`)
     * via `POST /api/widget/identity`, storing the credential on this client for automatic
     * `X-Chatty-Visitor` header attachment on all subsequent widget API calls.
     */
    suspend fun ensureIdentity(
        identityToken: String? = null,
        newConversation: Boolean = false,
    ): ChattyVisitorIdentity {
        if (identityToken.isNullOrBlank() && !newConversation) {
            val cachedToken = visitorToken
            val cachedSession = credentialedSessionId
            if (!cachedToken.isNullOrBlank() && cachedSession?.startsWith("ci-") == true) {
                return ChattyVisitorIdentity(
                    sessionId = cachedSession,
                    visitorToken = cachedToken,
                )
            }
        }

        val payload = JSONObject().apply {
            put("bot_id", botId)
            if (!identityToken.isNullOrBlank()) put("identity_token", identityToken)
            if (newConversation) put("new_conversation", true)
        }.toString().toRequestBody(JSON_MEDIA_TYPE)

        val req = newRequestBuilder(buildUrl("/api/widget/identity"))
            .post(payload)
            .build()
        val identity = ChattyVisitorIdentity.fromJson(execute(req))
        if (identity.visitorToken.isNotBlank()) {
            visitorToken = identity.visitorToken
        }
        if (identity.sessionId.isNotBlank()) {
            credentialedSessionId = identity.sessionId
        }
        return identity
    }

    /** Upgrades/binds the visitor to a customer-signed JWT identity token via `POST /api/widget/identity`. */
    suspend fun identify(identityToken: String): ChattyVisitorIdentity {
        require(identityToken.isNotBlank()) { "identityToken must not be blank" }
        return ensureIdentity(identityToken = identityToken, newConversation = false)
    }

    /** Revokes the current visitor credential family on the server and clears local credentials. */
    suspend fun logout(): Boolean {
        val token = visitorToken
        return try {
            if (!token.isNullOrBlank()) {
                val payload = JSONObject().apply {
                    put("bot_id", botId)
                }.toString().toRequestBody(JSON_MEDIA_TYPE)
                val req = newRequestBuilder(buildUrl("/api/widget/identity/logout"))
                    .post(payload)
                    .build()
                execute(req).optBoolean("ok", true)
            } else {
                true
            }
        } finally {
            visitorToken = null
            credentialedSessionId = null
        }
    }

    /** Registers a native push token (e.g. FCM) against this bot/session via `POST /api/widget/notifications/register`. */
    suspend fun registerPushToken(
        token: String,
        platform: String = "android",
        deviceId: String? = null,
        sessionId: String? = null,
    ): ChattyPushRegistrationResponse {
        require(token.isNotBlank()) { "Push token must not be blank" }
        val resolvedSessionId = sessionId ?: credentialedSessionId
        val payload = JSONObject().apply {
            put("bot_id", botId)
            resolvedSessionId?.takeIf { it.isNotBlank() }?.let { put("session_id", it) }
            put("subscription_id", token)
            put("external_id", deviceId?.takeIf { it.isNotBlank() } ?: resolvedSessionId ?: token)
            put("platform", platform)
            put("channel", "push")
            if (!deviceId.isNullOrBlank()) {
                put("metadata", JSONObject().put("device_id", deviceId))
            }
        }.toString().toRequestBody(JSON_MEDIA_TYPE)

        val req = newRequestBuilder(buildUrl("/api/widget/notifications/register"))
            .post(payload)
            .build()
        return ChattyPushRegistrationResponse.fromJson(execute(req))
    }

    suspend fun getTheme(): ChattyTheme {
        val url = buildUrl(
            "/api/widget/theme",
            linkedMapOf(
                "bot_id" to botId,
                "t" to System.currentTimeMillis().toString(),
            ),
        )
        val json = execute(newRequestBuilder(url).get().build())
        return ChattyTheme.fromJson(json)
    }

    suspend fun sendMessage(
        sessionId: String,
        text: String,
        visitorTimezone: String = TimeZone.getDefault().id,
    ): ChattyChatResponse {
        val body = JSONObject().apply {
            put("bot_id", botId)
            put("session_id", sessionId)
            put("text", text)
            put("visitor_timezone", visitorTimezone)
            host?.let { put("host", it) }
        }.toString().toRequestBody(JSON_MEDIA_TYPE)

        val req = newRequestBuilder(buildUrl("/api/widget/chat")).post(body).build()
        return ChattyChatResponse.fromJson(execute(req))
    }

    suspend fun sendMedia(
        sessionId: String,
        file: File,
        mimeType: String,
        text: String = "",
        visitorTimezone: String = TimeZone.getDefault().id,
    ): ChattyChatResponse {
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("bot_id", botId)
            .addFormDataPart("session_id", sessionId)
            .addFormDataPart("text", text)
            .addFormDataPart("visitor_timezone", visitorTimezone)
            .apply { host?.let { addFormDataPart("host", it) } }
            .addFormDataPart("file", file.name, file.asRequestBody(mimeType.toMediaType()))
            .build()

        val req = newRequestBuilder(buildUrl("/api/widget/chat/media")).post(multipart).build()
        return ChattyChatResponse.fromJson(execute(req))
    }

    suspend fun poll(sessionId: String, after: String): ChattyPollResponse {
        val url = buildUrl(
            "/api/widget/poll",
            linkedMapOf(
                "bot_id" to botId,
                "session_id" to sessionId,
                "after" to after,
            ),
        )
        return ChattyPollResponse.fromJson(execute(newRequestBuilder(url).get().build()))
    }

    /** Server-side speech-to-text for the mic button. Accepts wav/mp3/ogg/aac/aiff/flac
     * (not webm) up to 10MB. Returns the transcribed text, or "" if speech wasn't detected. */
    suspend fun transcribe(file: File, mimeType: String): String {
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("bot_id", botId)
            .addFormDataPart("file", file.name, file.asRequestBody(mimeType.toMediaType()))
            .build()
        val req = newRequestBuilder(buildUrl("/api/widget/transcribe")).post(multipart).build()
        return execute(req).optNullableString("text") ?: ""
    }

    /** Fetches public LiveKit voice configuration for this bot (`GET /api/widget/voice/config`). */
    suspend fun getVoiceConfig(): ChattyVoiceConfig {
        val url = buildUrl("/api/widget/voice/config", linkedMapOf("bot_id" to botId))
        return ChattyVoiceConfig.fromJson(execute(newRequestBuilder(url).get().build()))
    }

    /** Creates a short-lived LiveKit participant token for the official
     * LiveKit Android client. API keys and provider credentials stay server-side. */
    suspend fun createVoiceToken(
        sessionId: String,
        participantName: String = "Visitor",
        visitorTimezone: String = TimeZone.getDefault().id,
        roomNonce: String? = null,
        voiceLanguage: String? = null,
    ): ChattyVoiceToken {
        val body = JSONObject().apply {
            put("bot_id", botId)
            put("session_id", sessionId)
            put("participant_name", participantName)
            put("visitor_timezone", visitorTimezone)
            roomNonce?.takeIf { it.isNotBlank() }?.let { put("room_nonce", it) }
            voiceLanguage?.takeIf { it.isNotBlank() }?.let { put("voice_language", it) }
        }.toString().toRequestBody(JSON_MEDIA_TYPE)
        val req = newRequestBuilder(buildUrl("/api/widget/voice/token")).post(body).build()
        return ChattyVoiceToken.fromJson(execute(req))
    }

    /** Periodic keepalive ping while a voice session is active (`POST /api/widget/voice/keepalive`). */
    suspend fun keepaliveVoice(sessionId: String? = credentialedSessionId): Boolean {
        val body = JSONObject().apply {
            if (!sessionId.isNullOrBlank()) {
                put("bot_id", botId)
                put("session_id", sessionId)
            }
        }.toString().toRequestBody(JSON_MEDIA_TYPE)
        val req = newRequestBuilder(buildUrl("/api/widget/voice/keepalive")).post(body).build()
        val json = execute(req)
        val status = json.optNullableString("status")
        return status == null || status == "ok"
    }

    /** Resets a credentialed (`ci-*`) voice conversation session (`POST /api/widget/voice/reset`). */
    suspend fun resetVoiceSession(sessionId: String? = credentialedSessionId): Boolean {
        val sid = sessionId?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("resetVoiceSession requires an active sessionId")
        val body = JSONObject().apply {
            put("bot_id", botId)
            put("session_id", sid)
        }.toString().toRequestBody(JSON_MEDIA_TYPE)
        val req = newRequestBuilder(buildUrl("/api/widget/voice/reset")).post(body).build()
        val json = execute(req)
        return json.optBoolean("reset", json.optBoolean("success", true))
    }

    /** Submits thumbs-up / thumbs-down feedback on the latest AI reply (`POST /api/widget/feedback`). */
    suspend fun submitFeedback(sessionId: String, rating: String): Boolean {
        require(rating == "up" || rating == "down") { "rating must be 'up' or 'down'" }
        val body = JSONObject().apply {
            put("bot_id", botId)
            put("session_id", sessionId)
            put("rating", rating)
        }.toString().toRequestBody(JSON_MEDIA_TYPE)
        val req = newRequestBuilder(buildUrl("/api/widget/feedback")).post(body).build()
        return execute(req).optBoolean("ok", true)
    }

    /** Submits a 1–5 star post-chat CSAT rating and optional comment (`POST /api/widget/csat`). */
    suspend fun submitCsat(sessionId: String, rating: Int, comment: String? = null): Boolean {
        require(rating in 1..5) { "rating must be between 1 and 5" }
        val body = JSONObject().apply {
            put("bot_id", botId)
            put("session_id", sessionId)
            put("rating", rating)
            comment?.let { put("comment", it) }
        }.toString().toRequestBody(JSON_MEDIA_TYPE)
        val req = newRequestBuilder(buildUrl("/api/widget/csat")).post(body).build()
        return execute(req).optBoolean("ok", true)
    }

    /**
     * Streams the assistant's reply over Server-Sent Events (`POST /api/widget/chat/stream`).
     *
     * Supports the current backend wire format:
     * - `{"type": "token", "text": "..."}` (and `"delta"` text chunks)
     * - `{"type": "done", "reply": "..."}`
     * - `{"type": "paused"}`
     * - `{"type": "error", "detail": "..."}`
     *
     * Also preserves backward-compatible fallback parsing for legacy `{"token": "...", "done": true}` payloads.
     */
    suspend fun sendMessageStream(
        sessionId: String,
        text: String,
        visitorTimezone: String = TimeZone.getDefault().id,
        onPaused: (() -> Unit)? = null,
        onDone: ((String) -> Unit)? = null,
        onToken: (String) -> Unit,
    ): ChattyStreamResult = withContext(Dispatchers.IO) {
        val body = JSONObject().apply {
            put("bot_id", botId)
            put("session_id", sessionId)
            put("text", text)
            put("visitor_timezone", visitorTimezone)
            host?.let { put("host", it) }
        }.toString().toRequestBody(JSON_MEDIA_TYPE)

        val req = newRequestBuilder(buildUrl("/api/widget/chat/stream"))
            .header("Accept", "text/event-stream")
            .post(body)
            .build()

        val call = client.newCall(req)
        val cancellationHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }

        val accumulated = StringBuilder()
        var finalReply: String? = null
        var aiPaused = false
        var doneReceived = false

        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    when (response.code) {
                        429 -> throw ChattyRateLimitException()
                        403 -> throw ChattyDomainNotAllowedException()
                        else -> throw IOException("Chatty stream request failed: ${response.code}")
                    }
                }

                val source = response.body?.source()
                if (source != null) {
                    while (true) {
                        coroutineContext.ensureActive()
                        val line = source.readUtf8Line() ?: break
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data.isEmpty() || data == "[DONE]") continue

                        val json = JSONObject(data)
                        val eventType = json.optNullableString("type")
                        if (eventType != null) {
                            when (eventType) {
                                "token", "delta" -> {
                                    if (!doneReceived) {
                                        val chunk = json.optNullableString("text")
                                            ?: json.optNullableString("token")
                                            ?: ""
                                        if (chunk.isNotEmpty()) {
                                            accumulated.append(chunk)
                                            onToken(chunk)
                                        }
                                    }
                                }
                                "done" -> {
                                    doneReceived = true
                                    finalReply = json.optNullableString("reply")
                                    onDone?.invoke(finalReply ?: accumulated.toString())
                                }
                                "paused" -> {
                                    aiPaused = true
                                    onPaused?.invoke()
                                }
                                "error" -> {
                                    val detail = json.optNullableString("detail")
                                        ?: json.optNullableString("message")
                                        ?: "Unknown stream error"
                                    throw ChattyStreamException(detail)
                                }
                            }
                        } else {
                            // Backward-compatible legacy wire format: {"token": "...", "done": true}
                            if (json.optBoolean("done", false)) {
                                doneReceived = true
                                finalReply = json.optNullableString("reply")
                                onDone?.invoke(finalReply ?: accumulated.toString())
                                break
                            }
                            val token = json.optNullableString("token")
                                ?: json.optNullableString("text")
                                ?: ""
                            if (!doneReceived && token.isNotEmpty()) {
                                accumulated.append(token)
                                onToken(token)
                            }
                        }
                    }
                }
            }
        } finally {
            cancellationHandle?.dispose()
        }

        ChattyStreamResult(
            reply = finalReply ?: accumulated.toString(),
            aiPaused = aiPaused,
        )
    }

    private suspend fun execute(request: Request): JSONObject = suspendCancellableCoroutine { cont ->
        val call = client.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                // Everything inside onResponse — including JSONObject parsing — must resume `cont`
                // at most once and always close the response body.
                try {
                    response.use {
                        if (!cont.isActive) return
                        when (response.code) {
                            429 -> {
                                cont.resumeWithException(ChattyRateLimitException())
                                return
                            }
                            403 -> {
                                cont.resumeWithException(ChattyDomainNotAllowedException())
                                return
                            }
                        }
                        if (!response.isSuccessful) {
                            cont.resumeWithException(IOException("Chatty request failed: ${response.code}"))
                            return
                        }
                        val text = response.body?.string()
                        val parsed = if (text.isNullOrBlank()) JSONObject() else JSONObject(text)
                        if (cont.isActive) cont.resume(parsed)
                    }
                } catch (e: Exception) {
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }
        })
    }
}
