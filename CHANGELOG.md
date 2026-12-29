# Changelog

## 1.6.11

- Made the profile popup fade away smoothly in WebView: its dismissal now uses a compositor
  CSS transition (180 ms opacity/translate/scale) instead of Svelte's WAAPI outro, which could
  appear as an instant pop under WebView's synchronous compositor. Svelte still removes the
  popup after its normal outro duration.

## 1.6.10

- Reduced per-frame WebView compositing cost during sidebar/profile animations: the injected
  render-performance stylesheet removes the chat composer's `backdrop-filter` blur (which forced
  an extra full-frame blur render pass every frame) and keeps the profile dropdown on its own
  composited layer.

## 1.6.9

- Replaced the per-touch window refresh-rate toggle with a per-View frame-rate request on the
  WebView (Android 15+ adaptive refresh-rate API), falling back to one static window
  `preferredRefreshRate` on older builds. This removes the window relayout and display-mode
  transition that jolted the start of sidebar/profile-menu dismissal animations, and lets WebView
  animations vote for the display's maximum refresh rate whenever they draw.

## 1.6.8

- Added touch-window high-refresh-rate boost: on displays above 60 Hz, the app requests
  the display's maximum supported refresh rate while the user is touching/scrolling and
  resets after two seconds idle or when backgrounded. This keeps WebView CSS animations
  such as sidebar open/close smooth on high-refresh devices (e.g. Pixel 10 Pro XL).

## 1.6.7

- Reduced remaining UI animation stutter by limiting Android App Settings menu
  retries to clicks/keyboard activation of the profile-menu trigger. Other taps,
  including opening/closing the sidebar, now do no injected DOM scanning.

## 1.6.6

- Improved Open WebUI UI responsiveness by removing page-wide DOM mutation observers from the
  injected hooks: toast suppression now uses CSS plus an observer scoped to the Sonner toaster
  container (no subtree), and Android App Settings menu insertion is event-driven on
  click/keyboard with short retries instead of watching every page mutation.

## 1.6.5

- Fixed dictation/voice input failing after microphone permission was allowed. Added the
  normal Android `MODIFY_AUDIO_SETTINGS` permission that Chromium WebView requires alongside
  `RECORD_AUDIO` to open a recording device; without it `getUserMedia` failed with
  "Unable to select audio device".
- Reply notifications now preview the final assistant answer instead of intermediate work
  messages before tool calls. Both live completion events and fetched chat snapshots pick the
  trailing answer message block from Open WebUI's structured output items, with legacy content
  as a fallback.

## 1.6.4

- Added Settings → **Display** → **Bold text** to render all text in Open WebUI in bold for
  readability on e-readers. The toggle applies immediately, persists across restarts, works in
  native and web-only modes, and is cleared on sign-out or server change.

## 1.6.3

- Saved blob/data downloads (chat exports, workspace PDFs, images, CSVs, and similar
  exports) now open in the system viewer after saving. If no viewer is available, a
  "Saved to Downloads" toast is shown; save failures now show an error toast.

## 1.6.2

- Native share chats now mirror Open WebUI's fresh-chat Web Search default: when Web Search
  is enabled by default for the chosen model (or set to Always) and the server does not require
  Web Search confirmation, the chat request enables `features.web_search` so the model can use
  Open WebUI's `search_web`/`fetch_url` tools for shared links. Links are still sent as text and
  the app does not fetch pages itself.

## 1.6.1

- Prevented Open WebUI's own in-page notification card from appearing while using the app.
  `window.tether.isFocused()` now reports the real Android foreground state instead of
  `document.hasFocus()`, and native-bridge mode suppresses Open WebUI's notification cards
  as they appear (Android notifications still cover replies while the app is backgrounded).

## 1.6.0

- Added a **Translate** share target (also in the Process text menu) that starts a new
  chat with the shared text or attachment and a translation prompt.
- Added a **Translate language** setting in Settings → Share menu (default English;
  blank restores the default). It is stored locally and cleared on sign-out.

## 1.5.0

- Fixed a browser sign-in → chat hang: WebView creation/navigation requested while the
  Activity is stopped is deferred until it is started, tether bridge requests time out
  instead of hanging Open WebUI's splash screen, and cancelling browser sign-in during
  exchange no longer saves tokens.
- Performance: decrypted tokens are cached in memory instead of hitting Android Keystore
  on every request, static SPA assets bypass native subresource interception, the
  profile-menu observer is throttled, prompt edits are debounced, auth recovery pauses
  in the background, reply notifications skip unnecessary snapshot fetches, and cache
  cleanup/cookie clearing runs safely off the critical path.
