from __future__ import annotations

import json
import logging
import os
import threading
import time
from pathlib import Path

log = logging.getLogger("bridge")


class SessionStore:
    def __init__(self, path: Path):
        self.path = path
        self._lock = threading.Lock()
        self._data: dict[str, dict] = {}
        try:
            loaded = json.loads(path.read_text(encoding="utf-8"))
            if isinstance(loaded, dict):
                self._data = loaded
        except FileNotFoundError:
            pass
        except Exception as exc:  # 文件损坏时不阻塞启动
            log.warning("读取会话文件 %s 失败，将忽略旧会话：%s", path, exc)

    def get(self, key: str) -> str | None:
        with self._lock:
            entry = self._data.get(key)
            if isinstance(entry, dict):
                sid = entry.get("session_id")
                return str(sid) if sid else None
            return None

    def set(self, key: str, session_id: str) -> None:
        with self._lock:
            self._data[key] = {
                "session_id": session_id,
                "updated": time.strftime("%Y-%m-%d %H:%M:%S"),
            }
            self._save_locked()

    def reset(self, key: str) -> None:
        with self._lock:
            if self._data.pop(key, None) is not None:
                self._save_locked()

    def _save_locked(self) -> None:
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.path.with_name(self.path.name + ".tmp")
            tmp.write_text(json.dumps(self._data, ensure_ascii=False, indent=2), encoding="utf-8")
            os.replace(tmp, self.path)
        except Exception as exc:
            log.warning("保存会话文件 %s 失败：%s", self.path, exc)
