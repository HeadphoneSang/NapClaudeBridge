# cc-napcat 代码阅读路线

项目把 QQ 消息通过 NapCat 转给本机 Claude Code，再将结果发回原聊天。先浏览 [README](../README.md)，了解两种连接方式。下面按 Java 21 主实现安排阅读顺序。[Python 版](../python/README.md) 是独立实现，可以留到最后对照。

## 只有 10 分钟时

假设一位有权限的 QQ 好友发来「你好」。在 IDEA 里按住 Ctrl 点击方法名，沿着下面五个位置追踪这条消息。

1. [Main.java](../src/main/java/cc/napcat/bridge/Main.java#L38) 看启动时各组件如何组装。
2. [Dispatcher.java](../src/main/java/cc/napcat/bridge/core/Dispatcher.java#L27) 看消息如何进入队列。
3. [ConversationService.java](../src/main/java/cc/napcat/bridge/core/ConversationService.java#L21) 看消息如何变成提示词。
4. [ClaudeRunner.java](../src/main/java/cc/napcat/bridge/claude/ClaudeRunner.java#L130) 看本机 Claude 如何返回结果。
5. [ReplyService.java](../src/main/java/cc/napcat/bridge/core/ReplyService.java#L38) 看结果如何发回 QQ。

```text
QQ → NapCat → WebSocket / HTTP → Dispatcher.submit
                                  ├─ MessageParser 解析事件
                                  ├─ AccessPolicy 过滤消息
                                  └─ 按 convKey 排队
                                       ↓
                              ConversationService.handle
                                  ├─ 本地命令 → Commands.execute
                                  └─ 普通消息 → chat
                                       ├─ SessionStore 读取会话
                                       ├─ buildPrompt 构建提示词
                                       ├─ ClaudeRunner.run 调用本机 CLI
                                       └─ SessionStore 按结果更新会话
                                       ↓
                            ReplyService → Messenger → NapCat → QQ
```

## 第一轮 · 读懂核心业务（约 30 分钟）

| 顺序 | 文件 | 重点 | 用时 |
| --- | --- | --- | --- |
| 01 | [Main.java](../src/main/java/cc/napcat/bridge/Main.java#L38) | 看 `main()` 如何选择连接方式、组装依赖，先跳过日志配置 | 3 分钟 |
| 02 | [IncomingMessage.java](../src/main/java/cc/napcat/bridge/model/IncomingMessage.java) | 看消息字段、`convKey()` 和 `replyTarget()` | 2 分钟 |
| 03 | [Dispatcher.java](../src/main/java/cc/napcat/bridge/core/Dispatcher.java#L27) | 跟踪 `submit()` 中的提前返回和任务投递 | 4 分钟 |
| 04 | [MessageParser.java](../src/main/java/cc/napcat/bridge/core/MessageParser.java#L24) | 看 `extractMessage()` 如何把 OneBot 事件转成消息对象 | 3 分钟 |
| 05 | [AccessPolicy.java](../src/main/java/cc/napcat/bridge/core/AccessPolicy.java#L20) | 看 `admit()` 何时返回文本，何时忽略消息 | 2 分钟 |
| 06 | [ConversationService.java](../src/main/java/cc/napcat/bridge/core/ConversationService.java#L21) | 依次读 `handle()`、`chat()`、`buildPrompt()` | 5 分钟 |
| 07 | [Commands.java](../src/main/java/cc/napcat/bridge/core/Commands.java#L36) | 看 `execute()` 如何识别并处理本地命令 | 2 分钟 |
| 08 | [ChatClient.java](../src/main/java/cc/napcat/bridge/claude/ChatClient.java) | 看 `run()` 的入参和 `Result` 的字段 | 1 分钟 |
| 09 | [ClaudeRunner.java](../src/main/java/cc/napcat/bridge/claude/ClaudeRunner.java#L130) | 从 `run()` 进入 `invoke()`，跟踪子进程输入和输出 | 5 分钟 |
| 10 | [ReplyService.java](../src/main/java/cc/napcat/bridge/core/ReplyService.java#L38) | 看 `reply()` 如何分段发送长回复 | 3 分钟 |

### 三个值得停下来看的地方

**Dispatcher 如何保证消息顺序？** 私聊以用户 ID 区分会话，群聊以群 ID 区分会话。同一个群里两个人先后发言，会进入同一个队列。每个会话使用单线程执行器和 Java 21 虚拟线程，同一会话串行处理，不同会话可以并行处理。

**ConversationService 如何决定是否调用 Claude？** 先执行 `Commands.execute()`。如果返回了命令回复，就直接发送。否则进入 `chat()`，读取会话 ID，安排等待提示，拼接发送者信息和正文，再调用 Claude。留意 `finally` 中如何取消等待提示，以及调用失败时哪些情况会重置会话。

**ClaudeRunner 如何延续对话？** 对照第一次发送「你好」和第二次发送「你还记得我说了什么吗」两次调用。关注会话 ID 如何传给 CLI、进程输出如何转换成结果，以及超时和恢复失败如何处理。

## 第二轮 · 深入技术实现（约 30 分钟）

| 顺序 | 文件 | 阅读重点 |
| --- | --- | --- |
| 11 | [SessionStore.java](../src/main/java/cc/napcat/bridge/core/SessionStore.java) | 会话持久化、同步访问和重置 |
| 12 | [Messenger.java](../src/main/java/cc/napcat/bridge/messenger/Messenger.java) | 两种传输方式共用的发送接口 |
| 13 | [OneBotAction.java](../src/main/java/cc/napcat/bridge/model/OneBotAction.java) | 发给 NapCat 的请求结构 |
| 14 | [WebSocketMessenger.java](../src/main/java/cc/napcat/bridge/messenger/WebSocketMessenger.java) | 连接、事件接收、回复和断线重连 |
| 15 | [WebhookServer.java](../src/main/java/cc/napcat/bridge/core/WebhookServer.java) | HTTP 事件接收和鉴权 |
| 16 | [HttpMessenger.java](../src/main/java/cc/napcat/bridge/messenger/HttpMessenger.java) | HTTP 回复请求 |
| 17 | [Config.java](../src/main/java/cc/napcat/bridge/config/Config.java) | 配置加载和默认值 |
| 18 | [TextUtils.java](../src/main/java/cc/napcat/bridge/util/TextUtils.java) | 文本处理工具 |
| 19 | [RotatingFileHandler.java](../src/main/java/cc/napcat/bridge/util/RotatingFileHandler.java) | 日志轮转 |

### 跟读 Netty 网络层

1. 从 [NettyClient.bootstrap](../src/main/java/cc/napcat/bridge/messenger/NettyClient.java#L16) 开始，找到 HTTP 和 WebSocket 共用的连接超时、TLS 和 HTTP 编解码配置。
2. 进入 [WebSocketMessenger.connect](../src/main/java/cc/napcat/bridge/messenger/WebSocketMessenger.java#L139)，观察握手、分片聚合和断线重连。再看 [userEventTriggered](../src/main/java/cc/napcat/bridge/messenger/WebSocketMessenger.java#L176)，理解写空闲 30 秒发 Ping、读空闲 60 秒断开连接的逻辑。
3. 从 [WebhookServer.start](../src/main/java/cc/napcat/bridge/core/WebhookServer.java#L48) 跟到请求处理器，找到 HTTP 和 WebSocket 汇合的地方。两条路径都调用 Dispatcher.submit，由会话虚拟线程执行 Claude 调用和等待回复回执。
4. 看 [HttpMessenger.post](../src/main/java/cc/napcat/bridge/messenger/HttpMessenger.java#L82) 如何借用和归还连接。对照 WebSocket 的 echo 表，理解 HTTP 每次借用一条连接只处理一个请求的原因。

## 第三轮 · 用测试验证理解

1. [ConversationServiceTest.java](../src/test/java/cc/napcat/bridge/ConversationServiceTest.java) 看命令如何绕过 Claude，以及恢复会话失败时如何清理记录。
2. [BridgeTest.java](../src/test/java/cc/napcat/bridge/BridgeTest.java) 对照测试输入和断言，复习桥接程序的行为。
3. [WsEndToEndTest.java](../src/test/java/cc/napcat/bridge/WsEndToEndTest.java) 从 WebSocket 事件一路跟到回复。
4. [FakeClaude.java](../src/test/java/cc/napcat/bridge/FakeClaude.java) 看测试如何模拟本机 Claude CLI。

读完后，试着回答三个问题。哪一步会拦截无权限的消息？同一个群里两个人连续提问时，回复为什么按顺序处理？第二条消息如何沿用上一次的 Claude 会话？
