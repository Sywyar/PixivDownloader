package top.sywyar.pixivdownload.transfer;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import top.sywyar.pixivdownload.common.PlainFilePathGuard;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.config.credential.PluginCredentialStore;
import top.sywyar.pixivdownload.gui.config.ConfigFileEditor;
import top.sywyar.pixivdownload.gui.config.PropertiesConfigFileEditor;
import top.sywyar.pixivdownload.plugin.api.database.migration.MigrationFiles;
import top.sywyar.pixivdownload.plugin.api.gui.*;
import top.sywyar.pixivdownload.transfer.archive.TransferArchive;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.Supplier;

/** 配置按已安装 owner 的声明交换，保留目标文件中未选字段和注释。 */
final class ConfigurationTransfer {
    private static final ObjectMapper JSON = JsonMapper.builderWithJackson2Defaults()
            .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private final DesktopUiHost host;
    private final Supplier<List<DesktopUiPluginSnapshot>> plugins;
    private final PluginCredentialStore credentials;
    private final top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy requiredPlugins;

    record Key(String owner, String name) {}
    record Change(Key key, boolean sensitive, boolean path, String before, String after,
                  List<String> retiredCredentialKeys, List<String> requiredOriginKeys) {
        Change(Key key, boolean sensitive, boolean path, String before, String after, List<String> retiredCredentialKeys) {
            this(key, sensitive, path, before, after, retiredCredentialKeys, List.of());
        }
    }
    record Preview(List<Change> changes, Set<Key> unavailable, Map<String, String> baselines, Map<String, Owner> definitions,
                   Map<Key, String> archivedOrigins) {
        Preview {
            changes = List.copyOf(changes);
            unavailable = Set.copyOf(unavailable);
            baselines = Map.copyOf(baselines);
            definitions = Map.copyOf(definitions);
            archivedOrigins = Map.copyOf(archivedOrigins);
        }

        void checkSelection(Set<Key> selected, Set<Key> mappedPaths) throws IOException {
            Set<Key> pending = new LinkedHashSet<>(selected);
            for (Change change : changes) {
                Key key = change.key();
                if (!pending.remove(key)) continue;
                for (String required : change.requiredOriginKeys()) {
                    if (!selected.contains(new Key(key.owner(), required))) {
                        throw new IOException("transfer.credential-origin-mismatch");
                    }
                }
            }
            if (!pending.isEmpty() || !selected.containsAll(mappedPaths)) {
                throw new IOException("transfer.config-selection-invalid");
            }
        }
    }
    record Rendered(Map<String, Path> targets, List<FileRestoreTransaction.Replacement> replacements) {}
    private record Owner(String id, Map<String, GuiConfigFieldContribution> fields, Object identity,
                         Map<String, Set<String>> credentialScopes) {
        boolean hostOwned() { return id.equals("host"); }
        Path path(boolean secret) {
            return hostOwned() ? RuntimeFiles.peekConfigYamlPath()
                    : secret ? RuntimeFiles.peekPluginCredentialPath(id) : RuntimeFiles.peekPluginConfigPath(id);
        }
        String target(boolean secret) { return id + (secret && !hostOwned() ? "/credentials" : "/config"); }
    }

    ConfigurationTransfer(DesktopUiHost host, Supplier<List<DesktopUiPluginSnapshot>> plugins, PluginCredentialStore credentials,
                          top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy requiredPlugins) {
        this.host = host; this.plugins = plugins; this.credentials = credentials;
        this.requiredPlugins = requiredPlugins;
    }

    /** 快照来自磁盘中的已保存值，不读取界面的临时草稿。 */
    ExportSnapshot export(boolean includeCredentials) throws IOException {
        var snapshot = new ExportSnapshot();
        try { exportInto(snapshot, includeCredentials); return snapshot; }
        catch (IOException | RuntimeException failed) { snapshot.close(); throw failed; }
    }

