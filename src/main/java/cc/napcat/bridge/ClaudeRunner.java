package cc.napcat.bridge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 调用本机的 Claude Code CLI（无头/打印模式）：
 *   claude -p --output-format json [--permission-prompts none | --permission-mode <mode>] [--resume <会话id>] ...
 * prompt 走 stdin（UTF-8），回复从 stdout 的 JSON 里取 result / session_id。
 *
 * 权限参数在不同 claude 版本里名称不同：新版是 --permission-prompts，旧版（如 2.1.x）只有 --permission-mode。
 * 构造时跑一次 claude --help 探测本机支持哪些，只传受支持的，避免 unknown option。
 */
public final class ClaudeRunner {

    private static final Logger LOG = Logger.getLogger("bridge");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Claude Code 用这些环境变量标记“自己正跑在另一个 Claude Code 会话里”，子进程里要清掉。 */
    private static final String[] NESTED_SESSION_ENV_VARS = {
            "CLAUDECODE",
            "CLAUDE_CODE_ENTRYPOINT",
            "CLAUDE_CODE_SESSION_ID",
            "CLAUDE_CODE_CHILD_SESSION",
            "CLAUDE_CODE_SESSION_ATTENDED",
            "CLAUDE_CODE_MESSAGING_SOCKET",
    };

    public record Result(boolean ok, String text, String sessionId, boolean resumeFailed) {
    }

    private final Config cfg;
    private final Map<String, String> env = new HashMap<>();
    /** 本机 claude CLI 支持的权限参数。 */
    private final boolean supportsPermissionPrompts;
    private final boolean supportsPermissionMode;

    public ClaudeRunner(Config cfg) {
        this.cfg = cfg;
        env.putAll(System.getenv());
        for (String key : NESTED_SESSION_ENV_VARS) {
            env.remove(key);
        }
        String help = cliHelp();
        supportsPermissionPrompts = help.contains("--permission-prompts");
        supportsPermissionMode = help.contains("--permission-mode");
        LOG.info("claude CLI 权限参数探测：--permission-prompts=" + supportsPermissionPrompts
                + "，--permission-mode=" + supportsPermissionMode);
    }

    /** 跑一次 claude --help，返回帮助文本；失败返回空串（按都不支持处理）。 */
    private String cliHelp() {
        List<String> cmd = new ArrayList<>(cfg.claudeBin);
        cmd.add("--help");
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(cfg.claudeCwd.toFile());
            pb.environment().clear();
            pb.environment().putAll(env);
            Process proc = pb.start();
            proc.getOutputStream().close();
            String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String err = new String(proc.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            proc.waitFor(10, TimeUnit.SECONDS);
            return out + "\n" + err;
        } catch (Exception e) {
            LOG.warning("无法探测 claude CLI 参数（claude --help 失败），将按 --permission-mode 处理：" + e);
            return "";
        }
    }

    List<String> buildCommand(String resumeSid) {
        List<String> cmd = new ArrayList<>(cfg.claudeBin);
        cmd.add("-p");
        cmd.add("--output-format");
        cmd.add("json");
        // 新版 claude 用 --permission-prompts none；旧版（2.1.x）没有它、只有 --permission-mode。
        // 两个参数各自按探测结果传，只传受支持的，避免 unknown option。
        if (supportsPermissionPrompts) {
            cmd.add("--permission-prompts");
            cmd.add("none");
        }
        if (supportsPermissionMode && !cfg.claudePermissionMode.isEmpty()) {
            cmd.add("--permission-mode");
            cmd.add(cfg.claudePermissionMode);
        }
        if (resumeSid != null && !resumeSid.isEmpty()) {
            cmd.add("--resume");
            cmd.add(resumeSid);
        }
        if (!cfg.claudeModel.isEmpty()) {
            cmd.add("--model");
            cmd.add(cfg.claudeModel);
        }
        if (!cfg.claudeAllowedTools.isEmpty()) {
            cmd.add("--allowedTools");
            cmd.add(String.join(",", cfg.claudeAllowedTools));
        }
        if (!cfg.claudeDisallowedTools.isEmpty()) {
            cmd.add("--disallowedTools");
            cmd.add(String.join(",", cfg.claudeDisallowedTools));
        }
        if (!cfg.claudeAppendSystemPrompt.isEmpty()) {
            cmd.add("--append-system-prompt");
            cmd.add(cfg.claudeAppendSystemPrompt);
        }
        if (cfg.claudeMaxTurns > 0) {
            cmd.add("--max-turns");
            cmd.add(Integer.toString(cfg.claudeMaxTurns));
        }
        cmd.addAll(cfg.claudeExtraArgs);
        return cmd;
    }

    public Result run(String prompt, String sessionId) {
        if (sessionId != null && !sessionId.isEmpty()) {
            Result result = invoke(prompt, sessionId);
            if (result.ok() || !result.resumeFailed()) {
                return result;
            }
            LOG.warning("会话 " + sessionId + " 无法恢复，改用新会话重试");
            Result retry = invoke(prompt, null);
            if (!retry.ok()) {
                // 新会话也失败时仍标记 resumeFailed，让上层把失效的会话 id 清掉
                return new Result(false, retry.text(), null, true);
            }
            return retry;
        }
        return invoke(prompt, null);
    }

