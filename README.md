# cc-napcat：NapCat QQ 机器人 × Claude Code（Java 版）

把 QQ 消息交给本机的 Claude Code 处理，再把 Claude 的回复发回 QQ。

```
QQ 好友/群友
   │  发消息
   ▼
NapCat（登录着你的 QQ 号）
   │  OneBot 11 事件：HTTP POST 上报 或 WebSocket
   ▼
cc-napcat.jar（本项目，Java 21）
   │  每条消息启动一次：claude -p --output-format json [--resume <会话id>]
   ▼
Claude Code（本机已登录的 CLI，可读文件/搜索/按授权执行命令）
   │  最终文字回复
   ▼
cc-napcat.jar ──► NapCat 发送消息 API（send_private_msg / send_group_msg）──► QQ
```

- 每个私聊对象 / 每个群各自对应一个 Claude Code 会话（`data/sessions.json` 记录 `session_id`，下次消息用 `--resume` 续接，所以有上下文记忆）。
- 同一个人连发几条消息会按顺序排队处理；不同聊天之间互不阻塞。
- 支持 `/reset` 清空上下文、`/help`、`/ping`、`/id`。
- 回复超长自动分段；处理太久（默认 20 秒）会先回一句“还在处理中，请稍候…”。
- 需要在 PATH 里有 `claude`（Claude Code CLI 2.x），并且终端里执行 `claude -p "hi"` 能正常返回。桥接程序复用你终端里同一套 Claude Code 登录/环境配置。
- 旧的 Python 实现保留在 `python/` 目录，功能与本版一致，见 `python/README.md`。

## 什么是 Claude Code 的“无头模式”

Claude Code 平时是交互式终端：你输入一句话、它干活、你在界面里点“允许/拒绝”。**无头模式（headless，也叫 print mode / 非交互模式）** 就是 `claude -p` 这种用法：不打开交互界面，而是

1. 从命令行参数或 **stdin** 读入一条 prompt；
2. 自己跑完整个 agent 循环（思考、调用 Read/Bash 等工具、必要时多轮），没有人可以中途追问或点确认；
3. 把最终结果按 `--output-format` 指定的格式输出到 **stdout**（本项目用 `json`，里面 `result` 是回复文字，`session_id` 是这次会话的 ID），然后进程退出。

正因为无人值守，无头模式有几条和交互模式不同的规则，本项目都处理了：

- **权限没人确认**：桥接程序传 `--permission-prompts none`，凡是没被 `--permission-mode` / `--allowedTools` 放行的工具都会被自动拒绝；所以想在 QQ 里让它执行命令或改文件，要在 `config.properties` 里显式放开。
- **上下文靠 `--resume`**：每次都是一次性进程，要延续上次对话就传上次 JSON 里的 `session_id`；`/reset` 就是不再续接。
- **结构化输出**：`--output-format json` 让程序能稳定拿到“回复文本 + 会话 ID + 是否出错 + 费用”，而不是去解析带界面装饰的文本。

也可以用官方 `claude-agent-sdk`（Python/TS）以库的形式驱动同一个无头引擎；本项目选择直接调 CLI，好处是不用装额外 SDK、天然复用本机已登录的 `claude`，并且从日志能看到每次真实执行的命令。

## 目录

| 文件 | 说明 |
|---|---|
| `pom.xml` | Maven 工程（依赖 Jackson、Java-WebSocket；测试用 JUnit） |
| `src/main/java/cc/napcat/bridge/` | Java 源码 |
| `config.properties` | 配置文件（UTF-8；改完要重启） |
| `run.bat` | Windows 下一键构建并启动 |
| `src/test/java/.../BridgeTest.java`、`WsEndToEndTest.java` | 自动化测试（假 NapCat + 假 claude，不花钱） |
| `data/sessions.json` | 运行时生成，保存每个聊天的 Claude 会话 ID |
| `logs/bridge.log` | 运行时生成，日志（5MB 轮转，保留 `bridge.log.1`~`.3`） |
| `target/cc-napcat.jar` | `mvn package` 生成的可运行 jar |
| `python/` | 旧版 Python 实现（保留作参照） |

## 环境要求

