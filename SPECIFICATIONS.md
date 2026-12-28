# Specifications

Technical decisions behind [REQUIREMENTS.md](REQUIREMENTS.md). Each record says what was chosen and why, so future changes are deliberate.

## At a glance

| Area | Choice |
| --- | --- |
| Platform | Android 10+ (API 29+), Kotlin, Jetpack Compose + Material 3 |
| Chat UI | Open WebUI web UI in one Android `WebView` |
| Server | One user-configured Open WebUI server, pinned to v0.14.x APIs |
| Networking | OkHttp + kotlinx.serialization; Socket.IO (Engine.IO v4) over OkHttp WebSockets |
| Storage | DataStore for settings; Keystore AES-GCM store for tokens |
| Background work | Foreground service while replies are pending |
| Push | None in v1 (no FCM); local notifications from live socket events |
| Distribution | GitHub Releases APK (signed, R8-minified); not Play-store-only |

## D1 — Shell: Kotlin + Compose, WebView for chat

- **Decision:** A main activity hosts the WebView for chat; a transparent `ShareActivity` receives share intents and hands off. Compose screens handle setup, sign-in, settings, and the share sheet.
- **Why:** Share intents, foreground services, notifications, and secure storage need direct Android APIs. Rebuilding Open WebUI's chat UI natively is not worth it.
- **WebView setup:** JavaScript and DOM storage on, cookies persisted, file chooser and camera/microphone requests handled via `WebChromeClient` + Activity Result APIs, downloads handed to Android, external links opened in a Custom Tab, back navigates WebView history first, and the WebView pauses/resumes with the activity (N2). The WebView is hosted in a plain `FrameLayout` inside Compose's `AndroidView`: hosting a WebView directly in `AndroidView` caused WebView 113 to compute CSS viewport units (`vh`/`dvh`) as 0, collapsing Open WebUI's `h-dvh` layout to a blank screen.
- **Tether bearer auth for subresources:** Open WebUI's native web session is a bearer token attached by its JS `fetch` wrapper; raw `<img>`, `<video>`, `<audio>`, citation iframes, PDFs, profile images and file-content requests carry no Authorization header and no token cookie exists. `WebSubresourceInterceptor` (`shouldInterceptRequest`) replays same-origin, base-path, non-main-frame GET/HEAD requests without an existing Authorization header through OkHttp with a fresh bearer token, retries once after a 401 refresh, and streams the response back (redirects disabled so the bearer cannot leave the origin). Other requests/status cases are left to WebView.
- **Downloads:** Same-server HTTP(S) downloads go to `DownloadManager` with the bearer header (async token fetch off the main thread) and cookies. The document-start JS download hook intercepts `<a download>` clicks for `blob:`/`data:` URLs (chat/file exports, FileSaver-style downloads), reads the bytes, and sends them base64-encoded to the native bridge; `DownloadSaver` validates/size-caps (< 50 MB) and writes to public Downloads through MediaStore (`IS_PENDING`, sanitized unique names). `blob:`/`data:` are never sent to `DownloadManager`/external handlers.
- **File chooser:** `FileChooserMimes` parses `accept` values, splits comma lists, maps extension tokens (`.json`, `.md`, …) through `MimeTypeMap`, ignores invalid tokens, and uses `*/*` + `EXTRA_MIME_TYPES` for multiple types or `*/*` when only unknown extensions are given. Camera capture uses `ACTION_IMAGE_CAPTURE` via a FileProvider when an image input requests capture; other picks use the document picker.
- **State/lifecycle:** MainActivity saves the current WebView URL on instance state and restores it after process death (falling back to home if out of scope); config changes keep the WebView alive. Saved capture/share cache files are pruned after one hour, and all share/capture cache files are removed on sign-out/change-server.
- **Deep links:** internal route `openwebui-android://chat/<chat_id>` loads `/c/<chat_id>` in the WebView; `openwebui-android://settings` opens Settings. Internal prefill/chat handoff from `ShareActivity` uses a one-time process-local token (`InternalHandoff`); exported-activity extras alone are ignored so other apps cannot inject composer text.

