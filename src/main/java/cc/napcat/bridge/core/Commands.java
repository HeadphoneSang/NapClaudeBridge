package cc.napcat.bridge.core;

import cc.napcat.bridge.model.IncomingMessage;

import java.util.Locale;
import java.util.Map;

public final class Commands {
    private static final String HELP_TEXT =
            "可用命令（整条消息只发命令本身）：\n"
                    + "/reset 或 /重置 —— 清空当前会话上下文，重新开始\n"
                    + "/help 或 /帮助 —— 显示本帮助\n"
                    + "/ping —— 检查机器人是否在线\n"
                    + "/id —— 查看自己的 QQ 号和当前会话标识\n"
                    + "其他消息会交给 Claude Code 处理。";

    private static final Map<String, String> COMMAND_ALIASES = Map.ofEntries(
            Map.entry("/reset", "reset"),
            Map.entry("/new", "reset"),
            Map.entry("/重置", "reset"),
            Map.entry("/新会话", "reset"),
            Map.entry("/清空上下文", "reset"),
            Map.entry("/help", "help"),
            Map.entry("/帮助", "help"),
            Map.entry("/ping", "ping"),
            Map.entry("/id", "id")
    );

    private Commands() {
    }

    public static String commandOf(String text) {
        return COMMAND_ALIASES.get(text.strip().toLowerCase(Locale.ROOT));
    }

    static String execute(IncomingMessage msg, String text, SessionStore sessions) {
        String key = msg.convKey();
        return switch (commandOf(text)) {
            case "reset" -> {
                sessions.reset(key);
                yield "已清除上下文，开始新会话。";
            }
            case "help" -> HELP_TEXT;
            case "ping" -> "pong";
            case "id" -> msg.kind().equals("private")
                    ? "你的 QQ 号：" + msg.userId() + "\n当前会话标识：" + key
                    : "群号：" + msg.groupId() + "\n你的 QQ 号：" + msg.userId() + "\n当前群会话标识：" + key;
            case null, default -> null;
        };
    }
}