- Correctness: preserved notification/deep-link intents across process recreation,
  hardened ReplyWatchService restart/outcome handling and wall-clock file-processing
  deadlines, fixed compatibility-check races and web-only teardown, cleared notifications
  when chats are opened in the web UI, fixed notification permission/revocation cleanup,
  restored Ask-with-text handoffs, showed share previews during progress/errors, and
  hardened malformed share extras.
- Cleanup: deduplicated AppController routing/sign-out cleanup, removed dead legacy code,
  duplicated title-cleaning JS and unused constants/dependencies, and stabilized tests.

## 1.4.3

- Opening a chat from an Android reply notification now dismisses Open WebUI's own duplicate
  in-page notification toast for that reply, including delayed toasts shown when the
  resumed WebView processes the completion event.

## 1.4.2

- Notification taps now reuse the loaded Open WebUI page instead of reloading the whole
  WebView: the current chat is a no-op, and other app routes use client-side navigation.
- The notification small icon now uses Open WebUI's OI mark instead of a generic speech
  bubble.

## 1.4.1

- Fixed native Explain and Summarize requests not sending `"stream": true` like the
  Open WebUI web UI. With streaming/reasoning models this could leave the assistant reply
  empty (the chat title and history appeared, but no answer was shown).

## 1.4.0

- Explain and Summarize now include shared text or a file caption as a Markdown
  blockquote (`> ` lines) above the prompt, separated by a blank line. Ask attachment
  messages quote the caption above the user's question the same way.

## 1.3.2

- Ask prefill now adds a blank line (two newlines) after the `> ` quote before the cursor
  line, as Markdown convention requires to end the blockquote.

## 1.3.1

- Ask now stages shared text and links as a Markdown quote (`> ` on each line) in the
  composer and puts the cursor on a new line after it for the user's question. Earlier,
  the raw shared text was inserted without quoting, and focus/keyboard could land before
  the asynchronously applied prefill.

## 1.3.0

- Android's share sheet (and the text-selection Process text menu) now lists three
  separate Open WebUI items — **Explain**, **Summarize**, and **Ask** — instead of one
  item followed by an in-app mode chooser. Choosing an item goes straight to its action;
  the sheet appears only for loading/sending progress, errors, Ask's question box for
  attachments, or setup guidance.

## 1.2.2

- Default Explain prompt now also asks for the definition and etymology when a single
  term that is not a proper noun is sent.

## 1.2.1

- Default Explain and Summarize prompts now ask the model to be factual, concise, and
  easily understandable, using bullet points and Markdown formatting.

## 1.2.0

- App launcher icon now matches Open WebUI's icon (white background with the black
  OI mark, adaptive + monochrome + legacy PNG mipmaps).
- Added **Summarize** to the share sheet alongside Explain and Ask.
- Added Settings → **Share menu** with customizable Explain and Summarize prompts;
  shared text or a file caption is appended below the prompt, attachments are sent
  with it, and clearing a prompt restores its default.

## 1.1.0

- Moved Android settings into Open WebUI's left-drawer profile menu: **Android App
  Settings** appears immediately above **Settings** (with a phone icon) and opens the
  native Settings screen via the internal settings deep link. Removed the floating gear
  button from the chat WebView.

## 1.0.1

- Fixed a blank Open WebUI screen after sign-in on WebViews where hosting the WebView
  directly in Compose `AndroidView` made CSS viewport units (`vh`/`dvh`) evaluate to 0.
  The WebView is now hosted in a plain `FrameLayout` inside `AndroidView`, restoring
  Open WebUI's `h-dvh` layout.

## 1.0.0

First public GitHub release.

- Native setup, compatibility check, email/password + MFA sign-in with persistent
  renewable sessions, browser sign-in fallback, and sign-out that revokes the server
  session and clears local data.
- Full Open WebUI chat UI in a WebView with authenticated Tether bridge, media/file
  loading, downloads, file chooser, camera/microphone permissions, external links,
  and Android back navigation.
- Android share target for text, links, images, PDFs and documents plus Process Text:
  Explain starts a native background chat with attachments; Ask prefills the normal
  composer (or asks a question with an attachment).
- Reply notifications: pending-reply foreground watcher with Socket.IO and polling
  safety net, waiting notice, reply-ready/failure notifications, tap-to-open,
  notifications toggle and Android 13+ permission handling, 30-minute timeout.
- Settings for server, notifications, sign-out, and app version.
- Encrypted token storage, local-network-only HTTP warning, and no analytics.
- Offline unit/Robolectric tests and opt-in live end-to-end tests with a reproducible
  local Docker Open WebUI 0.14.3 harness.
