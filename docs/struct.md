# 项目架构说明（struct.md）

cc-napcat 是一个 **QQ ⇄ Claude Code 桥接程序**：NapCat（OneBot 11 协议端）把 QQ 消息事件交给本程序，本程序筛选后调用本机的 `claude` CLI，再把回复分段发回原聊天（私聊或群）。

本仓库同时保留了 Python 实现（`python/`），但本文档只说明 **Java 主实现**（`src/main/java/cc/napcat/bridge/`，约 1500 行，交付形态为单个 `target/cc-napcat.jar`）。两套实现**不可同时运行**，否则会重复回复。

---

## 1. 目录结构（Java 相关部分）

```text
.
├── config.properties            # Java 版配置（properties 格式，UTF-8）
├── pom.xml                      # Maven 构建：Java 21 + shade 打 fat jar
├── docker-compose.yml           # 只启动 NapCat 容器（QQ 登录 + 协议端），桥接程序在宿主机运行
├── run.bat                      # Windows 启动脚本（jar 缺失时自动 mvn package）
├── data/                        # 运行时数据（被 .gitignore 忽略）：qq 登录态、NapCat 配置、sessions.json
├── logs/                        # 运行时日志（bridge.log，按大小轮转）
└── src/
    ├── main/java/cc/napcat/bridge/   # 19 个源文件，按职责分成 6 个子包，见 §2
    │   ├── Main.java                 # 入口（根包）
    │   ├── config/                   # Config
    │   ├── model/                    # IncomingMessage、OneBotAction
    │   ├── core/                     # Dispatcher、ConversationService、Commands、AccessPolicy、ReplyService、SessionStore、MessageParser、WebhookServer
    │   ├── messenger/                # Messenger、NettyClient、HttpMessenger、WebSocketMessenger
    │   ├── claude/                   # ChatClient、ClaudeRunner
    │   └── util/                     # TextUtils、RotatingFileHandler
    └── test/java/cc/napcat/bridge/   # 5 个测试文件：JUnit 5 + 模拟 NapCat / 模拟 Claude CLI
```

---

## 2. 模块清单

### 2.1 源文件与职责

