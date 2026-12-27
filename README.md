# Albus Android SDK

Official Kotlin / Android SDK for the **Albus** in-app customer messenger, help center, feedback board, changelog, and native FCM push notifications.

## Requirements

- Android `minSdk 24` (Android 7.0+)
- `compileSdk 35`
- Java 17 / Kotlin 2.0+

## Installation

### Gradle (Maven Central / JitPack)

Add the dependency to your app module's `build.gradle.kts`:

```kotlin
dependencies {
    implementation("app.usealbus:albus-android:0.1.0")
}
```

Or via [JitPack](https://jitpack.io/#PlaybookMediaLLC/albus-android):

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

dependencies {
    implementation("com.github.PlaybookMediaLLC.albus-android:albus-android:0.1.0")
}
```

## Quick Start

### 1. Configure once at startup

Call `Albus.configure` in your `Application.onCreate()` or launcher `Activity`. Sessions are encrypted at rest with AndroidX Security Crypto (`EncryptedSharedPreferences` + `AES256_GCM` `MasterKey`) by default.

```kotlin
import app.usealbus.android.Albus
import app.usealbus.core.AlbusConfiguration
import app.usealbus.core.AlbusTheme

Albus.configure(
    context = applicationContext,
    configuration = AlbusConfiguration(
        instanceUrl = "https://support.acme.com",
        workspace = "acme",
        theme = AlbusTheme.AUTO,
        debug = BuildConfig.DEBUG, // Secret-free diagnostic logging
    ),
)
```

### 2. Present the Messenger

Open the full-screen messenger Activity or deep-link straight to a conversation:

```kotlin
import app.usealbus.core.AlbusPresentOptions
import app.usealbus.core.AlbusView

// Open full-screen messenger
Albus.present(activity, AlbusPresentOptions(view = AlbusView.MESSAGES))

// Deep-link directly to a conversation
Albus.present(
    activity,
    AlbusPresentOptions(
        view = AlbusView.MESSAGES,
        conversationId = "conv_01h...",
    ),
)
```

#### Embeddable View (`AlbusMessengerView`)

You can also embed `AlbusMessengerView` directly inside any Activity, Fragment, or bottom sheet:

```xml
<app.usealbus.android.AlbusMessengerView
    android:id="@+id/albusMessengerView"
    android:layout_width="match_parent"
    android:layout_height="match_parent" />
```

```kotlin
val messengerView = findViewById<AlbusMessengerView>(R.id.albusMessengerView)
messengerView.bind()
```

### 3. Identifying Customers Safely

> **Security Warning:** Always mint `ssoToken` HS256 JWTs on your own backend server using your workspace widget secret. **Never** bundle your widget secret or sign JWTs inside your Android application binary.

```kotlin
val ssoToken = yourBackendApi.fetchSignedAlbusToken()
val result = Albus.identify(ssoToken)
```

If the user previously chatted anonymously, `Albus.identify` automatically forwards the stored anonymous session token (both as `Authorization: Bearer` and in `previousToken`) so prior conversations merge cleanly into the verified customer profile, and re-registers any stored FCM push token.

### 4. Logout

Call `Albus.logout()` when a user signs out of your app. This unregisters the device push token, revokes the widget session on the server, clears encrypted local storage, clears pending WebView commands, and resets the unread count to `0`:

```kotlin
Albus.logout()
```

### 5. Unread Count & Events

Unread counts stay current via live WebView events while the messenger is open and refresh automatically when your app returns to the foreground — with zero background polling:

```kotlin
val sub = Albus.onUnreadCountChange { count ->
    updateBadge(count)
}

// Fetch on demand:
val count = Albus.getUnreadCount()

// Unsubscribe when finished:
sub.unsubscribe()
```

### 6. Firebase Cloud Messaging (FCM) Push Notifications

Forward token refreshes and incoming messages in your `FirebaseMessagingService`:

```kotlin
class MyFirebaseMessagingService : FirebaseMessagingService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onNewToken(token: String) {
        scope.launch {
            Albus.setPushToken(token = token, appId = packageName)
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        val data = remoteMessage.data
        if (!Albus.isAlbusPush(data)) return

        // Returns false when the user is already viewing this conversation.
        if (!Albus.shouldShowForeground(data)) return

        showNotification(remoteMessage)
    }
}
```

When the user taps the notification (in your launcher Activity's `onCreate` / `onNewIntent`):

```kotlin
if (Albus.isAlbusPush(intent.extras)) {
    lifecycleScope.launch {
        Albus.handlePush(intent.extras, this@MainActivity)
    }
}
```

### 7. Runtime Customization & Debug Logging

```kotlin
Albus.setLocale("fr")
Albus.setTheme(AlbusTheme.DARK)
Albus.setMetadata(mapOf("plan" to "enterprise", "appVersion" to BuildConfig.VERSION_NAME))
```

When `debug = true` is set in `AlbusConfiguration`, diagnostic logs scrub sensitive keys (`token`, `secret`, `key`, `auth`) and never emit session tokens, `ssoToken` JWTs, or raw FCM device tokens.

## Security & WebView Hardening

- Loads `{instanceUrl}/api/quills-public/{workspace}/widget/native` inside a hardened Android `WebView`.
- Locks in-WebView navigation strictly to your configured `instanceUrl` origin (`about:blank` allowed; external `http(s)` links and `window.open` popups routed to the OS browser; `file:`, `content:`, `javascript:`, `data:` blocked).
- Disables `allowFileAccess`, `allowContentAccess`, `allowFileAccessFromFileURLs`, `allowUniversalAccessFromFileURLs`, and mixed content (`MIXED_CONTENT_NEVER_ALLOW`).
- Fail-closed origin validation on inbound `window.QuillsAndroid.postMessage` bridge messages (reads `webView.url` on the Android main thread before dispatching).
- Double JSON serialization for outbound `window.QuillsNative.receive(...)` commands.

## Modules & Development

- `:albus-core` — Pure Kotlin/JVM protocol, API client, storage, push parsing, bridge, and controller engine (zero external runtime dependencies beyond `kotlinx-coroutines-core`).
- `:albus-android` — Android library (`Albus`, `EncryptedPrefsStorage`, `AlbusWebView`, `AlbusMessengerView`, `AlbusMessengerActivity`).
- `:example` — Sample Android application demonstrating messaging, identify/logout, unread badge, and FCM integration.

Run pure-JVM core tests anywhere (no Android SDK required):

```bash
./gradlew -Palbus.coreOnly=true :albus-core:test
```

Run full Android tests, lint, and debug APKs (requires Android SDK 35):

```bash
./gradlew :albus-core:test :albus-android:testDebugUnitTest :albus-android:lintDebug :albus-android:assembleDebug :example:assembleDebug
```

## License

MIT © [PlaybookMedia LLC](./LICENSE)
