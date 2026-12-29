# Requirements

**App:** an Android wrapper around a self-hosted Open WebUI instance. It adds the two things a phone browser cannot do well: a notification when a reply is ready, and a share-menu shortcut for asking about content from other apps.

**First release:** Android 10+ · one server and one account at a time · email + password sign-in · Open WebUI v0.14.x.

## Goals

- Keep the full Open WebUI chat experience in a phone app.
- Tell me when a reply finishes after I leave the app.
- Let me share text, links, images, or files into a new chat in one tap ("Explain", "Summarize", or "Translate") or with my own question ("Ask").
- Sign in once and stay signed in.
- No changes required to the Open WebUI server.

## Functional requirements

### Setup and account

- **R1 — Server setup.** On first launch, ask for the Open WebUI server address. Check that it is reachable and show its version. Allow changing it later in Settings.
- **R2 — Sign in once.** Sign in with the Open WebUI email and password (including an MFA code step when the server asks). Stay signed in across restarts; refresh the session automatically. The user is not asked for credentials again unless the session is revoked or expires. MFA enrollment or admin recovery is finished through browser sign-in. If the server is not a supported v0.14.x version, still open its web UI in the app with browser sign-in and disable app-specific sharing and notifications, explaining this in Settings.
- **R3 — Sign out.** A Settings action signs out on the server and clears tokens, WebView data, temporary caches, and local preferences except the server address and its version compatibility, even if the server is unreachable, slow, or the app is closed mid-sign-out. Changing the server does the same.

### Chat

- **R4 — Full chat UI.** Use Open WebUI's own web UI inside the app: models, streaming replies, reasoning, files, voice input, images, downloads, and every other Open WebUI feature work as they do in the browser. Downloads are saved to Downloads and handed to the system viewer after saving when one is available.
- **R5 — Phone-friendly navigation.** Android back moves through page/chat history before leaving the app. Links meant for other apps open in the browser. File picker, camera, and microphone prompts work.

### Sharing from other apps

- **R6 — Share targets.** The app appears in Android's share sheet as four separate items — **Explain**, **Summarize**, **Translate**, and **Ask** — for text, links, images, and files (PDFs and documents), and as those four choices in the text-selection "Process text" menu. Each item handles one shared item per action in v1.
- **R7 — Direct share actions.** Choosing Explain, Summarize, Translate, or Ask in Android's share menu goes straight to that action without an in-app mode chooser. A small sheet is shown only when needed: progress while loading or sending, retry on failure, Ask's question box for attachments, or setup/invalid-content guidance. The user can cancel, and the sheet previews the shared content including an attachment's name and size when available.
- **R8 — Explain.** One tap starts a new chat containing the shared content and an "explain this" prompt, then opens the chat so the user sees the reply arrive. Images and files are attached to the message; no typing is needed. If the app was backgrounded while the chat was being created, the chat is still saved and the reply notification (when enabled) can open it.
- **R9 — Ask.** Opens a new chat with shared text or a link staged as a Markdown quote (`> ` before each line), followed by two newlines (a blank line, as Markdown requires to leave the quote) with the cursor on the next line, so the user writes and sends their own question in the normal Open WebUI composer. Where an image or file cannot be staged in the composer, show a short question box instead and send the question with the item attached.
- **R10 — Model choice.** The app has no model setting. A chat started by Explain, Summarize, Translate, or Ask uses the same single model Open WebUI would pick for a fresh chat: the user's model preference in Open WebUI if one is set, otherwise the server's default model, otherwise the first available model. If a preference resolves to multiple models, the first is used; a model selected only inside a browser tab (not saved as the preference) is not mirrored. The user can change the model in the chat as usual.
- **R11 — Normal chat afterwards.** Shared chats are saved in the user's Open WebUI history and open normally in the web UI on any device, where the conversation continues.
- **R18 — Summarize and custom share prompts.** **Summarize** starts a new chat with the shared content and a "summarize this" prompt, just like Explain. In Settings, the prompts sent to the model for Explain and Summarize can be customized; shared text (or an attachment caption) is quoted as a Markdown blockquote (`> `) above the prompt, separated by a blank line, and attachments are uploaded with it. Leaving a prompt blank restores its default. Defaults ask the model to be factual, concise, and easily understandable, using bullet points and Markdown formatting. For Explain, the default also asks for the definition and etymology when a single term that is not a proper noun is sent.
- **R19 — Translate.** **Translate** starts a new chat with the shared content and a translation prompt into a configurable target language, just like Explain and Summarize. In Settings, the target language can be changed; leaving it blank restores the default, English. Shared text (or an attachment caption) is quoted as a Markdown blockquote (`> `) above the prompt, separated by a blank line, and attachments are uploaded with it. The default asks for an accurate, natural translation that preserves the original meaning and formatting.
- **R20 — Shared links and Web Search.** Shared links are sent as text; the app does not fetch pages itself. A chat started by Explain, Summarize, Translate, or Ask with an attachment enables Open WebUI's Web Search for its first message when a fresh Open WebUI chat would enable it by default for the chosen model (server Web Search on, model capable and default-enabled or the user's setting is Always), so Open WebUI's web fetch tool can read shared links. If the server requires Web Search confirmation, the share does not enable it because the share sheet has no confirmation step.
- **R21 — Bold text.** Settings → Display has a **Bold text** switch that renders all text in the Open WebUI interface in bold, for readability on e-readers. The setting takes effect immediately, persists across restarts, works in native and web-only chat modes, and is cleared on sign-out or server change.

