# -*- coding: utf-8 -*-
"""cc-napcat 测试：解析单元测试 + HTTP / WebSocket 两种模式的端到端测试（用假的 NapCat 和假的 claude）。

运行：python -m unittest discover -s tests -v
"""
from __future__ import annotations

import asyncio
import json
import os
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

import bridge  # noqa: E402

SELF_ID = 99999

# 假的 Claude Code：从 stdin 读 prompt，输出和 `claude -p --output-format json` 同形状的 JSON。
FAKE_CLAUDE = r'''
import json, os, sys, uuid

sys.stdin.reconfigure(encoding="utf-8")
sys.stdout.reconfigure(encoding="utf-8")
sys.stderr.reconfigure(encoding="utf-8")
argv = sys.argv[1:]
prompt = sys.stdin.read()
log_path = os.environ.get("FAKE_CLAUDE_LOG")
if log_path:
    with open(log_path, "a", encoding="utf-8") as f:
        f.write(json.dumps({"argv": argv, "prompt": prompt}, ensure_ascii=False) + "\n")

resume = argv[argv.index("--resume") + 1] if "--resume" in argv else None
if resume == "bad-sid-0000":
    sys.stderr.write("No conversation found with session ID: bad-sid-0000\n")
    sys.exit(1)
if prompt.splitlines()[-1].startswith("FAIL"):
    print(json.dumps({"type": "result", "subtype": "success", "is_error": True, "result": "boom"}, ensure_ascii=False))
    sys.exit(0)

sid = resume or str(uuid.uuid4())
text = prompt.splitlines()[-1].strip()
print(json.dumps({"type": "result", "subtype": "success", "is_error": False,
                  "result": "ECHO[" + text + "]", "session_id": sid, "total_cost_usd": 0.001},
                 ensure_ascii=False))
'''


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def toml_str(value: str) -> str:
    return json.dumps(value, ensure_ascii=False)


# --------------------------------------------------------------------------- #
# 单元测试
# --------------------------------------------------------------------------- #


class ParseTests(unittest.TestCase):
    def test_private_array_message(self):
        ev = {
            "post_type": "message",
            "message_type": "private",
            "sub_type": "friend",
            "self_id": SELF_ID,
            "user_id": 12345,
            "message": [{"type": "text", "data": {"text": "你好"}}],
            "sender": {"nickname": "小明", "card": ""},
        }
        msg = bridge.extract_message(ev)
        self.assertIsNotNone(msg)
        self.assertEqual(msg.kind, "private")
        self.assertEqual(msg.user_id, 12345)
        self.assertEqual(msg.text, "你好")
        self.assertEqual(msg.conv_key, "private:12345")
        self.assertFalse(msg.mentions_self)
        self.assertIn("小明", bridge.build_prompt(msg, msg.text))

    def test_group_at_self_and_mixed_segments(self):
        ev = {
            "post_type": "message",
            "message_type": "group",
            "sub_type": "normal",
            "self_id": SELF_ID,
            "group_id": 555,
            "user_id": 12345,
            "message": [
                {"type": "at", "data": {"qq": str(SELF_ID)}},
                {"type": "text", "data": {"text": " 帮我看下"}},
                {"type": "image", "data": {"file": "a.jpg"}},
            ],
            "sender": {"nickname": "小明", "card": "群名片"},
        }
        msg = bridge.extract_message(ev)
        self.assertIsNotNone(msg)
        self.assertTrue(msg.mentions_self)
        self.assertEqual(msg.group_id, 555)
        self.assertEqual(msg.text, "帮我看下[图片]")
        self.assertEqual(msg.conv_key, "group:555")
        self.assertEqual(msg.sender_name, "群名片")
        self.assertEqual(msg.reply_target, 555)

    def test_cq_string_message(self):
        ev = {
            "post_type": "message",
            "message_type": "group",
            "self_id": SELF_ID,
            "group_id": 555,
            "user_id": 12345,
            "message": f"[CQ:at,qq={SELF_ID}] 你好&#44;世界[CQ:image,file=x.png]",
        }
        msg = bridge.extract_message(ev)
        self.assertIsNotNone(msg)
        self.assertTrue(msg.mentions_self)
        self.assertEqual(msg.text, "你好,世界[图片]")

    def test_ignores_non_message_and_self(self):
        base = {
            "post_type": "message",
            "message_type": "private",
            "self_id": SELF_ID,
            "user_id": 12345,
            "message": [{"type": "text", "data": {"text": "hi"}}],
        }
        self.assertIsNone(bridge.extract_message({"post_type": "meta_event", "meta_event_type": "heartbeat"}))
        self.assertIsNone(bridge.extract_message({**base, "post_type": "message_sent"}))
        self.assertIsNone(bridge.extract_message({**base, "user_id": SELF_ID}))
        self.assertIsNone(bridge.extract_message({**base, "message": [{"type": "at", "data": {"qq": str(SELF_ID)}}]}))

    def test_split_text(self):
        self.assertEqual(bridge.split_text("", 10), [])
        self.assertEqual(bridge.split_text("短消息", 10), ["短消息"])
        long_line = "a" * 25
        chunks = bridge.split_text(long_line, 10)
        self.assertEqual([len(c) for c in chunks], [10, 10, 5])
        self.assertEqual("".join(chunks), long_line)
        text = "\n".join(f"第{i}行内容" for i in range(20))
        chunks = bridge.split_text(text, 30)
        self.assertTrue(all(len(c) <= 30 for c in chunks))
        self.assertEqual("".join(chunks).replace("\n", ""), text.replace("\n", ""))

    def test_command_aliases(self):
        self.assertEqual(bridge.COMMAND_ALIASES.get("/reset"), "reset")
        self.assertEqual(bridge.COMMAND_ALIASES.get("/重置"), "reset")


