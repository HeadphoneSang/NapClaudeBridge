package cc.napcat.bridge;

import cc.napcat.bridge.claude.ClaudeRunner;
import cc.napcat.bridge.config.Config;
import cc.napcat.bridge.core.Dispatcher;
import cc.napcat.bridge.core.SessionStore;
import cc.napcat.bridge.messenger.Messenger;
import cc.napcat.bridge.messenger.WebSocketMessenger;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static cc.napcat.bridge.BridgeTestSupport.MAPPER;
import static cc.napcat.bridge.BridgeTestSupport.fwd;
import static cc.napcat.bridge.BridgeTestSupport.groupEvent;
import static cc.napcat.bridge.BridgeTestSupport.privateEvent;
import static cc.napcat.bridge.BridgeTestSupport.quote;
import static cc.napcat.bridge.BridgeTestSupport.toProps;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WebSocket 模式端到端测试：假的 NapCat WebSocket 服务器 + 真的 WebSocketMessenger/Dispatcher + 假 claude。
 */
class WsEndToEndTest {

    /** 假 NapCat WebSocket 服务器：连接后先推一条私聊事件，收到动作后按 echo 回 ok。 */
    static final class FakeNapCatWs extends WebSocketServer {
        final List<JsonNode> received = Collections.synchronizedList(new ArrayList<>());
        final List<String> authSeen = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch started = new CountDownLatch(1);

        FakeNapCatWs() {
            super(new InetSocketAddress("127.0.0.1", 0));
            setReuseAddr(true);
        }

        @Override
        public void onStart() {
            setConnectionLostTimeout(0);
            started.countDown();
        }

        @Override
        public void onOpen(WebSocket conn, ClientHandshake handshake) {
            authSeen.add(handshake.getFieldValue("Authorization"));
            try {
                conn.send(MAPPER.writeValueAsString(privateEvent(10001, "ws 模式你好")));
            } catch (Exception ignored) {
            }
        }

        @Override
        public void onMessage(WebSocket conn, String message) {
            try {
                JsonNode msg = MAPPER.readTree(message);
                received.add(msg);
                ObjectNode resp = MAPPER.createObjectNode();
                resp.put("status", "ok");
                resp.put("retcode", 0);
                resp.putObject("data").put("message_id", 1);
                resp.put("echo", msg.path("echo").asText());
                conn.send(MAPPER.writeValueAsString(resp));
            } catch (Exception ignored) {
            }
        }

        @Override
        public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        }

        @Override
        public void onError(WebSocket conn, Exception ex) {
        }

