from __future__ import annotations

import hmac
import json
import logging
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

from .config import Config
from .dispatcher import Dispatcher

log = logging.getLogger("bridge")


class WebhookServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, addr, cfg: Config, dispatcher: Dispatcher):
        self.cfg = cfg
        self.dispatcher = dispatcher
        super().__init__(addr, WebhookHandler)


class WebhookHandler(BaseHTTPRequestHandler):
    server_version = "cc-napcat"
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt: str, *args) -> None:  # 把默认 stderr 访问日志降级
        log.debug("HTTP %s - " + fmt, self.address_string(), *args)

    def _send_json(self, code: int, obj: dict) -> None:
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _token_ok(self, query: dict) -> bool:
        expected = self.server.cfg.webhook_token
        if not expected:
            return True
        auth = self.headers.get("Authorization", "")
        if auth.startswith("Bearer ") and hmac.compare_digest(auth[7:].strip(), expected):
            return True
        token = (query.get("access_token") or [""])[0]
        return hmac.compare_digest(token, expected)

    def do_GET(self) -> None:
        path = urlsplit(self.path).path
        if path.rstrip("/") == "/health":
            self._send_json(200, {"status": "ok", "mode": "http"})
            return
        self._send_json(404, {"error": "not found"})

    def do_POST(self) -> None:
        parsed = urlsplit(self.path)
        expected_path = self.server.cfg.http_path.rstrip("/") or "/"
        actual_path = parsed.path.rstrip("/") or "/"
        if actual_path != expected_path:
            self._send_json(404, {"error": "not found"})
            return
        query = parse_qs(parsed.query)
        if not self._token_ok(query):
            log.warning("收到 token 不匹配的 webhook 请求，已拒绝（来自 %s）", self.address_string())
            self._send_json(401, {"error": "unauthorized"})
            return
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            length = 0
        if length <= 0:
            self._send_json(400, {"error": "empty body"})
            return
        if length > 8 * 1024 * 1024:
            self._send_json(413, {"error": "body too large"})
            return
        try:
            event = json.loads(self.rfile.read(length).decode("utf-8", "replace"))
        except Exception:
            self._send_json(400, {"error": "invalid json"})
            return
        if not isinstance(event, dict):
            self._send_json(400, {"error": "invalid event"})
            return
        try:
            # submit 只做解析和入队，很快返回；Claude 在后台线程里跑
            self.server.dispatcher.submit(event)
        except Exception:
            log.exception("处理 webhook 事件失败")
        self._send_json(200, {"status": "ok"})
