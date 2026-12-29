# Open WebUI Android

An unofficial Android app that wraps your self-hosted [Open WebUI](https://github.com/open-webui/open-webui)
v0.14.x server in a phone app. It keeps Open WebUI's own web UI for chatting and adds
two things a mobile browser does poorly:

- **Reply notifications** when a reply finishes after you leave the app.
- **Share-menu items** to start a new chat from text, links, images or files with
  **Explain**, **Summarize**, **Translate**, or **Ask** directly from Android's share sheet.

It talks to a stock Open WebUI server with no plugins or server-side changes.

## Requirements

- Android 10 or newer (API 29+).
- An Open WebUI **v0.14.x** server reachable from the phone. Bearer sessions and
  WebSocket support must be enabled (both are Open WebUI defaults). If the server runs
  multiple workers, configure Redis for WebSocket events as Open WebUI documents.
- One server and one account at a time. Email + password sign-in (with MFA code
  verification) and browser sign-in fallback are supported.
- HTTPS is expected. Plain HTTP is allowed only after an explicit warning for a server
  on your local network; public `http://` addresses are rejected. Self-signed
  certificates are not supported.

Servers whose `/api/version` is not `0.14.x` still open in web-only chat mode (Open
WebUI's own web login), with sharing and reply notifications disabled and explained in
Settings.

## Install

Download the signed APK from the **Releases** page and install it on your device
(allow installation from your browser or file manager), or install over ADB:

```bash
adb install -r openwebui-android-1.6.10.apk
```

## Use

1. **Server setup** — enter your server address; the app checks `/api/version` and shows
   the version. For a local `http://` server you must confirm the unencrypted warning.
2. **Sign in** — use your Open WebUI email and password. If the server returns an MFA
   challenge, enter the authenticator or recovery code. If direct app sessions are
   refused by server policy, use **Sign in with browser**, which completes through a
   loopback PKCE redirect.
3. **Chat** — the full Open WebUI web UI runs in the app. Back navigates web history
   first; links to other sites open in your browser. File picker, camera, microphone,
   downloads, and copy/paste work as in the web UI.
4. **Share into the app** — Android's share sheet (and the text-selection **Process
   text** menu) lists **Explain**, **Summarize**, **Translate**, and **Ask** as four
   separate Open WebUI items:
   - **Explain** starts a new chat with the content quoted above the prompt (`> ` lines
     with a blank line before it), uploads attachments, and opens the chat. The Explain
     prompt (default asks for a factual, concise, easily understandable answer using
     bullet points and Markdown, plus the definition and etymology for a single
     non-proper-noun term) is customizable in Settings.
   - **Summarize** starts a new chat with the content quoted above the Summarize prompt
     (same default style), also customizable in Settings.
   - **Translate** starts a new chat with the content quoted above a translation prompt
     into the target language configured in Settings (default English).
   - **Ask** opens a new chat with shared text or a link staged as a Markdown quote
     (`> ` on each line), followed by a blank line with the cursor on the next line for
     your question (or, for attachments, a short question box); the question is sent with
     the model Open WebUI would pick for a fresh chat.
   - A small progress/error (or Ask question) sheet appears only when needed; Cancel
     or Back closes it.
5. **Notifications** — if a reply is still generating when you leave the app, a
   low-key "Waiting for reply" notice stays while the watcher runs, and a reply-ready
   notification (chat title + reply preview) or failure notice is posted when it
   completes. Tap it to open that chat. Notifications can be disabled in Settings;
   Android 13+ will ask for notification permission the first time notifications are
   needed. On Android 13+, if permission is permanently denied, Settings opens the
   system notification settings page.
   - Notifications require the app process to stay alive while the reply is pending; a
     reply will not notify if you force-stop the app or Android kills the process. A
     pending wait times out after 30 minutes.
6. **Settings** — open the left drawer, tap your profile, and choose **Android App Settings**
   (just above **Settings**). Change the server (signs out and clears local data except the
   new server address), customize the **Explain** and **Summarize** prompts and the **Translate**
   language used by the share targets, toggle reply notifications, sign out (revokes the server session when
   reachable and always clears local data), and view the app version.

## Privacy and security

See [PRIVACY.md](PRIVACY.md). In short: no analytics or telemetry; credentials go only
to the server you configure; session tokens are stored AES-GCM encrypted with an
Android Keystore key; the WebView bridge uses an origin- and base-path-scoped
`WebMessageListener` with no global JavaScript interface; sign-out clears tokens,
WebView data, preferences, notifications and temporary caches.

## Build from source

Requirements:

- JDK 17 (`JAVA_HOME` pointing to it). The repository does not hard-code a JDK path.
- Android SDK platform 34 and build-tools 34.0.0, referenced by `ANDROID_HOME` or a
  local, untracked `local.properties` (`sdk.dir=...`).

```bash
export JAVA_HOME=/path/to/jdk-17
./gradlew --no-daemon test assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

### Release build and signing

Release builds enable R8 and resource shrinking. Create a release keystore once and
keep it somewhere safe outside the repository:

```bash
keytool -genkeypair -v -keystore /path/outside/repo/openwebui-android-release.jks \
  -alias openwebui -keyalg RSA -keysize 4096 -validity 10000
```

Then create an untracked `keystore.properties` in the repository root (already
ignored by git) or set the matching environment variables:

```properties
storeFile=/path/outside/repo/openwebui-android-release.jks
storePassword=...
keyAlias=openwebui
keyPassword=...
```

Environment variables are also supported: `OPENWEBUI_KEYSTORE_FILE`,
`OPENWEBUI_KEYSTORE_PASSWORD`, `OPENWEBUI_KEY_ALIAS`, `OPENWEBUI_KEY_PASSWORD`.
Then build:

```bash
./gradlew --no-daemon :app:assembleRelease
# signed APK: app/build/outputs/apk/release/app-release.apk (unsigned if no key is configured)
```

Never commit `*.jks`, `*.keystore`, or `keystore.properties`.

## Tests

All tests run offline by default; live tests are skipped unless configured.

```bash
./gradlew --no-daemon test        # JVM + Robolectric unit tests (debug and release variants)
./gradlew --no-daemon :app:lintDebug
```

### Live end-to-end tests

`LiveServerTest` exercises a real Open WebUI v0.14.x server: version check, native
sign-in and refresh rotation, model resolution, missing-chat mapping, sign-out
revocation, real Socket.IO `chat:completion` delivery matched to a chat snapshot,
Explain with attachment upload/processing/tracking, and authenticated file-content
fetch.

Against your own server (needs a configured chat model; attachment processing needs
RAG embeddings configured):

```bash
OPENWEBUI_LIVE_URL=http://127.0.0.1:3001 \
OPENWEBUI_LIVE_EMAIL=you@example.com \
OPENWEBUI_LIVE_PASSWORD='your-password' \
./scripts/run-live-tests.sh
```

Or run a reproducible local end-to-end harness (requires Docker, Python 3, curl): it
starts a throwaway `openwebui/open-webui:0.14.3` container plus a stub
OpenAI-compatible model/embeddings endpoint, signs up a test account, and runs the
live tests with a deterministic stub reply:

```bash
./scripts/run-live-e2e.sh
```

If `OPENWEBUI_LIVE_EXPECTED_REPLY` is set, tests assert the assistant reply contains
that text (the stub sets it); with a real model, leave it unset and tests assert a
non-empty completed reply.

## Documentation

- [REQUIREMENTS.md](REQUIREMENTS.md) — user-facing requirements.
- [SPECIFICATIONS.md](SPECIFICATIONS.md) — technical decisions and verification.
- [PRIVACY.md](PRIVACY.md) — data and permissions.
- [CHANGELOG.md](CHANGELOG.md) — release notes.
- [AGENTS.md](AGENTS.md) — contributor guidelines.

## Out of scope for v1

- iOS.
- Push notifications after the app process is killed or swiped away (no FCM).
- Multiple servers/accounts, multiple shared items per action, sharing into an existing
  chat, per-chat notification settings, self-signed certificates.

## License and trademarks

App code is licensed under the [MIT License](LICENSE). This is an unofficial client and
is not affiliated with or endorsed by the Open WebUI project; Open WebUI is a separate
project with its own license and trademarks.
