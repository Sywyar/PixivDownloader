package top.sywyar.pixivdownload.download.state;

import io.swagger.v3.oas.annotations.media.Schema;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import top.sywyar.pixivdownload.plugin.api.storage.EnvironmentFileContribution;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** 保留旧工作台队列，只有持有当前快照指纹的请求可以移除条目。 */
public final class LegacyQueue {
    private static final tools.jackson.databind.ObjectWriter CANONICAL = BatchStateTransfer.JSON.writer()
            .with(tools.jackson.databind.cfg.JsonNodeFeature.WRITE_PROPERTIES_SORTED);
    private static final List<String> EXECUTION = List.of("taskId", "taskPhase", "taskMissing", "taskObserved",
            "recoveryState", "liveStatus", "cancelWorkKey", "startTime", "endTime", "statusMessageKey",
            "lastMessage", "lastMessageParts", "ugoiraProgress", "imageProgress");
    public record Key(@Schema(minLength = 1, requiredMode = Schema.RequiredMode.REQUIRED) String kind,
                      @Schema(minLength = 1, requiredMode = Schema.RequiredMode.REQUIRED) String id) {}
    public record Page(int total, String fingerprint, @Schema(implementation = Map[].class) List<ObjectNode> items) {}
    public record Snapshot(int total, String fingerprint) {}
    public record Removal(@Schema(pattern = "^[0-9a-f]{64}$", requiredMode = Schema.RequiredMode.REQUIRED) String fingerprint,
                          @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Key> keys) {}
    public static final class Changed extends RuntimeException {}

    private final LinkedHashMap<Key, ObjectNode> items = new LinkedHashMap<>();

    public static JsonNode parseState(String state) { return BatchStateTransfer.JSON.readTree(state); }

    public static LegacyQueue read(Path file) throws IOException {
        var result = new LegacyQueue();
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            result.merge(BatchStateTransfer.JSON.readTree(input));
        } catch (NoSuchFileException missing) {
            return result;
        } catch (JacksonException invalid) {
            throw new IOException("Invalid legacy queue", invalid);
        }
        return result;
    }

    public int merge(JsonNode node) throws IOException {
        try {
            if (node != null && node.isString()) node = BatchStateTransfer.JSON.readTree(node.stringValue());
            if (node != null && node.isObject()) node = node.get("queue");
            if (node == null || !node.isArray()) throw new IOException("Invalid legacy queue");
            int before = items.size();
            for (var entry : node) {
                if (!(entry instanceof ObjectNode item)) throw new IOException("Invalid legacy queue entry");
                if (item.path("taskObserved").asBoolean(false)) continue;
                var id = item.get("id");
                var kind = item.get("kind");
                if (id == null || !(id.isString() || id.isIntegralNumber()) || id.asString().isBlank()
                        || kind != null && !kind.isString()) throw new IOException("Invalid legacy queue identity");
                var key = new Key(kind == null || kind.stringValue().isBlank() ? "illust" : kind.stringValue(), id.asString());
                if (items.containsKey(key)) continue;
                var clean = item.deepCopy();
                clean.remove(EXECUTION);
                clean.put("kind", key.kind()).put("id", key.id());
                items.put(key, clean);
            }
            return items.size() - before;
        } catch (JacksonException invalid) {
            throw new IOException("Invalid legacy queue", invalid);
        }
    }

    JsonNode array() { return BatchStateTransfer.JSON.valueToTree(items.values()); }

    private String fingerprint() {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var out = new java.security.DigestOutputStream(OutputStream.nullOutputStream(), digest)) {
                CANONICAL.writeValue(out, items.values());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException | IOException impossible) { throw new IllegalStateException(impossible); }
    }

    public Page page(int offset, int limit) {
        return new Page(items.size(), fingerprint(), items.values().stream().skip(offset).limit(limit).toList());
    }

    public Snapshot remove(String expected, List<Key> keys, Path file) throws IOException {
        if (!fingerprint().equals(expected)) throw new Changed();
        if (keys == null) items.clear();
        else keys.forEach(items::remove);
        save(file);
        return new Snapshot(items.size(), fingerprint());
    }

    public void save(Path target) throws IOException {
        if (items.isEmpty()) { Files.deleteIfExists(target); return; }
        var temporary = Files.createTempFile(target.getParent(), "legacy-queue-", ".tmp");
        try {
            try (var out = Files.newOutputStream(temporary)) { CANONICAL.writeValue(out, items.values()); }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }

    public int size() { return items.size(); }

    /** 独立迁移文件也随环境归档往返。导入时目标端已保留的条目优先。 */
    public static final class Transfer implements EnvironmentFileContribution {
        @Override public Definition definition() {
            return new Definition("legacy-queue", Root.STATE, "", "legacy-queue\\.json", 1, Kind.STATE, 1, BatchStateTransfer.MAX_BYTES, false);
        }

        @Override public void copy(String name, InputStream source, InputStream existing, OutputStream output,
                                   boolean includeCredentials) throws IOException {
            var queue = new LegacyQueue();
            if (existing != null) queue.merge(BatchStateTransfer.readBounded(existing));
            queue.merge(BatchStateTransfer.readBounded(source));
            output.write(CANONICAL.writeValueAsBytes(queue.items.values()));
        }
    }
}
