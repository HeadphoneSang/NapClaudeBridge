package cc.napcat.bridge.core;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 每个 QQ 私聊 / 群对应一个 Claude Code 会话，持久化到 data/sessions.json。
 * 文件结构：{ "private:12345": { "session_id": "...", "updated": "2026-12-25 10:00:00" } }
 */
public final class SessionStore {

    private static final Logger LOG = Logger.getLogger("bridge");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final TypeReference<LinkedHashMap<String, Map<String, String>>> TYPE =
            new TypeReference<>() {
            };

    private final Path path;
    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private final Map<String, Map<String, String>> data = new LinkedHashMap<>();

    public SessionStore(Path path) {
        this.path = path;
        try {
            if (Files.isRegularFile(path)) {
                Map<String, Map<String, String>> loaded = mapper.readValue(path.toFile(), TYPE);
                if (loaded != null) {
                    data.putAll(loaded);
                }
            }
        } catch (Exception e) {
            LOG.log(Level.WARNING, "读取会话文件 " + path + " 失败，将忽略旧会话：" + e.getMessage());
        }
    }

    public synchronized String get(String key) {
        Map<String, String> entry = data.get(key);
        if (entry == null) {
            return null;
        }
        String sid = entry.get("session_id");
        return sid == null || sid.isEmpty() ? null : sid;
    }

    public synchronized void set(String key, String sessionId) {
        Map<String, String> entry = new LinkedHashMap<>();
        entry.put("session_id", sessionId);
        entry.put("updated", LocalDateTime.now().format(TS));
        data.put(key, entry);
        saveLocked();
    }

    public synchronized void reset(String key) {
        if (data.remove(key) != null) {
            saveLocked();
        }
    }

    private void saveLocked() {
        try {
            Path parent = path.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = path.resolveSibling(path.getFileName().toString() + ".tmp");
            Files.writeString(tmp, mapper.writeValueAsString(data), StandardCharsets.UTF_8);
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            LOG.log(Level.WARNING, "保存会话文件 " + path + " 失败：" + e.getMessage());
        }
    }
}