- **JDK 21+**（Temurin 21 已验证）
- **Maven 3.9+**（只有首次构建需要；构建完成后 `java -jar target/cc-napcat.jar` 即可运行）
- **Claude Code CLI**：终端里 `claude -p "hi"` 能返回
- **NapCat** 已登录你的 QQ 号

## 一、在 NapCat 里配置一种连接方式

打开 NapCat 的 WebUI（本机默认 `http://127.0.0.1:6099/webui`，登录 token 在 NapCat 启动日志里），进入 **网络配置**，新建一个配置。下面两种方式**二选一**，并和 `config.properties` 的 `bridge.mode` 对应。
不同 NapCat 版本界面文字略有差异，认准括号里的类型即可。

### 方案 A：HTTP（`bridge.mode=http`，NapCat 和桥接程序在同一台电脑时推荐）

需要新建**两个**配置：

1. **HTTP 服务器**（给桥接程序发消息用）
   - Host：`127.0.0.1`
   - Port：`3000`（被占用就换一个，同时改 `napcat.api.url`）
   - Token：自定义一个，例如 `napcat-api-token`

2. **HTTP 客户端 / HTTP POST 上报**（把消息事件推给桥接程序）
   - URL：`http://127.0.0.1:8765/napcat`
   - Token：自定义一个，例如 `webhook-secret`
   - 消息格式：`array`（选 `string` 也能用，两种都解析）
   - 上报自身消息：**关闭**
   - 上报类型：消息事件要开启（其他类型开着也没关系，会被忽略）

然后在 `config.properties` 里填：

```properties
bridge.mode=http
bridge.http.host=127.0.0.1
bridge.http.port=8765
bridge.http.path=/napcat
bridge.webhook.token=webhook-secret    # 与「HTTP客户端」的 Token 一致

napcat.api.url=http://127.0.0.1:3000
napcat.token=napcat-api-token          # 与「HTTP服务器」的 Token 一致
```

> Token 留空也能跑（就不校验），但建议设上。
> 如果 NapCat 在**同一局域网的另一台机器**：把 `bridge.http.host` 改成 `0.0.0.0`，NapCat 的 URL 填 `http://<这台电脑的IP>:8765/napcat`，并放行 Windows 防火墙的 8765 端口。

### 方案 B：WebSocket（`bridge.mode=ws`，NapCat 在远程服务器 / Docker 里时推荐）

桥接程序主动连 NapCat，不需要 NapCat 能访问你的电脑。

在 NapCat 网络配置里新建一个 **WebSocket 服务器**：
- Host：`0.0.0.0`（NapCat 在本机就填 `127.0.0.1`）
- Port：`3001`
- Token：自定义一个，例如 `napcat-ws-token`
- 消息格式：`array`
- 心跳间隔：默认即可（心跳事件会被忽略）

（NapCat 若在 Docker 里，记得把 3001 端口映射出来。）

```properties
bridge.mode=ws
bridge.ws.url=ws://127.0.0.1:3001     # 远程填 ws://<服务器IP>:3001
bridge.ws.token=napcat-ws-token       # 与「WebSocket服务器」的 Token 一致
```

## 二、修改 `config.properties`

> 格式说明：`java.util.Properties` 风格。反斜杠是转义符，所以 **Windows 路径统一写正斜杠 `/`**（如 `D:/Projects/cc-napcatt`）；多个值用逗号分隔；要换行写 `\n`。

### 1. 访问白名单（必填，否则私聊一律被忽略）

```properties
access.allowed.users=你的QQ号           # 多个用逗号分隔；不填则忽略所有私聊
access.allowed.groups=群号              # 多个用逗号分隔；不填则忽略所有群消息
access.group.require.at=true           # 群里必须真的 @机器人 才响应（推荐）
access.trigger.prefix=                 # 可选，例如 /ai （注意保留等号后的空格）
```

不知道自己的 QQ 号：先保持 `access.allowed.users=` 为空启动，用 QQ 给机器人账号发一条消息，日志里会出现：

```
忽略私聊 user_id=123456789：不在 allowed_users 白名单中。如需允许，把这个 QQ 号加入 config.properties 的 access.allowed.users 并重启。
```

把号码填进 `access.allowed.users`，重启即可。

