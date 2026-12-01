package com.personaliai.chatty

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Pluggable key-value storage abstraction for Chatty SDK state (session IDs, cached messages,
 * and visitor credentials). Host apps can supply an encrypted implementation (for example,
 * wrapping AndroidX `EncryptedSharedPreferences` or a custom keystore vault) via
 * [ChattySession.storageProvider] or the `storage` parameter on [ChattyViewModel].
 */
interface ChattyStorage {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

/** [ChattyStorage] backed by any Android [SharedPreferences] instance (including EncryptedSharedPreferences). */
class SharedPreferencesChattyStorage(
    private val prefs: SharedPreferences,
) : ChattyStorage {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

/**
 * Encrypts stored values using AES-256-GCM backed by the Android Keystore (API 23+, matching
 * `minSdk = 24`) with zero extra transitive dependencies.
 *
 * Backward-compatible on read: values stored prior to encryption (without the `enc:v1:` prefix)
 * are returned transparently as plaintext. If the Android Keystore provider is unavailable
 * (e.g. JVM unit tests without Keystore shadows), falls back gracefully to [delegate].
 */
class KeystoreEncryptedChattyStorage(
    private val delegate: ChattyStorage,
    private val keyProvider: () -> SecretKey? = { getOrCreateAndroidKeystoreKey(DEFAULT_KEY_ALIAS) },
) : ChattyStorage {
    override fun getString(key: String): String? {
        val raw = delegate.getString(key) ?: return null
        if (!raw.startsWith(PREFIX_V1)) {
            // Legacy plaintext entry — readable without breaking existing sessions.
            return raw
        }
        val secretKey = keyProvider() ?: return null
        return try {
            val combined = Base64.decode(raw.removePrefix(PREFIX_V1), Base64.NO_WRAP)
            if (combined.size <= GCM_IV_BYTES) return null
            val iv = combined.copyOfRange(0, GCM_IV_BYTES)
            val ciphertext = combined.copyOfRange(GCM_IV_BYTES, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    override fun putString(key: String, value: String) {
        val secretKey = keyProvider()
        if (secretKey == null) {
            delegate.putString(key, value)
            return
        }
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + ciphertext.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
            val encoded = Base64.encodeToString(combined, Base64.NO_WRAP)
            delegate.putString(key, PREFIX_V1 + encoded)
        } catch (_: Exception) {
            delegate.putString(key, value)
        }
    }

    override fun remove(key: String) {
        delegate.remove(key)
    }

    companion object {
        internal const val PREFIX_V1 = "enc:v1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val DEFAULT_KEY_ALIAS = "com.personaliai.chatty.sdk.master_key_v1"

        private fun getOrCreateAndroidKeystoreKey(alias: String): SecretKey? = try {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = keyStore.getKey(alias, null) as? SecretKey
            if (existing != null) {
                existing
            } else {
                val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                val spec = KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
                keyGenerator.init(spec)
                keyGenerator.generateKey()
            }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Consolidated local storage for Chatty sessions, visitor credentials, and cached message history.
 *
 * Uses a single SharedPreferences file (`chatty_sdk_prefs`) by default, encrypts sensitive
 * visitor credentials via Android Keystore AES-256-GCM ([KeystoreEncryptedChattyStorage]),
 * and supports host-supplied storage overrides via [storageProvider].
 */
object ChattySession {
    const val PREFS_NAME = "chatty_sdk_prefs"
    private const val LEGACY_MESSAGES_PREFS = "chatty_prefs"

    /**
     * Optional host-supplied storage factory (e.g. wrapping `EncryptedSharedPreferences`).
     * When null, defaults to consolidated `chatty_sdk_prefs` with Keystore encryption for secrets.
     */
    @Volatile
    var storageProvider: ((Context) -> ChattyStorage)? = null

    fun getStorage(context: Context): ChattyStorage =
        storageProvider?.invoke(context) ?: SharedPreferencesChattyStorage(
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        )

    fun getSecureStorage(context: Context): ChattyStorage =
        storageProvider?.invoke(context) ?: KeystoreEncryptedChattyStorage(
            SharedPreferencesChattyStorage(
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
            ),
        )

    fun getOrCreateSessionId(context: Context, botId: String, hostKey: String = "app"): String {
        val storage = getStorage(context)
        val key = sessionKey(botId, hostKey)
        storage.getString(key)?.takeIf { it.isNotBlank() }?.let { return it }
        return newSession(context, botId, hostKey)
    }

    /** Overwrites the stored session id with a fresh one — used by the "clear chat" action. */
    fun newSession(context: Context, botId: String, hostKey: String = "app"): String {
        val storage = getStorage(context)
        val key = sessionKey(botId, hostKey)
        val sid = "v-${UUID.randomUUID().toString().replace("-", "")}"
        storage.putString(key, sid)
        return sid
    }

    /** Persists a credentialed `ci-*` visitor session + `visitor_token` into encrypted storage. */
    fun saveVisitorCredentials(
        context: Context,
        botId: String,
        hostKey: String = "app",
        identity: ChattyVisitorIdentity,
        storage: ChattyStorage? = null,
    ) {
        val store = storage ?: getSecureStorage(context)
        val json = JSONObject().apply {
            put("session_id", identity.sessionId)
            put("visitor_token", identity.visitorToken)
            identity.expiresAt?.let { put("expires_at", it) }
            put("identity_verified", identity.identityVerified)
        }
        store.putString(credentialsKey(botId, hostKey), json.toString())
        // Also mirror session id so legacy callers inspecting chatty_sid_* see the active session id.
        if (identity.sessionId.isNotBlank()) {
            (storage ?: getStorage(context)).putString(sessionKey(botId, hostKey), identity.sessionId)
        }
    }

    /** Loads previously persisted visitor credentials if present and valid. */
    fun getVisitorCredentials(
        context: Context,
        botId: String,
        hostKey: String = "app",
        storage: ChattyStorage? = null,
    ): ChattyVisitorIdentity? {
        val store = storage ?: getSecureStorage(context)
        val raw = store.getString(credentialsKey(botId, hostKey)) ?: return null
        return try {
            val identity = ChattyVisitorIdentity.fromJson(JSONObject(raw))
            if (identity.sessionId.isNotBlank() && identity.visitorToken.isNotBlank()) identity else null
        } catch (_: Exception) {
            null
        }
    }

    /** Removes persisted visitor credentials and session ID for this bot/hostKey. */
    fun clearVisitorCredentials(
        context: Context,
        botId: String,
        hostKey: String = "app",
        storage: ChattyStorage? = null,
    ) {
        (storage ?: getSecureStorage(context)).remove(credentialsKey(botId, hostKey))
        (storage ?: getStorage(context)).remove(sessionKey(botId, hostKey))
    }

    internal fun loadMessagesJson(
        context: Context,
        botId: String,
        hostKey: String = "app",
        storage: ChattyStorage? = null,
    ): String? {
        val key = messagesKey(botId, hostKey)
        val store = storage ?: getStorage(context)
        store.getString(key)?.let { return it }

        // Transparent one-time migration from legacy `chatty_prefs` file into consolidated `chatty_sdk_prefs`.
        if (storage == null && storageProvider == null) {
            val legacyPrefs = context.getSharedPreferences(LEGACY_MESSAGES_PREFS, Context.MODE_PRIVATE)
            val legacyValue = legacyPrefs.getString(key, null)
            if (legacyValue != null) {
                store.putString(key, legacyValue)
                legacyPrefs.edit().remove(key).apply()
                return legacyValue
            }
        }
        return null
    }

    internal fun saveMessagesJson(
        context: Context,
        botId: String,
        hostKey: String = "app",
        json: String,
        storage: ChattyStorage? = null,
    ) {
        val store = storage ?: getStorage(context)
        store.putString(messagesKey(botId, hostKey), json)
    }

    private fun sessionKey(botId: String, hostKey: String): String = "chatty_sid_${botId}_$hostKey"
    private fun credentialsKey(botId: String, hostKey: String): String = "chatty_cred_${botId}_$hostKey"
    private fun messagesKey(botId: String, hostKey: String): String = "chatty_msgs_${botId}_$hostKey"
}
