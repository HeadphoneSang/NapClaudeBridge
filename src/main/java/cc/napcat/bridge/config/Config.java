package cc.napcat.bridge.config;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

/**
 * 配置（config.properties）。
 */
public final class Config {

    public static final String DEFAULT_SYSTEM_PROMPT =
            "你正在通过 QQ 与用户对话，用户的消息会以 [QQ私聊] 或 [QQ群聊] 开头。\n"
                    + "请直接、简洁地用中文纯文本回答，QQ 不渲染 Markdown 表格或标题，避免使用它们。";

    private static final Set<String> VALID_PERMISSION_MODES =
            Set.of("acceptEdits", "auto", "bypassPermissions", "manual", "dontAsk", "plan");

    public final String mode;
    public final String httpHost;
    public final int httpPort;
    public final String httpPath;
    public final String webhookToken;
    public final String wsUrl;
    public final String wsToken;
    public final String napcatApiUrl;
    public final String napcatToken;
    public final List<Long> allowedUsers;
    public final List<Long> allowedGroups;
    public final boolean groupRequireAt;
    public final String triggerPrefix;
    public final List<String> claudeBin;
    public final Path claudeCwd;
    public final String claudeModel;
    public final String claudePermissionMode;
    public final List<String> claudeAllowedTools;
    public final List<String> claudeDisallowedTools;
    public final String claudeAppendSystemPrompt;
    public final int claudeMaxTurns;
    public final int claudeTimeoutSeconds;
    public final List<String> claudeExtraArgs;
    public final int maxChunkChars;
    public final int workingNoticeAfterSeconds;
    public final Path sessionsFile;
    public final Path logFile;

    public static final class ConfigException extends Exception {
        public ConfigException(String message) {
            super(message);
        }
    }

    private Config(Properties p, Path configPath) throws ConfigException {
        Path base = configPath.toAbsolutePath().getParent();

        this.mode = str(p, "bridge.mode", "http").toLowerCase(Locale.ROOT);  //  在这里继续读
        this.httpHost = str(p, "bridge.http.host", "127.0.0.1");
        this.httpPort = integer(p, "bridge.http.port", 8765);
        this.httpPath = str(p, "bridge.http.path", "/napcat");
        this.webhookToken = raw(p, "bridge.webhook.token", "");
        this.wsUrl = str(p, "bridge.ws.url", "ws://127.0.0.1:3001");
        this.wsToken = raw(p, "bridge.ws.token", "");
        this.napcatApiUrl = str(p, "napcat.api.url", "http://127.0.0.1:3000");
        this.napcatToken = raw(p, "napcat.token", "");

        this.allowedUsers = longList(p, "access.allowed.users");
        this.allowedGroups = longList(p, "access.allowed.groups");
        this.groupRequireAt = bool(p, "access.group.require.at", true);
        this.triggerPrefix = str(p, "access.trigger.prefix", "");

        this.claudeBin = splitCommand(str(p, "claude.bin", "claude"));
        if (this.claudeBin.isEmpty()) {
            throw new ConfigException("claude.bin 不能为空");
        }
        this.claudeCwd = resolve(base, str(p, "claude.cwd", base.toString()));
        this.claudeModel = str(p, "claude.model", "");
        this.claudePermissionMode = str(p, "claude.permission.mode", "acceptEdits");
        this.claudeAllowedTools = csv(raw(p, "claude.allowed.tools", "Read,Grep,Glob,WebSearch,WebFetch"));
        this.claudeDisallowedTools = csv(raw(p, "claude.disallowed.tools", ""));
        this.claudeAppendSystemPrompt = raw(p, "claude.append.system.prompt", DEFAULT_SYSTEM_PROMPT);
        this.claudeMaxTurns = integer(p, "claude.max.turns", 0);
        this.claudeTimeoutSeconds = integer(p, "claude.timeout.seconds", 900);
        this.claudeExtraArgs = splitCommand(str(p, "claude.extra.args", ""));

        this.maxChunkChars = integer(p, "reply.max.chunk.chars", 1500);
        this.workingNoticeAfterSeconds = integer(p, "reply.working.notice.after.seconds", 20);

        this.sessionsFile = resolve(base, str(p, "storage.sessions.file", "data/sessions.json"));
        this.logFile = resolve(base, str(p, "storage.log.file", "logs/bridge.log"));

        if (!mode.equals("http") && !mode.equals("ws")) {
            throw new ConfigException("bridge.mode 只能是 http 或 ws，当前为：" + mode);
        }
        if (httpPort < 1 || httpPort > 65535) {
            throw new ConfigException("bridge.http.port 无效：" + httpPort);
        }
        if (!VALID_PERMISSION_MODES.contains(claudePermissionMode)) {
            throw new ConfigException("claude.permission.mode=" + claudePermissionMode
                    + " 无效，可选：" + String.join(", ", VALID_PERMISSION_MODES.stream().sorted().toList()));
        }
    }

    public static Config load(Path configPath) throws ConfigException {
        if (!Files.isRegularFile(configPath)) {
            throw new ConfigException("找不到配置文件：" + configPath);
        }
        Properties p = new Properties();
        try (Reader reader = Files.newBufferedReader(configPath, StandardCharsets.UTF_8)) {
            p.load(reader);
        } catch (Exception e) {
            throw new ConfigException("读取配置文件 " + configPath + " 失败：" + e.getMessage());
        }
        return new Config(p, configPath);
    }

    private static String raw(Properties p, String key, String def) {
        String v = p.getProperty(key);
        return v == null ? def : v;
    }

    private static String str(Properties p, String key, String def) {
        return raw(p, key, def).trim();
    }

    private static int integer(Properties p, String key, int def) throws ConfigException {
        String v = str(p, key, "");
        if (v.isEmpty()) {
            return def;
        }
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new ConfigException(key + " 必须是整数，当前为：" + v);
        }
    }

    private static boolean bool(Properties p, String key, boolean def) {
        String v = str(p, key, "");
        if (v.isEmpty()) {
            return def;
        }
        return v.equalsIgnoreCase("true") || v.equals("1") || v.equalsIgnoreCase("yes");
    }

    private static List<String> csv(String value) {
        List<String> out = new ArrayList<>();
        if (value == null) {
            return out;
        }
        for (String part : value.split(",")) {
            String s = part.trim();
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    private static List<Long> longList(Properties p, String key) throws ConfigException {
        List<Long> out = new ArrayList<>();
        for (String part : csv(str(p, key, ""))) {
            try {
                out.add(Long.parseLong(part));
            } catch (NumberFormatException e) {
                throw new ConfigException(key + " 里只能是 QQ 号/群号整数，当前有：" + part);
            }
        }
        return out;
    }

    private static Path resolve(Path base, String value) {
        Path p = Path.of(value);
        return (p.isAbsolute() ? p : base.resolve(p)).normalize();
    }

    /**
     * 把一行命令拆成参数列表：空白分隔，单/双引号包住的段落作为一个参数。
     * 不把反斜杠当转义符，这样 Windows 路径可以不写双反斜杠。
     */
    static List<String> splitCommand(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuote = false;
        char quote = 0;
        boolean hasToken = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuote) {
                if (c == quote) {
                    inQuote = false;
                } else {
                    cur.append(c);
                }
            } else if (c == '"' || c == '\'') {
                inQuote = true;
                quote = c;
                hasToken = true;
            } else if (Character.isWhitespace(c)) {
                if (hasToken) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    hasToken = false;
                }
            } else {
                cur.append(c);
                hasToken = true;
            }
        }
        if (hasToken) {
            out.add(cur.toString());
        }
        return out;
    }
}