群里同理，第一次收到某群消息会打日志告诉你 `group_id`；加入 `access.allowed.groups` 后，需要 **@机器人**（选中机器人账号的 @，不是手打“@名字”），或者配置了 `access.trigger.prefix` 时以该前缀开头。

### 2. Claude Code 设置

```properties
claude.bin=claude                     # claude 不在 PATH 里就填完整路径，含空格要加引号：
                                      #   claude.bin="C:/Program Files/Claude/claude.exe"
claude.cwd=D:/Projects/cc-napcatt      # Claude 默认能读写的目录，按需改
claude.model=                         # 留空 = 默认模型；也可写 claude-opus-5-5 等
claude.permission.mode=acceptEdits
claude.allowed.tools=Read,Grep,Glob,WebSearch,WebFetch
claude.disallowed.tools=
claude.append.system.prompt=你正在通过 QQ 与用户对话…\n请直接、简洁地用中文纯文本回答…
claude.max.turns=0                    # 0 = 不限制
claude.timeout.seconds=900
claude.extra.args=                    # 如 --add-dir D:/other-project
```

**关于权限（重要）**：`claude -p` 无头模式下没人能点“允许”，桥接程序固定会传 `--permission-prompts none`——凡是没被 `permission_mode` 或 `allowed_tools` 放行的工具都会被自动拒绝，Claude 会在回复里告诉你它被拒绝了。因此：

- 默认只能读文件、搜索、查网页，聊天问答没问题；
- 想让它能执行命令：把 `Bash` 加入 `claude.allowed.tools`（可写 `Bash(git *)` 这种限定范围），或整体切换 `claude.permission.mode=bypassPermissions`（**跳过所有权限检查，风险自负**，不建议在有敏感资料/能联网的机器上开）；
- 想让它改文件：`acceptEdits` 模式下 Edit/Write 默认放行；不想让它改就换成 `dontAsk` 并只保留只读工具。

**关于模型 / 登录**：桥接程序直接调用你本机的 `claude` 命令，继承你的 `~/.claude/settings.json` 和当前环境变量（包括网关、代理配置）。先用终端验证 `claude -p "hi"` 能出结果即可。

## 三、构建、启动与测试

```powershell
cd D:\Projects\cc-napcatt
mvn -DskipTests package          # 首次构建，生成 target\cc-napcat.jar
java -jar target\cc-napcat.jar   # 默认读取当前目录的 config.properties
# 或者直接双击 run.bat（会自动构建再启动）
```

看到这样就对了：

```
cc-napcat 启动：mode=http，Claude 工作目录=D:\Projects\cc-napcatt
HTTP 上报服务已监听 http://127.0.0.1:8765/napcat（NapCat「HTTP客户端」的 URL 填这个），回复 API：http://127.0.0.1:3000
```

用白名单里的 QQ 给机器人账号发一句“你好”，几秒后应该收到回复；控制台 / `logs/bridge.log` 会打印：

```
收到 private:123456789 的消息：你好
调用 Claude Code（新会话，prompt 26 字，cwd=D:\Projects\cc-napcatt）
Claude 回复完成：xx 字，用时 3.2s，费用 $0.0x，会话 abcd1234
已回复 private:123456789（1 段，共 xx 字）
```

## 四、可用命令

整条消息只发命令本身：

| 命令 | 作用 |
|---|---|
| `/reset`、`/new`、`/重置`、`/新会话`、`/清空上下文` | 清空当前聊天的会话上下文，下一条消息开新会话 |
| `/help`、`/帮助` | 显示帮助 |
| `/ping` | 回复 `pong`，检查链路 |
| `/id` | 返回你的 QQ 号 / 群号 / 当前会话标识 |

## 五、工作原理