    private Result invoke(String prompt, String resumeSid) {
        if (!Files.isDirectory(cfg.claudeCwd)) {
            return new Result(false, "[claude] cwd 工作目录不存在：" + cfg.claudeCwd, null, false);
        }
        List<String> cmd = buildCommand(resumeSid);
        LOG.info("调用 Claude Code（" + (resumeSid != null ? "续接会话 " + shortId(resumeSid) + "…" : "新会话")
                + "，prompt " + prompt.length() + " 字，cwd=" + cfg.claudeCwd + "）");
        long t0 = System.nanoTime();

        Process proc;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(cfg.claudeCwd.toFile());
            pb.environment().clear();
            pb.environment().putAll(env);
            proc = pb.start();
        } catch (IOException e) {
            return new Result(false, "无法启动 Claude Code：" + e.getMessage()
                    + "（检查 config.properties 的 claude.bin，claude 是否在 PATH 里或填完整路径）", null, false);
        }

        // prompt 写 stdin
        try (OutputStream stdin = proc.getOutputStream()) {
            stdin.write(prompt.getBytes(StandardCharsets.UTF_8));
            stdin.flush();
        } catch (IOException ignored) {
            // 子进程可能提前退出导致 broken pipe，继续读输出找原因
        }

        // 并发读 stdout / stderr，避免管道写满导致子进程阻塞
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Thread tOut = Thread.ofVirtual().start(() -> copy(proc.getInputStream(), outBuf));
        Thread tErr = Thread.ofVirtual().start(() -> copy(proc.getErrorStream(), errBuf));

        boolean finished;
        try {
            finished = proc.waitFor(cfg.claudeTimeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            proc.destroyForcibly();
            return new Result(false, "等待 Claude Code 时被中断", null, false);
        }
        if (!finished) {
            proc.destroyForcibly();
            try {
                proc.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            joinQuietly(tOut);
            joinQuietly(tErr);
            return new Result(false, "Claude Code 处理超时（超过 " + cfg.claudeTimeoutSeconds + " 秒），已终止。", null, false);
        }
        joinQuietly(tOut);
        joinQuietly(tErr);

        int rc = proc.exitValue();
        String stdout = outBuf.toString(StandardCharsets.UTF_8);
        String stderr = errBuf.toString(StandardCharsets.UTF_8);
        double elapsed = (System.nanoTime() - t0) / 1e9;
        JsonNode data = parseClaudeJson(stdout);

        if (rc == 0 && data != null && !data.path("is_error").asBoolean(false)) {
            String sid = data.path("session_id").asText("");
            if (sid.isEmpty() && resumeSid != null) {
                sid = resumeSid;
            }
            String text = data.path("result").isTextual() ? data.path("result").asText() : "";
            if (text.isBlank()) {
                text = "（Claude 没有返回文字内容）";
            }
            JsonNode cost = data.get("total_cost_usd");
            LOG.info(String.format(Locale.ROOT, "Claude 回复完成：%d 字，用时 %.1fs，费用 $%s，会话 %s",
                    text.length(), elapsed, cost == null || cost.isNull() ? "?" : cost.asText(), shortId(sid)));
            return new Result(true, text.strip(), sid.isEmpty() ? null : sid, false);
        }

        // 失败：尽量从 JSON 或 stderr 里拿原因
        String errText = "";
        if (data != null) {
            JsonNode r = data.get("result");
            if (r == null || r.isNull()) {
                r = data.get("error");
            }
            if (r != null && !r.isNull()) {
                errText = r.isTextual() ? r.asText() : r.toString();
            }
            errText = errText.strip();
        }
        if (errText.isEmpty()) {
            errText = stderr.strip();
        }
        if (errText.isEmpty()) {
            errText = stdout.strip();
        }
        if (errText.isEmpty()) {
            errText = "exit code " + rc;
        }
        errText = truncate(errText, 1000);
        String lowered = errText.toLowerCase(Locale.ROOT);
        boolean resumeFailed = resumeSid != null && rc != 0
                && (lowered.contains("no conversation found") || lowered.contains("session id"));
        LOG.warning(String.format(Locale.ROOT, "Claude Code 调用失败（rc=%d，用时 %.1fs）：%s",
                rc, elapsed, truncate(errText, 300)));
        return new Result(false, errText, null, resumeFailed);
    }

    private static void copy(InputStream in, OutputStream out) {
        try (in) {
            in.transferTo(out);
        } catch (IOException ignored) {
        }
    }

    private static void joinQuietly(Thread t) {
        try {
            t.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static JsonNode parseClaudeJson(String stdout) {
        if (stdout == null) {
            return null;
        }
        String s = stdout.strip();
        if (s.isEmpty()) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(s);
            if (node != null && node.isObject()) {
                return node;
            }
        } catch (Exception ignored) {
        }
        // 兼容 stdout 前面混入警告/日志的情况：从后往前找一行能解析的 JSON
        String[] lines = s.split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].strip();
            if (!line.startsWith("{")) {
                continue;
            }
            try {
                JsonNode node = MAPPER.readTree(line);
                if (node != null && node.isObject()) {
                    return node;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static String shortId(String sid) {
        if (sid == null || sid.isEmpty()) {
            return "?";
        }
        return sid.length() <= 8 ? sid : sid.substring(0, 8);
    }

    static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
