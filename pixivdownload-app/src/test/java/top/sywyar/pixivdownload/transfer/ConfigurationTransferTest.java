package top.sywyar.pixivdownload.transfer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.config.credential.PluginCredentialStore;
import top.sywyar.pixivdownload.core.work.directory.DirectoryTemplateException;
import top.sywyar.pixivdownload.plugin.api.gui.*;
import top.sywyar.pixivdownload.transfer.archive.TransferArchive;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@DisplayName("配置迁移的选择、预检和目标合并")
class ConfigurationTransferTest {
    @TempDir Path root;
    private final String previous = System.getProperty(RuntimeFiles.CONFIG_DIR_PROPERTY);

    @AfterEach void restoreProperties() {
        if (previous == null) System.clearProperty(RuntimeFiles.CONFIG_DIR_PROPERTY);
        else System.setProperty(RuntimeFiles.CONFIG_DIR_PROPERTY, previous);
    }

    @Test @DisplayName("默认只导出已保存普通字段，选择导入保留目标注释、未知键、凭据与数据库连接")
    void importsSelectedSavedFieldsWithoutWholeFileReplacement() throws Exception {
        var host = host();
        var plugin = plugin();
        var credentials = new PluginCredentialStore();
        var configuration = new ConfigurationTransfer(host, () -> List.of(plugin), credentials,
                top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy.empty());
        configure("source", "# source\nserver.port: 8123\nserver.ssl.key-store-password: source-secret\n"
                + "database.provider: source-provider\nunknown: source-unknown\ndownload.root-folder: D:/old\n");
        Files.createDirectories(RuntimeFiles.peekPluginConfigPath("fixture").getParent());
        Files.writeString(RuntimeFiles.peekPluginConfigPath("fixture"), "fixture.value=from-source\nfixture.unmanaged=source\n");
        credentials.update("fixture", Map.of("fixture.token", "private-token"));
        Path archive = root.resolve("settings");
        var codec = new TransferArchive();
        TransferArchive.Preview preview;
        try (var snapshot = configuration.export(false)) {
            preview = codec.write(archive, null, "fixture", snapshot.sources());
        }
        assertThat(preview.items()).allSatisfy(item -> assertThat(item.descriptor().category()).isEqualTo(TransferArchive.Category.CONFIG));
        configure("target", "# target comment\nserver.port: 7001\nserver.ssl.key-store-password: keep-secret\n"
                + "database.provider: keep-provider\nunknown: keep-unknown\ndownload.root-folder: target-downloads\n");
        Files.createDirectories(RuntimeFiles.peekPluginConfigPath("fixture").getParent());
        Files.writeString(RuntimeFiles.peekPluginConfigPath("fixture"), "# plugin comment\nfixture.value=old\nfixture.unmanaged=keep\n");
        try (var contents = codec.readSelected(archive, null, preview, ConfigurationTransfer.indices(preview))) {
            assertThat(new String(contents.get(0), java.nio.charset.StandardCharsets.UTF_8))
                    .doesNotContain("source-secret", "unknown", "database.provider");
            var changes = configuration.preview(preview, contents);
            Path staging = Files.createDirectory(root.resolve("rendered"));
            var port = new ConfigurationTransfer.Key("host", "server.port");
            var value = new ConfigurationTransfer.Key("fixture", "fixture.value");
            var rendered = configuration.render(preview, contents, changes, Set.of(port, value), Map.of(), staging);
            assertThat(Files.readString(RuntimeFiles.peekConfigYamlPath())).contains("server.port: 7001");
            var transaction = new FileRestoreTransaction(root.resolve("run"), rendered.targets());
            transaction.prepare(rendered.replacements());
            transaction.commit();
        }
        assertThat(Files.readString(RuntimeFiles.peekConfigYamlPath())).contains("# target comment", "server.port: 8123",
                "keep-secret", "keep-provider", "keep-unknown", "target-downloads").doesNotContain("# source");
        assertThat(Files.readString(RuntimeFiles.peekPluginConfigPath("fixture"))).contains("# plugin comment",
                "fixture.value=from-source", "fixture.unmanaged=keep");
        assertThat(RuntimeFiles.peekPluginCredentialPath("fixture")).doesNotExist();
    }

