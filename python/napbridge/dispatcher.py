from __future__ import annotations

import logging
import queue
import threading

from .access import AccessPolicy
from .claude import ClaudeRunner
from .config import Config
from .conversation import ConversationService
from .onebot import extract_message
from .replies import ReplyService
from .sessions import SessionStore

log = logging.getLogger("bridge")


class Dispatcher:
    def __init__(self, cfg: Config, runner: ClaudeRunner, messenger, sessions: SessionStore):
        self.policy = AccessPolicy(cfg)
        self.replies = ReplyService(cfg, messenger)
        self.conversations = ConversationService(runner, sessions, self.replies)
        self._lock = threading.Lock()
        self._queues: dict[str, queue.Queue] = {}
        self._workers: dict[str, threading.Thread] = {}

    # ---- 入口（来自 HTTP 服务线程 / WS 事件循环线程）----

    def submit(self, event: dict) -> None:
        try:
            msg = extract_message(event)
        except Exception:
            log.exception("解析 OneBot 事件失败")
            return
        if msg is None:
            return
        text = self.policy.admit(msg)
        if text is None:
            return
        key = msg.conv_key
        with self._lock:
            q = self._queues.get(key)
            if q is None:
                q = queue.Queue()
                self._queues[key] = q
                worker = threading.Thread(
                    target=self._worker, args=(key, q), name=f"worker-{key}", daemon=True
                )
                self._workers[key] = worker
                worker.start()
        log.info("收到 %s 的消息：%s", key, _preview(text))
        q.put((msg, text))

    # ---- 每个会话一个工作线程，按顺序处理，避免同一会话并发写历史 ----

    def _worker(self, key: str, q: queue.Queue) -> None:
        while True:
            msg, text = q.get()
            try:
                self.conversations.handle(key, msg, text)
            except Exception:
                log.exception("处理消息时出现未预期错误")
                try:
                    self.replies.reply(msg, "处理消息时出错了，请稍后再试。")
                except Exception:
                    pass
            finally:
                q.task_done()


def _preview(text: str, limit: int = 80) -> str:
    one_line = " ".join(text.split())
    return one_line if len(one_line) <= limit else one_line[:limit] + "…"
