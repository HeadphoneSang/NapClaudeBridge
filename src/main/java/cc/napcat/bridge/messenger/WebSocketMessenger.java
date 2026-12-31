package cc.napcat.bridge.messenger;

import cc.napcat.bridge.model.OneBotAction;
import cc.napcat.bridge.util.TextUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.websocketx.*;
import io.netty.handler.timeout.*;

import java.net.URI;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * 连接 NapCat 的「WebSocket 服务器」：收到的消息事件回调给 onEvent，
 * 回复消息以 OneBot 11 动作 {"action":..,"params":..,"echo":..} 发回同一条连接，并按 echo 等待结果。
 */
public final class WebSocketMessenger implements Messenger {

    private static final Logger LOG = Logger.getLogger("bridge");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final URI uri;
    private final String token;
    private final Map<String, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(true);

    private final NioEventLoopGroup group = new NioEventLoopGroup(1);
    private volatile Channel client;
    private int delay = 1;

    public WebSocketMessenger(String url, String token) {
        this.uri = URI.create(url);
        if (uri.getHost() == null || !("ws".equalsIgnoreCase(uri.getScheme()) || "wss".equalsIgnoreCase(uri.getScheme()))) {
            throw new IllegalArgumentException("bridge.ws.url 需要有效的 ws 或 wss 地址");
        }
        this.token = token == null ? "" : token;
    }

    @Override
    public boolean sendText(String kind, long targetId, String text) {
        Channel c = client;
        if (c == null || !c.isActive() || c.eventLoop().inEventLoop()) {
            LOG.severe("NapCat WebSocket 未连接，无法发送消息");
            return false;
        }
        OneBotAction action = OneBotAction.sendText(kind, targetId, text);

        String echo = UUID.randomUUID().toString().replace("-", "");
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("action", action.name());
        payload.set("params", action.params());
        payload.put("echo", echo);

        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(echo, future);
        try {
            if (client != c) return false;
            c.writeAndFlush(new TextWebSocketFrame(payload.toString())).addListener(f -> {
                if (!f.isSuccess()) future.completeExceptionally(f.cause());
            });
            JsonNode resp = future.get(30, TimeUnit.SECONDS);
            if (!OneBotAction.isOk(resp)) {
                LOG.severe("WS 调用 " + action.name() + " 返回失败：" + TextUtils.truncate(String.valueOf(resp), 300));
                return false;
            }
            return true;
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            LOG.severe("WS 调用 " + action.name() + " 失败：" + e);
            return false;
        } finally {
            pending.remove(echo);
        }
    }

    private void handleRaw(String raw, Consumer<JsonNode> onEvent) {
        JsonNode node;
        try {
            node = MAPPER.readTree(raw);
        } catch (Exception e) {
            LOG.warning("无法解析 WS 消息：" + TextUtils.truncate(raw, 200));
            return;
        }
        if (node == null || !node.isObject()) {
            return;
        }
        if (node.has("echo") && !node.has("post_type")) {
            CompletableFuture<JsonNode> fut = pending.get(node.get("echo").asText());
            if (fut != null) {
                fut.complete(node);
            }
            return;
        }
        if (node.has("post_type")) {
            try {
                onEvent.accept(node);
            } catch (Exception e) {
                LOG.severe("处理 WS 事件失败：" + e);
            }
        }
    }

    private void failPending() {
        pending.forEach((key, fut) -> fut.completeExceptionally(new java.io.IOException("WebSocket 已断开")));
        pending.clear();
    }

    /** 断开连接并停止重连（测试/退出用）。 */
    public void close() {
        if (running.getAndSet(false)) {
            group.shutdownGracefully(0, 3, TimeUnit.SECONDS);
        }
        if (!group.next().inEventLoop()) group.terminationFuture().syncUninterruptibly();
    }

    public void runForever(Consumer<JsonNode> onEvent) {
        if (!running.get()) return;
        group.next().execute(() -> connect(onEvent));
        try {
            group.terminationFuture().sync();
        } catch (InterruptedException e) {
            close();
            Thread.currentThread().interrupt();
        }
    }

    // 所有连接状态变更和重连任务都在同一个 EventLoop 上执行。
    private void connect(Consumer<JsonNode> onEvent) {
        if (!running.get()) return;
        var headers = new DefaultHttpHeaders();
        if (!token.isEmpty()) headers.set("Authorization", "Bearer " + token);
        var config = WebSocketClientProtocolConfig.newBuilder()
                .webSocketUri(uri).customHeaders(headers).handshakeTimeoutMillis(15_000)
                .maxFramePayloadLength(NettyClient.LIMIT).build();
        var bootstrap = NettyClient.bootstrap(group, uri, new ChannelInitializer<Channel>() {
            protected void initChannel(Channel ch) {
                ch.pipeline().addLast(new IdleStateHandler(60, 30, 0),
                        new WebSocketClientProtocolHandler(config),
                        new WebSocketFrameAggregator(NettyClient.LIMIT), new Frames(onEvent));
            }
        });
        var connection = bootstrap.connect();
        connection.addListener(f -> {
            if (!f.isSuccess()) LOG.warning("WS 连接失败：" + f.cause());
        });
        connection.channel().closeFuture().addListener(f -> {
            client = null;
            failPending();
            if (running.get()) {
                LOG.info(delay + " 秒后重连 NapCat WebSocket");
                group.next().schedule(() -> connect(onEvent), delay, TimeUnit.SECONDS);
                delay = Math.min(30, delay * 2);
            }
        });
    }

    private final class Frames extends SimpleChannelInboundHandler<WebSocketFrame> {
        private final Consumer<JsonNode> onEvent;

        Frames(Consumer<JsonNode> onEvent) {
            this.onEvent = onEvent;
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
            if (event == WebSocketClientProtocolHandler.ClientHandshakeStateEvent.HANDSHAKE_COMPLETE) {
                client = ctx.channel();
                delay = 1;
                LOG.info("已连接 NapCat WebSocket");
            } else if (event == WebSocketClientProtocolHandler.ClientHandshakeStateEvent.HANDSHAKE_TIMEOUT) {
                ctx.close();
            } else if (event instanceof IdleStateEvent idle && client == ctx.channel()) {
                if (idle.state() == IdleState.READER_IDLE) ctx.close();
                else ctx.writeAndFlush(new PingWebSocketFrame()).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
            } else {
                ctx.fireUserEventTriggered(event);
            }
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, WebSocketFrame frame) {
            if (frame instanceof TextWebSocketFrame text) handleRaw(text.text(), onEvent);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            LOG.warning("WS 连接异常：" + cause.getClass().getSimpleName());
            ctx.close();
        }
    }
}
