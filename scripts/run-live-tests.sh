#!/usr/bin/env bash
# Run opt-in live end-to-end tests against a real Open WebUI v0.14.x server.
#
# Required environment variables:
#   OPENWEBUI_LIVE_URL       e.g. http://127.0.0.1:3001
#   OPENWEBUI_LIVE_EMAIL     an account on that server
#   OPENWEBUI_LIVE_PASSWORD  its password
# Optional:
#   OPENWEBUI_LIVE_EXPECTED_REPLY  assert the assistant reply contains this text
#   (e.g. set by scripts/run-live-e2e.sh when using the stub model)
#   JAVA_HOME                JDK 17 (required to run Gradle/AGP 8.7)
#
# The server needs a configured chat model. The attachment-processing test also
# needs RAG embeddings configured (Open WebUI v0.14.x with bearer sessions and
# WebSocket support enabled, both defaults).
set -euo pipefail

: "${OPENWEBUI_LIVE_URL:?Set OPENWEBUI_LIVE_URL to your local Open WebUI base URL}"
: "${OPENWEBUI_LIVE_EMAIL:?Set OPENWEBUI_LIVE_EMAIL to the test account email}"
: "${OPENWEBUI_LIVE_PASSWORD:?Set OPENWEBUI_LIVE_PASSWORD to the test account password}"

cd "$(dirname "$0")/.."
# Env vars are not Gradle task inputs, so force the live test task to execute
# instead of being skipped as UP-TO-DATE/FROM-CACHE from an earlier run.
exec ./gradlew --no-daemon --no-build-cache :app:testDebugUnitTest --rerun \
    --tests "com.openwebui.android.live.*" "$@"