1. NapCat 把 OneBot 11 消息事件推给桥接程序（HTTP POST 到 `/napcat`，或 WS 推送）。
2. `WebhookServer` / `WebSocketMessenger` 收到事件 → `Dispatcher.submit`：解析消息段（文本、@、图片占位等）、白名单和 @ 判断，按 `private:<QQ>` / `group:<群号>` 放进对应会话的队列，立刻返回（HTTP 模式马上回 200）。
3. 每个会话一个虚拟线程按顺序处理，调用 `ClaudeRunner`：

   ```
   claude -p --output-format json --permission-prompts none \
          --resume <上次的 session_id> --permission-mode ... \
          --allowedTools ... --append-system-prompt ...
   ```

   prompt 通过 stdin（UTF-8）传入，避免 Windows 命令行长度和编码问题；stdout 和 stderr 用两个线程并发读取防止管道阻塞。
4. 解析 `claude` 输出的 JSON（`result` 是回复文字，`session_id` 是会话 ID），保存到 `data/sessions.json`。
5. 回复按 `reply.max.chunk.chars` 分段，通过 NapCat 的 `send_private_msg` / `send_group_msg`（HTTP 或 WS）发出。
6. 如果 `--resume` 的会话失效（"No conversation found"），自动改为新会话重试一次。

## 六、排查问题

先看控制台或 `logs/bridge.log`。

| 现象 | 原因 / 处理 |
|---|---|
| 发消息后日志完全没动静 | ① NapCat 的 HTTP 客户端/WebSocket 服务器没启用或 URL、端口不对；② HTTP 模式下 `bridge.http.path` 和 URL 不一致；③ token 不一致（日志有 `收到 token 不匹配的 webhook 请求`，401）；④ WS 模式看日志有没有 `已连接 NapCat WebSocket` |
| 日志有 `忽略私聊 user_id=… 不在 allowed_users` | 把该 QQ 号加入 `access.allowed.users` 并重启 |
| 日志有 `忽略群 … 不在 allowed_groups` | 把群号加入 `access.allowed.groups` 并重启 |
| 群里 @ 了也不回 | 必须是真的 @ 段（`access.group.require.at=true`）；或设为 `false` 放开 |
| `处理失败：无法启动 Claude Code` | `claude.bin` 填完整路径（含空格加引号，路径用 `/`）；先确认终端 `claude -p "hi"` 可用 |
| `处理失败：Claude Code 处理超时` | 调大 `claude.timeout.seconds`，或让任务简单些；默认 900 秒 |
| Claude 说某操作被拒绝/没有权限 | 把对应工具加入 `claude.allowed.tools`（如 `Bash`），或调整 `claude.permission.mode` |
| 端口被占用 | 改 `bridge.http.port` 并在 NapCat 里同步改 URL |
| 回复很长但只收到一段 | 检查 NapCat 发送 API 是否报错（日志 `调用 NapCat API … 失败`），调小 `reply.max.chunk.chars` 试试 |
| 想从头开始 / 会话乱了 | 发 `/reset`，或删掉 `data/sessions.json` 里对应条目 |
| 构建失败 / 依赖下载慢 | 需要能访问 Maven Central；公司网络可给 Maven 配镜像（`~/.m2/settings.xml`） |

## 七、安全建议

- **一定配置 `access.allowed.users` / `access.allowed.groups`**：机器人账号登录的是你的 QQ，陌生人私聊或未授权群里不设防会让别人驱动你电脑上的 Claude Code。
- `bridge.webhook.token`、`bridge.ws.token`、`napcat.token` 都设成随机的非空值；`bridge.http.host` 能用 `127.0.0.1` 就不要开 `0.0.0.0`；不要把 8765 / 3000 / 3001 直接暴露到公网。
- 群聊保持 `access.group.require.at=true`，避免群友随便说话都触发。
- `claude.allowed.tools` 从最小集合开始，谨慎加 `Bash`；`bypassPermissions` 仅在你能接受 Claude 以你的身份在本机执行任意操作时使用。
- 桥接程序以你的用户权限运行，Claude Code 能访问的文件就是它进程能访问的文件；`claude.cwd` 决定了默认工作目录。

## 八、测试

```powershell
mvn test
```

测试用假的 NapCat（HTTP 服务器 + WebSocket 服务器）和假的 `ClaudeRunner` 子进程（`FakeClaude`），覆盖：消息解析、白名单、群 @、会话续接、`/reset` 等命令、长消息分段、失效会话自动新建、HTTP token 校验、HTTP 与 WS 两种模式端到端，不消耗 Claude 额度。
# NapClaudeBridge