# --------------------------------------------------------------------------- #
# 测试用的假 NapCat HTTP 服务器
# --------------------------------------------------------------------------- #


class FakeNapCatHTTP:
    def __init__(self):
        self.received: list[dict] = []
        self.lock = threading.Lock()
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                length = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(length).decode("utf-8"))
                with outer.lock:
                    outer.received.append(
                        {
                            "action": self.path.lstrip("/"),
                            "body": body,
                            "auth": self.headers.get("Authorization"),
                        }
                    )
                resp = json.dumps({"status": "ok", "retcode": 0, "data": {"message_id": 1}}).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(resp)))
                self.end_headers()
                self.wfile.write(resp)

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def wait_for(self, count: int, timeout: float = 20.0) -> list[dict]:
        deadline = time.time() + timeout
        while time.time() < deadline:
            with self.lock:
                if len(self.received) >= count:
                    return list(self.received)
            time.sleep(0.05)
        with self.lock:
            raise AssertionError(f"等待 {count} 个 API 请求超时，实际收到 {len(self.received)}：{self.received}")

    def count(self) -> int:
        with self.lock:
            return len(self.received)

    def close(self):
        self.server.shutdown()
        self.server.server_close()


def private_event(user_id: int, text: str) -> dict:
    return {
        "time": int(time.time()),
        "self_id": SELF_ID,
        "post_type": "message",
        "message_type": "private",
        "sub_type": "friend",
        "message_id": 1,
        "user_id": user_id,
        "message": [{"type": "text", "data": {"text": text}}],
        "raw_message": text,
        "sender": {"user_id": user_id, "nickname": "测试用户", "card": ""},
    }


def group_event(group_id: int, user_id: int, text: str, at_self: bool) -> dict:
    segments = []
    if at_self:
        segments.append({"type": "at", "data": {"qq": str(SELF_ID)}})
    segments.append({"type": "text", "data": {"text": text}})
    return {
        "time": int(time.time()),
        "self_id": SELF_ID,
        "post_type": "message",
        "message_type": "group",
        "sub_type": "normal",
        "message_id": 2,
        "group_id": group_id,
        "user_id": user_id,
        "message": segments,
        "raw_message": text,
        "sender": {"user_id": user_id, "nickname": "群友", "card": ""},
    }


