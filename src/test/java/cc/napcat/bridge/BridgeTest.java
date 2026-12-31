package cc.napcat.bridge;

import cc.napcat.bridge.core.Commands;
import cc.napcat.bridge.core.ConversationService;
import cc.napcat.bridge.core.MessageParser;
import cc.napcat.bridge.core.ReplyService;
import cc.napcat.bridge.model.IncomingMessage;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static cc.napcat.bridge.BridgeTestSupport.MAPPER;
import static cc.napcat.bridge.BridgeTestSupport.SELF_ID;
import static cc.napcat.bridge.BridgeTestSupport.groupEvent;
import static cc.napcat.bridge.BridgeTestSupport.privateEvent;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 解析单元测试 + HTTP 模式端到端测试（假 NapCat + 假 claude + 真的桥接组件）。
 */
class BridgeTest {

    // ------------------------------------------------------------------ //
    // 解析单元测试
    // ------------------------------------------------------------------ //

    @Test
    void parsePrivateArrayMessage() throws Exception {
        JsonNode ev = MAPPER.readTree("""
                {"post_type":"message","message_type":"private","sub_type":"friend","self_id":99999,
                 "user_id":12345,"message":[{"type":"text","data":{"text":"你好"}}],
                 "sender":{"nickname":"小明","card":""}}""");
        IncomingMessage msg = MessageParser.extractMessage(ev);
        assertNotNull(msg);
        assertEquals("private", msg.kind());
        assertEquals(12345L, msg.userId());
        assertEquals("你好", msg.text());
        assertEquals("private:12345", msg.convKey());
        assertFalse(msg.mentionsSelf());
        assertTrue(ConversationService.buildPrompt(msg, msg.text()).contains("小明"));
    }

    @Test
    void parseGroupAtSelfAndMixedSegments() throws Exception {
        JsonNode ev = MAPPER.readTree("""
                {"post_type":"message","message_type":"group","sub_type":"normal","self_id":99999,
                 "group_id":555,"user_id":12345,
                 "message":[{"type":"at","data":{"qq":"99999"}},
                            {"type":"text","data":{"text":" 帮我看下"}},
                            {"type":"image","data":{"file":"a.jpg"}}],
                 "sender":{"nickname":"小明","card":"群名片"}}""");
        IncomingMessage msg = MessageParser.extractMessage(ev);
        assertNotNull(msg);
        assertTrue(msg.mentionsSelf());
        assertEquals(555L, msg.groupId());
        assertEquals("帮我看下[图片]", msg.text());
        assertEquals("group:555", msg.convKey());
        assertEquals("群名片", msg.senderName());
        assertEquals(555L, msg.replyTarget());
    }

    @Test
    void parseCqStringMessage() throws Exception {
        JsonNode ev = MAPPER.readTree("""
                {"post_type":"message","message_type":"group","self_id":99999,"group_id":555,"user_id":12345,
                 "message":"[CQ:at,qq=99999] 你好&#44;世界[CQ:image,file=x.png]"}""");
        IncomingMessage msg = MessageParser.extractMessage(ev);
        assertNotNull(msg);
        assertTrue(msg.mentionsSelf());
        assertEquals("你好,世界[图片]", msg.text());
    }

    @Test
    void ignoreNonMessageAndSelf() throws Exception {
        String base = """
                {"post_type":"message","message_type":"private","self_id":99999,"user_id":12345,
                 "message":[{"type":"text","data":{"text":"hi"}}]}""";
        JsonNode baseNode = MAPPER.readTree(base);
        assertNull(MessageParser.extractMessage(MAPPER.readTree("{\"post_type\":\"meta_event\",\"meta_event_type\":\"heartbeat\"}")));
        assertNull(MessageParser.extractMessage(MAPPER.readTree(base.replace("\"post_type\":\"message\"", "\"post_type\":\"message_sent\""))));
        assertNull(MessageParser.extractMessage(MAPPER.readTree(base.replace("\"user_id\":12345", "\"user_id\":99999"))));
        assertNull(MessageParser.extractMessage(MAPPER.readTree("""
                {"post_type":"message","message_type":"private","self_id":99999,"user_id":12345,
                 "message":[{"type":"at","data":{"qq":"99999"}}]}""")));
        // 群里只 @ 不说话 → 算一条消息
        JsonNode atOnly = MAPPER.readTree("""
                {"post_type":"message","message_type":"group","self_id":99999,"group_id":555,"user_id":12345,
                 "message":[{"type":"at","data":{"qq":"99999"}}]}""");
        IncomingMessage msg = MessageParser.extractMessage(atOnly);
        assertNotNull(msg);
        assertTrue(msg.mentionsSelf());
        assertEquals(SELF_ID, msg.selfId());
        assertNotNull(baseNode);
    }

