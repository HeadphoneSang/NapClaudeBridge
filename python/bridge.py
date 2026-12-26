#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
cc-napcat: NapCat (OneBot 11) <-> Claude Code 桥接程序。

数据流:
    QQ -> NapCat -> (HTTP POST 上报 / WebSocket) -> bridge.py
       -> claude -p (Claude Code 无头模式) -> bridge.py
       -> NapCat 发送消息 API -> QQ

运行:
    python bridge.py                       # 默认读取同目录 config.toml
    python bridge.py --config other.toml   # 指定配置文件

只依赖 Python 标准库；仅 mode = "ws" 时需要 pip install websockets。
"""
from __future__ import annotations

import argparse
import logging
import sys
from logging.handlers import RotatingFileHandler
from pathlib import Path

from napbridge.claude import ClaudeRunner
from napbridge.config import BASE_DIR, Config, ConfigError, load_config
from napbridge.conversation import COMMAND_ALIASES, build_prompt
from napbridge.dispatcher import Dispatcher
from napbridge.messengers import HttpMessenger, WsMessenger
from napbridge.onebot import extract_message
from napbridge.replies import split_text
from napbridge.sessions import SessionStore
from napbridge.webhook import WebhookServer

log = logging.getLogger("bridge")


def setup_logging(cfg: Config) -> None:
    root = logging.getLogger()
    root.setLevel(logging.INFO)
    formatter = logging.Formatter("%(asctime)s [%(levelname)s] %(name)s: %(message)s", "%Y-%m-%d %H:%M:%S")

    console = logging.StreamHandler()
    console.setFormatter(formatter)
    root.addHandler(console)
    try:
        sys.stderr.reconfigure(errors="backslashreplace")
    except Exception:
        pass

    if cfg.log_file:
        try:
            Path(cfg.log_file).parent.mkdir(parents=True, exist_ok=True)
            file_handler = RotatingFileHandler(
                cfg.log_file, maxBytes=5 * 1024 * 1024, backupCount=3, encoding="utf-8"
            )
            file_handler.setFormatter(formatter)
            root.addHandler(file_handler)
        except Exception as exc:
            log.warning("无法写入日志文件 %s：%s", cfg.log_file, exc)

    # websockets 库自己的日志太吵
    logging.getLogger("websockets").setLevel(logging.WARNING)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="NapCat (OneBot 11) <-> Claude Code 桥接程序")
    parser.add_argument("--config", default=str(BASE_DIR / "config.toml"), help="配置文件路径（默认：同目录 config.toml）")
    args = parser.parse_args(argv)

    try:
        cfg = load_config(Path(args.config))
    except ConfigError as exc:
        print(f"配置错误：{exc}", file=sys.stderr)
        return 2

    setup_logging(cfg)
    log.info("cc-napcat 启动：mode=%s，Claude 工作目录=%s", cfg.mode, cfg.claude_cwd)
    if not Path(cfg.claude_cwd).is_dir():
        log.warning("[claude] cwd 目录不存在：%s（Claude Code 可能会启动失败）", cfg.claude_cwd)
    if not cfg.allowed_users:
        log.warning("allowed_users 为空：所有私聊都会被忽略。先用 QQ 给机器人发一条消息，从日志里复制 user_id 填入 config.toml。")
    if not cfg.allowed_groups:
        log.info("allowed_groups 为空：所有群消息都会被忽略（只做私聊可以不管）。")

    sessions = SessionStore(Path(cfg.sessions_file))
    runner = ClaudeRunner(cfg)

    if cfg.mode == "http":
        messenger = HttpMessenger(cfg.napcat_api_url, cfg.napcat_token)
        dispatcher = Dispatcher(cfg, runner, messenger, sessions)
        try:
            server = WebhookServer((cfg.http_listen_host, cfg.http_listen_port), cfg, dispatcher)
        except OSError as exc:
            log.error("无法监听 %s:%d：%s（端口被占用？改 config.toml 的 http_listen_port）", cfg.http_listen_host, cfg.http_listen_port, exc)
            return 1
        log.info(
            "HTTP 上报服务已监听 http://%s:%d%s（NapCat「HTTP客户端」的 URL 填这个），回复 API：%s",
            cfg.http_listen_host,
            cfg.http_listen_port,
            cfg.http_path,
            cfg.napcat_api_url,
        )
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            log.info("收到 Ctrl+C，退出")
        finally:
            server.server_close()
        return 0

    # mode == "ws"
    ws = WsMessenger(cfg.ws_url, cfg.ws_token)
    dispatcher = Dispatcher(cfg, runner, ws, sessions)
    ws.run_forever(dispatcher.submit)
    return 0


if __name__ == "__main__":
    sys.exit(main())