# --------------------------------------------------------------------------- #
# 端到端测试基类：启动假 NapCat + 假 claude + 真的 bridge.py 进程
# --------------------------------------------------------------------------- #


class BridgeProcess:
    def __init__(self, tmpdir: Path, cfg_text: str, fake_log: Path):
        self.tmpdir = tmpdir
        self.cfg_path = tmpdir / "config.toml"
        self.cfg_path.write_text(cfg_text, encoding="utf-8")
        self.out_path = tmpdir / "bridge_stdout.log"
        self.fake_log = fake_log
        env = os.environ.copy()
        env["FAKE_CLAUDE_LOG"] = str(fake_log)
        self._out = open(self.out_path, "wb")
        self.proc = subprocess.Popen(
            [sys.executable, str(ROOT / "bridge.py"), "--config", str(self.cfg_path)],
            stdout=self._out,
            stderr=subprocess.STDOUT,
            env=env,
        )

    def output(self) -> str:
        self._out.flush()
        return self.out_path.read_text(encoding="utf-8", errors="replace")

    def stop(self):
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self.proc.kill()
        self._out.close()

    def wait_http_ready(self, port: int, timeout: float = 15.0):
        deadline = time.time() + timeout
        while time.time() < deadline:
            if self.proc.poll() is not None:
                raise AssertionError("bridge 提前退出：\n" + self.output())
            try:
                with urllib.request.urlopen(f"http://127.0.0.1:{port}/health", timeout=1) as r:
                    if r.status == 200:
                        return
            except Exception:
                time.sleep(0.1)
        raise AssertionError("等待 bridge HTTP 就绪超时：\n" + self.output())


def make_fake_claude(tmpdir: Path) -> Path:
    script = tmpdir / "fake_claude.py"
    script.write_text(FAKE_CLAUDE, encoding="utf-8")
    return script


def http_config(tmpdir: Path, fake_script: Path, bridge_port: int, napcat_port: int, sessions_file: Path) -> str:
    return f"""
[bridge]
mode = "http"
http_listen_host = "127.0.0.1"
http_listen_port = {bridge_port}
http_path = "/napcat"
webhook_token = "hook-secret"

[napcat]
api_url = "http://127.0.0.1:{napcat_port}"
token = "api-secret"

[access]
allowed_users = [10001]
allowed_groups = [20002]
group_require_at = true
trigger_prefix = ""

[claude]
bin = [{toml_str(sys.executable)}, {toml_str(fake_script.as_posix())}]
cwd = {toml_str(tmpdir.as_posix())}
permission_mode = "acceptEdits"
allowed_tools = ["Read", "Grep"]
append_system_prompt = "你是测试机器人"
timeout_seconds = 60

[reply]
max_chunk_chars = 1500
working_notice_after_seconds = 0

[storage]
sessions_file = {toml_str(sessions_file.as_posix())}
log_file = {toml_str((tmpdir / "bridge.log").as_posix())}
"""


