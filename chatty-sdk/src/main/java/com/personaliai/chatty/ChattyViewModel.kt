package com.personaliai.chatty

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.TimeZone
import java.util.UUID

enum class ChattyRole { USER, ASSISTANT, AGENT }

/**
 * Maps the backend `/api/widget/poll` `sender` field onto a [ChattyRole].
 * The backend stores human agent replies with `sender = "human"`; `"agent"` is also accepted
 * for backward compatibility.
 */
internal fun chattyMapPollSenderToRole(sender: String?): ChattyRole =
    when (sender?.lowercase()) {
        "human", "agent" -> ChattyRole.AGENT
        else -> ChattyRole.ASSISTANT
    }

data class ChattyMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: ChattyRole,
    val text: String,
    val createdAt: String = Instant.now().toString(),
    val fileUrl: String? = null,
) {
    fun toJson(): JSONObject {
        val json = JSONObject()
        json.put("id", id)
        json.put("role", role.name)
        json.put("text", text)
        json.put("createdAt", createdAt)
        fileUrl?.let { json.put("fileUrl", it) }
        return json
    }

    companion object {
        fun fromJson(json: JSONObject): ChattyMessage {
            return ChattyMessage(
                id = json.optNullableString("id") ?: UUID.randomUUID().toString(),
                role = ChattyRole.valueOf(json.optNullableString("role") ?: ChattyRole.USER.name),
                text = json.optNullableString("text") ?: "",
                createdAt = json.optNullableString("createdAt") ?: Instant.now().toString(),
                fileUrl = json.optNullableString("fileUrl")?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

private fun List<ChattyMessage>.toJsonArray(): JSONArray {
    val array = JSONArray()
    this.forEach { array.put(it.toJson()) }
    return array
}

private fun jsonArrayToChattyMessages(array: JSONArray): List<ChattyMessage> {
    val list = mutableListOf<ChattyMessage>()
    for (i in 0 until array.length()) {
        list.add(ChattyMessage.fromJson(array.getJSONObject(i)))
    }
    return list
}

data class ChattyUiState(
    val theme: ChattyTheme? = null,
    val ready: Boolean = false,
    val messages: List<ChattyMessage> = emptyList(),
    val sending: Boolean = false,
    val aiPaused: Boolean = false,
    val error: String? = null,
)

/**
 * Drives a full Chatty conversation: loads bot theme/config, establishes a credentialed
 * `ci-*` visitor session, streams messages over SSE with non-streaming fallback, and polls
 * for human-agent replies every 4s.
 */
class ChattyViewModel(
    application: Application,
    private val botId: String,
    baseUrl: String = CHATTY_DEFAULT_BASE_URL,
    host: String? = null,
    private val hostKey: String = "app",
    private val pollIntervalMs: Long = 4000L,
    // Real IANA zone (e.g. "Asia/Colombo"), not a literal "UTC" default — the
    // assistant uses this to skip asking the visitor for their timezone.
    private val visitorTimezone: String = TimeZone.getDefault().id,
    private val onMessage: ((ChattyMessage) -> Unit)? = null,
    private val storage: ChattyStorage? = null,
) : AndroidViewModel(application) {

    private val client = ChattyClient(botId, baseUrl, host)
    private var sessionId: String? = null
    private var lastPollAt: String = Instant.now().toString()

    val currentSessionId: String?
        get() = sessionId

    private val _state = MutableStateFlow(ChattyUiState())
    val state: StateFlow<ChattyUiState> = _state.asStateFlow()

    private fun persistMessages(messages: List<ChattyMessage>) {
        val toStore = messages.takeLast(100)
        ChattySession.saveMessagesJson(
            context = getApplication(),
            botId = botId,
            hostKey = hostKey,
            json = toStore.toJsonArray().toString(),
            storage = storage,
        )
    }

    private suspend fun ensureCredentialedSession(): String {
        val app = getApplication<Application>()
        return try {
            val identity = client.ensureIdentity()
            if (identity.sessionId.isNotBlank() && identity.visitorToken.isNotBlank()) {
                ChattySession.saveVisitorCredentials(app, botId, hostKey, identity, storage)
                identity.sessionId
            } else {
                sessionId ?: ChattySession.getOrCreateSessionId(app, botId, hostKey)
            }
        } catch (_: Exception) {
            // Gracefully fall back if talking to an older self-hosted backend without /api/widget/identity.
            sessionId ?: ChattySession.getOrCreateSessionId(app, botId, hostKey)
        }
    }

    init {
        val cachedMsgsString = ChattySession.loadMessagesJson(application, botId, hostKey, storage)
        val cachedMsgs = if (cachedMsgsString != null) {
            try {
                jsonArrayToChattyMessages(JSONArray(cachedMsgsString))
            } catch (_: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }
        _state.update { it.copy(messages = cachedMsgs) }

        ChattySession.getVisitorCredentials(application, botId, hostKey, storage)?.let { creds ->
            sessionId = creds.sessionId
            client.setVisitorCredentials(creds.sessionId, creds.visitorToken)
        }

        viewModelScope.launch {
            try {
                val theme = client.getTheme()
                sessionId = ensureCredentialedSession()
                val welcome = theme.welcomeMessage?.let {
                    listOf(ChattyMessage(id = "welcome", role = ChattyRole.ASSISTANT, text = it))
                } ?: emptyList()
                val currentMsgs = _state.value.messages
                val newMsgs = if (currentMsgs.isEmpty()) welcome else currentMsgs
                _state.update { it.copy(theme = theme, ready = true, messages = newMsgs) }
                if (currentMsgs.isEmpty() && welcome.isNotEmpty()) {
                    persistMessages(newMsgs)
                }
                startPolling()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _state.update { it.copy(error = e.message ?: "Failed to load Chatty bot") }
            }
        }
    }

    private fun startPolling() {
        viewModelScope.launch {
            while (true) {
                delay(pollIntervalMs)
                val sid = sessionId ?: continue
                try {
                    val res = client.poll(sid, lastPollAt)
                    if (res.messages.isNotEmpty()) {
                        lastPollAt = res.messages.last().createdAt
                        val newMsgs = res.messages.map {
                            ChattyMessage(
                                role = chattyMapPollSenderToRole(it.sender),
                                text = it.content,
                                createdAt = it.createdAt,
                            )
                        }
                        val updatedMsgs = _state.value.messages + newMsgs
                        persistMessages(updatedMsgs)
                        _state.update { it.copy(messages = updatedMsgs, aiPaused = res.aiPaused) }
                        newMsgs.forEach { onMessage?.invoke(it) }
                    } else {
                        _state.update { it.copy(aiPaused = res.aiPaused) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // silent — polling failures shouldn't surface as user-facing errors
                }
            }
        }
    }

    fun sendTextStream(text: String) {
        val trimmed = text.trim()
        val sid = sessionId ?: return
        if (trimmed.isEmpty()) return

        val userMsg = ChattyMessage(role = ChattyRole.USER, text = trimmed)
        val afterUserMsgs = _state.value.messages + userMsg
        _state.update { it.copy(messages = afterUserMsgs, sending = true, error = null) }
        persistMessages(afterUserMsgs)

        viewModelScope.launch {
            var assistantMsgId: String? = null
            var receivedAnyToken = false
            try {
                val result = client.sendMessageStream(
                    sessionId = sid,
                    text = trimmed,
                    visitorTimezone = visitorTimezone,
                    onPaused = {
                        _state.update { it.copy(aiPaused = true) }
                    },
                ) { token ->
                    receivedAnyToken = true
                    _state.update { st ->
                        val currentId = assistantMsgId
                        val msgs = if (currentId == null) {
                            val newId = UUID.randomUUID().toString()
                            assistantMsgId = newId
                            st.messages + ChattyMessage(
                                id = newId,
                                role = ChattyRole.ASSISTANT,
                                text = token,
                            )
                        } else {
                            st.messages.map {
                                if (it.id == currentId) it.copy(text = it.text + token) else it
                            }
                        }
                        st.copy(messages = msgs)
                    }
                }

                // Handle streams that deliver the complete reply only in the `done` event.
                if (assistantMsgId == null && result.reply.isNotEmpty()) {
                    val replyMsg = ChattyMessage(role = ChattyRole.ASSISTANT, text = result.reply)
                    assistantMsgId = replyMsg.id
                    _state.update { st ->
                        st.copy(
                            messages = st.messages + replyMsg,
                            aiPaused = st.aiPaused || result.aiPaused,
                        )
                    }
                } else if (result.aiPaused) {
                    _state.update { it.copy(aiPaused = true) }
                }

                val currentState = _state.value
                // Persist once upon stream completion instead of on every SSE token.
                persistMessages(currentState.messages)
                val finishedId = assistantMsgId
                val finishedMsg = finishedId?.let { id -> currentState.messages.find { it.id == id } }
                if (finishedMsg != null && finishedMsg.text.isNotEmpty()) {
                    onMessage?.invoke(finishedMsg)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is ChattyRateLimitException || e is ChattyDomainNotAllowedException) {
                    _state.update { it.copy(error = e.message ?: "Failed to send message") }
                } else if (!receivedAnyToken) {
                    // Fall back to non-streaming /api/widget/chat inside this SAME coroutine so
                    // `sending = false` in `finally` never races with an async fallback launch.
                    sendTextFallback(sid, trimmed)
                } else {
                    persistMessages(_state.value.messages)
                    _state.update { it.copy(error = e.message ?: "Stream interrupted") }
                }
            } finally {
                _state.update { it.copy(sending = false) }
            }
        }
    }

    private suspend fun sendTextFallback(sid: String, trimmed: String) {
        try {
            val res = client.sendMessage(sid, trimmed, visitorTimezone)
            _state.update { it.copy(aiPaused = res.aiPaused) }
            if (!res.aiPaused && res.reply.isNotEmpty()) {
                val reply = ChattyMessage(role = ChattyRole.ASSISTANT, text = res.reply)
                val updatedMsgs = _state.value.messages + reply
                _state.update { it.copy(messages = updatedMsgs) }
                persistMessages(updatedMsgs)
                onMessage?.invoke(reply)
            }
        } catch (fallbackErr: Exception) {
            if (fallbackErr is CancellationException) throw fallbackErr
            _state.update { it.copy(error = fallbackErr.message ?: "Failed to send message") }
        }
    }

    fun sendText(text: String) {
        val trimmed = text.trim()
        val sid = sessionId ?: return
        if (trimmed.isEmpty()) return

        val newMsgs = _state.value.messages + ChattyMessage(role = ChattyRole.USER, text = trimmed)
        _state.update { it.copy(messages = newMsgs, sending = true, error = null) }
        persistMessages(newMsgs)
        viewModelScope.launch {
            try {
                sendTextFallback(sid, trimmed)
            } finally {
                _state.update { it.copy(sending = false) }
            }
        }
    }

    /**
     * Upgrades the active visitor session with a customer-signed identity JWT via
     * `POST /api/widget/identity`. Starts a fresh verified conversation without merging
     * prior anonymous messages.
     */
    fun identify(
        identityToken: String,
        onResult: ((Result<ChattyVisitorIdentity>) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            val result = runCatching {
                val identity = client.identify(identityToken)
                sessionId = identity.sessionId
                ChattySession.saveVisitorCredentials(getApplication(), botId, hostKey, identity, storage)
                val welcome = _state.value.theme?.welcomeMessage?.let {
                    listOf(ChattyMessage(id = "welcome", role = ChattyRole.ASSISTANT, text = it))
                } ?: emptyList()
                _state.update { it.copy(messages = welcome, aiPaused = false, error = null) }
                persistMessages(welcome)
                lastPollAt = Instant.now().toString()
                identity
            }
            result.onFailure { err ->
                if (err is CancellationException) throw err
                _state.update { it.copy(error = err.message ?: "Failed to identify visitor") }
            }
            onResult?.invoke(result)
        }
    }

    /**
     * Revokes the current visitor credential on the server (`POST /api/widget/identity/logout`),
     * clears locally stored credentials and history, and establishes a fresh anonymous session.
     */
    fun logout(onComplete: ((Result<Unit>) -> Unit)? = null) {
        viewModelScope.launch {
            val result = runCatching {
                val app = getApplication<Application>()
                try {
                    client.logout()
                } finally {
                    ChattySession.clearVisitorCredentials(app, botId, hostKey, storage)
                }
                sessionId = try {
                    val anon = client.ensureIdentity()
                    if (anon.sessionId.isNotBlank() && anon.visitorToken.isNotBlank()) {
                        ChattySession.saveVisitorCredentials(app, botId, hostKey, anon, storage)
                        anon.sessionId
                    } else {
                        ChattySession.newSession(app, botId, hostKey)
                    }
                } catch (_: Exception) {
                    ChattySession.newSession(app, botId, hostKey)
                }
                val welcome = _state.value.theme?.welcomeMessage?.let {
                    listOf(ChattyMessage(id = "welcome", role = ChattyRole.ASSISTANT, text = it))
                } ?: emptyList()
                _state.update { it.copy(messages = welcome, aiPaused = false, error = null) }
                persistMessages(welcome)
                lastPollAt = Instant.now().toString()
            }
            result.onFailure { err ->
                if (err is CancellationException) throw err
                _state.update { it.copy(error = err.message ?: "Failed to log out") }
            }
            onComplete?.invoke(result)
        }
    }

    /**
     * Registers a native push token (e.g. FCM) against this bot and active session via
     * `POST /api/widget/notifications/register`.
     */
    fun registerPushToken(
        token: String,
        platform: String = "android",
        deviceId: String? = null,
        onResult: ((Result<ChattyPushRegistrationResponse>) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            val result = runCatching {
                val sid = sessionId ?: ensureCredentialedSession().also { sessionId = it }
                client.registerPushToken(
                    token = token,
                    platform = platform,
                    deviceId = deviceId,
                    sessionId = sid,
                )
            }
            result.onFailure { err ->
                if (err is CancellationException) throw err
            }
            onResult?.invoke(result)
        }
    }

    /** Clears the local conversation and starts a fresh session — the native equivalent
     * of web's header "clear chat" button. */
    fun clearChat() {
        val welcome = _state.value.theme?.welcomeMessage?.let {
            listOf(ChattyMessage(id = "welcome", role = ChattyRole.ASSISTANT, text = it))
        } ?: emptyList()
        _state.update { it.copy(messages = welcome, aiPaused = false, error = null) }
        persistMessages(welcome)
        lastPollAt = Instant.now().toString()

        val app = getApplication<Application>()
        if (client.visitorToken != null && sessionId?.startsWith("ci-") == true) {
            viewModelScope.launch {
                try {
                    val fresh = client.ensureIdentity(newConversation = true)
                    if (fresh.sessionId.isNotBlank() && fresh.visitorToken.isNotBlank()) {
                        sessionId = fresh.sessionId
                        ChattySession.saveVisitorCredentials(app, botId, hostKey, fresh, storage)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    sessionId = ChattySession.newSession(app, botId, hostKey)
                }
            }
        } else {
            sessionId = ChattySession.newSession(app, botId, hostKey)
        }
    }

    /** Uploads a recorded voice note for server-side transcription (mic button). Result is
     * delivered via [onResult] rather than a suspend return so the caller doesn't need its
     * own coroutine scope; errors are swallowed to null since a failed transcription
     * shouldn't surface as a chat error banner. */
    fun transcribeVoiceNote(file: File, mimeType: String, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            val text = try {
                client.transcribe(file, mimeType).takeIf { it.isNotBlank() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            onResult(text)
        }
    }

    fun sendImage(file: File, mimeType: String, caption: String = "") {
        val sid = sessionId ?: return
        val newMsgs = _state.value.messages + ChattyMessage(role = ChattyRole.USER, text = caption, fileUrl = file.absolutePath)
        _state.update {
            it.copy(
                messages = newMsgs,
                sending = true,
                error = null,
            )
        }
        persistMessages(newMsgs)
        viewModelScope.launch {
            try {
                val res = client.sendMedia(sid, file, mimeType, caption, visitorTimezone)
                _state.update { it.copy(aiPaused = res.aiPaused) }
                if (!res.aiPaused && res.reply.isNotEmpty()) {
                    val reply = ChattyMessage(role = ChattyRole.ASSISTANT, text = res.reply)
                    val updatedMsgs = _state.value.messages + reply
                    _state.update { it.copy(messages = updatedMsgs) }
                    persistMessages(updatedMsgs)
                    onMessage?.invoke(reply)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(error = e.message ?: "Failed to send image") }
            } finally {
                _state.update { it.copy(sending = false) }
            }
        }
    }
}