## D2 — Server and compatibility

- Base URL lives in DataStore and is validated with `GET /api/version`; expected v0.14.x. URLs with credentials are rejected; query/fragment are stripped; base paths are preserved and API paths are built from path segments.
- Relies on server defaults: `ENABLE_BEARER_SESSIONS` (native sign-in) and `ENABLE_WEBSOCKET_SUPPORT` (reply events); Redis if the server runs multiple workers.
- HTTPS only by default. Plain HTTP is allowed only for a server on the local network (N1), after an explicit "unencrypted server" warning; a public HTTP address is rejected **before any probe request is sent**. Defense-in-depth: `LocalHttpOnlyInterceptor` also makes the native OkHttp/WebSocket clients refuse non-local `http://` URLs. Self-signed certificates are not supported in v1. The manifest permits cleartext so a user-confirmed local HTTP server works; mixed content in the WebView stays blocked. Native HTTP calls do not follow redirects.
- On a version mismatch, the result is stored (`nativeFeaturesAvailable=false`) and the app enters **web-only chat mode**: the WebView opens Open WebUI's own web UI with normal browser sign-in/cookies (no tether bridge installed, so no token bridge is exposed), while sharing, reply watching, and notification controls are disabled with an explanation in Settings. Native bearer sessions unusable on such a server are not required. If a signed-in server later becomes incompatible during the Settings compatibility re-check, pending waits/notifications are cleared immediately and the same explanation is shown.

## D3 — Sign-in and session

Native email + password flow:

1. `POST /api/v1/auths/signin` as a non-browser client, handling an MFA code challenge (`verify`) if returned. `enroll`/`recover` challenges direct the user to browser sign-in.
2. `POST /api/v1/auths/sessions` to create the app's renewable session: access token (~15 min), rotating refresh token, 90-day session.

- Tokens are AES-GCM encrypted with a Keystore key and never logged. Token loading is asynchronous (no main-thread Keystore decrypt in the application constructor); navigation awaits `AuthRepository.awaitLoaded()`. A corrupt/undecryptable store is cleared.
- Access-token refresh is single-flight in a manager-owned coroutine scope so cancelling one caller cannot cancel the shared refresh for waiters; it runs before expiry and on 401. Expiry uses the server-issued JWT lifetime (`exp - iat`) relative to the local clock (fallback: server `expires_at`/15 min) so device clock skew does not cause refresh storms; the WebView's `expiresAt` is likewise local-clock-relative. A `request_id` (UUID) is persisted with the refresh token to make retries safe; the pending `request_id` survives process death. Sign-out/token-save invalidate in-flight refreshes via a generation/token-identity guard.
- Sign-out revokes the session (`DELETE /api/v1/auths/sessions/{sid}`, retrying once after a 401 refresh), then clears WebView cookies/storage/form data, user preferences, caches, notifications, and tokens. Local cleanup is guaranteed in a `NonCancellable` finally block even if revocation is cancelled by Activity destruction; changing the server uses the same cleanup.
- Browser sign-in is available from the sign-in screen when direct session creation is refused (reauth policy, SSO): `POST /api/v1/auths/sessions/requests` → Custom Tab at `/auth/sessions/<id>` → loopback callback → `POST /api/v1/auths/sessions/exchange`. The loopback parser accepts only origin-form `/callback` requests, validates `state` before accepting success **or error** callbacks, bounds its request read to 8 KB, ignores junk connections, and closes on cancel/timeout. If the app is backgrounded before the Custom Tab can launch, the flow is cancelled cleanly rather than waiting for a callback that cannot arrive. 403/404/405 session-policy responses show friendly "Sign in with browser"/update guidance instead of raw technical details.

## D4 — One sign-in for native and WebView