class HttpEndToEndTests(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.tmpdir = Path(self._tmp.name)
        self.fake_script = make_fake_claude(self.tmpdir)
        self.fake_napcat = FakeNapCatHTTP()
        self.bridge_port = free_port()
        self.sessions_file = self.tmpdir / "sessions.json"
        self.fake_log = self.tmpdir / "fake_claude.jsonl"
        cfg = http_config(self.tmpdir, self.fake_script, self.bridge_port, self.fake_napcat.port, self.sessions_file)
        self.bridge = BridgeProcess(self.tmpdir, cfg, self.fake_log)
        try:
            self.bridge.wait_http_ready(self.bridge_port)
        except Exception:
            self.bridge.stop()
            raise
        self.url = f"http://127.0.0.1:{self.bridge_port}/napcat"

    def tearDown(self):
        self.bridge.stop()
        self.fake_napcat.close()
        self._tmp.cleanup()

    def post_event(self, event: dict, token: str | None = "hook-secret") -> int:
        headers = {"Content-Type": "application/json"}
        if token is not None:
            headers["Authorization"] = f"Bearer {token}"
        req = urllib.request.Request(
            self.url, data=json.dumps(event, ensure_ascii=False).encode("utf-8"), headers=headers, method="POST"
        )
        with urllib.request.urlopen(req, timeout=5) as resp:
            return resp.status

    def claude_calls(self) -> list[dict]:
        if not self.fake_log.exists():
            return []
        return [json.loads(line) for line in self.fake_log.read_text(encoding="utf-8").splitlines() if line.strip()]

    def wait_calls(self, n: int, timeout: float = 10.0) -> list[dict]:
        deadline = time.time() + timeout
        while time.time() < deadline:
            calls = self.claude_calls()
            if len(calls) >= n:
                return calls
            time.sleep(0.05)
        raise AssertionError(f"等待 fake claude 被调用 {n} 次超时\n{self.bridge.output()}")

    # ---- 测试用例 ----

    def test_auth_and_health(self):
        with urllib.request.urlopen(f"http://127.0.0.1:{self.bridge_port}/health", timeout=2) as r:
            self.assertEqual(r.status, 200)
            self.assertEqual(json.loads(r.read())["status"], "ok")
        with self.assertRaises(urllib.error.HTTPError) as ctx:
            self.post_event(private_event(10001, "hi"), token="wrong")
        with ctx.exception as response:
            self.assertEqual(response.code, 401)
        self.assertEqual(self.fake_napcat.count(), 0)

    def test_private_reply_and_session_resume(self):
        # 1) 白名单外用户：忽略
        self.post_event(private_event(30003, "陌生人消息"))
        time.sleep(0.6)
        self.assertEqual(self.fake_napcat.count(), 0)
        self.assertEqual(self.claude_calls(), [])

        # 2) 白名单内用户：第一次新会话
        self.post_event(private_event(10001, "你好"))
        sent = self.fake_napcat.wait_for(1)
        self.assertEqual(sent[0]["action"], "send_private_msg")
        self.assertEqual(sent[0]["body"]["user_id"], 10001)
        self.assertEqual(sent[0]["body"]["message"], "ECHO[你好]")
        self.assertEqual(sent[0]["auth"], "Bearer api-secret")

        calls = self.wait_calls(1)
        self.assertNotIn("--resume", calls[0]["argv"])
        self.assertIn("--permission-prompts", calls[0]["argv"])
        self.assertIn("--append-system-prompt", calls[0]["argv"])
        self.assertIn("QQ私聊", calls[0]["prompt"])
        sid = json.loads(self.sessions_file.read_text(encoding="utf-8"))["private:10001"]["session_id"]

        # 3) 第二条消息：带 --resume <同一个 session>
        self.post_event(private_event(10001, "第二句"))
        sent = self.fake_napcat.wait_for(2)
        self.assertEqual(sent[1]["body"]["message"], "ECHO[第二句]")
        calls = self.wait_calls(2)
        argv = calls[1]["argv"]
        self.assertIn("--resume", argv)
        self.assertEqual(argv[argv.index("--resume") + 1], sid)

    def test_group_requires_at(self):
        self.post_event(group_event(20002, 10001, "没at机器人", at_self=False))
        time.sleep(0.6)
        self.assertEqual(self.fake_napcat.count(), 0)

        # 白名单外的群
        self.post_event(group_event(99999, 10001, "别的群", at_self=True))
        time.sleep(0.6)
        self.assertEqual(self.fake_napcat.count(), 0)

        self.post_event(group_event(20002, 10001, "群里提问", at_self=True))
        sent = self.fake_napcat.wait_for(1)
        self.assertEqual(sent[0]["action"], "send_group_msg")
        self.assertEqual(sent[0]["body"]["group_id"], 20002)
        self.assertEqual(sent[0]["body"]["message"], "ECHO[群里提问]")

    def test_commands(self):
        self.post_event(private_event(10001, "/ping"))
        sent = self.fake_napcat.wait_for(1)
        self.assertEqual(sent[0]["body"]["message"], "pong")

        self.post_event(private_event(10001, "/id"))
        sent = self.fake_napcat.wait_for(2)
        self.assertIn("10001", sent[1]["body"]["message"])

        self.post_event(private_event(10001, "/help"))
        sent = self.fake_napcat.wait_for(3)
        self.assertIn("/reset", sent[2]["body"]["message"])

        # 建立会话后 /reset 清空
        self.post_event(private_event(10001, "建立会话"))
        self.fake_napcat.wait_for(4)
        self.wait_calls(1)
        self.assertIn("private:10001", json.loads(self.sessions_file.read_text(encoding="utf-8")))

        self.post_event(private_event(10001, "/reset"))
        sent = self.fake_napcat.wait_for(5)
        self.assertIn("清除上下文", sent[4]["body"]["message"])
        self.assertNotIn("private:10001", json.loads(self.sessions_file.read_text(encoding="utf-8")))
        self.assertEqual(len(self.claude_calls()), 1)  # 命令没有调用 claude

        self.post_event(private_event(10001, "重置之后"))
        self.fake_napcat.wait_for(6)
        calls = self.wait_calls(2)
        self.assertNotIn("--resume", calls[1]["argv"])

    def test_long_reply_is_chunked(self):
        long_text = "长" * 4000
        self.post_event(private_event(10001, long_text))
        sent = self.fake_napcat.wait_for(3)
        self.assertEqual(len(sent), 3)
        self.assertTrue(all(len(s["body"]["message"]) <= 1500 for s in sent))
        self.assertEqual("".join(s["body"]["message"] for s in sent), f"ECHO[{long_text}]")


class ResumeFailureTests(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.tmpdir = Path(self._tmp.name)
        self.fake_script = make_fake_claude(self.tmpdir)
        self.fake_napcat = FakeNapCatHTTP()
        self.bridge_port = free_port()
        self.sessions_file = self.tmpdir / "sessions.json"
        self.sessions_file.write_text(
            json.dumps({"private:10001": {"session_id": "bad-sid-0000"}}), encoding="utf-8"
        )
        self.fake_log = self.tmpdir / "fake_claude.jsonl"
        cfg = http_config(self.tmpdir, self.fake_script, self.bridge_port, self.fake_napcat.port, self.sessions_file)
        self.bridge = BridgeProcess(self.tmpdir, cfg, self.fake_log)
        self.bridge.wait_http_ready(self.bridge_port)
        self.url = f"http://127.0.0.1:{self.bridge_port}/napcat"

    def tearDown(self):
        self.bridge.stop()
        self.fake_napcat.close()
        self._tmp.cleanup()

    def test_bad_session_falls_back_to_new_session(self):
        ev = private_event(10001, "恢复失败的会话")
        req = urllib.request.Request(
            self.url,
            data=json.dumps(ev, ensure_ascii=False).encode("utf-8"),
            headers={"Content-Type": "application/json", "Authorization": "Bearer hook-secret"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=5):
            pass
        sent = self.fake_napcat.wait_for(1)
        self.assertEqual(sent[0]["body"]["message"], "ECHO[恢复失败的会话]")

        calls = [json.loads(l) for l in self.fake_log.read_text(encoding="utf-8").splitlines() if l.strip()]
        self.assertEqual(len(calls), 2)
        self.assertIn("--resume", calls[0]["argv"])
        self.assertNotIn("--resume", calls[1]["argv"])
        new_sid = json.loads(self.sessions_file.read_text(encoding="utf-8"))["private:10001"]["session_id"]
        self.assertNotEqual(new_sid, "bad-sid-0000")


# --------------------------------------------------------------------------- #
# WebSocket 模式端到端测试
# --------------------------------------------------------------------------- #


try:
    import websockets  # noqa: F401
except ImportError:  # pragma: no cover
    websockets = None


@unittest.skipIf(websockets is None, "未安装 websockets，跳过 WS 模式测试")
class WsEndToEndTests(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.tmpdir = Path(self._tmp.name)
        self.fake_script = make_fake_claude(self.tmpdir)
        self.fake_log = self.tmpdir / "fake_claude.jsonl"
        self.received: list[dict] = []
        self.received_lock = threading.Lock()
        self.auth_seen: list[str | None] = []
        self.ready = threading.Event()
        self._stop_event = None
        self.loop = None

        async def handler(ws):
            from websockets.exceptions import ConnectionClosed

            self.auth_seen.append(ws.request.headers.get("Authorization"))
            await ws.send(json.dumps(private_event(10001, "ws 模式你好"), ensure_ascii=False))
            try:
                async for raw in ws:
                    msg = json.loads(raw)
                    with self.received_lock:
                        self.received.append(msg)
                    await ws.send(
                        json.dumps(
                            {"status": "ok", "retcode": 0, "data": {"message_id": 1}, "echo": msg.get("echo")},
                            ensure_ascii=False,
                        )
                    )
            except ConnectionClosed:
                pass

        async def main():
            import websockets as wslib

            self._stop_event = asyncio.Event()
            async with wslib.serve(handler, "127.0.0.1", 0) as server:
                self.ws_port = server.sockets[0].getsockname()[1]
                self.ready.set()
                await self._stop_event.wait()

        def run_loop():
            self.loop = asyncio.new_event_loop()
            asyncio.set_event_loop(self.loop)
            self.loop.run_until_complete(main())

        threading.Thread(target=run_loop, daemon=True).start()
        self.assertTrue(self.ready.wait(5), "fake WS server 没起来")

        sessions_file = self.tmpdir / "sessions.json"
        cfg = f"""
[bridge]
mode = "ws"
ws_url = "ws://127.0.0.1:{self.ws_port}"
ws_token = "ws-secret"

[access]
allowed_users = [10001]
allowed_groups = []
group_require_at = true

[claude]
bin = [{toml_str(sys.executable)}, {toml_str(self.fake_script.as_posix())}]
cwd = {toml_str(self.tmpdir.as_posix())}
permission_mode = "acceptEdits"
allowed_tools = []
timeout_seconds = 60

[reply]
max_chunk_chars = 1500
working_notice_after_seconds = 0

[storage]
sessions_file = {toml_str(sessions_file.as_posix())}
log_file = {toml_str((self.tmpdir / "bridge.log").as_posix())}
"""
        self.bridge = BridgeProcess(self.tmpdir, cfg, self.fake_log)

    def tearDown(self):
        self.bridge.stop()
        if self.loop and self._stop_event:
            self.loop.call_soon_threadsafe(self._stop_event.set)
        self._tmp.cleanup()

    def test_ws_event_then_action(self):
        deadline = time.time() + 25
        while time.time() < deadline:
            with self.received_lock:
                if self.received:
                    break
            if self.bridge.proc.poll() is not None:
                raise AssertionError("bridge 提前退出：\n" + self.bridge.output())
            time.sleep(0.05)
        with self.received_lock:
            self.assertTrue(self.received, "没有收到 WS 回复：\n" + self.bridge.output())
            action = self.received[0]
        self.assertEqual(self.auth_seen[0], "Bearer ws-secret")
        self.assertEqual(action["action"], "send_private_msg")
        self.assertEqual(action["params"]["user_id"], 10001)
        self.assertEqual(action["params"]["message"], "ECHO[ws 模式你好]")
        self.assertTrue(action.get("echo"))


if __name__ == "__main__":
    unittest.main()
