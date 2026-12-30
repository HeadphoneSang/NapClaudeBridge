# 技术栈说明（tech.md）

本文档只说明 **Java 主实现**（`src/main/java/cc/napcat/bridge/`，按职责分成 `config`/`model`/`core`/`messenger`/`claude`/`util` 六个子包）使用的技术及各自作用。项目体量小，选型原则是**标准库优先、单 jar 部署**。

---

## 1. 总览

| 领域 | 技术 | 作用 |
| --- | --- | --- |
| 语言与运行时 | **Java 21**（`maven.compiler.release=21`；编译插件另配 `source/target 19` + `--enable-preview`） | 业务实现语言 |
| 构建与打包 | **Maven 3** + `maven-shade-plugin` 3.6.2 | 生成可执行 fat jar `target/cc-napcat.jar`（内置依赖与 `Main-Class`） |
| 聊天协议 | **OneBot 11**（由 **NapCat** 提供） | QQ 消息事件格式与发送 API 标准 |
| 协议端 | **NapCat**（Docker 镜像 `ccr.ccs.tencentyun.com/head-com/napcat:latest`） | 登录机器人 QQ，提供 WebSocket 服务器、HTTP 客户端/服务器；由 `docker-compose.yml` 独立启动 |
| 模型能力 | **Claude Code CLI**（无头模式 `claude -p`） | 真正的对话与工具调用；桥接程序只负责进程调用与结果转发 |
| 数据传输 | **HTTP 回调** 或 **WebSocket 长连接**（二选一，`bridge.mode`） | 与 NapCat 之间的入站事件与出站回复通道 |
| 配置 | `config.properties`（`java.util.Properties`，UTF-8） | 连接方式、令牌、白名单、Claude 参数、存储路径 |
| 测试 | **JUnit 5**（`junit-jupiter` 6.1.3） | 单元与端到端测试，全部用模拟 NapCat 与模拟 Claude，无需真实环境 |

---

## 2. 第三方依赖（`pom.xml`）

| 依赖 | 版本 | 用在哪些类 | 作用 |
| --- | --- | --- | --- |
| `com.fasterxml.jackson.core:jackson-databind` | 2.23.1 | `MessageParser`、`Dispatcher`、`ClaudeRunner`、`SessionStore`、`WebSocketMessenger`、`HttpMessenger`、`WebhookServer`、`OneBotAction` | 解析 OneBot 事件 JSON（`JsonNode`/`ObjectNode`）；解析 `claude -p --output-format json` 输出；读写 `sessions.json`；构造 WS 动作报文 |
| `org.java-websocket:Java-WebSocket` | 1.6.1 | `WebSocketMessenger` | WS 模式客户端：连接 NapCat WebSocket 服务器、接收事件、发送动作并匹配 echo 回执、断线重连（`Draft_6455`，连接超时 10s） |
| `org.slf4j:slf4j-nop` | 2.0.20 | —（全局） | 空实现，屏蔽 Java-WebSocket 的 SLF4J 绑定告警；项目日志统一走 `java.util.logging` |
| `org.junit.jupiter:junit-jupiter` | 6.1.3（`test`） | `src/test/...` | 测试框架 |

---

## 3. JDK 标准库的使用