    static final class ExportSnapshot implements AutoCloseable {
        private final List<byte[]> buffers = new ArrayList<>();
        private final List<TransferArchive.Source> sources = new ArrayList<>();
        private long remaining = MAX_BYTES;
        List<TransferArchive.Source> sources() { return List.copyOf(sources); }
        @Override public void close() { buffers.forEach(bytes -> Arrays.fill(bytes, (byte) 0)); buffers.clear(); sources.clear(); }
    }

    private void exportInto(ExportSnapshot snapshot, boolean includeCredentials) throws IOException {
        for (Owner owner : catalog().values()) {
            if (includeCredentials && !owner.credentialScopes().isEmpty()) {
                credentials.withReadLocks(Set.of(owner.id()), () -> exportOwner(snapshot, owner, true));
            } else {
                exportOwner(snapshot, owner, includeCredentials);
            }
        }
    }

    private void exportOwner(ExportSnapshot snapshot, Owner owner, boolean includeCredentials) throws IOException {
        Set<String> ordinaryKeys = new LinkedHashSet<>();
        Set<String> credentialKeys = new LinkedHashSet<>();
        owner.fields().forEach((key, field) -> (field.sensitive() ? credentialKeys : ordinaryKeys).add(key));
        Map<String, String> exportedCredentials = includeCredentials && !credentialKeys.isEmpty()
                ? read(owner, credentialKeys, true) : new LinkedHashMap<>();
        exportedCredentials.values().removeIf(String::isBlank);

        Map<String, String> ordinary = ordinaryKeys.isEmpty() ? new LinkedHashMap<>() : read(owner, ordinaryKeys, false);
        owner.credentialScopes().forEach((key, scopedCredentials) -> {
            if (Collections.disjoint(scopedCredentials, exportedCredentials.keySet())) return;
            String defaultAddress = owner.fields().get(key).defaultValue();
            if (GuiConfigCredentialOrigins.sameOrigin(defaultAddress, defaultAddress)) {
                ordinary.putIfAbsent(key, defaultAddress);
            }
        });
        for (boolean secret : new boolean[] {false, true}) {
            Map<String, String> values = secret ? exportedCredentials : ordinary;
            if (values.isEmpty()) continue;
            byte[] bytes = JSON.writeValueAsBytes(values);
            snapshot.buffers.add(bytes);
            if (bytes.length > snapshot.remaining) throw new IOException("transfer.archive-limit");
            snapshot.remaining -= bytes.length;
            var descriptor = new TransferArchive.Descriptor(owner.id(), secret
                    ? TransferArchive.Category.CREDENTIALS : TransferArchive.Category.CONFIG, "settings.json", 1);
            snapshot.sources.add(new TransferArchive.Source(descriptor, () -> new ByteArrayInputStream(bytes)));
        }
    }

