package cc.napcat.bridge;

import cc.napcat.bridge.claude.ClaudeRunner;
import cc.napcat.bridge.config.Config;
import cc.napcat.bridge.core.Dispatcher;
import cc.napcat.bridge.core.SessionStore;
import cc.napcat.bridge.core.WebhookServer;
import cc.napcat.bridge.messenger.HttpMessenger;
import cc.napcat.bridge.messenger.WebSocketMessenger;
import cc.napcat.bridge.util.RotatingFileHandler;

import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.logging.*;

/**
 * 程序入口。
 *
 * 用法：
 *   java -jar target/cc-napcat.jar                     默认读同目录 config.properties
 *   java -jar target/cc-napcat.jar --config other.properties
 */
public final class Main {

    private static final Logger LOG = Logger.getLogger("bridge");

    private Main() {
    }

    public static void main(String[] args) {
        int code = run(args);
        if (code != 0) {
            System.exit(code);
        }
    }

    static int run(String[] args) {
        Path configPath = Path.of("config.properties");
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ((a.equals("--config") || a.equals("-c")) && i + 1 < args.length) {
                configPath = Path.of(args[++i]);
            } else if (a.equals("--help") || a.equals("-h")) {
                PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
                out.println("用法: java -jar cc-napcat.jar [--config <配置文件路径>]");
                out.println("默认读取当前目录下的 config.properties");
                return 0;
            }
        }

        Config cfg;
        try {
            cfg = Config.load(configPath);
        } catch (Config.ConfigException e) {
            PrintStream err = new PrintStream(System.err, true, StandardCharsets.UTF_8);
            err.println("配置错误：" + e.getMessage());
            return 2;
        }

        setupLogging(cfg);
        LOG.info("cc-napcat 启动：mode=" + cfg.mode + "，Claude 工作目录=" + cfg.claudeCwd);
        if (!Files.isDirectory(cfg.claudeCwd)) {
            LOG.warning("[claude] cwd 目录不存在：" + cfg.claudeCwd + "（Claude Code 可能会启动失败）");
        }
        if (cfg.allowedUsers.isEmpty()) {
            LOG.warning("allowed_users 为空：所有私聊都会被忽略。先用 QQ 给机器人发一条消息，从日志里复制 user_id 填入 config.properties。");
        }
        if (cfg.allowedGroups.isEmpty()) {
            LOG.info("allowed_groups 为空：所有群消息都会被忽略（只做私聊可以不管）。");
        }

        SessionStore sessions = new SessionStore(cfg.sessionsFile);
        ClaudeRunner runner = new ClaudeRunner(cfg);

        if (cfg.mode.equals("http")) {
            HttpMessenger messenger = new HttpMessenger(cfg.napcatApiUrl, cfg.napcatToken);
            Dispatcher dispatcher = new Dispatcher(cfg, runner, messenger, sessions);
            WebhookServer server;
            try {
                server = new WebhookServer(cfg, dispatcher);
                server.start();
            } catch (IOException e) {
                messenger.close();
                LOG.severe("无法监听 " + cfg.httpHost + ":" + cfg.httpPort + "：" + e.getMessage()
                        + "（端口被占用？改 config.properties 的 bridge.http.port）");
                return 1;
            }
            LOG.info("HTTP 上报服务已监听 http://" + cfg.httpHost + ":" + server.port() + cfg.httpPath
                    + "（NapCat「HTTP客户端」的 URL 填这个），回复 API：" + cfg.napcatApiUrl);
            Runnable shutdown = () -> {
                server.stop();
                messenger.close();
            };
            Runtime.getRuntime().addShutdownHook(new Thread(shutdown));
            try {
                server.awaitClose();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                shutdown.run();
            }
            return 0;
        }

        // mode == "ws"
        WebSocketMessenger ws = new WebSocketMessenger(cfg.wsUrl, cfg.wsToken);
        Dispatcher dispatcher = new Dispatcher(cfg, runner, ws, sessions);
        Runtime.getRuntime().addShutdownHook(new Thread(ws::close));
        ws.runForever(dispatcher::submit);
        return 0;
    }

    static void setupLogging(Config cfg) {
        Logger root = Logger.getLogger("");
        root.setLevel(Level.INFO);
        for (Handler h : root.getHandlers()) {
            root.removeHandler(h);
            try {
                h.close();
            } catch (Exception ignored) {
            }
        }
        Formatter formatter = new BridgeFormatter();
        ConsoleHandler console = new ConsoleHandler();
        console.setFormatter(formatter);
        root.addHandler(console);

        if (cfg.logFile != null && !cfg.logFile.toString().isEmpty()) {
            try {
                root.addHandler(new RotatingFileHandler(cfg.logFile, 5L * 1024 * 1024, 3, formatter));
            } catch (Exception e) {
                LOG.warning("无法写入日志文件 " + cfg.logFile + "：" + e.getMessage());
            }
        }
        Logger.getLogger("org.java_websocket").setLevel(Level.WARNING);
    }

    private static final class BridgeFormatter extends Formatter {
        private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                .withZone(ZoneId.systemDefault());

        @Override
        public String format(LogRecord r) {
            StringBuilder sb = new StringBuilder();
            sb.append(TS.format(Instant.ofEpochMilli(r.getMillis())))
                    .append(" [").append(r.getLevel().getName()).append("] ")
                    .append(r.getLoggerName()).append(": ")
                    .append(formatMessage(r))
                    .append(System.lineSeparator());
            if (r.getThrown() != null) {
                StringWriter sw = new StringWriter();
                r.getThrown().printStackTrace(new PrintWriter(sw));
                sb.append(sw);
            }
            return sb.toString();
        }
    }
}
