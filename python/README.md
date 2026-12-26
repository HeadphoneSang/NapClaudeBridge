# cc-napcat 的 Python 实现

这个版本独立运行，使用 Python 3.11+ 和 TOML 配置。NapCat 连接方向、白名单、触发规则和聊天命令见[项目说明](../README.md)。请只运行一套桥接程序。

## 启动

以下命令在仓库根目录执行。先确认本机 Claude Code 已登录，NapCat 已登录机器人 QQ。

```powershell
Copy-Item python/config.toml python/local.toml
```

编辑 `python/local.toml` 中已有的配置段，替换白名单、工作目录和令牌。相对路径按 TOML 文件所在目录解析。

```toml
[access]
allowed_users = [123456789]
allowed_groups = []
group_require_at = true
trigger_prefix = ""

[claude]
bin = "claude"
cwd = "D:/Projects/my-workspace"
```

- **HTTP** 为仓库配置采用的模式，只需标准库。在 `[bridge]` 设置 `mode = "http"`，配置 `http_listen_host`、`http_listen_port`、`http_path` 和 `webhook_token`。NapCat HTTP 客户端上报到 `http://127.0.0.1:8765/napcat`。在 `[napcat]` 设置 `api_url` 和 `token`，供回复时调用。
- **WebSocket** 需要先执行 `python -m pip install -r python/requirements.txt`。在 `[bridge]` 设置 `mode = "ws"`、`ws_url = "ws://127.0.0.1:3001"` 和匹配的 `ws_token`，并启用 NapCat WebSocket 服务器。

```powershell
python python/bridge.py --config python/local.toml
```

省略 `--config` 或双击 `python/run.bat` 时读取 `python/config.toml`。先用白名单账号发送 `/ping`，再发送普通问题。若仅普通问题失败，请检查工作目录和 `claude --help`。Python 版会传递 `--permission-prompts none` 和配置的 `--permission-mode`，未做 Java 版的参数探测。

## 代码导航

[bridge.py](bridge.py) 负责参数、日志和组件装配。业务代码集中在 [napbridge](napbridge)，部署时需一起复制。

| 模块 | 职责 |
| --- | --- |
| `config.py` | 读取 TOML、检查配置、解析路径 |
| `webhook.py`、`messengers.py` | HTTP 上报鉴权、HTTP 回复、WebSocket 收发与重连 |
| `onebot.py`、`access.py` | 解析数组和 CQ 码，过滤消息并移除前缀 |
| `dispatcher.py` | 每个会话维护一个队列和工作线程 |
| `conversation.py` | 命令、提示词、会话续接和结果处理 |
| `claude.py`、`sessions.py` | CLI 子进程、超时、JSON 解析和会话映射持久化 |
| `replies.py` | 等待提示和长回复分段 |

## 测试

先安装 `python/requirements.txt` 以覆盖 WebSocket 场景，再执行以下命令。测试使用模拟服务和临时配置。

```powershell
python -m unittest discover -s python/tests -v
```