        List<JsonNode> waitForReceived(int n, double timeoutSeconds) throws InterruptedException {
            long deadline = System.nanoTime() + (long) (timeoutSeconds * 1e9);
            while (System.nanoTime() < deadline) {
                synchronized (received) {
                    if (received.size() >= n) {
                        return new ArrayList<>(received);
                    }
                }
                Thread.sleep(50);
            }
            synchronized (received) {
                throw new AssertionError("等待 WS 回复超时，实际收到 " + received.size() + "：" + received);
            }
        }
    }

    @Test
    void reconnectsAndStops() throws Exception {
        var fake = new FakeNapCatWs();
        fake.start();
        assertTrue(fake.started.await(5, TimeUnit.SECONDS));
        var ws = new WebSocketMessenger("ws://127.0.0.1:" + fake.getPort(), "secret");
        var events = new java.util.concurrent.LinkedBlockingQueue<JsonNode>();
        var thread = Thread.startVirtualThread(() -> ws.runForever(events::add));
        try {
            assertTrue(events.poll(5, TimeUnit.SECONDS) != null);
            fake.getConnections().iterator().next().close();
            assertTrue(events.poll(6, TimeUnit.SECONDS) != null);
            assertEquals(List.of("Bearer secret", "Bearer secret"), fake.authSeen);
            assertTrue(ws.sendText("private", 10001, "重连成功"));
        } finally {
            ws.close();
            thread.join(5000);
            fake.stop(1000);
        }
        assertFalse(thread.isAlive());
    }

    @Test
    void wsEventThenAction(@TempDir Path tmp) throws Exception {
        FakeNapCatWs fake = new FakeNapCatWs();
        fake.start();
        assertTrue(fake.started.await(5, TimeUnit.SECONDS), "fake WS server 没起来");
        int wsPort = fake.getPort();

        Path fakeLog = tmp.resolve("fake_claude.jsonl");
        String testClasses = Path.of(FakeClaude.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toAbsolutePath().toString();
        String javaExe = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String bin = quote(javaExe) + " -cp " + quote(fwd(Path.of(testClasses)))
                + " cc.napcat.bridge.FakeClaude --fake-log " + quote(fwd(fakeLog));

        Map<String, String> p = new LinkedHashMap<>();
        p.put("bridge.mode", "ws");
        p.put("bridge.ws.url", "ws://127.0.0.1:" + wsPort);
        p.put("bridge.ws.token", "ws-secret");
        p.put("access.allowed.users", "10001");
        p.put("access.allowed.groups", "");
        p.put("access.group.require.at", "true");
        p.put("claude.bin", bin);
        p.put("claude.cwd", fwd(tmp));
        p.put("claude.permission.mode", "acceptEdits");
        p.put("claude.allowed.tools", "");
        p.put("claude.append.system.prompt", "你是测试机器人");
        p.put("claude.timeout.seconds", "60");
        p.put("reply.max.chunk.chars", "1500");
        p.put("reply.working.notice.after.seconds", "0");
        p.put("storage.sessions.file", fwd(tmp.resolve("sessions.json")));
        p.put("storage.log.file", fwd(tmp.resolve("bridge.log")));

        Path cfgPath = tmp.resolve("config.properties");
        Files.writeString(cfgPath, toProps(p), StandardCharsets.UTF_8);
        Config cfg = Config.load(cfgPath);

        WebSocketMessenger ws = new WebSocketMessenger(cfg.wsUrl, cfg.wsToken);
        Dispatcher dispatcher = new Dispatcher(cfg, new ClaudeRunner(cfg), ws, new SessionStore(cfg.sessionsFile));
        Thread clientThread = Thread.ofVirtual().name("ws-client").start(() -> ws.runForever(dispatcher::submit));
        try {
            List<JsonNode> got = fake.waitForReceived(1, 25);
            JsonNode action = got.get(0);
            assertEquals("Bearer ws-secret", fake.authSeen.get(0));
            assertEquals("send_private_msg", action.path("action").asText());
            assertEquals(10001L, action.path("params").path("user_id").asLong());
            assertEquals("ECHO[ws 模式你好]", action.path("params").path("message").asText());
            assertFalse(action.path("echo").asText().isEmpty());

            List<JsonNode> calls = new ArrayList<>();
            long deadline = System.nanoTime() + (long) (10e9);
            while (System.nanoTime() < deadline && Files.isRegularFile(fakeLog) && calls.isEmpty()) {
                for (String line : Files.readAllLines(fakeLog, StandardCharsets.UTF_8)) {
                    if (!line.isBlank()) {
                        calls.add(MAPPER.readTree(line));
                    }
                }
                if (calls.isEmpty()) {
                    Thread.sleep(50);
                }
            }
            assertFalse(calls.isEmpty(), "fake claude 没被调用");
            assertTrue(calls.get(0).get("prompt").asText().contains("QQ私聊"));
        } finally {
            ws.close();
            fake.stop(1000);
            clientThread.interrupt();
        }
    }

    @Test
    void groupEventStillRequiresAt() throws Exception {
        // 仅用 Dispatcher 逻辑验证（不经过网络）：群消息未 @ 不回复
        Path tmp2 = Files.createTempDirectory("ccnapcat-ws-group-");
        Map<String, String> p = new LinkedHashMap<>();
        p.put("bridge.mode", "ws");
        p.put("access.allowed.users", "10001");
        p.put("access.allowed.groups", "20002");
        p.put("access.group.require.at", "true");
        p.put("claude.bin", "claude");
        p.put("claude.cwd", fwd(tmp2));
        p.put("reply.working.notice.after.seconds", "0");
        p.put("storage.sessions.file", fwd(tmp2.resolve("sessions.json")));
        p.put("storage.log.file", fwd(tmp2.resolve("bridge.log")));
        Path cfgPath = tmp2.resolve("config.properties");
        Files.writeString(cfgPath, toProps(p), StandardCharsets.UTF_8);
        Config cfg = Config.load(cfgPath);

        List<String> sent = Collections.synchronizedList(new ArrayList<>());
        Messenger noop = (kind, target, text) -> {
            sent.add(kind + ":" + target + ":" + text);
            return true;
        };
        Dispatcher dispatcher = new Dispatcher(cfg, new ClaudeRunner(cfg), noop, new SessionStore(cfg.sessionsFile));
        dispatcher.submit(groupEvent(20002, 10001, "/ping", false));
        dispatcher.submit(groupEvent(99999, 10001, "/ping", true));
        dispatcher.submit(groupEvent(20002, 10001, "/ping", true));
        long deadline = System.nanoTime() + (long) 5e9;
        while (sent.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertEquals(List.of("group:20002:pong"), sent);
    }
}