### Notifications

- **R12 — Reply ready.** For a chat started in the app (typed or shared), if a reply is still generating when the user leaves the app, post a notification when the reply finishes: chat title and a short preview of the final reply answer. A failed reply shows a short failure message instead. Intermediate "more is coming" completion states are not treated as the final reply, and intermediate work messages before tool calls do not replace the final answer preview.
- **R13 — Tap to open.** Tapping the notification opens that chat quickly, reusing an already-loaded Open WebUI page instead of reloading it, dismisses Open WebUI's duplicate in-page reply toast for that notification, and clears the notification. Opening that chat inside the Web UI also clears its notification. No reply-ready notification and no Open WebUI in-page notification card is shown while the app is in the foreground; Open WebUI's focus check reflects whether the app itself is in the foreground.
- **R14 — Waiting notice.** While a reply is pending and the watcher is running, a low-key persistent notification says the app is waiting for the reply. Android requires this notice while the background watcher runs, so it can also be visible if the app is open.
- **R15 — Control.** Notifications can be switched off in Settings; switching them off stops background reply watching and clears pending waits. On Android 13+, notification permission is requested when notifications are first needed and enabled. If permission is denied, notifications are switched off and pending waits are cleared; if it was permanently denied or system notifications are disabled, Settings opens the system notification settings page. When notifications are allowed, the waiting notice is restored.
- **R16 — Limits.** Notifications need the reply to still be pending while the app process is alive. Nothing is delivered if the user force-stops the app or Android kills it. A pending wait times out after 30 minutes.
- **R17 — Settings screen.** Open it from **Android App Settings** in Open WebUI's drawer profile menu, immediately above **Settings**. It shows server address, bold text display option, custom share prompts and Translate language, notifications on/off, sign out, and app version.

## Non-functional requirements

- **N1 — Security and privacy.** Credentials and tokens are stored encrypted and never logged. HTTPS is the default; plain HTTP is allowed only after an explicit warning for a server on the local network. Public plain-HTTP addresses are rejected without sending a request. No analytics. Shared content is read only from Android `content://` URIs. The WebView bridge is scoped to the configured server origin and base path.
- **N2 — Battery.** Background work runs only while replies are pending and notifications are allowed. The WebView pauses while backgrounded.
- **N3 — Reachability.** Buttons and touch targets follow standard Android accessibility expectations (labels for screen readers, comfortable touch sizes).
- **N4 — Server untouched.** Work with a stock Open WebUI v0.14.x server; no plugins, webhooks, or configuration changes.
- **N5 — Responsiveness.** The wrapped Open WebUI interface stays responsive: app-injected page hooks must not run page-wide DOM observers on every UI update, injected styles avoid avoidable per-frame rendering work such as full-frame backdrop blur during animations, and WebView animations use a high-refresh display's maximum refresh rate.

## Out of scope for v1

- iOS.
- Multiple servers or accounts.
- Push notifications after the app is killed or swiped away.
- Multiple items in one share.
- Self-signed server certificates.
- Sharing into an existing chat.
- Per-chat notification settings.

## Assumptions

- The server runs Open WebUI v0.14.x with bearer sessions and WebSocket support enabled (both are defaults).
- Accounts may use MFA; sign-in handles it.
- "Reply finished" means Open WebUI finished generating the reply on the server, even if the app was in the background.
