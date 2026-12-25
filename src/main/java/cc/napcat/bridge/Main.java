package cc.napcat.bridge;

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
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.ConsoleHandler;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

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
            } catch (IOException e) {
                LOG.severe("无法监听 " + cfg.httpHost + ":" + cfg.httpPort + "：" + e.getMessage()
                        + "（端口被占用？改 config.properties 的 bridge.http.port）");
                return 1;
            }
            server.start();
            LOG.info("HTTP 上报服务已监听 http://" + cfg.httpHost + ":" + server.port() + cfg.httpPath
                    + "（NapCat「HTTP客户端」的 URL 填这个），回复 API：" + cfg.napcatApiUrl);
            // HttpServer 的线程都是守护线程，这里挡住主线程直到进程被终止（Ctrl+C）
            Object forever = new Object();
            synchronized (forever) {
                try {
                    forever.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return 0;
        }

        // mode == "ws"
        AtomicReference<Dispatcher> holder = new AtomicReference<>();
        WebSocketMessenger ws = new WebSocketMessenger(cfg.wsUrl, cfg.wsToken, event -> {
            Dispatcher dispatcher = holder.get();
            if (dispatcher != null) {
                dispatcher.submit(event);
            }
        });
        holder.set(new Dispatcher(cfg, runner, ws, sessions));
        ws.runForever();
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
