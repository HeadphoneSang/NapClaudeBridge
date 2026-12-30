# cc-napcat

让 QQ 好友或群成员通过 NapCat 与本机 Claude Code 对话。桥接程序接收 OneBot 11 事件，筛选允许处理的消息，调用本机 `claude`，再把结果分段发回原聊天。

主实现使用 Java 21。仓库也保留了[独立的 Python 实现](python/README.md)。同一个机器人只需启动其中一套，避免重复回复。

## 首次运行

先在运行桥接程序的系统账号下执行 `claude --version`，再进入预定工作目录运行 `claude`，完成登录并确认能正常对话。Java 版还需要 JDK 21 和 Maven，可以用 `mvn -v` 检查 Maven 实际使用的 JDK。

### 1. 连接 NapCat

登录机器人 QQ，在 NapCat 的网络配置中选择下面一种方式。地址以两端运行在同一台主机为例。消息格式支持数组和 CQ 码字符串。

| 模式 | NapCat 端 | 桥接程序端 |
| --- | --- | --- |
| WebSocket | 开启 WebSocket 服务器，监听 3001，启用事件和 API | 主动连接该服务器，同一连接收消息和发回复，断线自动重连 |
| HTTP | 开启 HTTP 客户端，上报到 `http://127.0.0.1:8765/napcat`，同时开启 HTTP 服务器监听 3000 | 在 8765 接收事件，向 3000 发起回复请求 |

使用仓库的 [docker-compose.yml](docker-compose.yml) 时，`docker compose up -d` 只会启动 NapCat。桥接程序另行启动。容器里的 `127.0.0.1` 指向容器自身，宿主机运行桥接程序时可优先通过映射的 3001 端口连接。限制 6099 管理端口和 API 端口的访问范围。

### 2. 配置本机副本

[config.properties](config.properties) 中已有非空的 WebSocket 令牌和私聊白名单。**启动前请替换成自己的值**。如果其中的令牌曾用于真实服务，请在 NapCat 端同步轮换。可把配置复制到已被 Git 忽略的目录，避免提交本机凭据。

```powershell
New-Item -ItemType Directory -Force data
Copy-Item config.properties data/local.properties
```

首次复制后，编辑 `data/local.properties` 中已有的对应项。下面以 WebSocket 和单人私聊为例。替换示例 QQ 号、令牌和工作目录，确认目录已存在。

```properties
bridge.mode=ws
bridge.ws.url=ws://127.0.0.1:3001
bridge.ws.token=YOUR_NAPCAT_TOKEN
access.allowed.users=123456789
access.allowed.groups=
access.group.require.at=true
access.trigger.prefix=
claude.bin=claude
claude.cwd=D:/Projects/my-workspace
storage.sessions.file=sessions.json
storage.log.file=logs/bridge.log
```

工作目录、会话文件和日志文件的相对路径以**配置文件所在目录**为基准。上述示例会写入 `data/sessions.json` 和 `data/logs/bridge.log`。Windows 路径可用正斜杠。修改配置后重启进程。

使用 HTTP 时，保留白名单和 Claude 配置，将连接项改为以下内容。

```properties
bridge.mode=http
bridge.http.host=127.0.0.1
bridge.http.port=8765
bridge.http.path=/napcat
bridge.webhook.token=YOUR_WEBHOOK_TOKEN
napcat.api.url=http://127.0.0.1:3000
napcat.token=YOUR_API_TOKEN
```

`bridge.webhook.token` 用于验证 NapCat 上报，支持 `Authorization: Bearer <token>` 或 URL 参数 `access_token`。留空会关闭上报鉴权。`napcat.token` 用于调用 NapCat 的 HTTP 服务器。两个方向分别配置，优先用请求头传递令牌。

### 3. 构建并验证

在仓库根目录运行以下命令。

```powershell
mvn clean package
java -jar target/cc-napcat.jar --config data/local.properties
```

省略 `--config` 时读取当前目录下的 `config.properties`。Windows 的 `run.bat` 固定读取根目录配置，只在 JAR 缺失时构建。更新源码后请重新打包。

1. 用白名单账号私聊发送 `/ping`。收到 `pong` 表示事件接收、访问控制和回复链路均可用。
2. 发送“请记住代号青松”，再问“刚才的代号是什么？”，检查 Claude 调用和上下文续接。
3. 发送 `/reset` 后再次提问，确认开始新会话。

## 消息规则

- 私聊只检查 `access.allowed.users`，群聊只检查 `access.allowed.groups`。多项用英文逗号分隔，留空表示该类消息全部忽略。放行一个群后，群成员无需再进入私聊白名单。
- 配置了 `access.trigger.prefix` 后，私聊必须带前缀。群聊开启 `access.group.require.at=true` 时，真实 @ 机器人或匹配非空前缀均可触发。关闭后，白名单群里的普通文字也会触发。
- 匹配的前缀会在识别命令前移除。例如前缀为 `!` 时，私聊发送 `!/ping`。命令必须占满清理后的整条消息，`/reset 数据库` 会作为普通问题交给 Claude。
- 私聊按 `private:<QQ号>` 隔离，群聊按 `group:<群号>` 共享上下文。同一会话按入队顺序执行，其他会话可以并行。命令也要排队，`/reset` 不会中断正在运行的任务。