- **Implemented:** a document-start shim exposes `window.tether` (`refresh(force)`, `onToken(callback)`, `onEvent(callback)`, `signedOut()`) and talks to native code through a `WebMessageListener` (`androidx.webkit`) scoped to the configured server origin **and base path**; there is no global JavaScript interface. The shim, reply hook, and download hook self-check the page path against the base path, and bridge messages require the current page URL to be under it, so sibling paths on the same origin cannot receive tokens. Native bridging is installed only when both `WEB_MESSAGE_LISTENER` and `DOCUMENT_START_SCRIPT` are supported; otherwise it is skipped rather than falling back to a late/unsafe injection, and the page uses normal browser login.
- Token refresh is pull-based; transient refresh failures reject the promise while a signed-out session resolves `null`; web sign-out calls native sign-out. If a valid native session lands on Open WebUI's `/auth` page after a transient refresh/validation failure, the controller retries `accessToken` with 2s→30s backoff and reloads home once a token is available, stopping when the session is truly gone or the user navigates away. Browser-only sign-in/MFA pages without a native session stay on `/auth`.

## D5 — Share intake

- `ShareActivity` (transparent, `singleTop`) receives:
  - `ACTION_SEND` with `text/plain`, `image/*`, `application/pdf`, markdown/rtf/csv, and Office document MIME types (manifest list matches the parser);
  - `ACTION_PROCESS_TEXT` with `text/plain` (selected text).
- One item per share. Text/URLs come from `EXTRA_TEXT`; a `text/plain` send carrying `EXTRA_STREAM` is treated as a file attachment. Attachments must use a `content://` URI with a non-blank authority (rejected before any resolver access otherwise — a `file://` URI cannot make the app read its own private files). Images/files are streamed from `EXTRA_STREAM` into app cache first; empty or oversized (>25 MB) items are rejected with a message; OpenableColumns metadata (name/size) is resolved up front for preview and early rejection without reading bytes.
- `ShareViewModel` retains payload, stage, typed Ask question, last attempt, and in-flight load/send jobs across configuration changes (and saves/restores session state via instance state for process death); only leaving/cancelling clears the ViewModel.
- `ShareActivity` shows a Compose bottom sheet with a content preview (attachment name, MIME, size when known), **Explain**, and **Ask**, with Cancel available during loading/sending and system back stepping within the sheet. Navigation to `MainActivity` is only launched while the share activity is at least STARTED (Android blocks background activity launches); if Explain finishes in the background the chat is still saved/tracked for notifications and the sheet closes.
- Prompt templates live in `PromptTemplates.kt`. Camera capture in the WebView file chooser uses FileProvider; temporary capture and share cache files are pruned and cleared on sign-out.

## D6 — Explain: native background run

1. Upload attachments with `POST /api/v1/files/` and keep the returned file objects.
2. Start the chat with `POST /api/chat/completions`:

   ```json
   {
     "model": "<model a fresh chat would use>",
     "parent_id": null,
     "user_message": {"id": "<uuid>", "role": "user", "content": "<explain template + shared text>", "timestamp": 1700000000},
     "id": "<assistant placeholder uuid>",
     "session_id": "<uuid>"
   }
   ```

   Leaving out `chat_id` with `parent_id: null` creates the chat. `session_id` makes it a background run, so the call returns `{status, run_ids, chat_id}` right away.
3. Open the WebView at `/c/<chat_id>` when foregrounded so the existing UI shows the reply streaming or completed.

