package top.sywyar.pixivdownload.config.credential;

import top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Service;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.function.Consumer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** 核心采集凭据库；持久化复用安装密钥和 core owner 的加密存储。 */
@Service
public final class AcquisitionCredentialLibrary {
    public static final String KEY = "core.acquisition-library";
    /** 默认条目 ID 单独存放，库文档结构与既有版本一致。 */
    public static final String DEFAULT_KEY = "core.acquisition-default";
    // 空白值会被凭据存储删除，因此用不属于 ID 字符范围的值记录已清除的设置。
    private static final String NO_DEFAULT = "_none";
    private static final Logger LOG = LoggerFactory.getLogger(AcquisitionCredentialLibrary.class);
    public static final int MAX_BYTES = 256 * 1024;
    private static final JsonMapper JSON = JsonMapper.builderWithJackson2Defaults()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final PluginCredentialStore store;

    public AcquisitionCredentialLibrary(PluginCredentialStore store) { this.store = store; }
    public record Entry(String id, String name, boolean enabled, @HttpApiNullable String secret) {
        @Override public String toString() { return "Entry[redacted]"; }
    }
    public record View(String id, String name, boolean enabled) {}
    public record Snapshot(String revision, List<View> entries, @HttpApiNullable String defaultId, boolean defaultInitialized) {}
    /** 省略时保留已保存的选择，首次添加时设为默认。空字符串持久清除默认。 */
    public record Update(String revision, List<Entry> entries, @HttpApiNullable String defaultId) {
        public Update(String revision, List<Entry> entries) { this(revision, entries, null); }
        @Override public String toString() { return "Update[redacted]"; }
    }
    public record Document(int schemaVersion, List<Entry> entries) {
        @Override public String toString() { return "Document[redacted]"; }
    }
    private record Stored(Document document, String defaultSetting) {
        String defaultId() { return listed(document, defaultSetting) ? defaultSetting : null; }
        @Override public String toString() { return "Stored[redacted]"; }
    }

    public Snapshot read() throws IOException {
        return snapshot(load());
    }

    /** 首选顺序归其界面 owner。宿主只消费已保存的首选 ID。 */
    @Bean("initializeAcquisitionDefault")
    Consumer<String> initializeAcquisitionDefault() {
        return preferred -> {
            try { migrateDefault(preferred); }
            catch (IOException failure) { throw new UncheckedIOException(failure); }
        };
    }

    void migrateDefault(String preferred) throws IOException {
        store.withOwnerLocks(List.of("core"), () -> {
            Stored stored = load();
            if (stored.defaultSetting() != null || stored.document().entries().isEmpty()) return;
            boolean available = stored.document().entries().stream()
                    .anyMatch(entry -> entry.enabled() && entry.id().equals(preferred));
            store.update("core", Map.of(DEFAULT_KEY, available ? preferred : NO_DEFAULT));
            LOG.info("Initialized API acquisition default from saved preference: defaultSet={}", available);
        });
    }

    public Snapshot save(Update update) throws IOException {
        if (update == null || update.entries() == null || update.entries().size() > AcquisitionCredentials.MAX_CANDIDATES)
            throw new IllegalArgumentException("Invalid credential library");
        var result = new java.util.concurrent.atomic.AtomicReference<Snapshot>();
        store.withOwnerLocks(List.of("core"), () -> {
            Stored stored = load();
            Document old = stored.document();
            if (!snapshot(stored).revision().equals(update.revision())) throw new Conflict();
            List<Entry> entries = new ArrayList<>();
            Set<String> ids = new HashSet<>();
            for (Entry input : update.entries()) {
                if (input == null || input.id() == null || !input.id().matches("[a-zA-Z0-9-]{1,64}")
                        || !ids.add(input.id()) || input.name() == null || input.name().isBlank() || input.name().length() > 80)
                    throw new IllegalArgumentException("Invalid credential library");
                String secret = input.secret();
                if (secret == null || secret.isBlank()) secret = old.entries().stream()
                        .filter(entry -> entry.id().equals(input.id())).findFirst().map(Entry::secret).orElse(null);
                new AcquisitionCredentials(Collections.singletonList(secret));
                entries.add(new Entry(input.id(), input.name().strip(), input.enabled(), secret.strip()));
            }
            Document document = new Document(1, List.copyOf(entries));
            Stored next = new Stored(document, nextDefault(document, update.defaultId(), stored));
            String encoded = JSON.writeValueAsString(document);
            if (encoded.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES)
                throw new IllegalArgumentException("Credential library exceeds limit");
            store.update("core", Map.of(KEY, encoded, DEFAULT_KEY, Objects.toString(next.defaultSetting(), "")));
            Stored verified = load();
            if (!verified.equals(next)) throw new IOException("Credential library verification failed");
            result.set(snapshot(verified));
        });
        return result.get();
    }