| 类（分包后的路径，基包 `cc.napcat.bridge`） | 职责 |
| --- | --- |
| `Main`（根包） | 程序入口：解析 `--config`/`-h`、加载配置、装配组件、按 `bridge.mode` 启动 HTTP 或 WS 入口、初始化日志（`BridgeFormatter` 为其内部类） |
| `config.Config` | 读取并校验 `config.properties`：`bridge.*`、`napcat.*`、`access.*`、`claude.*`、`reply.*`、`storage.*`；相对路径按配置文件所在目录解析；`splitCommand` 拆分带引号的命令行 |
| `model.IncomingMessage`（record） | 统一消息模型：`kind`(private/group)、`userId`、`groupId`、`selfId`、昵称/群名片、`text`、`mentionsSelf`、`messageId`；派生 `convKey()`、`senderName()`、`replyTarget()` |
| `core.MessageParser` | 识别 `post_type=message` 事件，过滤自身消息、`message_sent`、其他事件类型；解析 **数组消息段** 与 **CQ 码字符串**；把图片/表情/语音/视频/文件转为 `[图片]` 等占位文本，提取 `mentionsSelf` |
| `core.AccessPolicy` | 访问控制：私聊按 `access.allowed.users`、群聊按 `access.allowed.groups` 白名单；群聊要求真实 `@机器人` 或匹配触发前缀；剥离触发前缀；不通过返回 `null` 丢弃 |
| `core.Dispatcher` | 网络线程只做「解析 → 过滤 → 投递」；**每个会话（convKey）一个串行的单线程虚拟线程执行器**，同会话排队、跨会话并行 |
| `core.ConversationService` | 单条消息的处理编排：先试命令，否则拼提示词、调用模型、维护会话映射、失败/恢复失败时清理映射 |
| `core.Commands` | `/ping`、`/id`、`/help`(帮助)、`/reset`(new/重置/新会话/清空上下文) 命令及别名；命令不调用 Claude |
| `claude.ChatClient`（接口） | 模型客户端抽象：`run(prompt, sessionId) → Result(ok, text, sessionId, resumeFailed)` |
| `claude.ClaudeRunner`（实现 `ChatClient`） | 启动 `claude -p --output-format json` 子进程：stdin 写 prompt、并发读 stdout/stderr、超时强杀、`claude --help` 探测权限参数、解析 JSON、`--resume` 失败自动开新会话重试 |
| `core.SessionStore` | `会话标识 → Claude session_id` 映射持久化到 `data/sessions.json`（写 `.tmp` 后原子替换）；`get/set/reset` |
| `core.ReplyService` | 等待提示（超时回「还在处理中，请稍候…」）、长回复按长度切段（优先在换行处切）、段间 150ms 间隔发送 |
| `messenger.Messenger`（接口） | 回复出口抽象：`sendText(kind, targetId, text) → boolean` |
| `model.OneBotAction`（record） | 两种 `Messenger` 实现共享的 OneBot 动作构造（`send_private_msg`/`send_group_msg`）与回执判定（`status=ok/async` 或 `retcode∈{0,1}`） |
| `messenger.HttpMessenger`（实现 `Messenger`） | HTTP 模式出站：`POST <napcat.api.url>/send_private_msg|send_group_msg`，可选 Bearer token |
| `messenger.WebSocketMessenger`（实现 `Messenger`） | WS 模式入站+出站同一条连接：收 `post_type` 事件回调 `onEvent`；发送时带 `echo` 并用 `CompletableFuture` 匹配回执；断线指数退避重连（1s → 30s） |
| `core.WebhookServer` | HTTP 模式入站：`POST /napcat`（路径、token 校验、8MB 限制，立即回 200 后异步处理）、`GET /health` 健康检查；Netty ServerBootstrap 与 EventLoop |
| `util.RotatingFileHandler` | 自研轮转日志 Handler：UTF-8、`bridge.log` 按 5MB 轮转保留 3 份（替代默认 `FileHandler` 的 `.0` 命名和 `.lck` 文件） |
| `util.TextUtils` | 文本截断小工具 |

### 2.2 分层视图与依赖方向

```text
┌─ 装配层 ─────────────────────────────────────────────────────────────┐
│ Main(Config, SessionStore, ClaudeRunner, Messenger, Dispatcher)      │
└──────────────────────────────────┬───────────────────────────────────┘
                                   │ 构造注入
┌─ 接入层（网络线程）───────────────▼───────────────────────────────────┐
│ WebhookServer      ──┐                                               │
│ WebSocketMessenger ──┴─► Dispatcher.submit(JsonNode event)           │
│                            ├─► MessageParser   → IncomingMessage      │
│                            └─► AccessPolicy    → String / null        │
└──────────────────────────────────┬───────────────────────────────────┘
                                   │ workers[convKey]（每个会话串行）
┌─ 处理层（会话工作线程）────────────▼──────────────────────────────────┐
│ ConversationService.handle(msg, text)                                │
│    ├─► Commands.execute        → 命令直接出结果                       │
│    ├─► buildPrompt(msg, text)  → 加 [QQ私聊]/[QQ群聊] 消息头          │
│    └─► chat()                                                         │
│          ├─► SessionStore.get(key)                                   │
│          ├─► ReplyService.scheduleNotice(msg)                        │
│          └─► ChatClient.run(prompt, sessionId)                       │
└──────────────────────────────────┬───────────────────────────────────┘
                                   │
┌─ 模型层 ──────────────────────────▼──────────────────────────────────┐
│ ClaudeRunner：ProcessBuilder → claude -p --output-format json ...     │
│    stdin 写 prompt，stdout 读 JSON（result / session_id / cost）       │
│    返回 Result(ok, text, sessionId, resumeFailed)                    │
└──────────────────────────────────┬───────────────────────────────────┘
                                   │ 成功/失败收尾（更新或清理 SessionStore）
┌─ 出站层 ──────────────────────────▼──────────────────────────────────┐
│ ReplyService.reply → splitText → Messenger.sendText                 │
│    ├─ HttpMessenger      → NapCat HTTP 服务器 (:3000)                 │
│    └─ WebSocketMessenger → NapCat WS 服务器 (:3001，同一条连接)        │
└──────────────────────────────────────────────────────────────────────┘
```

