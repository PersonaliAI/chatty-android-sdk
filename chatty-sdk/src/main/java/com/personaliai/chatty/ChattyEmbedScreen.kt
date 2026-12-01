package com.personaliai.chatty

import android.annotation.SuppressLint
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

/** Defaults to the production widget site's own host (not the `api.` API host). */
const val CHATTY_DEFAULT_EMBED_BASE_URL = "https://chatty.personaliai.com"

private const val JS_BRIDGE_NAME = "ChattyAndroidBridge"

/**
 * Navigation decision for WebView link interceptions.
 *
 * Fails closed (`BLOCK`) on any unrecognized or dangerous scheme (`file:`, `javascript:`,
 * `content:`, `data:`, `intent:`, null, etc.).
 */
internal enum class ChattyWebViewNavAction {
    ALLOW_IN_WEBVIEW,
    OPEN_EXTERNALLY,
    BLOCK,
}

/**
 * Extracts a canonical `scheme://host[:port]` origin (no trailing slash, default ports omitted)
 * suitable for `WebViewCompat.addDocumentStartJavaScript` and permission origin comparisons.
 */
internal fun chattyExtractOrigin(url: String?): String? {
    if (url.isNullOrBlank()) return null
    val uri = try {
        Uri.parse(url.trim())
    } catch (_: Exception) {
        return null
    }
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "https" && scheme != "http") return null
    val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
    val port = uri.port
    val defaultPort = if (scheme == "https") 443 else 80
    return if (port == -1 || port == defaultPort) {
        "$scheme://$host"
    } else {
        "$scheme://$host:$port"
    }
}

/** Returns true iff [requestOrigin] and [expectedOrigin] resolve to the exact same web origin. */
internal fun chattyOriginsMatch(requestOrigin: String?, expectedOrigin: String?): Boolean {
    val expected = chattyExtractOrigin(expectedOrigin) ?: return false
    val actual = chattyExtractOrigin(requestOrigin) ?: return false
    return actual == expected
}

/**
 * Classifies a WebView navigation request:
 * - Only HTTPS (or local-dev HTTP on `localhost` / `127.0.0.1`) targeting [embedHost] stays in WebView.
 * - External `http`, `https`, `mailto`, and `tel` URLs open via an external system Intent.
 * - ALL other schemes (`file:`, `javascript:`, `content:`, `data:`, `intent:`, `null`, etc.) are BLOCKED.
 */
internal fun chattyClassifyWebViewUrl(uri: Uri?, embedHost: String?): ChattyWebViewNavAction {
    uri ?: return ChattyWebViewNavAction.BLOCK
    val scheme = uri.scheme?.lowercase() ?: return ChattyWebViewNavAction.BLOCK
    val host = uri.host?.lowercase()
    val normalizedEmbedHost = embedHost?.lowercase()?.takeIf { it.isNotBlank() }

    val isAllowedEmbedScheme = scheme == "https" ||
        (scheme == "http" && (host == "localhost" || host == "127.0.0.1"))
    if (isAllowedEmbedScheme && normalizedEmbedHost != null && host == normalizedEmbedHost) {
        return ChattyWebViewNavAction.ALLOW_IN_WEBVIEW
    }

    return when (scheme) {
        "http", "https", "mailto", "tel" -> ChattyWebViewNavAction.OPEN_EXTERNALLY
        else -> ChattyWebViewNavAction.BLOCK
    }
}

/**
 * Named `@JavascriptInterface` bridge class so R8/ProGuard consumer keep rules retain the
 * bridge class and `@JavascriptInterface` method cleanly in minified release builds.
 */
internal class ChattyAndroidJsBridge(
    private val mainHandler: Handler,
    private val onReady: () -> Unit,
    private val onMessage: () -> Unit,
    private val onClose: () -> Unit,
    private val onRequestNotificationPermission: (botName: String?) -> Unit,
) {
    // @JavascriptInterface methods execute on a WebView background thread — dispatch all
    // Compose state mutations and host callbacks onto the Android main looper.
    @JavascriptInterface
    fun postMessage(json: String) {
        val msg = try {
            JSONObject(json)
        } catch (_: Exception) {
            return
        }
        mainHandler.post {
            when (msg.optNullableString("type")) {
                "chatty:ready" -> onReady()
                "chatty:message" -> onMessage()
                "chatty:close" -> onClose()
                "chatty-request-notification" ->
                    onRequestNotificationPermission(msg.optNullableString("botName"))
            }
        }
    }
}

