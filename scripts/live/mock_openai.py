#!/usr/bin/env python3
"""Tiny OpenAI-compatible stub for local Open WebUI live e2e tests.

Listens on MOCK_OPENAI_HOST (default 0.0.0.0) and MOCK_OPENAI_PORT (default 19001).
Provides /v1/models, streaming and non-streaming /v1/chat/completions, and
/v1/embeddings so Open WebUI can be exercised without a real model provider.
"""
import json
import os
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HOST = os.environ.get("MOCK_OPENAI_HOST", "0.0.0.0")
PORT = int(os.environ.get("MOCK_OPENAI_PORT", "19001"))
MODEL = os.environ.get("MOCK_OPENAI_MODEL", "live-model")
REPLY = os.environ.get("MOCK_OPENAI_REPLY", "Live reply from the mock LLM.")


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        print("LLM", self.command, self.path, flush=True)

    def _send_json(self, code, obj):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        path = self.path.split("?")[0]
        if path == "/v1/models":
            return self._send_json(200, {
                "object": "list",
                "data": [{
                    "id": MODEL,
                    "object": "model",
                    "created": int(time.time()),
                    "owned_by": "mock",
                }],
            })
        if path in ("/health", "/"):
            return self._send_json(200, {"status": "ok"})
        return self._send_json(404, {"error": {"message": "not found"}})

    def do_POST(self):
        path = self.path.split("?")[0]
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b"{}"
        try:
            body = json.loads(raw)
        except Exception:
            body = {}
        print("LLM BODY", path, str(body)[:300], flush=True)
        if path == "/v1/chat/completions":
            stream = bool(body.get("stream"))
            created = int(time.time())
            cid = "chatcmpl-" + uuid.uuid4().hex[:8]
            # Split into a few chunks so Open WebUI sees a streamed reply.
            words = REPLY.split(" ")
            chunks = [word + (" " if i < len(words) - 1 else "") for i, word in enumerate(words)]
            if not chunks:
                chunks = [REPLY]
            if stream:
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.send_header("Cache-Control", "no-cache")
                self.send_header("Connection", "close")
                self.end_headers()
                try:
                    for idx, text in enumerate(chunks):
                        event = {
                            "id": cid,
                            "object": "chat.completion.chunk",
                            "created": created,
                            "model": body.get("model", MODEL),
                            "choices": [{
                                "index": 0,
                                "delta": ({"role": "assistant", "content": text}
                                          if idx == 0 else {"content": text}),
                                "finish_reason": None,
                            }],
                        }
                        self.wfile.write(f"data: {json.dumps(event)}\n\n".encode())
                        self.wfile.flush()
                        time.sleep(0.15)
                    final = {
                        "id": cid,
                        "object": "chat.completion.chunk",
                        "created": created,
                        "model": body.get("model", MODEL),
                        "choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}],
                        "usage": {"prompt_tokens": 5, "completion_tokens": 5, "total_tokens": 10},
                    }
                    self.wfile.write(f"data: {json.dumps(final)}\n\n".encode())
                    self.wfile.write(b"data: [DONE]\n\n")
                    self.wfile.flush()
                except Exception as e:
                    print("LLM stream error", e, flush=True)
                return
            return self._send_json(200, {
                "id": cid,
                "object": "chat.completion",
                "created": created,
                "model": body.get("model", MODEL),
                "choices": [{
                    "index": 0,
                    "message": {"role": "assistant", "content": REPLY},
                    "finish_reason": "stop",
                }],
                "usage": {"prompt_tokens": 5, "completion_tokens": 5, "total_tokens": 10},
            })
        if path == "/v1/embeddings":
            inputs = body.get("input", [])
            if isinstance(inputs, str):
                inputs = [inputs]
            return self._send_json(200, {
                "object": "list",
                "data": [
                    {"object": "embedding", "index": i, "embedding": [0.01] * 8}
                    for i in range(len(inputs))
                ],
                "model": body.get("model", "embedding-model"),
                "usage": {"prompt_tokens": 1, "total_tokens": 1},
            })
        return self._send_json(404, {"error": {"message": "not found"}})


if __name__ == "__main__":
    ThreadingHTTPServer((HOST, PORT), Handler).serve_forever()
