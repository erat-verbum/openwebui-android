# AGENTS.md

Android app wrapping a self-hosted Open WebUI instance, with reply notifications and a share-menu entry point for chats.

## Start here

- [REQUIREMENTS.md](REQUIREMENTS.md) — what the app does, from the user's point of view.
- [SPECIFICATIONS.md](SPECIFICATIONS.md) — technical decisions and what to verify.

These two documents are the source of truth. Read both before changing code and check the relevant requirement and decision IDs.

## Working rules

- Build the simplest, cleanest implementation that conforms to both documents. Avoid features, settings, or abstractions the docs and the task do not call for.
- Keep docs and code in sync. Behaviour changes start in REQUIREMENTS.md; technical decisions and deviations start in SPECIFICATIONS.md, with the reason. Keep existing IDs stable; add new ones instead of renumbering.
- When code and docs disagree, fix one of them rather than leaving the gap.
- Match the structure, naming, and style of the surrounding code, and keep changes focused.

## Tests

- Every behaviour change comes with tests that show the app behaves as REQUIREMENTS.md says. If a test is not practical, explain why.
- Prefer fast JVM tests for pure logic. Use instrumented tests or Robolectric for Android-specific behaviour, with fakes for the Open WebUI server and socket rather than a live server.
- Run the test suite before finishing.