    Preview preview(TransferArchive.Preview archive, TransferArchive.SelectedContents contents) throws IOException {
        Map<String, Owner> owners = catalog();
        List<Change> changes = new ArrayList<>();
        List<Change> unchangedCredentials = new ArrayList<>();
        Set<Key> affectedCredentials = new LinkedHashSet<>();
        Set<Key> unavailable = new LinkedHashSet<>();
        Map<String, String> baselines = new LinkedHashMap<>();
        Map<Key, String> archivedOrigins = new LinkedHashMap<>();
        Map<Key, String> savedOrigins = new HashMap<>();
        for (int index : indices(archive)) {
            var descriptor = archive.items().get(index).descriptor();
            Map<String, String> values = parse(contents.get(index));
            Owner owner = owners.get(descriptor.owner());
            boolean secret = descriptor.category() == TransferArchive.Category.CREDENTIALS;
            if (owner == null) {
                values.keySet().forEach(key -> unavailable.add(new Key(descriptor.owner(), key)));
                continue;
            }
            baselines.put(owner.target(secret), digest(owner.path(secret)));
            Map<String, String> existing = read(owner, owner.fields().keySet(), secret);
            if (!secret) {
                for (String address : owner.credentialScopes().keySet()) {
                    savedOrigins.put(new Key(owner.id(), address), existing.getOrDefault(address, owner.fields().get(address).defaultValue()));
                }
            }
            for (var entry : values.entrySet()) {
                Key key = new Key(owner.id(), entry.getKey());
                var field = owner.fields().get(key.name());
                if (field == null) { unavailable.add(key); continue; }
                if (field.sensitive() != secret) throw new IOException("transfer.config-category-mismatch");
                if (!secret && owner.credentialScopes().containsKey(key.name())) archivedOrigins.put(key, entry.getValue());
                if (Objects.equals(existing.get(key.name()), entry.getValue())) {
                    if (secret && !owner.hostOwned()) unchangedCredentials.add(new Change(key, true, false, "", "", List.of()));
                    continue;
                }
                var retired = secret ? List.<String>of() : List.copyOf(GuiConfigCredentialOrigins.retiredFields(
                        owner.credentialScopes(),
                        Map.of(key.name(), existing.getOrDefault(key.name(), field.defaultValue())),
                        Map.of(key.name(), entry.getValue())));
                if (!retired.isEmpty()) {
                    retired.forEach(name -> affectedCredentials.add(new Key(owner.id(), name)));
                    if (!baselines.containsKey(owner.target(true))) baselines.put(owner.target(true), digest(owner.path(true)));
                    if (!baselines.containsKey("host/config")) baselines.put("host/config", digest(RuntimeFiles.peekConfigYamlPath()));
                }
                changes.add(new Change(key, secret, isPath(field), secret ? "" : existing.getOrDefault(key.name(), ""),
                        secret ? "" : entry.getValue(), retired));
            }
        }
        unchangedCredentials.stream().filter(change -> affectedCredentials.contains(change.key())).forEach(changes::add);
        List<Change> selectable = new ArrayList<>();
        for (Change change : changes) {
            Key key = change.key();
            List<String> origins = change.sensitive() ? credentialOrigins(owners.get(key.owner()), key.name()) : List.of();
            List<String> requiredOrigins = new ArrayList<>();
            for (String field : origins) {
                Key address = new Key(key.owner(), field);
                String source = archivedOrigins.get(address);
                if (!GuiConfigCredentialOrigins.sameOrigin(source, source)) {
                    unavailable.add(key);
                    break;
                }
                if (!GuiConfigCredentialOrigins.sameOrigin(source, savedOrigins.get(address))) {
                    requiredOrigins.add(field);
                }
            }
            if (!unavailable.contains(key)) selectable.add(new Change(key, change.sensitive(), change.path(),
                    change.before(), change.after(), change.retiredCredentialKeys(), List.copyOf(requiredOrigins)));
        }
        return new Preview(selectable, unavailable, baselines, owners, archivedOrigins);
    }