关键抽象点：

- **`ChatClient`**：换成别的模型客户端只需实现它并在 `Main` 中注入；`ClaudeRunner` 只负责现有 CLI 参数、进程管理与 JSON 解析。
- **`Messenger`**：HTTP / WebSocket 两种回发方式对上层透明，差异封装在各自实现里，共享 `OneBotAction`。
- **两条接入路径共用同一个 `Dispatcher`**：`WebhookServer` 和 `WebSocketMessenger` 都只调用 `dispatcher::submit`。

---

## 3. 数据流 + 模块（形象流程）

下面是一次完整请求从 QQ 到 Claude 再回到 QQ 的全过程，每个节点都标注了负责的类。

```text
① QQ 用户发消息（私聊 / 群里 @机器人）
      │
      ▼
② NapCat（docker-compose.yml 启动的协议端，已登录机器人 QQ）
      │  OneBot 11 事件 JSON（post_type=message）
      │
      ├── HTTP 模式：POST http://127.0.0.1:8765/napcat
      │        └─► [WebhookServer]  校验路径/token（MessageDigest.isEqual 常量时间比较）
      │                              → 立即回 200 → dispatcher.submit
      │
      └── WS 模式：bridge 主动连接 ws://127.0.0.1:3001（Authorization: Bearer）
               └─► [WebSocketMessenger.runForever]  收 post_type 事件 → dispatcher.submit
                 （断线后 1s→30s 指数退避重连；收到的 echo 响应交给 pending 表，不进业务流）
      │
      ▼
③ [Dispatcher.submit(event)]   ← 网络线程，只做解析 / 过滤 / 投递
      ├─► [MessageParser.extractMessage]   数组消息段或 CQ 码 → IncomingMessage（纯文本 + mentionsSelf）
      ├─► [AccessPolicy.admit]             白名单 / 群需@ / 触发前缀 → 清理后的 text 或 null（丢弃）
      └─► [workers.computeIfAbsent(convKey)]  每个会话一个串行 virtual-thread 执行器，入队
            convKey = private:<QQ号> | group:<群号>
      │
      ▼
④ [ConversationService.handle(msg, text)]   ← 会话工作线程（同会话串行，跨会话并行）
      ├─► [Commands.execute]    /ping→pong、/id、/help、/reset（reset → SessionStore.reset）
      │        命令命中 → 直接进入 ⑦，不调用模型
      └─► chat()
             ├─► [SessionStore.get(convKey)]       取上次的 Claude session_id（可能为空）
             ├─► [ReplyService.scheduleNotice]     N 秒（默认 20s）后若仍在处理 → 回「还在处理中，请稍候…」
             ├─► [ConversationService.buildPrompt] 加「[QQ私聊]/[QQ群聊] 发送者/群号」消息头
             └─► [ChatClient.run(prompt, sessionId)] → 进入 ⑤
      │
      ▼
⑤ [ClaudeRunner]   ← 模型层（本机 CLI 子进程）
      ├─ 清理 CLAUDECODE / CLAUDE_CODE_* 环境变量，避免嵌套会话限制
      ├─ 子进程：claude -p --output-format json [--permission-prompts none]
      │          [--permission-mode <mode>] [--resume <sid>] [--model] [--allowedTools]
      │          [--disallowedTools] [--append-system-prompt] [--max-turns] <extra args>
      │          （构造时跑 claude --help 探测本机支持哪些权限参数；cwd = claude.cwd）
      ├─ prompt 写 stdin；并发读 stdout/stderr；超时（默认 900s）destroyForcibly
      └─ 解析 stdout JSON：result / session_id / total_cost_usd / is_error
             ├─ 成功 → Result(ok, text, sessionId)
             └─ 失败且 resumeFailed（no conversation found / session id）
                       → 自动去掉 --resume 用新会话重试一次
      │
      ▼
⑥ 收尾 [ConversationService]
      ├─ 成功且 session 变化 → SessionStore.set(key, sessionId)（写 sessions.json.tmp → 原子替换）
      ├─ 失败且 resumeFailed → SessionStore.reset(key) 清理失效映射
      └─ 结果文本（或「处理失败：…」）交给 ReplyService
      │
      ▼
⑦ [ReplyService.reply(msg, text)]
      ├─ splitText：按 reply.max.chunk.chars（默认 1500）切段，优先在换行处切
      └─ 逐段 [Messenger.sendText(kind, replyTarget, chunk)]，段间 sleep 150ms
             ├─ HTTP 模式 → [HttpMessenger] POST <napcat.api.url>/send_private_msg|send_group_msg
             └─ WS 模式   → [WebSocketMessenger] 同连接发 {"action":..,"params":..,"echo":..}，按 echo 等回执
      │
      ▼
⑧ NapCat → QQ 用户收到回复（长回复为多条消息）
```

