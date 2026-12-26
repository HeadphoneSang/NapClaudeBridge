from __future__ import annotations

import asyncio
import json
import logging
import threading
import urllib.error
import urllib.request
import uuid

log = logging.getLogger("bridge")


def _action_for(kind: str, target_id: int, text: str) -> tuple[str, dict]:
    if kind == "private":
        return "send_private_msg", {"user_id": target_id, "message": text}
    return "send_group_msg", {"group_id": target_id, "message": text}


class HttpMessenger:
    """调用 NapCat 的 HTTP 服务器（OneBot 11 HTTP API）回复消息。"""

    def __init__(self, api_url: str, token: str = ""):
        self.api_url = api_url.rstrip("/")
        self.token = token

    def _call(self, action: str, payload: dict) -> bool:
        url = f"{self.api_url}/{action}"
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers = {"Content-Type": "application/json; charset=utf-8"}
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        req = urllib.request.Request(url, data=body, headers=headers, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                raw = resp.read().decode("utf-8", "replace")
        except urllib.error.HTTPError as exc:
            detail = exc.read().decode("utf-8", "replace")[:300]
            log.error("NapCat API %s 返回 HTTP %s：%s", action, exc.code, detail)
            return False
        except Exception as exc:
            log.error("调用 NapCat API %s 失败：%s（检查 [napcat] api_url 和 NapCat HTTP 服务器是否开启）", action, exc)
            return False
        try:
            data = json.loads(raw)
        except json.JSONDecodeError:
            log.warning("NapCat API %s 返回非 JSON：%s", action, raw[:200])
            return False
        if not isinstance(data, dict) or (
            str(data.get("status", "")).lower() not in ("ok", "async")
            and data.get("retcode") not in (0, 1)
        ):
            log.error("NapCat API %s 返回失败：%s", action, raw[:300])
            return False
        return True

    def send_text(self, kind: str, target_id: int, text: str) -> bool:
        action, payload = _action_for(kind, target_id, text)
        return self._call(action, payload)


class WsMessenger:
    """连接 NapCat 的 WebSocket 服务器：收事件和发 API 调用走同一条连接。"""

    def __init__(self, url: str, token: str):
        self.url = url
        self.token = token
        self.loop: asyncio.AbstractEventLoop | None = None
        self._ws = None
        self._pending: dict[str, asyncio.Future] = {}
        self._connected = threading.Event()

    def send_text(self, kind: str, target_id: int, text: str) -> bool:
        if self.loop is None or not self._connected.is_set():
            log.error("NapCat WebSocket 未连接，无法发送消息")
            return False
        action, payload = _action_for(kind, target_id, text)
        try:
            future = asyncio.run_coroutine_threadsafe(self._call(action, payload), self.loop)
            return future.result(timeout=35)
        except Exception as exc:
            log.error("WS 调用 %s 失败：%s", action, exc)
            return False

    async def _call(self, action: str, params: dict) -> bool:
        ws = self._ws
        if ws is None:
            log.error("NapCat WebSocket 未连接，无法调用 %s", action)
            return False
        echo = uuid.uuid4().hex
        fut: asyncio.Future = self.loop.create_future()
        self._pending[echo] = fut
        try:
            await ws.send(json.dumps({"action": action, "params": params, "echo": echo}, ensure_ascii=False))
            resp = await asyncio.wait_for(fut, timeout=30)
        except Exception as exc:
            log.error("WS 调用 %s 失败：%s", action, exc)
            return False
        finally:
            self._pending.pop(echo, None)
        ok = isinstance(resp, dict) and (
            str(resp.get("status", "")).lower() in ("ok", "async") or resp.get("retcode") in (0, 1)
        )
        if not ok:
            log.error("WS 调用 %s 返回失败：%s", action, str(resp)[:300])
        return ok

    def _on_raw(self, raw, on_event) -> None:
        try:
            if isinstance(raw, bytes):
                raw = raw.decode("utf-8", "replace")
            obj = json.loads(raw)
        except Exception:
            log.debug("无法解析 WS 消息：%s", str(raw)[:200])
            return
        if not isinstance(obj, dict):
            return
        if "echo" in obj and "post_type" not in obj:
            fut = self._pending.get(str(obj.get("echo")))
            if fut is not None and not fut.done():
                fut.set_result(obj)
            return
        if "post_type" in obj:
            try:
                on_event(obj)
            except Exception:
                log.exception("处理 WS 事件失败")

    async def _run(self, on_event) -> None:
        import websockets

        headers = {"Authorization": f"Bearer {self.token}"} if self.token else None
        backoff = 1.0
        while True:
            try:
                async with websockets.connect(
                    self.url,
                    additional_headers=headers,
                    proxy=None,  # 直连，避免系统 HTTP_PROXY 环境变量把 WS 流量带去代理
                    max_size=16 * 1024 * 1024,
                ) as ws:
                    self._ws = ws
                    self._connected.set()
                    backoff = 1.0
                    log.info("已连接 NapCat WebSocket：%s", self.url)
                    async for raw in ws:
                        self._on_raw(raw, on_event)
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                log.warning("NapCat WebSocket 连接断开/失败：%s", exc)
            finally:
                self._connected.clear()
                self._ws = None
                for fut in self._pending.values():
                    if not fut.done():
                        fut.set_exception(ConnectionError("WebSocket 已断开"))
                self._pending.clear()
            log.info("%.0f 秒后重连 NapCat WebSocket…", backoff)
            await asyncio.sleep(backoff)
            backoff = min(backoff * 2, 30.0)

    def run_forever(self, on_event) -> None:
        self.loop = asyncio.new_event_loop()
        asyncio.set_event_loop(self.loop)
        try:
            self.loop.run_until_complete(self._run(on_event))
        except KeyboardInterrupt:
            log.info("收到 Ctrl+C，退出")