    @Test @DisplayName("敏感预览隐藏内容，路径只按明确字段映射，修改后的目标阻止导入")
    void redactsCredentialsAndMapsOnlyDeclaredPaths() throws Exception {
        var host = host();
        var configuration = new ConfigurationTransfer(host, List::of, new PluginCredentialStore(),
                top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy.empty());
        String sourceTemplate = root.resolve("source-downloads/{artwork_id}").toString().replace('\\', '/');
        String mappedRoot = root.resolve("mapped-downloads").toString().replace('\\', '/');
        String mappedTemplate = mappedRoot + "/{artwork_id}";
        configure("source", "server.port: 8123\nserver.ssl.key-store-password: unique-source-secret\ndownload.root-folder: "
                + sourceTemplate + "\n");
        Path archive = root.resolve("encrypted");
        char[] password = "fixture-password".toCharArray();
        var codec = new TransferArchive();
        TransferArchive.Preview preview;
        try (var snapshot = configuration.export(true)) { preview = codec.write(archive, password, "fixture", snapshot.sources()); }
        configure("target", "# target\nserver.port: 7001\ndownload.root-folder: downloads/{artwork_id}\n");
        try (var contents = codec.readSelected(archive, password, preview, ConfigurationTransfer.indices(preview))) {
            var changes = configuration.preview(preview, contents);
            assertThat(changes.toString()).doesNotContain("unique-source-secret");
            var path = new ConfigurationTransfer.Key("host", "download.root-folder");
            var secret = new ConfigurationTransfer.Key("host", "server.ssl.key-store-password");
            assertThat(changes.changes()).filteredOn(change -> change.key().equals(path))
                    .singleElement().satisfies(change -> assertThat(change.path()).isTrue());
            assertThatThrownBy(() -> configuration.render(preview, contents, changes, Set.of(path, secret),
                    Map.of(path, mappedRoot), Files.createDirectory(root.resolve("invalid"))))
                    .isInstanceOfSatisfying(DirectoryTemplateException.class,
                            failure -> assertThat(failure.reason()).isEqualTo("identity"));
            assertThat(Files.readString(RuntimeFiles.peekConfigYamlPath()))
                    .contains("downloads/{artwork_id}").doesNotContain("unique-source-secret");
            var rendered = configuration.render(preview, contents, changes, Set.of(path, secret),
                    Map.of(path, mappedTemplate), Files.createDirectory(root.resolve("rendered")));
            var transaction = new FileRestoreTransaction(root.resolve("run"), rendered.targets());
            transaction.prepare(rendered.replacements());
            transaction.commit();
            assertThat(Files.readString(RuntimeFiles.peekConfigYamlPath()))
                    .contains(mappedTemplate, "unique-source-secret", "server.port: 7001");
            assertThatThrownBy(() -> configuration.render(preview, contents, changes, Set.of(path), Map.of(),
                    Files.createDirectory(root.resolve("stale")))).hasMessage("transfer.target-changed");
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"same-origin", "retire", "replacement", "rollback"})
    @DisplayName("恢复选中地址时同源保留凭据，换源清退或替换，中断恢复还原两者")
    void restoresScopedAddressAndCredentialsTogether(String scenario) throws Exception {
        String original = "http://127.0.0.1:32101/v1";
        String imported = scenario.equals("same-origin") ? "http://127.0.0.1:32101/other" : "http://127.0.0.1:32102/v1";
        String owner = "fixture", address = "fixture.base-url", token = "fixture.token";
        var source = scopedPlugin(null);
        var store = new PluginCredentialStore();
        var transfer = new ConfigurationTransfer(host(), () -> List.of(source), store,
                top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy.empty());

        configure("source", "server.port: 8123\n");
        Path config = RuntimeFiles.peekPluginConfigPath(owner);
        Files.createDirectories(config.getParent());
        Files.writeString(config, address + "=" + imported + "\n");
        store.update(owner, Map.of(token, "fixture-new"));
        char[] password = "fixture-archive-password".toCharArray();
        var codec = new TransferArchive();
        Path bundle = root.resolve("scoped-settings");
        TransferArchive.Preview archive;
        try (var snapshot = transfer.export(true)) {
            archive = codec.write(bundle, password, "fixture", snapshot.sources());
        }

        configure("target", token + ": legacy-yaml\n");
        config = RuntimeFiles.peekPluginConfigPath(owner);
        Files.createDirectories(config.getParent());
        Files.writeString(config, address + "=" + original + "\n" + token + "=legacy-properties\n");
        store.update(owner, Map.of(token, "fixture-old"));
        var editor = new top.sywyar.pixivdownload.gui.config.PropertiesConfigFileEditor(config);
        var addressKey = new ConfigurationTransfer.Key(owner, address);
        var secretKey = new ConfigurationTransfer.Key(owner, token);
        try (var contents = codec.readSelected(bundle, password, archive, ConfigurationTransfer.indices(archive))) {
            var preview = transfer.preview(archive, contents);
            assertThat(preview.changes()).filteredOn(change -> change.key().equals(addressKey))
                    .singleElement().satisfies(change -> assertThat(change.retiredCredentialKeys())
                            .containsExactlyElementsOf(scenario.equals("same-origin") ? List.of() : List.of(token)));
            assertThat(preview.toString()).doesNotContain("fixture-new", "fixture-old");
            var rendered = transfer.render(archive, contents, preview,
                    scenario.equals("replacement") ? Set.of(addressKey, secretKey) : Set.of(addressKey), Map.of(),
                    Files.createDirectory(root.resolve("rendered")));
            Path run = root.resolve("run");
            var transaction = new FileRestoreTransaction(run, rendered.targets());
            transaction.prepare(rendered.replacements());
            assertThat(editor.readAll(List.of(address))).containsEntry(address, original);
            assertThat(store.readForTransfer(owner)).containsEntry(token, "fixture-old");

            if (scenario.equals("rollback")) {
                var json = tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build();
                Path journalPath = run.resolve("journal.json");
                var journal = json.readValue(Files.readAllBytes(journalPath), FileRestoreTransaction.Journal.class);
                Files.write(journalPath, json.writeValueAsBytes(new FileRestoreTransaction.Journal(1,
                        FileRestoreTransaction.Status.APPLYING, journal.entries().size(), journal.entries())));
                for (int i = 0; i < journal.entries().size(); i++) {
                    var entry = journal.entries().get(i);
                    Path destination = rendered.targets().get(entry.target());
                    if (entry.after().equals("ABSENT")) Files.deleteIfExists(destination);
                    else Files.copy(run.resolve(i + ".after"), destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                assertThat(editor.readAll(List.of(address))).containsEntry(address, imported);
                assertThat(store.readForTransfer(owner)).isEmpty();
                assertThat(transaction.recover()).isEqualTo(FileRestoreTransaction.Status.ROLLED_BACK);
            } else transaction.commit();
        }

        boolean keepsOld = scenario.equals("same-origin") || scenario.equals("rollback");
        assertThat(editor.readAll(List.of(address))).containsEntry(address, scenario.equals("rollback") ? original : imported);
        assertThat(store.readForTransfer(owner)).isEqualTo(keepsOld ? Map.of(token, "fixture-old")
                : scenario.equals("replacement") ? Map.of(token, "fixture-new") : Map.of());
        assertThat(editor.readAll(List.of(token))).isEqualTo(keepsOld ? Map.of(token, "legacy-properties") : Map.of());
        assertThat(new top.sywyar.pixivdownload.gui.config.ConfigFileEditor(RuntimeFiles.peekConfigYamlPath()).readAll(List.of(token)))
                .isEqualTo(keepsOld ? Map.of(token, "legacy-yaml") : Map.of());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"same-origin", "other-origin", "missing-origin", "changed-before-commit"})
    @DisplayName("仅恢复凭据时要求归档来源与提交时的有效地址一致")
    void bindsCredentialOnlyRestoreToArchiveOrigin(String scenario) throws Exception {
        boolean different = scenario.equals("other-origin");
        boolean missing = scenario.equals("missing-origin");
        boolean drift = scenario.equals("changed-before-commit");
        String original = different ? "http://127.0.0.1:32101/v1" : "http://127.0.0.1:32102/v1";
        String archived = "http://127.0.0.1:32102/new";
        var store = new PluginCredentialStore();
        var transfer = new ConfigurationTransfer(host(), () -> List.of(scopedPlugin(null)), store,
                top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy.empty());
        var bundle = createScopedArchive(transfer, store, missing ? "" : archived);
        Path config = setScopedTarget(store, original);
        var address = new ConfigurationTransfer.Key("fixture", "fixture.base-url");
        var token = new ConfigurationTransfer.Key("fixture", "fixture.token");
        try (var contents = bundle.codec().readSelected(bundle.path(), bundle.password(), bundle.archive(),
                ConfigurationTransfer.indices(bundle.archive()))) {
            var preview = transfer.preview(bundle.archive(), contents);
            if (missing) {
                assertThat(preview.unavailable()).contains(token);
                assertThat(preview.changes()).noneMatch(change -> change.key().equals(token));
            } else {
                assertThat(preview.changes()).filteredOn(change -> change.key().equals(token)).singleElement()
                        .satisfies(change -> assertThat(change.requiredOriginKeys())
                                .containsExactlyElementsOf(different ? List.of(address.name()) : List.of()));
            }
            if (different || missing) {
                assertThatThrownBy(() -> transfer.render(bundle.archive(), contents, preview, Set.of(token), Map.of(),
                        Files.createDirectory(root.resolve("rejected"))))
                        .hasMessage(missing ? "transfer.config-selection-invalid" : "transfer.credential-origin-mismatch");
                assertThat(Files.readString(config)).isEqualTo("fixture.base-url=" + original + "\n");
                assertThat(store.readForTransfer("fixture")).containsEntry("fixture.token", "fixture-old");
            }
            if (missing) return;
            Set<ConfigurationTransfer.Key> selected = different ? Set.of(address, token) : Set.of(token);
            var rendered = transfer.render(bundle.archive(), contents, preview, selected, Map.of(),
                    Files.createDirectory(root.resolve("rendered")));
            var transaction = new FileRestoreTransaction(root.resolve("run"), rendered.targets());
            transaction.prepare(rendered.replacements());
            if (drift) {
                Files.writeString(config, "fixture.base-url=http://127.0.0.1:32103/v1\n");
                assertThatThrownBy(transaction::commit).hasMessage("transfer.target-changed");
                assertThat(Files.readString(config)).contains("http://127.0.0.1:32103/v1");
                assertThat(store.readForTransfer("fixture")).containsEntry("fixture.token", "fixture-old");
            } else {
                transaction.commit();
                assertThat(Files.readString(config)).contains(different ? archived : original);
                assertThat(store.readForTransfer("fixture")).containsEntry("fixture.token", "fixture-new");
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"retained", "retired", "replaced"})
    @DisplayName("引用凭据的必填规则按恢复后保留、清退或替换的凭据校验")
    void validatesRequiredFieldsAgainstEffectiveCredentials(String scenario) throws Exception {
        String original = "http://127.0.0.1:32101/v1";
        boolean retained = scenario.equals("retained");
        boolean replaced = scenario.equals("replaced");
        String archived = retained ? "http://127.0.0.1:32101/new" : "http://127.0.0.1:32102/new";
        var store = new PluginCredentialStore();
        var transfer = new ConfigurationTransfer(host(), () -> List.of(scopedPlugin(archived)), store,
                top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy.empty());
        var bundle = createScopedArchive(transfer, store, archived);
        Path config = setScopedTarget(store, original);
        var address = new ConfigurationTransfer.Key("fixture", "fixture.base-url");
        var token = new ConfigurationTransfer.Key("fixture", "fixture.token");
        var label = new ConfigurationTransfer.Key("fixture", "fixture.label");
        try (var contents = bundle.codec().readSelected(bundle.path(), bundle.password(), bundle.archive(),
                ConfigurationTransfer.indices(bundle.archive()))) {
            var preview = transfer.preview(bundle.archive(), contents);
            Set<ConfigurationTransfer.Key> selected = replaced ? Set.of(address, token) : Set.of(address);
            if (retained || replaced) {
                assertThatThrownBy(() -> transfer.render(bundle.archive(), contents, preview, selected, Map.of(),
                        Files.createDirectory(root.resolve("invalid")))).hasMessage("transfer.config-required");
                assertThat(Files.readString(config)).isEqualTo("fixture.base-url=" + original + "\n");
                assertThat(store.readForTransfer("fixture")).containsEntry("fixture.token", "fixture-old");
            }
            var complete = new java.util.LinkedHashSet<>(selected);
            if (retained || replaced) complete.add(label);
            var rendered = transfer.render(bundle.archive(), contents, preview, complete, Map.of(),
                    Files.createDirectory(root.resolve("rendered")));
            var transaction = new FileRestoreTransaction(root.resolve("run"), rendered.targets());
            transaction.prepare(rendered.replacements());
            transaction.commit();
            assertThat(Files.readString(config)).contains(archived);
            assertThat(store.readForTransfer("fixture")).isEqualTo(retained ? Map.of("fixture.token", "fixture-old")
                    : replaced ? Map.of("fixture.token", "fixture-new") : Map.of());
        }
    }

    @Test @DisplayName("旧桌面预览的地址值包含凭据清退提示，新桌面提供结构化字段")
    void previewsRetirementForBothProviderGenerations() throws Exception {
        var host = host();
        when(host.message(eq("transfer.legacy-scoped-credential-needs-address"), anyString()))
                .thenAnswer(call -> "Select this address with its credential. Changing origin clears old credentials. " + call.getArgument(1));
        when(host.applicationVersion()).thenReturn("fixture");
        var plugin = scopedPlugin(null);
        var store = new PluginCredentialStore();
        var configuration = new ConfigurationTransfer(host, () -> List.of(plugin), store,
                top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy.empty());
        String archived = "http://127.0.0.1:32102/new";
        var bundle = createScopedArchive(configuration, store, archived);
        setScopedTarget(store, "http://127.0.0.1:32101/v1");
        for (boolean current : List.of(false, true)) {
            var service = new EnvironmentTransferService(host, () -> List.of(plugin), () -> true, null, new String[0], current);
            var preview = service.previewConfiguration(bundle.path(), bundle.password());
            assertThat(preview.changes()).filteredOn(change -> change.field().key().equals("fixture.base-url")).singleElement()
                    .satisfies(change -> {
                        assertThat(change.after()).isEqualTo(current ? archived
                                : "Select this address with its credential. Changing origin clears old credentials. " + archived);
                        assertThat(change.retiredCredentialKeys()).containsExactly("fixture.token");
                    });
            assertThat(preview.changes()).filteredOn(change -> change.field().key().equals("fixture.label")).singleElement()
                    .satisfies(change -> assertThat(change.after()).isEqualTo("source-label"));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @DisplayName("缺省地址按有效来源预览和恢复，同源保留凭据而异源清退")
    void usesEffectiveDefaultOriginAtPreviewAndCommit(boolean crossOrigin) throws Exception {
        String original = "http://127.0.0.1:32101/v1";
        String archived = crossOrigin ? "http://127.0.0.1:32102/v2" : "http://127.0.0.1:32101/v2";
        var store = new PluginCredentialStore();
        var transfer = new ConfigurationTransfer(host(), () -> List.of(scopedPlugin(null, original)), store,
                top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy.empty());
        var bundle = createScopedArchive(transfer, store, archived);
        Path config = setScopedTarget(store, original);
        Files.writeString(config, "fixture.label=keep\n");
        var address = new ConfigurationTransfer.Key("fixture", "fixture.base-url");
        try (var contents = bundle.codec().readSelected(bundle.path(), bundle.password(), bundle.archive(),
                ConfigurationTransfer.indices(bundle.archive()))) {
            var preview = transfer.preview(bundle.archive(), contents);
            assertThat(preview.changes()).filteredOn(change -> change.key().equals(address)).singleElement()
                    .satisfies(change -> assertThat(change.retiredCredentialKeys())
                            .containsExactlyElementsOf(crossOrigin ? List.of("fixture.token") : List.of()));
            var rendered = transfer.render(bundle.archive(), contents, preview, Set.of(address), Map.of(),
                    Files.createDirectory(root.resolve("rendered")));
            var transaction = new FileRestoreTransaction(root.resolve("run"), rendered.targets());
            transaction.prepare(rendered.replacements());
            transaction.commit();
        }
        assertThat(Files.readString(config)).contains(archived, "fixture.label=keep");
        assertThat(store.readForTransfer("fixture")).isEqualTo(crossOrigin ? Map.of() : Map.of("fixture.token", "fixture-old"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"empty", "scoped", "explicit"})
    @DisplayName("包含凭据的归档只为实际导出的受限凭据补足默认来源，显式地址照常导出")
    void exportsDefaultsOnlyForIncludedScopedCredentials(String scenario) throws Exception {
        String defaultAddress = "http://127.0.0.1:32101/v1";
        String otherDefault = "http://127.0.0.1:32102/v1";
        String targetAddress = "http://127.0.0.1:32103/v1";
        String targetOther = "http://127.0.0.1:32104/v1";
        String explicitAddress = "http://127.0.0.1:32104/explicit";
        boolean scoped = scenario.equals("scoped");
        boolean explicit = scenario.equals("explicit");
        var store = new PluginCredentialStore();
        var transfer = new ConfigurationTransfer(host(),
                () -> List.of(scopedPlugin(null, defaultAddress, otherDefault)), store,
                top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy.empty());
        configure("source", "server.port: 8123\n");
        if (scoped) store.update("fixture", Map.of("fixture.token", "fixture-new"));
        if (explicit) {
            Path config = RuntimeFiles.peekPluginConfigPath("fixture");
            Files.createDirectories(config.getParent());
            Files.writeString(config, "fixture.other-url=" + explicitAddress + "\n");
        }
        char[] password = "fixture-archive-password".toCharArray();
        var codec = new TransferArchive();
        Path archivePath = root.resolve("defaults");
        TransferArchive.Preview archive;
        try (var snapshot = transfer.export(true)) {
            archive = codec.write(archivePath, password, "fixture", snapshot.sources());
        }
        Path config = setScopedTarget(store, targetAddress);
        Files.writeString(config, "fixture.base-url=" + targetAddress + "\nfixture.other-url=" + targetOther + "\n");
        store.update("fixture", Map.of("fixture.other-token", "fixture-other"));
        var port = new ConfigurationTransfer.Key("host", "server.port");
        var address = new ConfigurationTransfer.Key("fixture", "fixture.base-url");
        var token = new ConfigurationTransfer.Key("fixture", "fixture.token");
        var other = new ConfigurationTransfer.Key("fixture", "fixture.other-url");
        try (var contents = codec.readSelected(archivePath, password, archive, ConfigurationTransfer.indices(archive))) {
            var preview = transfer.preview(archive, contents);
            var selected = scoped ? Set.of(port, address, token) : explicit ? Set.of(port, other) : Set.of(port);
            assertThat(preview.changes()).extracting(ConfigurationTransfer.Change::key)
                    .containsExactlyInAnyOrderElementsOf(selected);
            var rendered = transfer.render(archive, contents, preview, selected, Map.of(),
                    Files.createDirectory(root.resolve("rendered")));
            var transaction = new FileRestoreTransaction(root.resolve("run"), rendered.targets());
            transaction.prepare(rendered.replacements());
            transaction.commit();
        }
        assertThat(Files.readString(config)).contains("fixture.base-url=" + (scoped ? defaultAddress : targetAddress),
                "fixture.other-url=" + (explicit ? explicitAddress : targetOther));
        assertThat(store.readForTransfer("fixture")).containsExactlyInAnyOrderEntriesOf(Map.of(
                "fixture.token", scoped ? "fixture-new" : "fixture-old", "fixture.other-token", "fixture-other"));
    }

    private record ScopedArchive(TransferArchive codec, Path path, char[] password, TransferArchive.Preview archive) {}

    private ScopedArchive createScopedArchive(ConfigurationTransfer transfer, PluginCredentialStore store, String address) throws Exception {
        configure("source", "server.port: 8123\n");
        Path config = RuntimeFiles.peekPluginConfigPath("fixture");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "fixture.label=source-label\n" + (address.isBlank() ? "" : "fixture.base-url=" + address + "\n"));
        store.update("fixture", Map.of("fixture.token", "fixture-new"));
        char[] password = "fixture-archive-password".toCharArray();
        var codec = new TransferArchive();
        Path bundle = root.resolve("scoped-settings");
        try (var snapshot = transfer.export(true)) {
            return new ScopedArchive(codec, bundle, password, codec.write(bundle, password, "fixture", snapshot.sources()));
        }
    }

    private Path setScopedTarget(PluginCredentialStore store, String address) throws Exception {
        configure("target", "server.port: 7001\n");
        Path config = RuntimeFiles.peekPluginConfigPath("fixture");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "fixture.base-url=" + address + "\n");
        store.update("fixture", Map.of("fixture.token", "fixture-old"));
        return config;
    }

    private static DesktopUiPluginSnapshot scopedPlugin(String requiredAtAddress) {
        return scopedPlugin(requiredAtAddress, "");
    }

    private static DesktopUiPluginSnapshot scopedPlugin(String requiredAtAddress, String defaultAddress) {
        return scopedPlugin(requiredAtAddress, defaultAddress, null);
    }

    private static DesktopUiPluginSnapshot scopedPlugin(String requiredAtAddress, String defaultAddress, String otherAddress) {
        String owner = "fixture", address = "fixture.base-url", token = "fixture.token";
        var label = new GuiConfigFieldContribution("fixture.label", "ai", "label", GuiConfigFieldType.STRING, "", 3);
        if (requiredAtAddress != null) {
            label = label.requiredWhen(GuiConfigCondition.equalsTo(address, requiredAtAddress), GuiConfigCondition.notBlank(token));
        }
        var fields = new java.util.ArrayList<>(List.of(
                new GuiConfigFieldContribution(address, "ai", "address", GuiConfigFieldType.STRING, defaultAddress, 1),
                new GuiConfigFieldContribution(token, "ai", "token", GuiConfigFieldType.PASSWORD, "", 2), label));
        var actions = new java.util.ArrayList<GuiConfigActionContribution>();
        actions.add(new GuiConfigActionContribution("fixture.test", "test", "fixture-test", 1,
                List.of(new GuiConfigActionPayloadField("baseUrl", address),
                        GuiConfigActionPayloadField.originScopedCredential("apiKey", token, address))));
        if (otherAddress != null) {
            String otherUrl = "fixture.other-url", otherToken = "fixture.other-token";
            fields.add(new GuiConfigFieldContribution(otherUrl, "ai", "other-address", GuiConfigFieldType.STRING, otherAddress, 4));
            fields.add(new GuiConfigFieldContribution(otherToken, "ai", "other-token", GuiConfigFieldType.PASSWORD, "", 5));
            actions.add(new GuiConfigActionContribution("fixture.other", "other", "fixture-other", 2,
                    List.of(new GuiConfigActionPayloadField("baseUrl", otherUrl),
                            GuiConfigActionPayloadField.originScopedCredential("apiKey", otherToken, otherUrl))));
        }
        var section = new GuiConfigSectionContribution("fixture.connection", "ai", "", "", null,
                GuiConfigSectionLayout.FIELD_LIST, 1, List.of(), actions, List.of());
        return new DesktopUiPluginSnapshot(owner, false, owner, 1, false, null, "",
                List.of(), List.of(new GuiConfigContribution(List.of(), fields, List.of(section))),
                List.of(), List.of(), List.of());
    }

    private void configure(String name, String text) throws Exception {
        Path config = Files.createDirectory(root.resolve(name));
        System.setProperty(RuntimeFiles.CONFIG_DIR_PROPERTY, config.toString());
        Files.writeString(RuntimeFiles.peekConfigYamlPath(), text);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"host", "properties", "credentials"})
    @DisplayName("渲染后未选字段被正常入口修改时，准备事务拒绝旧副本且保留新值")
    void rejectsConcurrentUnselectedChangesAfterRendering(String kind) throws Exception {
        var credentials = new PluginCredentialStore();
        var transfer = new ConfigurationTransfer(host(), () -> List.of(plugin()), credentials,
                top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy.empty());
        configure("source", "server.port: 8123\n");
        Files.createDirectories(RuntimeFiles.peekPluginConfigPath("fixture").getParent());
        Files.writeString(RuntimeFiles.peekPluginConfigPath("fixture"), "fixture.value=source\n");
        credentials.update("fixture", Map.of("fixture.token", "source-token"));
        Path bundle = root.resolve("settings");
        char[] password = "fixture-password".toCharArray();
        var codec = new TransferArchive();
        TransferArchive.Preview archive;
        try (var snapshot = transfer.export(true)) {
            archive = codec.write(bundle, password, "fixture", snapshot.sources());
        }
        configure("target", "server.port: 7001\nunselected: old\n");
        Files.createDirectories(RuntimeFiles.peekPluginConfigPath("fixture").getParent());
        Files.writeString(RuntimeFiles.peekPluginConfigPath("fixture"), "fixture.value=old\nfixture.unselected=old\n");
        credentials.update("fixture", Map.of("fixture.token", "old-token", "fixture.unselected", "old"));
        var selected = switch (kind) {
            case "host" -> new ConfigurationTransfer.Key("host", "server.port");
            case "properties" -> new ConfigurationTransfer.Key("fixture", "fixture.value");
            default -> new ConfigurationTransfer.Key("fixture", "fixture.token");
        };
        try (var contents = codec.readSelected(bundle, password, archive, ConfigurationTransfer.indices(archive))) {
            var rendered = transfer.render(archive, contents, transfer.preview(archive, contents),
                    Set.of(selected), Map.of(), Files.createDirectory(root.resolve("staging")));
            Path target;
            if (kind.equals("host")) {
                target = RuntimeFiles.peekConfigYamlPath();
                new top.sywyar.pixivdownload.gui.config.ConfigFileEditor(target).write("unselected", "concurrent-update");
            } else if (kind.equals("properties")) {
                target = RuntimeFiles.peekPluginConfigPath("fixture");
                new top.sywyar.pixivdownload.gui.config.PropertiesConfigFileEditor(target)
                        .writeAll(Map.of("fixture.unselected", "concurrent-update"));
            } else {
                target = RuntimeFiles.peekPluginCredentialPath("fixture");
                credentials.update("fixture", Map.of("fixture.unselected", "concurrent-update"));
            }
            byte[] latest = Files.readAllBytes(target);
            var transaction = new FileRestoreTransaction(root.resolve("run"), rendered.targets());
            assertThatThrownBy(() -> transaction.prepare(rendered.replacements()))
                    .isInstanceOf(java.io.IOException.class).hasMessage("transfer.target-changed");
            assertThat(Files.readAllBytes(target)).isEqualTo(latest);
            assertThat(root.resolve("run/journal.json")).doesNotExist();
            if (kind.equals("credentials")) assertThat(credentials.readForTransfer("fixture"))
                    .containsEntry("fixture.token", "old-token").containsEntry("fixture.unselected", "concurrent-update");
            else assertThat(Files.readString(target)).contains("concurrent-update").doesNotContain("8123", "=source");
        }
    }

    @Test @DisplayName("界面偏好随已保存配置导出，插件换代使旧预览失效")
    void includesPreferencesAndRejectsReplacedDeclarations() throws Exception {
        var current = new java.util.concurrent.atomic.AtomicReference<>(plugin());
        var configuration = new ConfigurationTransfer(host(), () -> List.of(current.get()), new PluginCredentialStore(),
                top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy.empty());
        configure("source", "app.language: en-US\napp.theme: dark\napp.gui-provider: fixture-ui\napp.config-menu-expand-all: true\n");
        var codec = new TransferArchive();
        Path archive = root.resolve("preferences");
        TransferArchive.Preview inspected;
        try (var snapshot = configuration.export(false)) { inspected = codec.write(archive, null, "fixture", snapshot.sources()); }
        configure("target", "app.theme: light\n");
        try (var contents = codec.readSelected(archive, null, inspected, ConfigurationTransfer.indices(inspected))) {
            var preview = configuration.preview(inspected, contents);
            assertThat(preview.changes()).extracting(change -> change.key().name()).containsExactlyInAnyOrder(
                    "app.language", "app.theme", "app.gui-provider", "app.config-menu-expand-all");
            var original = current.get();
            current.set(new DesktopUiPluginSnapshot(original.id(), false, original.packageId(), original.generation() + 1,
                    false, null, "", List.of(), original.configContributions(), List.of(), List.of(), List.of()));
            assertThatThrownBy(() -> configuration.render(inspected, contents, preview,
                    Set.of(new ConfigurationTransfer.Key("host", "app.theme")), Map.of(), root))
                    .hasMessage("transfer.target-changed");
            assertThat(Files.readString(RuntimeFiles.peekConfigYamlPath())).isEqualTo("app.theme: light\n");
        }
    }
    private DesktopUiHost host() {
        var host = mock(DesktopUiHost.class);
        when(host.coreConfigFields()).thenReturn(List.of(field("server.port", GuiConfigFieldType.PORT),
                field("server.ssl.key-store-password", GuiConfigFieldType.PASSWORD),
                field("database.provider", GuiConfigFieldType.STRING), field("download.root-folder", GuiConfigFieldType.DIRECTORY_TEMPLATE)));
        return host;
    }

    @Test @DisplayName("迁移已安装插件开关，目标必选策略拒绝禁用，未知界面偏好不写入")
    void validatesTogglesAndPreferences() throws Exception {
        var empty = top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy.empty();
        var transfer = new ConfigurationTransfer(host(), () -> List.of(plugin()), new PluginCredentialStore(), empty);
        configure("source", "plugins.fixture.enabled: false\napp.theme: missing-theme\n");
        var archive = new TransferArchive();
        Path file = root.resolve("toggles");
        TransferArchive.Preview inspected;
        try (var snapshot = transfer.export(false)) { inspected = archive.write(file, null, "fixture", snapshot.sources()); }
        configure("target", "# target\napp.theme: light\n");
        var toggle = new ConfigurationTransfer.Key("host", "plugins.fixture.enabled");
        try (var contents = archive.readSelected(file, null, inspected, ConfigurationTransfer.indices(inspected))) {
            var preview = transfer.preview(inspected, contents);
            assertThat(preview.changes()).anySatisfy(change -> {
                assertThat(change.key()).isEqualTo(toggle); assertThat(change.before()).isEqualTo("true");
                assertThat(change.after()).isEqualTo("false");
            });
            var rendered = transfer.render(inspected, contents, preview, Set.of(toggle), Map.of(), Files.createDirectory(root.resolve("toggle-rendered")));
            var transaction = new FileRestoreTransaction(root.resolve("toggle-run"), rendered.targets());
            transaction.prepare(rendered.replacements()); transaction.commit();
            assertThat(Files.readString(RuntimeFiles.peekConfigYamlPath())).contains("plugins.fixture.enabled: false", "# target");
            assertThatThrownBy(() -> transfer.render(inspected, contents, transfer.preview(inspected, contents),
                    Set.of(new ConfigurationTransfer.Key("host", "app.theme")), Map.of(), Files.createDirectory(root.resolve("bad-theme"))))
                    .hasMessage("transfer.config-value-invalid");
            var required = top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy.of(List.of(
                    new top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy.RequiredPlugin("fixture", null, false, "fixture.required")));
            var protectedTransfer = new ConfigurationTransfer(host(), () -> List.of(plugin()), new PluginCredentialStore(), required);
            assertThatThrownBy(() -> protectedTransfer.render(inspected, contents, protectedTransfer.preview(inspected, contents),
                    Set.of(toggle), Map.of(), Files.createDirectory(root.resolve("required"))))
                    .hasMessage("transfer.config-value-invalid");
        }
    }
    private DesktopUiPluginSnapshot plugin() {
        return new DesktopUiPluginSnapshot("fixture", false, "fixture", 1, false, null, "", List.of(),
                List.of(new GuiConfigContribution(List.of(field("fixture.value", GuiConfigFieldType.STRING),
                        field("fixture.token", GuiConfigFieldType.PASSWORD)))), List.of(), List.of(), List.of());
    }
    private GuiConfigFieldContribution field(String key, GuiConfigFieldType type) {
        return new GuiConfigFieldContribution(key, "fixture", "fixture.label", type, "", 1);
    }
}