### 3.1 启动装配（`Main.run`）

```text
--config / -c ──► [Config.load] ──► 校验 mode / 端口 / 权限模式，解析相对路径
                     │
                     ├─► [Main.setupLogging]  控制台 + RotatingFileHandler（logs/bridge.log）
                     ├─► [SessionStore]       加载 data/sessions.json（损坏则忽略旧会话）
                     ├─► [ClaudeRunner]       构造时探测 claude CLI；清除嵌套会话环境变量
                     │
                     ├─ mode=http ──► [HttpMessenger] + [Dispatcher] + [WebhookServer]（监听 8765）
                     │                 主线程等待 Netty 服务端 Channel 关闭
                     └─ mode=ws   ──► [WebSocketMessenger] + [Dispatcher] + runForever(dispatcher::submit)
```

### 3.2 会话与并发模型

- **会话标识**：私聊 `private:<QQ号>`（个人独立上下文），群聊 `group:<群号>`（群内共享上下文）。
- **串行保证**：`Dispatcher` 为每个 `convKey` 惰性创建 `Executors.newSingleThreadExecutor(Thread.ofVirtual()...)`，同一会话的消息（含命令）按入队顺序执行；`/reset` 不会打断正在执行的任务。
- **跨会话并行**：不同 `convKey` 的执行器互不影响；`WebhookServer` 用 `newVirtualThreadPerTaskExecutor()` 接收请求并立刻回 200。
- **状态仅两处持久化**：`storage.sessions.file`（聊天标识 ↔ Claude session_id）和 `storage.log.file`；等待队列只在内存中，重启后不会重放。

### 3.3 测试模块

| 测试文件 | 覆盖内容 |
| --- | --- |
| `BridgeTest` | 消息解析（数组 / CQ 码）、长文本分段、命令、HTTP 端到端链路 |
| `ConversationServiceTest` | 注入假 `ChatClient`：命令绕过模型调用、普通错误保留会话、恢复失败清理映射 |
| `WsEndToEndTest` | WebSocket 收发与群聊 @ 过滤 |
| `FakeClaude` | 模拟 `claude` CLI（读取 stdin、输出 JSON 形式的结果/会话 id） |
| `BridgeTestSupport` | 测试公共支撑：临时配置/目录、模拟 NapCat HTTP 与 WS 服务 |