- File loading/upload runs off the main thread; attachments are rejected if empty or if server processing fails. Images/audio/video (and raster images per the web UI's `isRasterImageContentType`) are uploaded with `process=false`; documents — including `image/svg+xml` — use `process=true` and the app polls `GET /api/v1/files/{id}/process/status` until completed/failed before starting the chat. Transient non-401 poll errors are retried with backoff within a 5-minute overall deadline; a `failed` status fails immediately; unrecoverable 401 fails with the session-expired path.
- Uploaded files are attached as the web UI does: `user_message.files` holds file items `{type: "file", file: <full upload response JSON>, id, url, name, collection_name, status, size, content_type, itemId}`, and top-level `files` repeats non-raster-image items (documents and SVG). The first user message includes an epoch-seconds `timestamp` like web UI messages.
- **Model choice:** the app never stores a model. Before each native send it resolves what Open WebUI would pick for a fresh chat, using the same order as the web UI's `resolveDefaultModelIds`: (1) the user's model preference (`ui.models` from `GET /api/v1/users/user/settings`), (2) `default_models` from `GET /api/config`, (3) `fallback_default_models`, (4) the first non-hidden model from `GET /api/v1/models`. Anonymous config responses (auth expiry returning 200 without authenticated fields) are treated as 401 and retried after refresh. This happens per send and is never persisted. It lives in one helper (`FreshChatModel.kt`). **Documented divergence:** native sends are single-model and use the first matching model when a preference resolves to multiple models, and cannot see a temporary model selection made only in the WebView's `sessionStorage` (R10). Text/link Ask needs no resolver because the web UI submits that message itself; the image/file Ask fallback uses the same helper.
- Links are sent as text; the app does not fetch pages itself.

## D7 — Ask: hybrid composer prefill

- Text and link shares: hand off (one-time token) to a new chat in the WebView and prefill the composer through the page's same-origin `postMessage` input (`{type: 'input:prompt', text}`), then explicitly focus the message input and put the cursor at the end (the page's own focus call is a no-op on phone widths). The user writes the question and sends normally.
- Image/file shares: v0.14.x has no page hook to stage file attachments in the composer, so the sheet shows a short question field (with the shared caption kept as context) and sends through the D6 path with the file attached. The typed question survives rotation/process recreation.

## D8 — Reply notifications: foreground service + Socket.IO

- **Pending chats** (chat id + title) are tracked in memory:
  - added by native Explain sends after the chat starts, and by the injected JS hook only after a successful composer send response (chat id from the response or a bounded new-chat route watcher);
  - skipped when notifications are disabled or the server is incompatible;
  - removed on done, failure, cancellation, or a 30-minute timeout (swept by the watcher service while pending; no app-wide sweep loop).