/**
 * The exact bridge protocol EmbedClient.tsx speaks to `window.parent` (read
 * from that file, not guessed). Outbound (page -> us): chatty:ready,
 * chatty:message, chatty:close, chatty-request-notification,
 * chatty-trigger-notification. Inbound (us -> page): chatty-notification-status,
 * chatty-fullscreen.
 */
internal const val BRIDGE_SHIM_JS = """
(function() {
  if (window.__chattyBridgeInstalled) { return; }
  window.__chattyBridgeInstalled = true;
  var fakeParent = new MessageChannel().port1;
  fakeParent.postMessage = function(data) {
      try { window.ChattyAndroidBridge.postMessage(JSON.stringify(data)); } catch (e) {}
  };
  try {
    Object.defineProperty(window, 'parent', { get: function() { return fakeParent; }, configurable: true });
  } catch (e) {}
  window.__chattyDeliver = function(json) {
    try {
      var data = JSON.parse(json);
      window.dispatchEvent(new MessageEvent('message', { data: data, origin: window.location.origin, source: fakeParent }));
    } catch (e) {}
  };
})();
"""

/**
 * Loads the bot's own web widget page (the exact code chatty.personaliai.com
 * serves at `/embed/{botId}`) in a hardened WebView — pixel-for-pixel and
 * feature-for-feature parity with the web widget. See [ChattyChatScreen] for the
 * pure Jetpack Compose alternative.
 *
 * @param onRequestNotificationPermission Called when the visitor taps the in-chat
 *   "enable notifications" control. This SDK never requests `POST_NOTIFICATIONS`
 *   itself — declare it in your host manifest and request it here.
 * @param onMicPermissionNeeded Called when the visitor taps the composer's mic
 *   button and `RECORD_AUDIO` isn't granted yet — declare `RECORD_AUDIO` (and
 *   `MODIFY_AUDIO_SETTINGS`) in your host manifest and request it here.
 * @param onLocationPermissionNeeded Same pattern as [onMicPermissionNeeded],
 *   for the composer's "share location" attach-menu option and
 *   `ACCESS_COARSE_LOCATION`.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ChattyEmbedScreen(
    botId: String,
    modifier: Modifier = Modifier,
    baseUrl: String = CHATTY_DEFAULT_EMBED_BASE_URL,
    voiceOnly: Boolean = false,
    onReady: (() -> Unit)? = null,
    onMessage: (() -> Unit)? = null,
    onClose: (() -> Unit)? = null,
    onRequestNotificationPermission: ((botName: String?) -> Unit)? = null,
    onMicPermissionNeeded: (() -> Unit)? = null,
    onLocationPermissionNeeded: (() -> Unit)? = null,
    /** Set false to hide the WebView (e.g. ChattyLauncher keeps this composed
     * but invisible while closed, to avoid reloading on every reopen). */
    visible: Boolean = true,
    /** Optional override for the widget API host when distinct from [baseUrl]. */
    apiBaseUrl: String = if (baseUrl.trimEnd('/') == CHATTY_DEFAULT_EMBED_BASE_URL) {
        CHATTY_DEFAULT_BASE_URL
    } else {
        baseUrl
    },
) {
    val context = LocalContext.current
    val embedUrl = remember(baseUrl, botId, voiceOnly) {
        val base = baseUrl.trimEnd('/')
        val encodedBotId = Uri.encode(botId)
        val params = mutableListOf("platform=android", "safeArea=true", "topInset=0")
        if (voiceOnly) params.add("voice=only")
        "$base/embed/$encodedBotId?" + params.joinToString("&")
    }
    val embedHost = remember(embedUrl) { Uri.parse(embedUrl).host }
    val embedOrigin = remember(embedUrl) { chattyExtractOrigin(embedUrl) }

    val latestOnReady by rememberUpdatedState(onReady)
    val latestOnMessage by rememberUpdatedState(onMessage)
    val latestOnClose by rememberUpdatedState(onClose)
    val latestOnRequestNotif by rememberUpdatedState(onRequestNotificationPermission)
    val latestOnMicNeeded by rememberUpdatedState(onMicPermissionNeeded)
    val latestOnLocationNeeded by rememberUpdatedState(onLocationPermissionNeeded)

    var pageReady by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf(false) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var isOnline by remember { mutableStateOf(true) }
    var notifGranted by remember { mutableStateOf(hasPostNotificationsPermission(context)) }
    var theme by remember { mutableStateOf<ChattyTheme?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    var filePathCallback by remember { mutableStateOf<android.webkit.ValueCallback<Array<Uri>>?>(null) }
    val fileChooserLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val callback = filePathCallback
        filePathCallback = null
        if (callback == null) return@rememberLauncherForActivityResult
        val data = result.data
        val uris = if (result.resultCode == android.app.Activity.RESULT_OK) {
            when {
                data?.clipData != null -> (0 until data.clipData!!.itemCount)
                    .map { data.clipData!!.getItemAt(it).uri }
                    .toTypedArray()
                data?.data != null -> arrayOf(data.data!!)
                else -> null
            }
        } else null
        callback.onReceiveValue(uris)
    }

    LaunchedEffect(botId, apiBaseUrl) {
        try {
            theme = ChattyClient(botId, apiBaseUrl).getTheme()
        } catch (_: Exception) {
            // Loading/offline screens fall back to the "minimal" design — the
            // embedded page itself owns all real theming regardless.
        }
    }
    val designId = chattyNormalizeWidgetStyle(theme?.widgetStyle)
    val t = chattyDesignTokens[designId] ?: chattyDesignTokens.getValue("minimal")

    // Connectivity — proper offline handling, not a blank/broken WebView.
    DisposableEffect(Unit) {
        val cm = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        fun currentlyOnline(): Boolean {
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
        isOnline = currentlyOnline()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { isOnline = currentlyOnline() }
            override fun onLost(network: Network) { isOnline = currentlyOnline() }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                isOnline = currentlyOnline()
            }
        }
        cm.registerNetworkCallback(NetworkRequest.Builder().build(), callback)
        onDispose { cm.unregisterNetworkCallback(callback) }
    }

    // Re-check POST_NOTIFICATIONS on resume — never requested by this SDK itself.
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                notifGranted = hasPostNotificationsPermission(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(pageReady, notifGranted) {
        if (pageReady) {
            deliverToPage(webViewRef, JSONObject().apply {
                put("type", "chatty-notification-status")
                put("granted", notifGranted)
            })
        }
    }

    fun retry() {
        loadError = false
        pageReady = false
        reloadKey += 1
    }

    if (!isOnline) {
        OfflineOrErrorState(
            title = "You're offline",
            body = "Check your connection and try again.",
            bg = t.containerBg,
            fg = t.headerText,
            onRetry = ::retry,
        )
        return
    }
    if (loadError) {
        OfflineOrErrorState(title = "Couldn't load chat", body = null, bg = t.containerBg, fg = t.headerText, onRetry = ::retry)
        return
    }

    Box(modifier = modifier.fillMaxSize().background(t.containerBg).statusBarsPadding().imePadding()) {
        key(embedOrigin) {
            DisposableEffect(embedOrigin) {
                onDispose {
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = null
                    webViewRef?.let { wv ->
                        wv.removeJavascriptInterface(JS_BRIDGE_NAME)
                        wv.stopLoading()
                        wv.webChromeClient = null
                        wv.webViewClient = WebViewClient()
                        wv.destroy()
                    }
                    webViewRef = null
                }
            }

            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.mediaPlaybackRequiresUserGesture = false
                        settings.setGeolocationEnabled(true)
                        settings.textZoom = 100
                        overScrollMode = WebView.OVER_SCROLL_NEVER
                        isVerticalScrollBarEnabled = false

                        val mainHandler = Handler(Looper.getMainLooper())
                        val jsBridge = ChattyAndroidJsBridge(
                            mainHandler = mainHandler,
                            onReady = {
                                pageReady = true
                                latestOnReady?.invoke()
                            },
                            onMessage = { latestOnMessage?.invoke() },
                            onClose = { latestOnClose?.invoke() },
                            onRequestNotificationPermission = { botName ->
                                latestOnRequestNotif?.invoke(botName)
                            },
                        )
                        addJavascriptInterface(jsBridge, JS_BRIDGE_NAME)

                        if (embedOrigin != null && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                            WebViewCompat.addDocumentStartJavaScript(this, BRIDGE_SHIM_JS, setOf(embedOrigin))
                        }

                        webChromeClient = object : android.webkit.WebChromeClient() {
                            override fun onGeolocationPermissionsShowPrompt(
                                origin: String?,
                                callback: android.webkit.GeolocationPermissions.Callback?,
                            ) {
                                if (!chattyOriginsMatch(origin, embedOrigin)) {
                                    callback?.invoke(origin, false, false)
                                    return
                                }
                                val granted = ContextCompat.checkSelfPermission(
                                    context,
                                    android.Manifest.permission.ACCESS_COARSE_LOCATION,
                                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                if (!granted) latestOnLocationNeeded?.invoke()
                                callback?.invoke(origin, granted, false)
                            }

                            override fun onPermissionRequest(request: android.webkit.PermissionRequest?) {
                                request ?: return
                                if (!chattyOriginsMatch(request.origin?.toString(), embedOrigin)) {
                                    request.deny()
                                    return
                                }
                                val wantsAudio = request.resources.contains(
                                    android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE,
                                )
                                val micGranted = ContextCompat.checkSelfPermission(
                                    context,
                                    android.Manifest.permission.RECORD_AUDIO,
                                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                                if (wantsAudio && micGranted) {
                                    request.grant(arrayOf(android.webkit.PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                                } else {
                                    if (wantsAudio) latestOnMicNeeded?.invoke()
                                    request.deny()
                                }
                            }

                            override fun onShowFileChooser(
                                webView: WebView?,
                                callback: android.webkit.ValueCallback<Array<Uri>>?,
                                params: android.webkit.WebChromeClient.FileChooserParams?,
                            ): Boolean {
                                val intent = params?.createIntent() ?: return false
                                filePathCallback?.onReceiveValue(null)
                                filePathCallback = callback
                                return try {
                                    fileChooserLauncher.launch(intent)
                                    true
                                } catch (_: Exception) {
                                    filePathCallback = null
                                    false
                                }
                            }

                            override fun onJsAlert(
                                view: WebView?,
                                url: String?,
                                message: String?,
                                result: android.webkit.JsResult?,
                            ): Boolean {
                                result?.cancel()
                                return true
                            }
                        }

                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
                                    chattyOriginsMatch(url, embedOrigin)
                                ) {
                                    view?.evaluateJavascript(BRIDGE_SHIM_JS, null)
                                }
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: android.webkit.WebResourceError?,
                            ) {
                                if (request?.isForMainFrame == true) loadError = true
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean {
                                val uri = request?.url
                                return when (chattyClassifyWebViewUrl(uri, embedHost)) {
                                    ChattyWebViewNavAction.ALLOW_IN_WEBVIEW -> false
                                    ChattyWebViewNavAction.OPEN_EXTERNALLY -> {
                                        if (uri != null) openExternally(context, uri)
                                        true
                                    }
                                    ChattyWebViewNavAction.BLOCK -> true
                                }
                            }
                        }
                        tag = reloadKey to embedUrl
                        loadUrl(embedUrl)
                        webViewRef = this
                    }
                },
                update = { view ->
                    val currentTag = reloadKey to embedUrl
                    if (view.tag != currentTag) {
                        view.tag = currentTag
                        pageReady = false
                        view.loadUrl(embedUrl)
                    }
                    view.visibility = if (visible) android.view.View.VISIBLE else android.view.View.GONE
                },
            )
        }
        if (!pageReady && visible) {
            Box(Modifier.fillMaxSize().background(t.containerBg), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = t.userBubbleBg)
            }
        }
    }
}

