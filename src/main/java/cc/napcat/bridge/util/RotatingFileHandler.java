package cc.napcat.bridge.util;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.LogRecord;

/**
 * 按大小轮转的 UTF-8 文件日志：写 logs/bridge.log，超过上限后轮转为 bridge.log.1、bridge.log.2 …
 * （java.util.logging 自带的 FileHandler 会写成 bridge.log.0 并留下 .lck 文件，不太直观，所以自己写一个。）
 */
public final class RotatingFileHandler extends Handler {

    private final Path file;
    private final long maxBytes;
    private final int backups;
    private OutputStream out;
    private long size;

    public RotatingFileHandler(Path file, long maxBytes, int backups, Formatter formatter) throws IOException {
        this.file = file;
        this.maxBytes = maxBytes;
        this.backups = Math.max(0, backups);
        setFormatter(formatter);
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        openLocked();
    }

    private void openLocked() throws IOException {
        out = new FileOutputStream(file.toFile(), true);
        size = Files.exists(file) ? Files.size(file) : 0L;
    }

    private Path sibling(int index) {
        return file.resolveSibling(file.getFileName().toString() + "." + index);
    }

    private void rotateLocked() throws IOException {
        if (out != null) {
            out.close();
            out = null;
        }
        if (backups <= 0) {
            Files.deleteIfExists(file);
        } else {
            Files.deleteIfExists(sibling(backups));
            for (int i = backups - 1; i >= 1; i--) {
                Path src = sibling(i);
                if (Files.exists(src)) {
                    Files.move(src, sibling(i + 1), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            if (Files.exists(file)) {
                Files.move(file, sibling(1), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        openLocked();
    }

    @Override
    public synchronized void publish(LogRecord record) {
        if (!isLoggable(record)) {
            return;
        }
        try {
            String msg = getFormatter().format(record);
            byte[] bytes = msg.getBytes(StandardCharsets.UTF_8);
            if (size > 0 && size + bytes.length > maxBytes) {
                rotateLocked();
            }
            if (out == null) {
                openLocked();
            }
            out.write(bytes);
            out.flush();
            size += bytes.length;
        } catch (IOException e) {
            System.err.println("写日志文件 " + file + " 失败：" + e.getMessage());
        }
    }

    @Override
    public synchronized void flush() {
        try {
            if (out != null) {
                out.flush();
            }
        } catch (IOException ignored) {
        }
    }

    @Override
    public synchronized void close() {
        try {
            if (out != null) {
                out.close();
                out = null;
            }
        } catch (IOException ignored) {
        }
    }
}