- **Pause/resume for permission:** While the pending set is non-empty and notifications are enabled/compatible, `ReplyWatchService` runs as a `dataSync` foreground service with a low-importance "Waiting for reply" notification. It stops when the set empties and is started only from the foreground app or a share action (Android 12+ rules); MainActivity restarts it on foreground if a start was missed. On Android 13+ before permission is granted, the service starts/attempts foreground but pauses (stops without clearing pending chats) so MainActivity's permission prompt can resolve; after permission grant MainActivity starts the watcher again and the waiting notice is re-posted. If permission is denied, AppController disables notifications and clears pending/notifications; if permanently denied or app notifications are disabled in Android settings, the Settings/Allow action opens the system notification settings page. A permission check backstop also stops the watcher without dropping pending if notifications become unavailable mid-wait. `AppForeground` counts all app activities (including the share sheet).
- **Service robustness:** foreground start is wrapped in try/catch (`ForegroundServiceStartNotAllowedException`, `SecurityException`, `InvalidForegroundServiceTypeException`, etc.) so the service stops instead of crashing; a defensive `onTimeout(startId, fgsType)` method (matching Android 15+'s Service signature) stops the watcher if the system enforces a dataSync time limit.
- The service holds a Socket.IO connection to the server with the native access token (`{auth: {token}}`, path `/ws/socket.io`). Access tokens last ~15 minutes and the server re-checks every 30 seconds, so the service reconnects with refreshed tokens; handshake 401 refreshes once, while a proxy/WAF 403 does not trigger token-refresh loops; connect errors reconnect with backoff.
- On the `events` channel: `chat:completion` with `done: true` and `has_upcoming_reply` not true means the reply is ready; `done && has_upcoming_reply` is an intermediate state (queued messages/subagents/processes) and keeps waiting; an `error` on `chat:completion` or `chat:message:error` means failure. `chat:title` events update cached/pending chat titles. Events are matched to pending chats by `chat_id`; completion titles update the cached title. Output extraction prefers `type == "message"` items and ignores reasoning/tool output so notification previews contain the answer rather than chain-of-thought.
- Notification channel "Replies" (high importance): title = chat title (snapshot preferred, brand suffix stripped), body = clean first ~180 characters of the reply (or the error summary). Notifications use a dedicated small icon and `VISIBILITY_PRIVATE` (content hidden on secure lock screens). Tap opens `openwebui-android://chat/<chat_id>`; the notification is cleared when the app opens that chat. Reply-ready notifications are suppressed while the app is foreground (re-checked after snapshot fetch); the waiting notice is exempt because Android requires it for the service.
- **Races and staleness:** the tracker increments a generation on every `clear()` and discards buffered outcomes. In-flight outcome handlers re-check the generation, foreground state, stopping flag, stored notification/compatibility flags, and notification permission after the snapshot fetch and immediately before posting. Disabling notifications, signing out, compatibility loss, or clearing cancels/discards pending outcome jobs; stopping the service waits only a short bounded grace for a normal completion and stops promptly on a clear.
- **Fallback and safety net:** poll `GET /api/v1/chats/{chat_id}` every 5s while Socket.IO is not connected and every 15s while connected, ignoring background title/tag runs and waiting for the latest assistant message to finish (including a definitive done-with-empty reply). A missing chat (`ChatNotFoundException`) is dropped without token refresh. 401 refresh is retried once; other errors wait for the next poll. Snapshot parsing follows the active message branch (`currentId` / parent-children links / latest timestamp) rather than map order. **Known limitation:** stock `GET /api/v1/chats/{id}` does not expose `has_upcoming_reply`; if Socket.IO is unavailable (proxy blocking WebSockets), the safety poll can treat an intermediate `done` as ready. When notifications are disabled, pending waits and notifications are cleared and the service stops. Not used in v1: FCM, Open WebUI Tether notification connections.

## D9 — Data and privacy

- DataStore: server URL, notifications enabled, and the last server compatibility result (`nativeFeaturesAvailable`, kept across sign-out).
- Encrypted token store: access token, refresh token, session id, expiry, and the pending refresh `request_id`.
- Android backup and device-to-device transfer are disabled (`allowBackup=false` plus explicit `dataExtractionRules`/`fullBackupContent` exclusions). Share/capture caches are pruned and cleared on sign-out. No analytics or third-party SDKs beyond AndroidX, Kotlin, and OkHttp; tokens and shared content are never logged.

## D10 — Verification

- **First step — spike against v0.14.x:** native sign-in → renewable session; `window.tether` bridge or token injection; the composer prefill hook; file upload and attachment shape; the fresh-chat model resolution order; Socket.IO event payloads.
- **Automated tests:** 469 tests per variant (463 offline JVM/Robolectric tests + 6 opt-in live tests skipped when `OPENWEBUI_LIVE_URL` is unset). Coverage includes prompt/payload parsing, fresh-chat resolution, config anonymous-shape refresh, token refresh races (owner cancellation, generation/token guards, persisted `request_id`), clock-skew expiry, sign-out cancellation cleanup, MFA mapping, PKCE loopback state/size/bounds validation, file processing transient retry/timeout, SVG/timestamp attachment payloads, poll/socket decision logic (`has_upcoming_reply`, `chat:title`, reasoning output, completed-empty), notification formatting/visibility/permission gating/service race logic, WebView subresource interception/auth/401 retry, base-path scoping, bridge message/origin rules, download hook/bridge parsing, file-chooser MIME mapping, share `content://` enforcement, preview metadata, share ViewModel state restore, auth recovery backoff, tracker clear/timeout concurrency, WebView FrameLayout host regression, and app setup/sign-in/settings/web-only/permission flows. `./gradlew test` passes for debug and release variants; lintDebug has 0 errors (only dependency-version and static-analysis warnings).
- **Android 14 emulator smoke test (earlier baseline):** mock server run covered local HTTP warning, native sign-in/session creation, origin-scoped `WebMessageListener` `window.tether` refresh/validation, Ask composer prefill with input focus, Explain background send/polling, and background reply notifications with the waiting notice. Release 1.0.1 was also verified on the Android 14 emulator against a live `open-webui.repond.org` (Open WebUI 0.14.3) server: setup, native sign-in, Tether session validation, Open WebUI home rendering, and Settings all worked after the `FrameLayout` WebView-host fix.
- **Live tests:** `app/src/test/java/com/openwebui/android/live/LiveServerTest.kt` runs against a real local Open WebUI: `GET /api/version`, native sign-in + session refresh rotation + model resolution, missing-chat mapping, sign-out revocation, Socket.IO `chat:completion` delivery matched to a chat snapshot, authenticated file-content fetch (bearer works, unauthenticated 401), and Explain with attachment upload/processing/tracking. Reply assertions require only a non-empty completed reply; optional `OPENWEBUI_LIVE_EXPECTED_REPLY` asserts expected text. They are skipped unless `OPENWEBUI_LIVE_URL` is set; otherwise set `OPENWEBUI_LIVE_EMAIL`/`OPENWEBUI_LIVE_PASSWORD` and run `scripts/run-live-tests.sh` (forces the test task to rerun; prerequisites: v0.14.x server with a chat model and RAG embeddings for attachment tests). `scripts/run-live-e2e.sh` provides a reproducible Docker+stub-model harness (`scripts/live/mock_openai.py`) and cleans up after itself. All 6 live tests pass against a fresh `openwebui/open-webui:0.14.3` container with the stub model/embeddings endpoint.
- **Still to do against a live v0.14.3 server / physical device:** manual real Web UI verification of subresource media/file rendering, blob downloads, JS reply-tracking hooks, the tether bridge and transient-auth recovery; camera capture on a physical device; and the full manual matrix on Android 10 and Android 14/15 (every share type × Explain/Ask, permission prompts, background/screen-off completion, failure, timeout, sign-out and server change). Automated offline coverage does not replace those device checks.

## D11 — Release and distribution

- Distributed as a **GitHub Release** APK, not a Play Store listing. Google Play's target-API requirements therefore do not gate this release; `compileSdk`/`targetSdk` remain 34 (signed release built and smoke-tested on Android 14), with a defensive Android 15 foreground-service timeout handler already in place. Bumping SDK/AGP later should re-run the Android 15/16 device matrix.
- Release builds enable R8 (`isMinifyEnabled`) and resource shrinking (`isShrinkResources`), reducing the APK from ~42 MB unshrunk to ~2.7 MB signed. (1.0.1 adds the WebView-in-`FrameLayout` host fix; versionCode 2.) Release signing reads an untracked `keystore.properties` or `OPENWEBUI_KEYSTORE_*` environment variables; keystores/secrets are git-ignored and never committed. Without signing config `assembleRelease` builds an unsigned APK.
- Includes adaptive launcher icon (monochrome support), Android 13+ notification permission/settings flow, private-lock-screen notifications with a dedicated small icon, dark-mode window background, day/night share sheet theming, and camera/mic optional `uses-feature` declarations (including `camera.autofocus`).
- Repository includes `README.md`, `PRIVACY.md`, `CHANGELOG.md`, `LICENSE` (MIT), and a portable Gradle setup (no hard-coded JDK path; JDK 17 via `JAVA_HOME`; pinned wrapper SHA-256). App is labeled unofficial and not affiliated with Open WebUI.

## Deferred

FCM push when the app is killed; multiple servers/accounts; self-signed certificates; multiple items per share; sharing into an existing chat; iOS.