    /** 确认后先在私有暂存目录编辑副本，回读成功后才交给停机恢复事务。 */
    Rendered render(TransferArchive.Preview archive, TransferArchive.SelectedContents contents, Preview expected,
                    Set<Key> selected, Map<Key, String> mappedPaths, Path staging) throws IOException {
        Preview current = preview(archive, contents);
        if (!current.equals(expected)) throw new IOException("transfer.target-changed");
        current.checkSelection(selected, mappedPaths.keySet());
        Map<Key, Change> allowed = new HashMap<>();
        current.changes().forEach(change -> allowed.put(change.key(), change));
        Map<String, Owner> owners = catalog();
        Map<String, Path> targets = new LinkedHashMap<>();
        List<FileRestoreTransaction.Replacement> replacements = new ArrayList<>();
        Map<String, Map<String, String>> selectedValues = new LinkedHashMap<>();
        Map<String, Set<String>> retirement = new LinkedHashMap<>();
        Set<String> legacyYamlKeys = new LinkedHashSet<>();
        for (Key key : selected) {
            var retired = allowed.get(key).retiredCredentialKeys();
            if (!retired.isEmpty()) {
                retirement.computeIfAbsent(key.owner(), ignored -> new LinkedHashSet<>()).addAll(retired);
                legacyYamlKeys.addAll(retired);
            }
        }
        for (int index : indices(archive)) {
            String owner = archive.items().get(index).descriptor().owner();
            Map<String, String> values = parse(contents.get(index));
            values.keySet().removeIf(key -> !selected.contains(new Key(owner, key)));
            if (!values.isEmpty()) selectedValues.computeIfAbsent(owner, ignored -> new LinkedHashMap<>()).putAll(values);
        }
        for (var mapping : mappedPaths.entrySet()) {
            Key key = mapping.getKey();
            if (!allowed.get(key).path()) throw new IOException("transfer.config-selection-invalid");
            selectedValues.get(key.owner()).put(key.name(), ConfigFileEditor.requireSafeValue(mapping.getValue()));
        }
        Set<String> guardedOwners = new LinkedHashSet<>();
        for (var entry : selectedValues.entrySet()) {
            Owner owner = owners.get(entry.getKey());
            Map<String, String> updates = entry.getValue();
            for (String credential : updates.keySet()) {
                List<String> origins = credentialOrigins(owner, credential);
                if (origins.isEmpty()) continue;
                guardedOwners.add(owner.id());
                Map<String, String> saved = read(owner, origins, false);
                for (String origin : origins) {
                    if (!GuiConfigCredentialOrigins.sameOrigin(current.archivedOrigins().get(new Key(owner.id(), origin)),
                            updates.getOrDefault(origin, saved.getOrDefault(origin, owner.fields().get(origin).defaultValue())))) {
                        throw new IOException("transfer.credential-origin-mismatch");
                    }
                }
            }
            validate(owner, updates, retirement.getOrDefault(owner.id(), Set.of()));
        }
        if (!legacyYamlKeys.isEmpty()) selectedValues.putIfAbsent("host", Map.of());
        for (var entry : selectedValues.entrySet()) {
            Owner owner = owners.get(entry.getKey());
            Map<String, String> normal = new LinkedHashMap<>(entry.getValue());
            Set<String> retired = retirement.getOrDefault(owner.id(), Set.of());
            Set<String> legacy = owner.hostOwned() ? legacyYamlKeys : retired;
            if (!owner.hostOwned()) {
                Map<String, String> secret = new LinkedHashMap<>();
                normal.entrySet().removeIf(update -> {
                    if (!owner.fields().get(update.getKey()).sensitive()) return false;
                    secret.put(update.getKey(), update.getValue());
                    return true;
                });
                if (!secret.isEmpty() || !retired.isEmpty()) {
                    byte[] envelope = credentials.prepareTransfer(owner.id(), secret, retired);
                    Path shadow = null;
                    if (envelope != null) {
                        try {
                            shadow = stage(staging, replacements.size(), null);
                            Files.write(shadow, envelope, LinkOption.NOFOLLOW_LINKS);
                        } finally { Arrays.fill(envelope, (byte) 0); }
                    }
                    targets.put(owner.target(true), owner.path(true));
                    replacements.add(new FileRestoreTransaction.Replacement(owner.target(true), shadow,
                            expected.baselines().get(owner.target(true))));
                }
            }
            // A scoped credential-only restore must still verify its address at offline commit.
            if (normal.isEmpty() && legacy.isEmpty() && !guardedOwners.contains(owner.id())) continue;
            Path destination = owner.path(false);
            String target = owner.target(false);
            String baseline = expected.baselines().get(target);
            Path shadow = null;
            if (!normal.isEmpty() || !"ABSENT".equals(baseline)) {
                boolean existed = !"ABSENT".equals(baseline);
                shadow = stage(staging, replacements.size(), existed ? destination : null);
                if (existed && !baseline.equals(digest(shadow))) throw new IOException("transfer.target-changed");
                if (owner.hostOwned()) {
                    var editor = new ConfigFileEditor(shadow);
                    if (!legacy.isEmpty()) editor.removeAll(legacy);
                    if (!normal.isEmpty()) editor.writeAll(normal);
                    verifyRendered(editor.readAll(normal.keySet()), normal, editor.readAll(legacy));
                } else {
                    var editor = new PropertiesConfigFileEditor(shadow);
                    if (!legacy.isEmpty()) editor.removeAll(legacy);
                    if (!normal.isEmpty()) editor.writeAll(normal);
                    verifyRendered(editor.readAll(normal.keySet()), normal, editor.readAll(legacy));
                }
            }
            targets.put(target, destination);
            replacements.add(new FileRestoreTransaction.Replacement(target, shadow, baseline));
        }
        for (var target : targets.entrySet()) {
            if (!digest(target.getValue()).equals(expected.baselines().get(target.getKey()))) throw new IOException("transfer.target-changed");
        }
        return new Rendered(Map.copyOf(targets), List.copyOf(replacements));
    }

