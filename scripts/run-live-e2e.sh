#!/usr/bin/env bash
# Start a throwaway local Open WebUI v0.14.x + stub OpenAI-compatible backend,
# then run the opt-in live tests against it. Requires docker, python3 and curl.
#
# Usage: scripts/run-live-e2e.sh [extra Gradle args...]
# Override OPENWEBUI_IMAGE (default openwebui/open-webui:0.14.3) or ports if needed.
set -euo pipefail

cd "$(dirname "$0")/.."
ROOT="$(pwd)"
IMAGE="${OPENWEBUI_IMAGE:-openwebui/open-webui:0.14.3}"
RUN_ID="$$-$(date +%s)"
CONTAINER="owui-live-${RUN_ID}"
MOCK_LOG="$(mktemp -t owui-mock-XXXXXX.log)"
MOCK_PID=""
WEBUI_PORT=""
LLM_PORT=""

cleanup() {
    if [ -n "$MOCK_PID" ]; then
        kill "$MOCK_PID" 2>/dev/null || true
        wait "$MOCK_PID" 2>/dev/null || true
    fi
    if [ -n "$CONTAINER" ]; then
        if [ "${LIVE_E2E_KEEP_LOGS:-0}" = "1" ] && docker ps -aq -f "name=^/${CONTAINER}$" | grep -q .; then
            echo "--- Open WebUI container logs (tail) ---" >&2
            docker logs --tail 80 "$CONTAINER" 2>&1 | tail -80 >&2 || true
        fi
        docker rm -f "$CONTAINER" >/dev/null 2>&1 || true
    fi
    rm -f "$MOCK_LOG"
}
trap cleanup EXIT

for tool in docker python3 curl; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        echo "Missing required tool: $tool" >&2
        exit 1
    fi
done

if ! docker image inspect "$IMAGE" >/dev/null 2>&1; then
    echo "Pulling $IMAGE ..."
    docker pull "$IMAGE"
fi

pick_port() {
    python3 - <<'PY'
import socket
s = socket.socket()
s.bind(("127.0.0.1", 0))
print(s.getsockname()[1])
s.close()
PY
}
WEBUI_PORT="$(pick_port)"
LLM_PORT="$(pick_port)"

echo "Starting stub OpenAI backend on port $LLM_PORT..."
MOCK_OPENAI_HOST=0.0.0.0 MOCK_OPENAI_PORT="$LLM_PORT" \
    python3 scripts/live/mock_openai.py >"$MOCK_LOG" 2>&1 &
MOCK_PID=$!

# Wait for the stub backend.
for _ in $(seq 1 50); do
    if curl -fsS --max-time 1 "http://127.0.0.1:${LLM_PORT}/health" >/dev/null 2>&1; then
        break
    fi
    sleep 0.2
done
if ! curl -fsS --max-time 1 "http://127.0.0.1:${LLM_PORT}/health" >/dev/null 2>&1; then
    echo "Stub OpenAI backend failed to start; log:" >&2
    cat "$MOCK_LOG" >&2 || true
    exit 1
fi

echo "Starting $IMAGE on 127.0.0.1:${WEBUI_PORT}..."
docker run -d --rm --name "$CONTAINER" \
    -p "127.0.0.1:${WEBUI_PORT}:8080" \
    --add-host=host.docker.internal:host-gateway \
    -e "WEBUI_SECRET_KEY=live-e2e-${RUN_ID}-secret-0123456789abcdef" \
    -e ENABLE_SIGNUP=true \
    -e ENABLE_OLLAMA_API=false \
    -e "OPENAI_API_BASE_URLS=http://host.docker.internal:${LLM_PORT}/v1" \
    -e OPENAI_API_KEYS=sk-test \
    -e DEFAULT_MODELS=live-model \
    -e "WEBUI_URL=http://127.0.0.1:${WEBUI_PORT}" \
    -e ENABLE_OPENAI_API=true \
    -e RAG_EMBEDDING_ENGINE=openai \
    -e "RAG_OPENAI_API_BASE_URL=http://host.docker.internal:${LLM_PORT}/v1" \
    -e RAG_OPENAI_API_KEY=sk-test \
    -e RAG_EMBEDDING_MODEL=embedding-model \
    -e ENABLE_WEBSOCKET_SUPPORT=true \
    "$IMAGE" >/dev/null

BASE_URL="http://127.0.0.1:${WEBUI_PORT}"
VERSION=""
for _ in $(seq 1 90); do
    VERSION="$(curl -fsS --max-time 2 "${BASE_URL}/api/version" 2>/dev/null || true)"
    if [ -n "$VERSION" ] && printf '%s' "$VERSION" | grep -q '"version"'; then
        break
    fi
    if ! docker ps -q -f "name=^/${CONTAINER}$" | grep -q .; then
        echo "Open WebUI container exited before becoming ready." >&2
        exit 1
    fi
    sleep 2
done
if [ -z "$VERSION" ] || ! printf '%s' "$VERSION" | grep -q '"version"'; then
    echo "Open WebUI did not become ready at ${BASE_URL}." >&2
    exit 1
fi
echo "Open WebUI ready: $VERSION"

EMAIL="live@example.com"
PASSWORD="LiveTestPass123!"
SIGNUP_STATUS="$(
    curl -sS --max-time 10 -o /dev/null -w '%{http_code}' \
        -X POST "${BASE_URL}/api/v1/auths/signup" \
        -H 'Content-Type: application/json' \
        -d "{\"name\":\"Live Test\",\"email\":\"${EMAIL}\",\"password\":\"${PASSWORD}\",\"profile_image_url\":\"/user.png\"}"
)"
if [ "$SIGNUP_STATUS" != "200" ]; then
    echo "Could not create live test account (HTTP ${SIGNUP_STATUS})." >&2
    exit 1
fi

echo "Running live tests against ${BASE_URL}..."
OPENWEBUI_LIVE_URL="$BASE_URL" \
OPENWEBUI_LIVE_EMAIL="$EMAIL" \
OPENWEBUI_LIVE_PASSWORD="$PASSWORD" \
OPENWEBUI_LIVE_EXPECTED_REPLY="Live reply from the mock LLM." \
    "$ROOT/scripts/run-live-tests.sh" "$@"