| 命令 | 效果 |
| --- | --- |
| `/ping` | 返回 `pong`，无需调用 Claude |
| `/id` | 查看发送者 QQ 号、会话标识和适用的群号 |
| `/help`、`/帮助` | 查看命令列表 |
| `/reset`、`/new`、`/重置`、`/新会话`、`/清空上下文` | 删除本地会话映射，下条消息开启新会话。Claude 自身的历史文件仍保留 |

## 运行与排查

每条普通消息启动一次 `claude -p --output-format json`。已有会话使用 `--resume`，识别到会话无法恢复时会尝试新会话。会话文件只保存聊天标识与 Claude 会话 ID 的映射。等待队列在内存中，重启后不会重放未处理消息。

| 现象 | 检查方法 |
| --- | --- |
| 私聊或群聊无响应 | 查看日志中被忽略的 QQ 号或群号，检查前缀和真实 @。机器人自己的消息会被过滤 |
| HTTP 没有收到事件 | 执行 `curl.exe http://127.0.0.1:8765/health` 检查监听，再核对上报路径和令牌。健康检查只验证桥接服务 |
| 能收到事件，发不出回复 | HTTP 检查 NapCat HTTP 服务器地址及 API 令牌。WS 检查连接是否支持 API 调用 |
| `/ping` 正常，普通消息失败 | 用同一系统账号检查 `claude.bin`、登录、工作目录、模型和 CLI 参数。Java 启动时会通过 `claude --help` 探测权限参数 |
| 回复慢或过长 | `claude.timeout.seconds` 控制单次调用超时，示例为 900 秒。`reply.working.notice.after.seconds` 控制等待提示，设为 0 关闭。`reply.max.chunk.chars` 控制分段长度，示例为 1500 |

**权限边界**　获准聊天的人可以向本机 Claude Code 提交任务。建议使用独立的低权限系统账号和专用工作目录，逐项检查 `claude.permission.mode`、`claude.allowed.tools`、`claude.disallowed.tools` 和 `claude.extra.args`。工作目录本身不提供文件系统隔离。日志包含消息摘要，群成员能看到群内回复，请避免在共享会话中处理凭据或私人数据。

## 从哪里读代码

Java 源码位于 [cc.napcat.bridge](src/main/java/cc/napcat/bridge)，按职责分成 `config`/`model`/`core`/`messenger`/`claude`/`util` 六个子包（入口 `Main.java` 留在根包）。从 [Main.java](src/main/java/cc/napcat/bridge/Main.java) 看组件装配，从 [Dispatcher.java](src/main/java/cc/napcat/bridge/core/Dispatcher.java) 看单条消息的处理过程。

```text
WebhookServer / WebSocketMessenger
  → Dispatcher → MessageParser → IncomingMessage → AccessPolicy
  → 按会话排队 → ConversationService
                  ├─ Commands
                  └─ SessionStore + ChatClient → ClaudeRunner
  → ReplyService → Messenger → HttpMessenger / WebSocketMessenger
```

| 要修改的行为 | 负责的组件 |
| --- | --- |
| 识别新的消息段、提取发送者 | `MessageParser`、`IncomingMessage` |
| 调整白名单、前缀或 @ 规则 | `AccessPolicy` |
| 改变同一会话的执行顺序 | `Dispatcher` |
| 增加命令、别名和帮助文字 | `Commands` |
| 调整提示词、续接与失败处理 | `ConversationService`，持久化由 `SessionStore` 负责 |
| 接入其他模型客户端 | 实现 `ChatClient`，在 `Main` 中注入。`ClaudeRunner` 负责现有 CLI 参数、进程和 JSON 解析 |
| 调整等待提示、分段或发送间隔 | `ReplyService` |
| 调整 OneBot 发送参数和回执判断 | `OneBotAction` 供 HTTP 和 WS 两种 `Messenger` 实现共用 |

## 测试

在根目录执行 `mvn test`。测试使用临时目录、模拟 NapCat 和模拟 Claude CLI，无需登录 QQ 或调用真实模型。

- [BridgeTest](src/test/java/cc/napcat/bridge/BridgeTest.java) 覆盖消息解析、分段、命令和 HTTP 链路。
- [ConversationServiceTest](src/test/java/cc/napcat/bridge/ConversationServiceTest.java) 通过注入测试客户端，验证命令绕过模型调用、普通错误保留会话、恢复失败清理映射。
- [WsEndToEndTest](src/test/java/cc/napcat/bridge/WsEndToEndTest.java) 验证 WebSocket 收发和群聊过滤。

Python 的启动与测试见 [python/README.md](python/README.md)。