    /** 只在已鉴权的请求中解析；顺序属于调用方，不能退回库中的其它条目。 */
    public AcquisitionCredentials resolve(List<String> ids) throws IOException {
        if (ids == null || ids.isEmpty() || ids.size() > AcquisitionCredentials.MAX_CANDIDATES
                || new HashSet<>(ids).size() != ids.size()
                || ids.stream().anyMatch(id -> id == null || !id.matches("[a-zA-Z0-9-]{1,64}"))) throw new IllegalArgumentException("Invalid credential selection");
        return resolve(load().document(), ids);
    }

    private static AcquisitionCredentials resolve(Document document, List<String> ids) {
        List<String> values = new ArrayList<>();
        for (String id : ids) values.add(document.entries().stream()
                .filter(entry -> entry.enabled() && entry.id().equals(id)).findFirst()
                .orElseThrow(() -> new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException(0)).secret());
        return new AcquisitionCredentials(values);
    }

    /**
     * 调用方未指定凭据时仅使用保存的 API 默认条目。该条目停用时报告不可用。
     */
    public Optional<AcquisitionCredentials> resolveDefault() throws IOException {
        return defaultSelection().map(Selection::credentials);
    }

    public record Selection(String id, AcquisitionCredentials credentials) {
        @Override public String toString() { return "Selection[redacted]"; }
    }

    public List<Selection> enabledSelections() throws IOException {
        return load().document().entries().stream().filter(Entry::enabled)
                .map(entry -> new Selection(entry.id(), new AcquisitionCredentials(List.of(entry.secret())))).toList();
    }

    public Optional<Selection> defaultSelection() throws IOException {
        Stored stored = load();
        String id = stored.defaultId();
        return id == null ? Optional.empty() : Optional.of(new Selection(id, resolve(stored.document(), List.of(id))));
    }

    private static boolean listed(Document document, String id) {
        return document.entries().stream().anyMatch(entry -> entry.id().equals(id));
    }

    private static String nextDefault(Document document, String requested, Stored stored) {
        if (requested == null) {
            if (stored.defaultSetting() != null)
                return listed(document, stored.defaultId()) ? stored.defaultId() : NO_DEFAULT;
            if (stored.document().entries().isEmpty() && !document.entries().isEmpty()) {
                Entry first = document.entries().getFirst();
                return first.enabled() ? first.id() : NO_DEFAULT;
            }
            return null;
        }
        if (requested.isEmpty()) return NO_DEFAULT;
        if (document.entries().stream().noneMatch(entry -> entry.enabled() && entry.id().equals(requested)))
            throw new IllegalArgumentException("Invalid default credential");
        return requested;
    }

    private Stored load() throws IOException {
        Map<String, String> values = store.readAll("core");
        Document document = parse(values.get(KEY));
        return new Stored(document, values.get(DEFAULT_KEY));
    }

    private static Document parse(String raw) throws IOException {
        if (raw == null) return new Document(1, List.of());
        try {
            if (raw.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new IllegalArgumentException();
            Document document = JSON.readValue(raw, Document.class);
            if (document.schemaVersion() != 1 || document.entries() == null
                    || document.entries().size() > AcquisitionCredentials.MAX_CANDIDATES) throw new IllegalArgumentException();
            Set<String> ids = new HashSet<>();
            for (Entry entry : document.entries()) {
                if (entry == null || entry.id() == null || !entry.id().matches("[a-zA-Z0-9-]{1,64}")
                        || !ids.add(entry.id()) || entry.name() == null || entry.name().isBlank() || entry.name().length() > 80)
                    throw new IllegalArgumentException();
                new AcquisitionCredentials(Collections.singletonList(entry.secret()));
            }
            return document;
        } catch (RuntimeException invalid) { throw new IOException("Credential library is invalid"); }
    }

    private Snapshot snapshot(Stored stored) {
        try {
            String revision = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(JSON.writeValueAsBytes(stored)));
            return new Snapshot(revision, stored.document().entries().stream()
                    .map(entry -> new View(entry.id(), entry.name(), entry.enabled())).toList(), stored.defaultId(), stored.defaultSetting() != null);
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    public static Update parse(byte[] input) {
        if (input.length > MAX_BYTES) throw new IllegalArgumentException("Credential library exceeds limit");
        return JSON.readValue(input, Update.class);
    }
    public static final class Conflict extends RuntimeException {}
}
