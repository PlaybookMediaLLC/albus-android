# Albus Android Example App

Runnable sample Android application demonstrating:

- `Albus.configure(...)` with `EncryptedPrefsStorage`
- Opening the full-screen messenger (`Albus.present`) and deep-linking to a specific conversation
- Identifying customers with a server-signed `ssoToken` and logging out cleanly (`Albus.logout`)
- Observing live unread counts (`Albus.onUnreadCountChange` + `Albus.getUnreadCount`)
- Integrating `FirebaseMessagingService` (`setPushToken`, `isAlbusPush`, `shouldShowForeground`, `handlePush`)

## Running Locally

1. Open the repository root in Android Studio (JDK 17, Android SDK 35).
2. Update `instanceUrl` and `workspace` in `ExampleApplication.kt` to point at your Albus / Quills instance.
3. (Optional, for FCM push notifications) Add your Firebase `google-services.json` into `example/`, apply the `com.google.gms.google-services` plugin, and uncomment `ExampleFirebaseMessagingService` in `example/src/main/AndroidManifest.xml`.
4. Run the `:example` configuration on an Android emulator or device (API 24+).