    private static Path stage(Path staging, int index, Path destination) throws IOException {
        Path shadow = staging.resolve(Integer.toString(index));
        PlainFilePathGuard.requirePlainParent(shadow, false);
        Files.createFile(shadow);
        MigrationFiles.makePrivate(shadow);
        if (destination != null && Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            requireBounded(destination);
            try (var input = Files.newInputStream(destination, LinkOption.NOFOLLOW_LINKS);
                 var output = Files.newOutputStream(shadow, LinkOption.NOFOLLOW_LINKS)) { input.transferTo(output); }
        }
        return shadow;
    }

    private static void verifyRendered(Map<String, String> actual, Map<String, String> expected,
                                       Map<String, String> legacy) throws IOException {
        if (!actual.equals(expected) || !legacy.isEmpty()) throw new IOException("transfer.restore-verification-failed");
    }

    static Set<Integer> indices(TransferArchive.Preview archive) throws IOException {
        Set<Integer> indices = new LinkedHashSet<>();
        for (int i = 0; i < archive.items().size(); i++) {
            var descriptor = archive.items().get(i).descriptor();
            if (descriptor.category() != TransferArchive.Category.CONFIG && descriptor.category() != TransferArchive.Category.CREDENTIALS) continue;
            if (descriptor.category() == TransferArchive.Category.CREDENTIALS && !descriptor.path().equals("settings.json")) continue;
            if (!descriptor.path().equals("settings.json") || descriptor.schemaVersion() != 1)
                throw new IOException("transfer.config-schema-unsupported");
            indices.add(i);
        }
        return indices;
    }