| 技术 | 所在类 | 作用 |
| --- | --- | --- |
| `java.net.http.HttpClient` | `HttpMessenger` | HTTP 模式出站：向 NapCat HTTP 服务器 POST OneBot 动作（`/send_private_msg`、`/send_group_msg`），连接超时 10s / 请求超时 30s，可选 `Authorization: Bearer` |
| `com.sun.net.httpserver.HttpServer` | `WebhookServer` | HTTP 模式入站：监听 `/napcat` 接收事件上报、`/health` 健康检查；限制请求体 8MB；读超时由虚拟线程执行器承载 |
| `java.lang.ProcessBuilder` + `Process` | `ClaudeRunner` | 启动/管理 `claude` 子进程：清空并重建环境变量（去掉 `CLAUDECODE*` 等嵌套会话标记）、设置工作目录、stdin 写 prompt、并发读取 stdout/stderr、`waitFor(timeout)` + `destroyForcibly()` |
| 虚拟线程 `Thread.ofVirtual()` / `Executors.newVirtualThreadPerTaskExecutor()` | `Dispatcher`、`WebhookServer`、`ClaudeRunner` | 每个会话一个串行执行器；每个 HTTP 请求一个线程；读取子进程输出的两个辅助线程。阻塞式 I/O（等模型、等回执）不占用平台线程 |
| `CompletableFuture` + `ConcurrentHashMap` | `WebSocketMessenger` | `echo` 与响应配对：发送时注册 future，收到 `echo` 响应时 `complete`，最多等 30s；断线时 `failPending` 统一失败 |
| `ConcurrentHashMap` / `CountDownLatch` / `AtomicBoolean` | `Dispatcher`、`WebSocketMessenger` | 会话执行器表（惰性创建）；连接关闭等待与重连状态判断 |
| `ScheduledExecutorService`（守护线程） | `ReplyService` | 等待提示定时器：N 秒后回「还在处理中，请稍候…」，结果返回后取消 |
| `Executors.newSingleThreadScheduledExecutor` + `Thread.sleep(150)` | `ReplyService` | 分段发送的节奏控制 |
| `java.util.logging`（`Logger`、`Handler`、`Formatter`） | `Main` 及各业务类 | 统一日志 API；`Main.BridgeFormatter` 输出「时间戳 [级别] logger: 消息」格式 |
| `java.nio.file`（`Files.writeString`、`Files.move(REPLACE_EXISTING)`） | `SessionStore`、`RotatingFileHandler` | 会话文件先写 `.tmp` 再原子替换；日志轮转重命名 |
| `java.util.Properties` | `Config` | 读取 UTF-8 `.properties`；`Config.splitCommand` 手写拆分带引号的命令行 |
| `java.security.MessageDigest.isEqual` | `WebhookServer` | 常量时间比较 webhook token，避免时序侧信道 |
| `java.net.URLDecoder` | `WebhookServer` | 解析 `?access_token=` 查询参数 |
| `java.util.regex`（`Pattern`/`Matcher`） | `MessageParser` | 解析 CQ 码 `[CQ:type,key=value...]` 字符串格式 |
| `java.time`（`DateTimeFormatter`、`Duration`） | `SessionStore`、`Main`、`HttpMessenger` | 会话时间戳、日志时间格式、HTTP 超时 |
| Java 语言特性：`record`、`switch` 表达式 + 模式匹配、文本块 | `IncomingMessage`、`OneBotAction`、`Commands`、`MessageParser`、`ConversationService` | 精简数据模型、命令分发与消息解析代码 |
| `@FunctionalInterface`、`Runnable` 取消句柄 | `ChatClient`、`ReplyService` | 模型客户端抽象为函数式接口；`scheduleNotice` 返回取消动作，在 `try/finally` 中释放 |

---

## 4. 构建与运行

| 技术 / 文件 | 作用 |
| --- | --- |
| `maven-compiler-plugin` 3.14.1 | 编译 Java 源码（配置中带 `--enable-preview`） |
| `maven-surefire-plugin` 3.7.0 | 运行测试；`argLine` 统一 UTF-8 编码输出 |
| `maven-shade-plugin` 3.6.2 | `package` 阶段打 fat jar：`finalName=cc-napcat`、`Main-Class: cc.napcat.bridge.Main`、排除签名文件与 `module-info.class` |
| `run.bat` | Windows 启动脚本：jar 不存在时执行 `mvn -q -DskipTests package`，再 `java -jar target\cc-napcat.jar --config config.properties` |
| `docker-compose.yml` | 仅编排 `napcat` 服务：映射 6099（WebUI）/3000（HTTP）/3001（WS），持久化 `data/qq`、`data/config`、`data/plugins`；容器内 `127.0.0.1` 不指向宿主机，桥接程序在宿主机通过映射端口连接 |
| `run.bat` / `mvn test` | 直接运行 JAR 与测试，无需额外运行时依赖（fat jar 自带 Jackson 与 Java-WebSocket） |

