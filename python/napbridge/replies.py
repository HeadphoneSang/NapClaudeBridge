from __future__ import annotations

import logging
import threading
import time

from .config import Config
from .onebot import IncomingMessage

log = logging.getLogger("bridge")


def split_text(text: str, limit: int = 1500) -> list[str]:
    """把长回复按长度分段，尽量在换行处切。"""
    text = text.strip()
    if not text:
        return []
    if limit <= 0 or len(text) <= limit:
        return [text]
    chunks: list[str] = []
    remaining = text
    while len(remaining) > limit:
        cut = remaining.rfind("\n", 0, limit + 1)
        if cut <= 0:
            cut = limit
        chunk = remaining[:cut].rstrip("\n")
        if chunk.strip():
            chunks.append(chunk)
        remaining = remaining[cut:].lstrip("\n")
    if remaining.strip():
        chunks.append(remaining.strip())
    return chunks


class ReplyService:
    def __init__(self, cfg: Config, messenger):
        self.cfg = cfg
        self.messenger = messenger

    def start_working_notice(self, msg: IncomingMessage, done: threading.Event) -> None:
        delay = self.cfg.working_notice_after_seconds
        if delay <= 0:
            return

        def fire() -> None:
            if not done.is_set():
                self.reply(msg, "还在处理中，请稍候…")

        timer = threading.Timer(delay, fire)
        timer.daemon = True
        timer.start()

    def reply(self, msg: IncomingMessage, text: str) -> None:
        chunks = split_text(text, self.cfg.max_chunk_chars)
        if not chunks:
            return
        for i, chunk in enumerate(chunks):
            ok = self.messenger.send_text(msg.kind, msg.reply_target, chunk)
            if not ok:
                log.error("发送回复失败（%s，第 %d/%d 段）", msg.conv_key, i + 1, len(chunks))
                return
            if i < len(chunks) - 1:
                time.sleep(0.15)
        log.info("已回复 %s（%d 段，共 %d 字）", msg.conv_key, len(chunks), sum(len(c) for c in chunks))
