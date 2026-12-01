<div align="center">

# Chatty Android SDK

**Jetpack Compose UI & Kotlin API client for [Chatty](https://github.com/PersonaliAI/chatty).**

Drop an on-brand AI support chat and LiveKit voice surface into any Android app in minutes — choose
between the pure Jetpack Compose [`ChattyChatScreen`](#chattychatscreen) talking directly to
`/api/widget/*`, or the hardened full-parity [`ChattyEmbedScreen`](#chattyembedscreen) /
[`ChattyLauncher`](#chattylauncher) / [`ChattyVoiceScreen`](#chattyvoicescreen) surfaces.

[![CI](https://github.com/PersonaliAI/chatty-android-sdk/actions/workflows/ci.yml/badge.svg)](https://github.com/PersonaliAI/chatty-android-sdk/actions/workflows/ci.yml)
[![Release](https://jitpack.io/v/PersonaliAI/chatty-android-sdk.svg)](https://jitpack.io/#PersonaliAI/chatty-android-sdk)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![minSdk 24](https://img.shields.io/badge/minSdk-24-brightgreen.svg)](#requirements)
[![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white)](#requirements)
[![Stars](https://img.shields.io/github/stars/PersonaliAI/chatty-android-sdk?style=social)](https://github.com/PersonaliAI/chatty-android-sdk/stargazers)

[Install](#install) · [Quick start](#quick-start) · [Design gallery](#design-gallery) · [API reference](#api-reference) · [Permissions](#permissions) · [Example app](#example-app)

</div>

---

## Why this SDK

| | |
|---|---|
| **Two UI modes — native Compose or full-parity embed** | Use [`ChattyChatScreen`](#chattychatscreen) for a 100% native Jetpack Compose UI (with SSE token streaming, CommonMark + GFM tables + LaTeX math, emoji picker, attachments, and mic transcription), or [`ChattyEmbedScreen`](#chattyembedscreen) / [`ChattyLauncher`](#chattylauncher) for pixel-for-pixel parity with the hosted web widget inside a hardened, origin-locked WebView. |
| **Credentialed visitor identity & push support** | [`ChattyClient`](#chattyclient) and [`ChattyViewModel`](#chattyviewmodel) support capability-backed `ci-*` sessions (`POST /api/widget/identity` + `X-Chatty-Visitor`), customer-signed JWT verification (`identify()`), session revocation (`logout()`), encrypted local storage via Android Keystore, and push token registration (`registerPushToken()`). |
| **LiveKit voice ready** | Call `ChattyClient(botId).createVoiceToken(...)` (with `roomNonce` & `voiceLanguage`), `getVoiceConfig()`, `keepaliveVoice()`, and `resetVoiceSession()` for native LiveKit integration — or drop in [`ChattyVoiceScreen`](#chattyvoicescreen) for a turnkey voice-only surface. |
| **Zero forced dangerous permissions** | The SDK manifest declares only `INTERNET` and `ACCESS_NETWORK_STATE`. Optional mic, notification, and location capabilities are strictly opt-in in your host app's manifest. |
| **Matches your dashboard automatically** | Fetches the bot's theme and renders with all 10 Chatty design presets, custom per-section color overrides, corner radii, and launcher shapes chosen in the dashboard. |

## Install

### Via Maven Central

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("com.personaliai:chatty-android-sdk:1.2.3")
}
```

### Via JitPack

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}
```

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("com.github.PersonaliAI:chatty-android-sdk:v1.2.3")
}
```

<details>
<summary><strong>As a local module</strong> (building from source)</summary>

<br>

```kotlin
// settings.gradle.kts
include(":chatty-sdk")
project(":chatty-sdk").projectDir = file("../chatty-android-sdk/chatty-sdk")
```

```kotlin
// app/build.gradle.kts
dependencies {
    implementation(project(":chatty-sdk"))
}
```

</details>

## Quick start

Find your bot ID in the Chatty dashboard under **Embed & Integrate → Android SDK**.

**Floating launcher** *(recommended)* — a themed floating bubble that opens a persistent full-screen
[`ChattyEmbedScreen`](#chattyembedscreen) panel without reloading on reopen:

```kotlin
@Composable
fun AppRoot() {
    Box(Modifier.fillMaxSize()) {
        // ...your app content...
        ChattyLauncher(botId = "YOUR_BOT_ID")
    }
}
```

**Pure Jetpack Compose full-screen chat** — zero WebView, streams replies token-by-token over SSE:

```kotlin
@Composable
fun SupportScreen() {
    ChattyChatScreen(botId = "YOUR_BOT_ID", modifier = Modifier.fillMaxSize())
}
```

**Standalone LiveKit voice screen**:

```kotlin
@Composable
fun VoiceSupportScreen(onRequestMic: () -> Unit) {
    ChattyVoiceScreen(
        botId = "YOUR_BOT_ID",
        modifier = Modifier.fillMaxSize(),
        onMicPermissionNeeded = onRequestMic,
    )
}
```

## Design gallery

The SDK ships all 10 Chatty widget designs as Compose color/radius tokens, ported 1:1 from the
web widget's `globals.css`, including legacy `widget_style` IDs and dashboard `color_scheme` overrides.

| Design | Accent |
|---|---|
| `minimal` | ![#1c1a15](https://img.shields.io/badge/%20-1c1a15?style=flat-square&color=1c1a15) |
| `playful` | ![#ff8a5c](https://img.shields.io/badge/%20-ff8a5c?style=flat-square&color=ff8a5c) |
| `corporate` | ![#1c2e4a](https://img.shields.io/badge/%20-1c2e4a?style=flat-square&color=1c2e4a) |
| `dark-sleek` | ![#00e5c7](https://img.shields.io/badge/%20-00e5c7?style=flat-square&color=00e5c7) |
| `gradient-glow` | ![#a855f7](https://img.shields.io/badge/%20-a855f7?style=flat-square&color=a855f7) |
| `glassmorphism` | ![#8f6ff0](https://img.shields.io/badge/%20-8f6ff0?style=flat-square&color=8f6ff0) |
| `ecommerce` | ![#0f9d8c](https://img.shields.io/badge/%20-0f9d8c?style=flat-square&color=0f9d8c) |
| `healthcare-calm` | ![#6f9c7d](https://img.shields.io/badge/%20-6f9c7d?style=flat-square&color=6f9c7d) |
| `neubrutalism` | ![#ff3d67](https://img.shields.io/badge/%20-ff3d67?style=flat-square&color=ff3d67) |
| `luxury-editorial` | ![#161412](https://img.shields.io/badge/%20-161412?style=flat-square&color=161412) |

## API reference

### `ChattyLauncher`

```kotlin
@Composable
fun ChattyLauncher(
    botId: String,
    baseUrl: String = CHATTY_DEFAULT_BASE_URL,
    host: String? = null,
    position: ChattyPosition = ChattyPosition.BOTTOM_END,
    color: Color? = null,
    onRequestNotificationPermission: ((botName: String?) -> Unit)? = null,
    onMicPermissionNeeded: (() -> Unit)? = null,
    onLocationPermissionNeeded: (() -> Unit)? = null,
    embedBaseUrl: String? = null,
)
```

| Param | Description |
|---|---|
| `botId` | **Required.** Your bot's ID from the dashboard. |
| `baseUrl` | Chatty API base URL. Defaults to `https://api.chatty.personaliai.com`. Forwarded to `ChattyEmbedScreen` for custom/self-hosted deployments. |
| `host` | Advisory host string forwarded to theme requests (not used for access control). |
| `position` | Corner the launcher bubble docks to (`BOTTOM_END` or `BOTTOM_START`). |
| `color` | Overrides the launcher button color. Defaults to the bot's dashboard design/override. |
| `onRequestNotificationPermission` | Forwarded to `ChattyEmbedScreen` when the user taps enable notifications. |
| `onMicPermissionNeeded` | Forwarded to `ChattyEmbedScreen` when the user taps the mic button without `RECORD_AUDIO`. |
| `onLocationPermissionNeeded` | Forwarded to `ChattyEmbedScreen` when the user taps Share Location without `ACCESS_COARSE_LOCATION`. |
| `embedBaseUrl` | Optional embed web origin override when your hosted embed UI and API live on different custom domains. |

### `ChattyEmbedScreen` & `ChattyVoiceScreen`

```kotlin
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
    visible: Boolean = true,
    apiBaseUrl: String = ...,
)

@Composable
fun ChattyVoiceScreen(
    botId: String,
    modifier: Modifier = Modifier,
    baseUrl: String = CHATTY_DEFAULT_EMBED_BASE_URL,
    onReady: (() -> Unit)? = null,
    onClose: (() -> Unit)? = null,
    onMicPermissionNeeded: (() -> Unit)? = null,
)
```

WebView hardening built in:
- Origin-scoped document-start JS bridge (`setOf(embedOrigin)`) with R8/ProGuard consumer rules preserving `ChattyAndroidJsBridge`.
- Fail-closed navigation policy: only HTTPS (or `http://localhost` / `http://127.0.0.1`) on the embed host stays in the WebView; external `http`/`https`/`mailto`/`tel` links open in system apps; `file:`, `javascript:`, `content:`, `data:`, `intent:`, and unknown schemes are blocked.
- Permission and geolocation requests verify that the requesting origin strictly matches the embed origin before reflecting already-granted host permissions.
- Full `WebView` teardown (`removeJavascriptInterface`, `stopLoading()`, `destroy()`) on disposal.

### `ChattyChatScreen`

```kotlin
@Composable
fun ChattyChatScreen(
    botId: String,
    baseUrl: String = CHATTY_DEFAULT_BASE_URL,
    host: String? = null,
    hostKey: String = "app",
    modifier: Modifier = Modifier,
    onMessage: ((ChattyMessage) -> Unit)? = null,
    onNotificationBellPress: (() -> Unit)? = null,
    onClose: (() -> Unit)? = null,
    enableVoiceNotes: Boolean = true,
    enableNotificationBell: Boolean = true,
    enableLocationSharing: Boolean = true,
)
```

- Pure Jetpack Compose UI — streams replies live via `sendTextStream()` with automatic fallback to `sendMessage()`.
- Supports IME Send (`KeyboardActions`), CommonMark + GFM tables + LaTeX math (with URL scheme validation allowing only `https:`, `http:`, `mailto:`), emoji picker, attachments, and voice note transcription.
- Releases `MediaRecorder` and cleans temporary cache files automatically in `DisposableEffect`.

### `ChattyClient`

```kotlin
val client = ChattyClient(
    botId = "YOUR_BOT_ID",
    baseUrl = CHATTY_DEFAULT_BASE_URL, // optional
    host = null,                        // optional
    initialVisitorToken = null,         // optional
)

// 1. Credentialed visitor session (attaches X-Chatty-Visitor automatically to all /api/widget/* calls)
val identity = client.ensureIdentity()
// Or bind a customer-signed HS256 identity JWT:
val verified = client.identify(signedIdentityJwt)
// Revoke session family on sign-out:
client.logout()

// 2. Streaming chat (SSE) & non-streaming chat
val streamResult = client.sendMessageStream(
    sessionId = identity.sessionId,
    text = "Hello!",
    onPaused = { /* human agent took over */ },
) { token ->
    print(token)
}
val reply = client.sendMessage(identity.sessionId, "Hello!")

// 3. Push notifications, feedback, CSAT
client.registerPushToken(token = fcmToken, platform = "android", deviceId = deviceId)
client.submitFeedback(identity.sessionId, rating = "up") // "up" | "down"
client.submitCsat(identity.sessionId, rating = 5, comment = "Super helpful!")

// 4. LiveKit voice
val voiceConfig = client.getVoiceConfig()
val voiceToken = client.createVoiceToken(
    sessionId = identity.sessionId,
    participantName = "Alex",
    roomNonce = "reconnect-nonce-1234",
    voiceLanguage = "en-US",
)
client.keepaliveVoice()
client.resetVoiceSession()
```

### `ChattyViewModel` & Pluggable Encrypted Storage

`ChattyViewModel` exposes `identify(identityToken)`, `logout()`, `registerPushToken(token, platform, deviceId)`, `sendTextStream(text)`, `sendText(text)`, `sendImage(...)`, `transcribeVoiceNote(...)`, and `clearChat()`.

By default, all SDK state is consolidated into `chatty_sdk_prefs` and sensitive visitor credentials are encrypted at rest with Android Keystore AES-256-GCM (`KeystoreEncryptedChattyStorage`). Host apps can plug in a custom storage implementation (such as `EncryptedSharedPreferences`) globally via `ChattySession.storageProvider`:

```kotlin
ChattySession.storageProvider = { context ->
    SharedPreferencesChattyStorage(myEncryptedSharedPreferences)
}
```

## Permissions

The SDK's own `AndroidManifest.xml` declares **only** two normal (install-time) permissions:

- `android.permission.INTERNET`
- `android.permission.ACCESS_NETWORK_STATE`

**No dangerous permissions are merged into your app automatically.** If you want to enable optional
mic, notification-bell, or location-sharing features, declare the corresponding permissions in **your
host app's** `AndroidManifest.xml` and request them at runtime from your own UI (or inside the
`onMicPermissionNeeded` / `onRequestNotificationPermission` / `onLocationPermissionNeeded` callbacks):

```xml
<!-- Host app AndroidManifest.xml — declare only the optional capabilities you want -->
<uses-permission android:name="android.permission.RECORD_AUDIO" />
<uses-permission android:name="android.permission.MODIFY_AUDIO_SETTINGS" /> <!-- needed for WebView audio routing -->
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
```

| Optional permission | Used for | SDK behavior when not granted |
|---|---|---|
| `RECORD_AUDIO` (+ `MODIFY_AUDIO_SETTINGS` for WebView) | Voice notes in `ChattyChatScreen` & LiveKit/mic in `ChattyEmbedScreen`/`ChattyVoiceScreen` | Hidden in `ChattyChatScreen`; triggers `onMicPermissionNeeded` in `ChattyEmbedScreen`/`ChattyVoiceScreen` |
| `POST_NOTIFICATIONS` (Android 13+) | Notification bell in `ChattyChatScreen` & notification toggle in `ChattyEmbedScreen` | Hidden in `ChattyChatScreen`; triggers `onRequestNotificationPermission` in `ChattyEmbedScreen` |
| `ACCESS_COARSE_LOCATION` | Share Location option in attach menu | Hidden in `ChattyChatScreen`; triggers `onLocationPermissionNeeded` in `ChattyEmbedScreen` |

Camera and Photo Library/Document pickers use system intents and Storage Access Framework (`OpenDocument` / `GetContent` / `TakePicturePreview`) and require no runtime storage or camera permissions.

## Example app

[`chatty-example-app/`](chatty-example-app) is a runnable Compose app demonstrating both the floating
launcher and full-screen embedded chat with opt-in contextual runtime permissions. Open
`chatty-example-app/` in Android Studio or run:

```bash
cd chatty-example-app && ./gradlew :app:installDebug
```

## Requirements

- `minSdk 24+`
- Kotlin, Jetpack Compose (Material3)
- **[Core library desugaring](https://developer.android.com/studio/write/java8-support#library-desugaring)
  enabled in your app module** (`java.time` desugared down to `minSdk 24`):

  ```kotlin
  // app/build.gradle.kts
  android {
      compileOptions {
          isCoreLibraryDesugaringEnabled = true
      }
  }
  dependencies {
      coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.3")
  }
  ```

---

<div align="center">

**[Contributing](CONTRIBUTING.md)** — bug reports, design-parity fixes, and PRs are welcome.

Licensed under [MIT](LICENSE) © PersonaliAI

</div>
