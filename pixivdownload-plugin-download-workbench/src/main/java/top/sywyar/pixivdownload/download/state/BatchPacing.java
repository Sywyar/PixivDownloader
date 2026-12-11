package top.sywyar.pixivdownload.download.state;

import io.swagger.v3.oas.annotations.media.Schema;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import top.sywyar.pixivdownload.plugin.api.contract.InputFieldException;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** 下载插件持有的手动包等待时间。已持久化的快照供执行线程无锁读取。 */
public final class BatchPacing {
    public static final int BODY_LIMIT = 16 * 1024;
    public record Values(@Schema(minimum = "0", maximum = "2147483647") int imageDelayMs,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.ALWAYS)
                         @Schema(types = {"integer", "null"}, minimum = "0", maximum = "2147483647") Integer pageDelayMs) {}

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BatchPacing.class);
    private final Path file;
    private volatile Values current = new Values(0, null);

    public BatchPacing(Path file) throws IOException {
        this.file = file;
        try (var input = Files.newInputStream(file)) {
            byte[] bytes = input.readNBytes(BODY_LIMIT + 1);
            if (bytes.length > BODY_LIMIT) throw new IOException("Pacing file exceeds size limit");
            current = updated(JsonMapper.shared().readTree(bytes));
        } catch (NoSuchFileException missing) {
            // A fresh installation uses the in-memory defaults until the first change.
        }
    }

    public Values current() { return current; }

    public synchronized void update(JsonNode changes) throws IOException {
        Values next = updated(changes);
        if (next.equals(current)) return;
        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), "pacing-", ".tmp");
        try {
            Files.write(temporary, JsonMapper.shared().writeValueAsBytes(next));
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            current = next;
            LOG.info("Updated manual packet pacing imageDelayMs={} pageDelayMs={}", next.imageDelayMs(), next.pageDelayMs());
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private Values updated(JsonNode changes) {
        if (changes == null || !changes.isObject()) throw new InputFieldException("", "type");
        if (changes.isEmpty()) throw new InputFieldException("", "required");
        int image = current.imageDelayMs();
        Integer page = current.pageDelayMs();
        for (var field : changes.properties()) {
            String name = field.getKey();
            var value = field.getValue();
            switch (name) {
                case "imageDelayMs" -> image = delay(name, value);
                case "pageDelayMs" -> page = value.isNull() ? null : delay(name, value);
                default -> throw new InputFieldException("/" + name.replace("~", "~0").replace("/", "~1"), "unknown_field");
            }
        }
        return new Values(image, page);
    }

    private static int delay(String name, JsonNode value) {
        if (!value.isIntegralNumber()) throw new InputFieldException("/" + name, "type");
        if (!value.canConvertToInt() || value.intValue() < 0) throw new InputFieldException("/" + name, "out_of_range");
        return value.intValue();
    }
}
