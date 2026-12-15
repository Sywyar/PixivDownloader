package top.sywyar.pixivdownload.download.state;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import top.sywyar.pixivdownload.plugin.api.storage.EnvironmentFileContribution;

import java.io.*;
import java.util.List;

/** 迁移工作台保存的偏好与显式选择的凭据。 */
public final class BatchStateTransfer implements EnvironmentFileContribution {
    static final int MAX_BYTES = 8 * 1024 * 1024;
    static final ObjectMapper JSON = JsonMapper.builderWithJackson2Defaults()
            .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();
    private static final List<String> PREFERENCES = List.of("pixiv_mode", "pixiv_search_filters",
            "pixiv_search_blur_r18", "pixiv_search_submode", "pixiv_user_input", "pixiv_batch_user_data_source");

    @Override public Definition definition() {
        return new Definition("workbench", Root.STATE, "", "batch_state\\.json", 1, Kind.STATE, 1, MAX_BYTES, false);
    }

    @Override public void copy(String name, InputStream source, InputStream existing, OutputStream output,
                               boolean includeCredentials) throws IOException {
        byte[] bytes = source.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw new IOException("transfer.file-limit");
        try {
            ObjectNode saved = object(JSON.readTree(bytes));
            ObjectNode result = JSON.createObjectNode();
            if (existing != null) {
                byte[] current = existing.readNBytes(MAX_BYTES + 1);
                try {
                    if (current.length > MAX_BYTES) throw new IOException("transfer.file-limit");
                    result = object(JSON.readTree(current));
                } finally { java.util.Arrays.fill(current, (byte) 0); }
            }
            for (String key : PREFERENCES) if (saved.has(key)) result.set(key, saved.get(key));
            for (String key : saved.propertyNames()) {
                if (key.startsWith("pixiv_batch_user_input:") && saved.get(key).isTextual()) result.set(key, saved.get(key));
            }
            if (includeCredentials) for (String key : List.of("pixiv_cookie", "pixiv_cookie_fmt"))
                if (saved.has(key)) result.set(key, saved.get(key));
            ObjectNode settings = saved.has("pixiv_batch_settings") ? storedObject(saved.get("pixiv_batch_settings")) : JSON.createObjectNode();
            settings.put("autoStartOnEnqueue", false);
            settings.remove("collectionId");
            result.put("pixiv_batch_settings", JSON.writeValueAsString(settings));
            if (saved.has("pixiv_batch_queue") || result.has("pixiv_batch_queue")) {
                var queue = new LegacyQueue();
                if (result.has("pixiv_batch_queue")) queue.merge(result.get("pixiv_batch_queue"));
                if (saved.has("pixiv_batch_queue")) queue.merge(saved.get("pixiv_batch_queue"));
                result.set("pixiv_batch_queue", queue.array());
            }
            output.write(JSON.writeValueAsBytes(result));
        } catch (JacksonException invalid) {
            throw new IOException("transfer.file-invalid", invalid);
        } finally { java.util.Arrays.fill(bytes, (byte) 0); }
    }

    static JsonNode readBounded(InputStream input) throws IOException {
        var bytes = input.readNBytes(MAX_BYTES + 1);
        try {
            if (bytes.length > MAX_BYTES) throw new IOException("transfer.file-limit");
            return JSON.readTree(bytes);
        } catch (JacksonException invalid) {
            throw new IOException("transfer.file-invalid", invalid);
        } finally { java.util.Arrays.fill(bytes, (byte) 0); }
    }

    private static ObjectNode storedObject(JsonNode node) throws IOException {
        return object(node.isString() ? JSON.readTree(node.stringValue()) : node);
    }
    private static ObjectNode object(JsonNode node) throws IOException {
        if (!(node instanceof ObjectNode object)) throw new IOException("transfer.file-invalid");
        return object;
    }
}