---

## 5. 外部系统集成

| 组件 | 交互方式 | 说明 |
| --- | --- | --- |
| **NapCat（HTTP 模式）** | 入站：NapCat「HTTP 客户端」把事件 `POST` 到 `http://<bridge>:8765/napcat`（Bearer token 或 `?access_token=`）；出站：桥接程序向 `napcat.api.url`（默认 `http://127.0.0.1:3000`）发起 `POST /send_private_msg`、`POST /send_group_msg` | 收到事件后立即回 200，模型处理在后台虚拟线程完成；两个方向的令牌分别由 `bridge.webhook.token` 与 `napcat.token` 配置 |
| **NapCat（WebSocket 模式）** | 桥接程序主动连接 `bridge.ws.url`（默认 `ws://127.0.0.1:3001`），带 `Authorization: Bearer <bridge.ws.token>`；事件与动作走同一条连接 | 动作报文为 `{"action":..,"params":..,"echo":..}`，按 `echo` 等待同连接响应；使用 `Draft_6455`；断线自动指数退避重连（1s 起、上限 30s） |
| **Claude Code CLI** | `claude -p --output-format json`，prompt 走 stdin（UTF-8），结果取 stdout JSON 的 `result` / `session_id` / `total_cost_usd` / `is_error` | 构造时跑一次 `claude --help` 探测是否支持 `--permission-prompts` 与 `--permission-mode`，只传受支持的参数，避免 `unknown option`；其它参数按配置传递：`--resume`、`--model`、`--allowedTools`、`--disallowedTools`、`--append-system-prompt`、`--max-turns`、`claude.extra.args`；`--resume` 失效（`no conversation found` / `session id`）自动改用新会话重试一次 |
| **QQ** | 经由 NapCat | 私聊按 `private:<QQ号>`、群聊按 `group:<群号>` 隔离会话；支持数组消息段与 CQ 码字符串两种上报格式 |

---

## 6. 非功能相关技术

| 主题 | 做法 |
| --- | --- |
| 认证 | HTTP 入站支持 `Authorization: Bearer <token>` 或 `?access_token=`，常量时间比较，留空关闭；WS 连接用 `Authorization: Bearer`；调用 NapCat HTTP 用 `napcat.token` |
| 访问控制 | QQ 号 / 群号白名单；群聊默认要求真实 `@机器人` 或匹配 `access.trigger.prefix`；前缀在识别命令前剥离 |
| 鲁棒性 | 会话映射损坏则忽略旧会话启动；写会话文件用 `.tmp` + 原子替换；`--resume` 失效自动开新会话；WS 断线指数退避重连；HTTP 上报立即回 200 异步处理；单次调用超时默认 900s 强杀子进程；子进程 stdout/stderr 并发读取避免管道写满死锁；环境变量清洗避免嵌套 Claude 会话限制 |
| 消息适配 | 数组消息段 / CQ 码统一转纯文本占位（`[图片]`、`[表情]`、`[语音]`、`[视频]`、`[文件:名]`），`reply`/`rps`/`dice`/`poke`/`markdown` 段丢弃；`@全体成员` 与 `@他人` 保留为文本 |
| 长消息 | 超过 `reply.max.chunk.chars`（默认 1500）优先在换行处切段，逐段发送、段间 150ms |
| 等待反馈 | 模型处理超过 `reply.working.notice.after.seconds`（默认 20s）先回「还在处理中，请稍候…」 |
| 日志与观测 | 控制台 + `logs/bridge.log` 轮转（5MB × 3，自研 `RotatingFileHandler`）；记录消息摘要、模型耗时与费用、会话 id 前 8 位、失败原因；`GET /health` 存活检查 |
