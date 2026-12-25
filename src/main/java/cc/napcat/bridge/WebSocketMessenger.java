package cc.napcat.bridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.handshake.ServerHandshake;

import java.net.URI;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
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
    private final Consumer<JsonNode> onEvent;
    private final Map<String, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(true);

    private volatile WebSocketClient client;
    private volatile boolean connected = false;

    public WebSocketMessenger(String url, String token, Consumer<JsonNode> onEvent) {
        this.uri = URI.create(url);
        this.token = token == null ? "" : token;
        this.onEvent = onEvent;
    }

    @Override
    public boolean sendText(String kind, long targetId, String text) {
        WebSocketClient c = client;
        if (c == null || !connected) {
            LOG.severe("NapCat WebSocket 未连接，无法发送消息");
            return false;
        }
        String action = kind.equals("private") ? "send_private_msg" : "send_group_msg";
        ObjectNode params = MAPPER.createObjectNode();
        if (kind.equals("private")) {
            params.put("user_id", targetId);
        } else {
            params.put("group_id", targetId);
        }
        params.put("message", text);

        String echo = UUID.randomUUID().toString().replace("-", "");
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("action", action);
        payload.set("params", params);
        payload.put("echo", echo);

        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(echo, future);
        try {
            c.send(MAPPER.writeValueAsString(payload));
            JsonNode resp = future.get(30, TimeUnit.SECONDS);
            if (resp == null || !resp.isObject() || !HttpMessenger.isOk(resp)) {
                LOG.severe("WS 调用 " + action + " 返回失败：" + ClaudeRunner.truncate(String.valueOf(resp), 300));
                return false;
            }
            return true;
        } catch (Exception e) {
            LOG.severe("WS 调用 " + action + " 失败：" + e);
            return false;
        } finally {
            pending.remove(echo);
        }
    }

    private void handleRaw(String raw) {
        JsonNode node;
        try {
            node = MAPPER.readTree(raw);
        } catch (Exception e) {
            LOG.warning("无法解析 WS 消息：" + ClaudeRunner.truncate(raw, 200));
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
        running.set(false);
        WebSocketClient c = client;
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
    }

    /** 主循环：连接 -> 等断开 -> 退避重连。阻塞当前线程。 */
    public void runForever() {
        double backoff = 1.0;
        while (running.get()) {
            CountDownLatch closed = new CountDownLatch(1);
            AtomicBoolean released = new AtomicBoolean(false);
            Runnable release = () -> {
                if (released.compareAndSet(false, true)) {
                    closed.countDown();
                }
            };
            Map<String, String> headers = new HashMap<>();
            if (!token.isEmpty()) {
                headers.put("Authorization", "Bearer " + token);
            }

            WebSocketClient c = new WebSocketClient(uri, new Draft_6455(), headers, 10_000) {
                @Override
                public void onOpen(ServerHandshake handshake) {
                    WebSocketMessenger.this.connected = true;
                    LOG.info("已连接 NapCat WebSocket：" + uri);
                }

                @Override
                public void onMessage(String message) {
                    handleRaw(message);
                }

                @Override
                public void onClose(int code, String reason, boolean remote) {
                    WebSocketMessenger.this.connected = false;
                    if (running.get()) {
                        LOG.warning("NapCat WebSocket 连接关闭：code=" + code + " reason=" + reason);
                    }
                    release.run();
                }

                @Override
                public void onError(Exception ex) {
                    WebSocketMessenger.this.connected = false;
                    if (running.get()) {
                        LOG.warning("NapCat WebSocket 连接断开/失败：" + ex);
                    }
                    release.run();
                }
            };
            this.client = c;
            try {
                boolean ok = c.connectBlocking(15, TimeUnit.SECONDS);
                if (ok) {
                    backoff = 1.0;
                    closed.await();
                } else {
                    LOG.warning("NapCat WebSocket 连接超时");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                if (running.get()) {
                    LOG.warning("NapCat WebSocket 连接失败：" + e);
                }
            } finally {
                connected = false;
                if (this.client == c) {
                    this.client = null;
                }
                failPending();
                try {
                    c.close();
                } catch (Exception ignored) {
                }
            }
            if (!running.get()) {
                break;
            }
            long delay = Math.max(1, (long) backoff);
            LOG.info(delay + " 秒后重连 NapCat WebSocket…");
            try {
                Thread.sleep(delay * 1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            backoff = Math.min(backoff * 2, 30.0);
        }
    }
}