private fun hasPostNotificationsPermission(context: android.content.Context): Boolean =
    android.os.Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED

private fun deliverToPage(webView: WebView?, payload: JSONObject) {
    val js = "window.__chattyDeliver && window.__chattyDeliver(${JSONObject.quote(payload.toString())});"
    webView?.evaluateJavascript(js, null)
}

private fun openExternally(context: android.content.Context, uri: Uri) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
    } catch (_: Exception) {
        // No app can handle it — fail silently without crashing the host app.
    }
}

@Composable
private fun OfflineOrErrorState(
    title: String,
    body: String?,
    bg: androidx.compose.ui.graphics.Color,
    fg: androidx.compose.ui.graphics.Color,
    onRetry: () -> Unit,
) {
    Box(Modifier.fillMaxSize().background(bg), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(title, color = fg, style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
            if (body != null) {
                Text(body, color = fg.copy(alpha = 0.7f), modifier = Modifier.padding(top = 6.dp, bottom = 16.dp))
            } else {
                androidx.compose.foundation.layout.Spacer(Modifier.padding(top = 8.dp))
            }
            Button(onClick = onRetry) { Text("Retry") }
        }
    }
}

/** Standalone LiveKit voice-agent surface using the official Chatty web UI. */
@Composable
fun ChattyVoiceScreen(
    botId: String,
    modifier: Modifier = Modifier,
    baseUrl: String = CHATTY_DEFAULT_EMBED_BASE_URL,
    onReady: (() -> Unit)? = null,
    onClose: (() -> Unit)? = null,
    onMicPermissionNeeded: (() -> Unit)? = null,
) {
    ChattyEmbedScreen(
        botId = botId,
        modifier = modifier,
        baseUrl = baseUrl,
        voiceOnly = true,
        onReady = onReady,
        onClose = onClose,
        onMicPermissionNeeded = onMicPermissionNeeded,
    )
}
