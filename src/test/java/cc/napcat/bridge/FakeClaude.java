package cc.napcat.bridge;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * 测试用的假 Claude Code：从 stdin 读 prompt，输出和 `claude -p --output-format json` 同形状的 JSON。
 * 用法（作为 claude.bin 的命令前缀）：java -cp <test-classes> cc.napcat.bridge.FakeClaude --fake-log <文件>
 * 另外支持 --help：打印一份模拟的帮助文本（含 --permission-prompts / --permission-mode），
 * 供 ClaudeRunner 启动时的参数探测使用，探测调用不写 fake-log。
 */
public final class FakeClaude {

    public static void main(String[] args) throws Exception {
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        List<String> argv = Arrays.asList(args);
        if (argv.contains("--help")) {
            out.println("Usage: claude [options] [command] [prompt]");
            out.println("Options:");
            out.println("  --permission-mode <mode>       Permission mode for the session");
            out.println("  --permission-prompts <mode>    Permission prompts mode for the session");
            return;
        }
        String prompt = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);

        String logPath = optionValue(argv, "--fake-log");
        if (logPath != null) {
            String line = "{\"argv\":" + jsonArray(argv) + ",\"prompt\":" + jsonString(prompt) + "}\n";
            Files.writeString(Path.of(logPath), line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        }

        String resume = optionValue(argv, "--resume");
        if ("bad-sid-0000".equals(resume)) {
            System.err.println("No conversation found with session ID: bad-sid-0000");
            System.exit(1);
        }

        String[] lines = prompt.split("\\R");
        String last = lines.length > 0 ? lines[lines.length - 1].strip() : "";
        if (last.startsWith("FAIL")) {
            out.println("{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":true,\"result\":\"boom\"}");
            return;
        }

        String sid = resume != null ? resume : UUID.randomUUID().toString();
        String result = "ECHO[" + last + "]";
        out.println("{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":" + jsonString(result)
                + ",\"session_id\":" + jsonString(sid) + ",\"total_cost_usd\":0.001}");
    }

    private static String optionValue(List<String> argv, String name) {
        int i = argv.indexOf(name);
        return (i >= 0 && i + 1 < argv.size()) ? argv.get(i + 1) : null;
    }

    static String jsonString(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    static String jsonArray(List<String> xs) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < xs.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(jsonString(xs.get(i)));
        }
        return sb.append(']').toString();
    }
}