    private Map<String, Owner> catalog() throws IOException {
        Map<String, Owner> owners = new LinkedHashMap<>();
        Set<String> connectionKeys = new HashSet<>();
        connectionKeys.add("database.provider");
        host.databaseSettings().ifPresent(settings -> settings.providers().forEach(provider ->
                provider.connectionFields().forEach(field -> connectionKeys.add(field.key()))));
        Map<String, GuiConfigFieldContribution> core = fields(host.coreConfigFields());
        connectionKeys.forEach(core::remove);
        for (String key : List.of("app.language", "app.theme", "app.gui-provider", "app.config-menu-expand-all")) {
            core.put(key, new GuiConfigFieldContribution(key, "interface", "transfer.title",
                    key.equals("app.config-menu-expand-all") ? GuiConfigFieldType.BOOL : GuiConfigFieldType.STRING, "", 0));
        }
        Set<String> databaseOwners = host.databaseSettings().map(settings -> settings.providers().stream()
                .map(DesktopDatabaseSettings.ProviderChoice::owner).collect(java.util.stream.Collectors.toSet())).orElse(Set.of());
        List<DesktopUiPluginSnapshot> snapshots = plugins.get();
        for (var plugin : snapshots) if (!plugin.builtIn() && !databaseOwners.contains(plugin.id())) {
            String key = "plugins." + plugin.id() + ".enabled";
            core.put(key, new GuiConfigFieldContribution(key, "plugins", "transfer.title", GuiConfigFieldType.BOOL, "true", 0));
        }
        owners.put("host", new Owner("host", Map.copyOf(core), requiredPlugins.required(), Map.of()));
        Set<String> allKeys = new HashSet<>(core.keySet());
        for (var plugin : snapshots) {
            if (plugin.id().equals("host")) throw new IOException("transfer.config-owner-invalid");
            Map<String, GuiConfigFieldContribution> fields = fields(plugin.configContributions().stream()
                    .flatMap(contribution -> contribution.fields().stream()).toList());
            for (var field : fields.values()) {
                if (!allKeys.add(field.key()) || connectionKeys.contains(field.key())) throw new IOException("transfer.config-owner-invalid");
                if (field.sensitive() && !top.sywyar.pixivdownload.config.credential.migration.PluginCredentialDefinitionResolver
                        .isOwnedNamespace(plugin.id(), field.key())) throw new IOException("transfer.config-owner-invalid");
            }
            owners.put(plugin.id(), new Owner(plugin.id(), Map.copyOf(fields), plugin.fingerprint(),
                    GuiConfigCredentialOrigins.fields(plugin.configContributions())));
        }
        return owners;
    }

    private static Map<String, GuiConfigFieldContribution> fields(List<GuiConfigFieldContribution> fields) throws IOException {
        Map<String, GuiConfigFieldContribution> result = new LinkedHashMap<>();
        for (var field : fields) {
            if (field == null || field.type() == null || result.putIfAbsent(ConfigFileEditor.requireSafeKey(field.key()), field) != null)
                throw new IOException("transfer.config-owner-invalid");
        }
        return result;
    }

    private Map<String, String> read(Owner owner, Collection<String> keys, boolean secret) throws IOException {
        Path path = owner.path(secret);
        requireBounded(path);
        Map<String, String> values = secret && !owner.hostOwned() ? new LinkedHashMap<>(credentials.readForTransfer(owner.id()))
                : owner.hostOwned() ? new ConfigFileEditor(path).readAll(keys) : new PropertiesConfigFileEditor(path).readAll(keys);
        values.keySet().retainAll(keys);
        if (owner.hostOwned() && !secret) for (String key : keys)
            if (key.startsWith("plugins.") && key.endsWith(".enabled")) {
                String id = key.substring("plugins.".length(), key.length() - ".enabled".length());
                if (requiredPlugins.requirement(id).map(requirement -> !requirement.allowDisable()).orElse(false)) values.put(key, "true");
                else values.putIfAbsent(key, "true");
            }
        return values;
    }

    private static List<String> credentialOrigins(Owner owner, String credential) {
        return owner.credentialScopes().entrySet().stream().filter(entry -> entry.getValue().contains(credential))
                .map(Map.Entry::getKey).sorted().toList();
    }

