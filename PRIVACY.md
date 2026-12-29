# Privacy

Open WebUI Android is a client for an Open WebUI server that you choose and control.
The app has no analytics, crash reporting, advertising, or telemetry SDKs, and it
does not communicate with any server other than the one you configure.

## What the app handles

- **Server address and preferences** — stored locally on your device (DataStore),
  including any custom Explain/Summarize share prompts you enter in Settings.
- **Account email and password** — used only to sign in to your Open WebUI server.
  The password is not stored. After sign-in, the app keeps the server-issued session
  tokens encrypted with Android Keystore (AES-GCM).
- **Chats, messages, uploads and shared content** — sent only to your Open WebUI
  server (and to whatever model provider that server is configured with). Shared
  files are copied into the app's private cache while they are uploaded; temporary
  share copies are pruned and cleared on sign-out, and camera captures are cleared
  on sign-out.
- **WebView data** — cookies, local storage, cache and form data for your server's
  web UI. Signing out or changing the server clears this data.
- **Notifications** — notification content is generated on-device from chat data
  fetched from your server. Notifications are hidden on secure lock screens. Reply
  watching runs only while a reply is pending and stops when it finishes, times out
  (30 minutes), is cancelled, notifications are disabled, or you sign out.

## Network security

HTTPS is expected. Plain HTTP is allowed only after an explicit warning and only
for servers on your local network; the app rejects public HTTP addresses. Android's
manifest permits cleartext so a local HTTP server can work, while WebView mixed
content and other-origin requests are blocked.

## Permissions

- **Internet** — talk to your Open WebUI server.
- **Notifications** — tell you when a reply finishes in the background (Android 13+
  asks at the time notifications are first needed).
- **Camera / microphone** — only when you choose to take a photo or use voice input
  inside the Open WebUI web UI.
- **Modify audio settings** — normal Android permission required by the WebView to select
  the microphone for voice input; it does not prompt or change your audio settings.
- **Foreground service (data sync)** — run the reply watcher while a reply is pending
  and show the required "Waiting for reply" notice.

## Backup

Android backup and device-to-device transfer are disabled for app data.

## Removing your data

Sign out in Settings, or clear the app's storage/uninstall the app, to remove local
data. Signing out also revokes the session on your server when it is reachable.
