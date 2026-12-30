package cc.napcat.bridge;

import cc.napcat.bridge.claude.ChatClient;
import cc.napcat.bridge.config.Config;
import cc.napcat.bridge.core.ConversationService;
import cc.napcat.bridge.core.MessageParser;
import cc.napcat.bridge.core.ReplyService;
import cc.napcat.bridge.core.SessionStore;
import cc.napcat.bridge.model.IncomingMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConversationServiceTest {
    @Test
    void commandsBypassClientAndOnlyFailedResumeDropsSession(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("config.properties"), "reply.working.notice.after.seconds=0");
        Config cfg = Config.load(file);
        SessionStore sessions = new SessionStore(cfg.sessionsFile);
        IncomingMessage msg = MessageParser.extractMessage(BridgeTestSupport.privateEvent(10001, "hello"));
        sessions.set(msg.convKey(), "previous");
        List<String> replies = new ArrayList<>();
        ReplyService output = new ReplyService(cfg, (kind, target, text) -> replies.add(text));
        ChatClient client = (prompt, session) -> {
            assertEquals("previous", session);
            return new ChatClient.Result(false, "error", null, prompt.endsWith("expired"));
        };
        ConversationService service = new ConversationService(client, sessions, output);
        service.handle(msg, "/ping");
        service.handle(msg, "temporary");
        assertEquals("previous", sessions.get(msg.convKey()));
        service.handle(msg, "expired");
        assertNull(sessions.get(msg.convKey()));
        assertEquals(List.of("pong", "处理失败：error", "处理失败：error"), replies);
    }
}