    @Test
    void splitText() {
        assertTrue(ReplyService.splitText("", 10).isEmpty());
        assertEquals(List.of("短消息"), ReplyService.splitText("短消息", 10));

        String longLine = "a".repeat(25);
        List<String> chunks = ReplyService.splitText(longLine, 10);
        assertEquals(List.of(10, 10, 5), chunks.stream().map(String::length).toList());
        assertEquals(longLine, String.join("", chunks));

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append("第").append(i).append("行内容");
        }
        String text = sb.toString();
        List<String> chunks2 = ReplyService.splitText(text, 30);
        assertTrue(chunks2.stream().allMatch(c -> c.length() <= 30));
        assertEquals(text.replace("\n", ""), String.join("", chunks2).replace("\n", ""));
    }

    @Test
    void commandAliases() {
        assertEquals("reset", Commands.commandOf("/reset"));
        assertEquals("reset", Commands.commandOf("/重置"));
        assertEquals("help", Commands.commandOf("/帮助"));
        assertNull(Commands.commandOf("/reset 数据库"));
        assertNull(Commands.commandOf("普通消息"));
    }

    // ------------------------------------------------------------------ //
    // HTTP 模式端到端测试
    // ------------------------------------------------------------------ //

    @TempDir
    Path tmp;

    BridgeTestSupport.HttpHarness harness;

    @BeforeEach
    void setUp() throws Exception {
        harness = new BridgeTestSupport.HttpHarness(tmp);
    }

    @AfterEach
    void tearDown() {
        harness.close();
    }

    private static boolean hasArg(JsonNode argv, String name) {
        return argValue(argv, name) != null;
    }

    private static String argValue(JsonNode argv, String name) {
        for (int i = 0; i < argv.size(); i++) {
            if (argv.get(i).asText().equals(name) && i + 1 < argv.size()) {
                return argv.get(i + 1).asText();
            }
        }
        return null;
    }

    private JsonNode sessionsJson() throws Exception {
        return MAPPER.readTree(Files.readString(harness.sessionsFile, StandardCharsets.UTF_8));
    }

    @Test
    void oversizedWebhookRejectedBeforeUpload() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + harness.port + "/napcat"))
                .header("Authorization", "Bearer hook-secret").expectContinue(true)
                .timeout(java.time.Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[8 * 1024 * 1024 + 1])).build();
        assertEquals(413, BridgeTestSupport.HTTP.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(0, harness.fakeNapcat.count());
    }

    @Test
    void authAndHealth() throws Exception {
        HttpResponse<String> health = BridgeTestSupport.HTTP.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + harness.port + "/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertEquals(200, health.statusCode());
        assertEquals("ok", MAPPER.readTree(health.body()).path("status").asText());

        assertEquals(401, harness.post(privateEvent(10001, "hi"), "wrong-token"));
        assertEquals(0, harness.fakeNapcat.count());
    }

    @Test
    void privateReplyAndSessionResume() throws Exception {
        // 1) 白名单外用户：忽略
        assertEquals(200, harness.post(privateEvent(30003, "陌生人消息"), "hook-secret"));
        Thread.sleep(600);
        assertEquals(0, harness.fakeNapcat.count());
        assertEquals(0, harness.claudeCalls().size());

        // 2) 白名单内用户：第一次新会话
        harness.post(privateEvent(10001, "你好"), "hook-secret");
        List<BridgeTestSupport.FakeNapCatHttp.Received> sent = harness.fakeNapcat.waitFor(1, 20);
        assertEquals("send_private_msg", sent.get(0).action());
        assertEquals(10001L, sent.get(0).body().path("user_id").asLong());
        assertEquals("ECHO[你好]", sent.get(0).body().path("message").asText());
        assertEquals("Bearer api-secret", sent.get(0).auth());

        List<JsonNode> calls = harness.waitCalls(1, 10);
        JsonNode argv0 = calls.get(0).get("argv");
        assertFalse(hasArg(argv0, "--resume"));
        assertTrue(hasArg(argv0, "--permission-prompts"));
        assertTrue(hasArg(argv0, "--append-system-prompt"));
        assertTrue(argValue(argv0, "--allowedTools").contains("Read"));
        assertTrue(calls.get(0).get("prompt").asText().contains("QQ私聊"));
        String sid = sessionsJson().path("private:10001").path("session_id").asText();
        assertFalse(sid.isEmpty());

        // 3) 第二条消息：带 --resume <同一个 session>
        harness.post(privateEvent(10001, "第二句"), "hook-secret");
        sent = harness.fakeNapcat.waitFor(2, 20);
        assertEquals("ECHO[第二句]", sent.get(1).body().path("message").asText());
        calls = harness.waitCalls(2, 10);
        assertEquals(sid, argValue(calls.get(1).get("argv"), "--resume"));
    }

    @Test
    void groupRequiresAt() throws Exception {
        harness.post(groupEvent(20002, 10001, "没at机器人", false), "hook-secret");
        Thread.sleep(600);
        assertEquals(0, harness.fakeNapcat.count());

        // 白名单外的群
        harness.post(groupEvent(99999, 10001, "别的群", true), "hook-secret");
        Thread.sleep(600);
        assertEquals(0, harness.fakeNapcat.count());

        harness.post(groupEvent(20002, 10001, "群里提问", true), "hook-secret");
        List<BridgeTestSupport.FakeNapCatHttp.Received> sent = harness.fakeNapcat.waitFor(1, 20);
        assertEquals("send_group_msg", sent.get(0).action());
        assertEquals(20002L, sent.get(0).body().path("group_id").asLong());
        assertEquals("ECHO[群里提问]", sent.get(0).body().path("message").asText());
    }

    @Test
    void commands() throws Exception {
        harness.post(privateEvent(10001, "/ping"), "hook-secret");
        List<BridgeTestSupport.FakeNapCatHttp.Received> sent = harness.fakeNapcat.waitFor(1, 10);
        assertEquals("pong", sent.get(0).body().path("message").asText());

        harness.post(privateEvent(10001, "/id"), "hook-secret");
        sent = harness.fakeNapcat.waitFor(2, 10);
        assertTrue(sent.get(1).body().path("message").asText().contains("10001"));

        harness.post(privateEvent(10001, "/help"), "hook-secret");
        sent = harness.fakeNapcat.waitFor(3, 10);
        assertTrue(sent.get(2).body().path("message").asText().contains("/reset"));

        // 建立会话后 /reset 清空
        harness.post(privateEvent(10001, "建立会话"), "hook-secret");
        harness.fakeNapcat.waitFor(4, 20);
        harness.waitCalls(1, 10);
        assertTrue(sessionsJson().has("private:10001"));

        harness.post(privateEvent(10001, "/reset"), "hook-secret");
        sent = harness.fakeNapcat.waitFor(5, 10);
        assertTrue(sent.get(4).body().path("message").asText().contains("清除上下文"));
        assertFalse(sessionsJson().has("private:10001"));
        assertEquals(1, harness.claudeCalls().size()); // 命令没有调用 claude

        harness.post(privateEvent(10001, "重置之后"), "hook-secret");
        harness.fakeNapcat.waitFor(6, 20);
        List<JsonNode> calls = harness.waitCalls(2, 10);
        assertFalse(hasArg(calls.get(1).get("argv"), "--resume"));
    }

    @Test
    void longReplyIsChunked() throws Exception {
        String longText = "长".repeat(4000);
        harness.post(privateEvent(10001, longText), "hook-secret");
        List<BridgeTestSupport.FakeNapCatHttp.Received> sent = harness.fakeNapcat.waitFor(3, 20);
        assertEquals(3, sent.size());
        StringBuilder joined = new StringBuilder();
        for (BridgeTestSupport.FakeNapCatHttp.Received r : sent) {
            String m = r.body().path("message").asText();
            assertTrue(m.length() <= 1500, "分段长度 " + m.length());
            joined.append(m);
        }
        assertEquals("ECHO[" + longText + "]", joined.toString());
    }

    @Test
    void badSessionFallsBackToNewSession() throws Exception {
        Path tmp2 = Files.createTempDirectory("ccnapcat-bad-session-");
        try (BridgeTestSupport.HttpHarness h = new BridgeTestSupport.HttpHarness(
                tmp2, "{\"private:10001\":{\"session_id\":\"bad-sid-0000\"}}")) {
            h.post(privateEvent(10001, "恢复失败的会话"), "hook-secret");
            List<BridgeTestSupport.FakeNapCatHttp.Received> sent = h.fakeNapcat.waitFor(1, 20);
            assertEquals("ECHO[恢复失败的会话]", sent.get(0).body().path("message").asText());

            List<JsonNode> calls = h.waitCalls(2, 10);
            assertEquals("bad-sid-0000", argValue(calls.get(0).get("argv"), "--resume"));
            assertFalse(hasArg(calls.get(1).get("argv"), "--resume"));

            JsonNode sessions = MAPPER.readTree(Files.readString(h.sessionsFile, StandardCharsets.UTF_8));
            String newSid = sessions.path("private:10001").path("session_id").asText();
            assertFalse(newSid.isEmpty());
            assertFalse(newSid.equals("bad-sid-0000"));
        }
    }
}