    private void validate(Owner owner, Map<String, String> updates, Set<String> retired) throws IOException {
        Map<String, String> merged = new LinkedHashMap<>();
        owner.fields().forEach((key, field) -> merged.put(key, field.defaultValue()));
        Map<String, String> saved = read(owner, owner.fields().keySet(), false);
        if (!owner.hostOwned()) {
            saved.keySet().removeIf(key -> owner.fields().get(key).sensitive());
            read(owner, owner.fields().keySet(), true).forEach((key, value) -> {
                if (owner.fields().get(key).sensitive()) saved.put(key, value);
            });
        }
        merged.putAll(saved);
        retired.forEach(merged::remove);
        merged.putAll(updates);
        for (var entry : updates.entrySet()) {
            var field = owner.fields().get(entry.getKey());
            String value = ConfigFileEditor.requireSafeValue(entry.getValue());
            boolean valid = switch (field.type()) {
                case BOOL -> value.equals("true") || value.equals("false");
                case INT, PORT -> validNumber(field, value);
                case ENUM -> field.enumValues().contains(value);
                case MULTI_ENUM -> GuiConfigFieldType.validMultiSelection(value, field.enumValues());
                case TIME -> host.validMaintenanceTime(value);
                default -> true;
            };
            if (!valid || field.sensitive() && value.isBlank()) throw new IOException("transfer.config-value-invalid");
            if (owner.hostOwned()) {
                validatePreference(entry.getKey(), value, merged);
                host.validateCoreConfigValue(entry.getKey(), value);
            }
        }
        for (var field : owner.fields().values()) {
            if (field.missingRequiredValue(merged)) throw new IOException("transfer.config-required");
        }
    }

    private void validatePreference(String key, String value, Map<String, String> merged) throws IOException {
        boolean valid = true;
        if (key.equals("app.language") && !value.isBlank()) valid = host.matchLocale(value).isPresent();
        if (key.equals("app.theme") && !value.isBlank()) valid = Set.of("system", "light", "dark").contains(value)
                || plugins.get().stream().flatMap(plugin -> plugin.themes().stream()).anyMatch(theme -> theme.themeId().equals(value));
        if (key.equals("app.gui-provider") && !value.isBlank()) valid = plugins.get().stream()
                .anyMatch(plugin -> plugin.desktopUiProvider() && plugin.id().equals(value));
        if (key.startsWith("plugins.") && key.endsWith(".enabled") && value.equals("false")) {
            String id = key.substring("plugins.".length(), key.length() - ".enabled".length());
            valid = requiredPlugins.requirement(id).map(requirement -> requirement.allowDisable()).orElse(true);
        }
        String gui = merged.getOrDefault("app.gui-provider", "");
        if (!gui.isBlank() && (key.equals("app.gui-provider") || key.equals("plugins." + gui + ".enabled"))
                && merged.getOrDefault("plugins." + gui + ".enabled", "true").equals("false")) valid = false;
        if (!valid) throw new IOException("transfer.config-value-invalid");
    }

    private static boolean validNumber(GuiConfigFieldContribution field, String value) {
        try {
            int parsed = Integer.parseInt(value);
            return (field.minValue() == null || parsed >= field.minValue())
                    && (field.maxValue() == null || parsed <= field.maxValue())
                    && (field.type() != GuiConfigFieldType.PORT || parsed >= 1 && parsed <= 65535);
        } catch (NumberFormatException invalid) { return false; }
    }
    private static boolean isPath(GuiConfigFieldContribution field) {
        return field.type() == GuiConfigFieldType.PATH_DIR || field.type() == GuiConfigFieldType.PATH_FILE
                || field.type() == GuiConfigFieldType.DIRECTORY_TEMPLATE;
    }
    private static Map<String, String> parse(byte[] bytes) throws IOException {
        var node = JSON.readTree(bytes);
        if (node == null || !node.isObject() || node.size() > 10_000) throw new IOException("transfer.config-value-invalid");
        Map<String, String> values = new LinkedHashMap<>();
        for (var iterator = node.properties().iterator(); iterator.hasNext();) {
            var entry = iterator.next();
            if (!entry.getValue().isString()) throw new IOException("transfer.config-value-invalid");
            values.put(ConfigFileEditor.requireSafeKey(entry.getKey()), ConfigFileEditor.requireSafeValue(entry.getValue().stringValue()));
        }
        return values;
    }
    private static void requireBounded(Path path) throws IOException {
        MigrationFiles.requirePlain(path, false);
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) > MAX_BYTES) throw new IOException("transfer.archive-limit");
    }
    private static String digest(Path path) throws IOException {
        requireBounded(path);
        return FileRestoreTransaction.stateDigest(path);
    }
}
