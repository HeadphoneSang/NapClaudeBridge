package cc.napcat.bridge;

import cc.napcat.bridge.claude.ClaudeRunner;
import cc.napcat.bridge.config.Config;
import cc.napcat.bridge.core.Dispatcher;
import cc.napcat.bridge.core.SessionStore;
import cc.napcat.bridge.core.WebhookServer;
import cc.napcat.bridge.messenger.HttpMessenger;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * 测试辅助：假 NapCat HTTP 服务器、假的私有/群消息事件、启动好的 HTTP 模式桥接组件。
 */
final class BridgeTestSupport {

    static final long SELF_ID = 99999L;
    static final ObjectMapper MAPPER = new ObjectMapper();
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private BridgeTestSupport() {
    }

    static int freePort() {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** config.properties 里反斜杠是转义符，路径统一转成正斜杠。 */
    static String fwd(Path p) {
        return p.toAbsolutePath().toString().replace('\\', '/');
    }

    static String quote(String s) {
        return "\"" + s + "\"";
    }

    static String toProps(Map<String, String> map) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : map.entrySet()) {
            sb.append(e.getKey()).append('=').append(propsEscape(e.getValue())).append('\n');
        }
        return sb.toString();
    }

    /** .properties 里反斜杠、换行等是转义序列，写文件时要再转义一次。 */
    static String propsEscape(String v) {
        return v.replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n");
    }

    static ObjectNode privateEvent(long userId, String text) {
        ObjectNode ev = MAPPER.createObjectNode();
        ev.put("time", 0);
        ev.put("self_id", SELF_ID);
        ev.put("post_type", "message");
        ev.put("message_type", "private");
        ev.put("sub_type", "friend");
        ev.put("message_id", 1);
        ev.put("user_id", userId);
        ArrayNode msg = ev.putArray("message");
        ObjectNode seg = msg.addObject();
        seg.put("type", "text");
        seg.putObject("data").put("text", text);
        ev.put("raw_message", text);
        ObjectNode sender = ev.putObject("sender");
        sender.put("user_id", userId);
        sender.put("nickname", "测试用户");
        sender.put("card", "");
        return ev;
    }

    static ObjectNode groupEvent(long groupId, long userId, String text, boolean atSelf) {
        ObjectNode ev = MAPPER.createObjectNode();
        ev.put("time", 0);
        ev.put("self_id", SELF_ID);
        ev.put("post_type", "message");
        ev.put("message_type", "group");
        ev.put("sub_type", "normal");
        ev.put("message_id", 2);
        ev.put("group_id", groupId);
        ev.put("user_id", userId);
        ArrayNode msg = ev.putArray("message");
        if (atSelf) {
            ObjectNode at = msg.addObject();
            at.put("type", "at");
            at.putObject("data").put("qq", Long.toString(SELF_ID));
        }
        ObjectNode seg = msg.addObject();
        seg.put("type", "text");
        seg.putObject("data").put("text", text);
        ev.put("raw_message", text);
        ObjectNode sender = ev.putObject("sender");
        sender.put("user_id", userId);
        sender.put("nickname", "群友");
        sender.put("card", "");
        return ev;
    }

    /** 假 NapCat HTTP 服务器：记录收到的 send_private_msg / send_group_msg 请求并回 ok。 */
    static final class FakeNapCatHttp implements AutoCloseable {
        record Received(String action, JsonNode body, String auth) {
        }

        final List<Received> received = Collections.synchronizedList(new ArrayList<>());
        final HttpServer server;

        FakeNapCatHttp() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", ex -> {
                try {
                    byte[] body = ex.getRequestBody().readAllBytes();
                    String action = ex.getRequestURI().getPath().replaceFirst("^/", "");
                    JsonNode node = MAPPER.readTree(new String(body, StandardCharsets.UTF_8));
                    received.add(new Received(action, node, ex.getRequestHeaders().getFirst("Authorization")));
                    byte[] resp = "{\"status\":\"ok\",\"retcode\":0,\"data\":{\"message_id\":1}}"
                            .getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().set("Content-Type", "application/json");
                    ex.sendResponseHeaders(200, resp.length);
                    try (OutputStream os = ex.getResponseBody()) {
                        os.write(resp);
                    }
                } finally {
                    ex.close();
                }
            });
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        int count() {
            synchronized (received) {
                return received.size();
            }
        }

        List<Received> waitFor(int count, double timeoutSeconds) {
            long deadline = System.nanoTime() + (long) (timeoutSeconds * 1e9);
            while (System.nanoTime() < deadline) {
                synchronized (received) {
                    if (received.size() >= count) {
                        return new ArrayList<>(received);
                    }
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            synchronized (received) {
                throw new AssertionError("等待 " + count + " 个 API 请求超时，实际收到 " + received.size() + "：" + received);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    /** HTTP 模式的完整桥接组件（不启动 Main，直接在测试 JVM 里跑）。 */
    static final class HttpHarness implements AutoCloseable {
        final Path tmp;
        final FakeNapCatHttp fakeNapcat;
        final Path sessionsFile;
        final Path fakeLog;
        final Config cfg;
        final SessionStore sessions;
        final HttpMessenger messenger;
        final WebhookServer server;
        final int port;

        HttpHarness(Path tmp) throws Exception {
            this(tmp, null);
        }

        HttpHarness(Path tmp, String preseededSessionsJson) throws Exception {
            this.tmp = tmp;
            this.fakeNapcat = new FakeNapCatHttp();
            this.sessionsFile = tmp.resolve("sessions.json");
            if (preseededSessionsJson != null) {
                Files.writeString(sessionsFile, preseededSessionsJson, StandardCharsets.UTF_8);
            }
            this.fakeLog = tmp.resolve("fake_claude.jsonl");
            int bridgePort = freePort();

            String testClasses = Path.of(FakeClaude.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                    .toAbsolutePath().toString();
            String javaExe = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            String bin = quote(javaExe) + " -cp " + quote(fwd(Path.of(testClasses)))
                    + " cc.napcat.bridge.FakeClaude --fake-log " + quote(fwd(fakeLog));

            Map<String, String> p = new LinkedHashMap<>();
            p.put("bridge.mode", "http");
            p.put("bridge.http.host", "127.0.0.1");
            p.put("bridge.http.port", Integer.toString(bridgePort));
            p.put("bridge.http.path", "/napcat");
            p.put("bridge.webhook.token", "hook-secret");
            p.put("napcat.api.url", "http://127.0.0.1:" + fakeNapcat.port());
            p.put("napcat.token", "api-secret");
            p.put("access.allowed.users", "10001");
            p.put("access.allowed.groups", "20002");
            p.put("access.group.require.at", "true");
            p.put("access.trigger.prefix", "");
            p.put("claude.bin", bin);
            p.put("claude.cwd", fwd(tmp));
            p.put("claude.model", "");
            p.put("claude.permission.mode", "acceptEdits");
            p.put("claude.allowed.tools", "Read,Grep");
            p.put("claude.disallowed.tools", "");
            p.put("claude.append.system.prompt", "你是测试机器人");
            p.put("claude.max.turns", "0");
            p.put("claude.timeout.seconds", "60");
            p.put("claude.extra.args", "");
            p.put("reply.max.chunk.chars", "1500");
            p.put("reply.working.notice.after.seconds", "0");
            p.put("storage.sessions.file", fwd(sessionsFile));
            p.put("storage.log.file", fwd(tmp.resolve("bridge.log")));

            Path cfgPath = tmp.resolve("config.properties");
            Files.writeString(cfgPath, toProps(p), StandardCharsets.UTF_8);
            this.cfg = Config.load(cfgPath);
            this.sessions = new SessionStore(cfg.sessionsFile);
            ClaudeRunner runner = new ClaudeRunner(cfg);
            messenger = new HttpMessenger(cfg.napcatApiUrl, cfg.napcatToken);
            Dispatcher dispatcher = new Dispatcher(cfg, runner, messenger, sessions);
            this.server = new WebhookServer(cfg, dispatcher);
            this.server.start();
            this.port = server.port();
        }

        int post(JsonNode event, String token) throws Exception {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/napcat"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(event), StandardCharsets.UTF_8));
            if (token != null) {
                b.header("Authorization", "Bearer " + token);
            }
            HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return r.statusCode();
        }

        List<JsonNode> claudeCalls() {
            List<JsonNode> out = new ArrayList<>();
            if (!Files.isRegularFile(fakeLog)) {
                return out;
            }
            try {
                for (String line : Files.readAllLines(fakeLog, StandardCharsets.UTF_8)) {
                    if (line.isBlank()) {
                        continue;
                    }
                    try {
                        out.add(MAPPER.readTree(line));
                    } catch (Exception ignored) {
                        // 可能读到写了一半的行，下次再读
                    }
                }
            } catch (IOException ignored) {
            }
            return out;
        }

        List<JsonNode> waitCalls(int n, double timeoutSeconds) {
            long deadline = System.nanoTime() + (long) (timeoutSeconds * 1e9);
            while (System.nanoTime() < deadline) {
                List<JsonNode> calls = claudeCalls();
                if (calls.size() >= n) {
                    return calls;
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            throw new AssertionError("等待 fake claude 被调用 " + n + " 次超时，实际 " + claudeCalls().size() + " 次");
        }

        @Override
        public void close() {
            server.stop();
            messenger.close();
            fakeNapcat.close();
        }
    }
}
