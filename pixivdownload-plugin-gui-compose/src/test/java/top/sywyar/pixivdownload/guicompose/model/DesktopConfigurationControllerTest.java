package top.sywyar.pixivdownload.guicompose.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiHost;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiPluginSnapshot;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigCondition;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldType;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigGroupContribution;
import top.sywyar.pixivdownload.plugin.api.gui.importing.LocalArtworkImports.VariableException;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@DisplayName("Compose 配置未保存状态")
class DesktopConfigurationControllerTest {
    @Test
    @DisplayName("本地导入预设编辑确认只更新草稿，设置保存后才持久化")
    @SuppressWarnings("unchecked")
    void localImportPresetsSaveThroughSettings() throws Exception {
        var stored = new HashMap<String, String>();
        var opened = new AtomicReference<java.net.URI>();
        var variableFailure = new AtomicReference<VariableException>();
        String guide = "https://sywyar.github.io/PixivDownloader/#/ja/local-import";
        var parsed = new AtomicReference<List<top.sywyar.pixivdownload.plugin.api.gui.importing.LocalArtworkImports.Preset>>(List.of());
        String encoded = "[{\"template\":\"D:/{artwork_id}/\"}]";
        var field = new GuiConfigFieldContribution("local-import.presets", "fixture", "Presets", "",
                GuiConfigFieldType.PATH_TEMPLATES, "[]", 0, false,
                top.sywyar.pixivdownload.plugin.api.gui.GuiConfigEffect.BACKEND_RESTART);
        try (var model = model(stored, Map.of(
                "coreConfigFields", args -> List.of(field),
                "message", args -> "local-import.guide-url".equals(args[0]) ? guide : args[0],
                "openExternalUri", args -> { opened.set((java.net.URI) args[0]); return null; },
                "coreConfigGroups", args -> List.of(new GuiConfigGroupContribution("fixture", "Fixture", 0)),
                "parseLocalImportPresets", args -> "[]".equals(args[0]) ? List.of() : parsed.get(),
                "formatLocalImportPresets", args -> {
                    if (variableFailure.get() != null) throw variableFailure.get();
                    parsed.set((List<top.sywyar.pixivdownload.plugin.api.gui.importing.LocalArtworkImports.Preset>) args[0]); return encoded;
                },
                "validateCoreConfigValue", args -> null
        ))) {
            awaitReady(model);
            activate(model, "config.app.local-import.presets.input");
            activate(model, "import-presets.add");
            for (String variable : List.of("foo", "ai")) {
                variableFailure.set(new VariableException(variable, variable.equals("ai")));
                dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                        "import-presets.field.0.template", DesktopUiNode.Value.text("D:/{artwork_id}_{" + variable + "}/")));
                activate(model, "import-presets.apply");
                var notice = model.snapshot().document().dialogs().stream()
                        .flatMap(dialog -> descendants(dialog.content()))
                        .filter(n -> n.id().equals("import-presets.error"))
                        .map(DesktopUiNode.Text.class::cast).findFirst().orElseThrow();
                assertEquals("local-import.error." + variableFailure.get().getMessage(), notice.text().key());
                assertEquals(List.of("{" + variable + "}"), notice.text().arguments());
                assertTrue(stored.isEmpty());
                assertTrue(parsed.get().isEmpty());
            }
            variableFailure.set(null);
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "import-presets.field.0.template", DesktopUiNode.Value.text("D:/{artwork_id}/")));
            activate(model, "import-presets.apply");
            assertEquals(List.of(new top.sywyar.pixivdownload.plugin.api.gui.importing.LocalArtworkImports.Preset("D:/{artwork_id}/")), parsed.get());
            assertTrue(stored.isEmpty());
            assertTrue(pendingCount(model) > 0);
            activate(model, "config.app.local-import.presets.guide");
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                while (opened.get() == null) Thread.sleep(10);
            });
            assertEquals(guide, opened.get().toString());
            assertTrue(stored.isEmpty());
            assertTrue(pendingCount(model) > 0);
            save(model);
            assertEquals(encoded, stored.get("local-import.presets"));
        }
    }

    @Test
    void failedPinShowsTheStorageReasonAndKeepsTheRootDraft() throws Exception {
        String root = "download.root-folder";
        var stored = new HashMap<>(Map.of(root, "old-root"));
        var field = new GuiConfigFieldContribution(root, "fixture", "Root", GuiConfigFieldType.STRING, "old-root", 0);
        var listed = DesktopUiHost.GuiValue.of(Map.of("symbolicReferenced", true,
                "prefixes", List.of(Map.of("symbolic", true, "path", "old-root"))));
        var failed = DesktopUiHost.GuiValue.of(Map.of("success", false, "errors", List.of(Map.of("reason", "write-failed"))));
        try (var model = model(stored, Map.of(
                "coreConfigFields", args -> List.of(field),
                "coreConfigGroups", args -> List.of(new GuiConfigGroupContribution("fixture", "Fixture", 0)),
                "normalizeRootFolder", args -> args[0],
                "validateCoreConfigValue", args -> null,
                "guiGet", args -> "path-prefixes".equals(args[0]) ? new DesktopUiHost.GuiResponse(true, 200, listed, "", false)
                        : DesktopUiHost.GuiResponse.unreachable(),
                "guiPostJson", args -> {
                    assertEquals("path-prefixes/pin", args[0]);
                    return new DesktopUiHost.GuiResponse(true, 200, failed, "", false);
                }))) {
            awaitReady(model);
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "config.app.download.root-folder.input", DesktopUiNode.Value.text("new-root")));
            activate(model, "config.save");
            DesktopSnapshotAwaiter.awaitEnabled(model, "config.symbolic-pin.confirm");
            activate(model, "config.symbolic-pin.confirm");
            var snapshot = DesktopSnapshotAwaiter.await(model, state -> state.document().dialogs().stream()
                    .anyMatch(dialog -> dialog.id().equals("config.symbolic-pin.failed")));
            var message = descendants(snapshot.document().dialogs().getFirst().content())
                    .filter(DesktopUiNode.Text.class::isInstance).map(DesktopUiNode.Text.class::cast)
                    .map(DesktopUiNode.Text::text).filter(token -> token.key().equals("gui.config.symbolic-pin.failed")).findFirst().orElseThrow();
            assertEquals(List.of("gui.migrate-dir.reason.write-failed"), message.arguments());
            assertEquals("old-root", stored.get(root));
            assertTrue(pendingCount(model) > 0);
        }
    }

    @Test
    @DisplayName("存储失败没有字段错误时仍显示错误提示并保留草稿")
    void storageFailureHasErrorNoticeWithoutInvalidField() throws Exception {
        DesktopUiHost.ConfigFile file = new DesktopUiHost.ConfigFile() {
            public Map<String, String> readAll(Collection<String> keys) { return Map.of(); }
            public void writeAll(Map<String, String> values) { throw new AssertionError("unexpected write"); }
            public void removeAll(Collection<String> keys) { throw new AssertionError("unexpected removal"); }
            public DesktopUiHost.ConfigSnapshot snapshot() {
                throw new java.io.UncheckedIOException(new java.io.IOException("fixture storage unavailable"));
            }
            public void restore(DesktopUiHost.ConfigSnapshot snapshot) { throw new AssertionError("unexpected restore"); }
        };
        try (var model = model(new HashMap<>(), Map.of("applicationConfig", args -> file))) {
            select(model, "theme", "dark");
            activate(model, "config.save");
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                while (model.busy() || nodes(model).noneMatch(node -> node.id().equals("config.notice")))
                    Thread.sleep(10);
            });
            assertEquals("", ((DesktopUiNode.SettingsWorkspace) workspace(model)).invalidRow());
            assertTrue(pendingCount(model) > 0);
            assertEquals(DesktopUiNode.TextStyle.ERROR, nodes(model)
                    .filter(node -> node.id().equals("config.notice")).map(DesktopUiNode.Text.class::cast)
                    .findFirst().orElseThrow().style());
        }
    }

    @Test
    @DisplayName("FFmpeg 代理保留保存的启用状态，无效端口不替换为默认值")
    void ffmpegProxyPreservesExplicitConfiguration() throws Exception {
        Map<String, String> stored = new HashMap<>(Map.of(
                "proxy.enabled", "true", "proxy.host", "", "proxy.port", "17891"));
        try (var model = model(stored)) {
            assertTrue(model.proxySettings().enabled());
            assertEquals("", model.proxySettings().host());
            stored.put("proxy.port", "invalid-port");
            org.junit.jupiter.api.Assertions.assertThrows(NumberFormatException.class, model::proxySettings);
        }
    }

    @Test
    @DisplayName("保存结果区分成功与已保存但热更新失败")
    void saveNoticeReflectsApplicationResult() throws Exception {
        assertSaveNotice(200, DesktopUiNode.TextStyle.SUCCESS);
        assertSaveNotice(503, DesktopUiNode.TextStyle.WARNING);
    }

    private void assertSaveNotice(int status, DesktopUiNode.TextStyle style) throws Exception {
        var stored = new HashMap<String, String>();
        var field = new GuiConfigFieldContribution("fixture.value", "fixture", "Value", "",
                GuiConfigFieldType.STRING, "initial", 0, false,
                top.sywyar.pixivdownload.plugin.api.gui.GuiConfigEffect.HOT_RELOAD);
        try (var model = model(stored, Map.of(
                "coreConfigFields", args -> List.of(field),
                "coreConfigGroups", args -> List.of(new GuiConfigGroupContribution("fixture", "Fixture", 0)),
                "validateCoreConfigValue", args -> null,
                "guiPostJson", args -> new DesktopUiHost.GuiResponse(true, status, null, "", false)
        ))) {
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "config.app.fixture.value.input", DesktopUiNode.Value.text("changed")));
            save(model);
            assertEquals("changed", stored.get("fixture.value"));
            assertEquals(style, nodes(model).filter(node -> node.id().equals("config.notice"))
                    .map(DesktopUiNode.Text.class::cast).findFirst().orElseThrow().style());
        }
    }

    @Test
    @DisplayName("读取缺项不补写，外部保存同步未改字段并保留草稿")
    void synchronizesSavedValuesWithoutDiscardingDrafts() throws Exception {
        var fields = List.of(
                new GuiConfigFieldContribution("fixture.proxy", "fixture", "proxy", GuiConfigFieldType.STRING, "default", 1),
                new GuiConfigFieldContribution("fixture.other", "fixture", "other", GuiConfigFieldType.STRING, "", 2));
        Map<String, String> stored = new HashMap<>(Map.of("fixture.proxy", "saved-proxy"));
        try (var model = model(stored, Map.of(
                "coreConfigGroups", args -> List.of(new GuiConfigGroupContribution("fixture", "fixture", null, 1, true)),
                "coreConfigFields", args -> fields,
                "validateCoreConfigValue", args -> null))) {
            assertEquals(Map.of("fixture.proxy", "saved-proxy"), stored);
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "config.app.fixture.other.input", DesktopUiNode.Value.text("draft")));
            stored.put("fixture.proxy", "wizard-proxy");
            model.coreConfigValuesSaved(Map.of("fixture.proxy", "wizard-proxy"));
            model.rebuild();
            assertEquals(1, pendingCount(model));
            assertTrue(nodes(model).filter(DesktopUiNode.TextInput.class::isInstance)
                    .map(DesktopUiNode.TextInput.class::cast)
                    .anyMatch(input -> input.id().equals("config.app.fixture.proxy.input") && input.value().equals("wizard-proxy")));
            activate(model, "config.save");
            awaitReady(model);
            assertEquals("draft", stored.get("fixture.other"));
            assertEquals("wizard-proxy", stored.get("fixture.proxy"));
        }
    }

    @Test
    @DisplayName("插件分组未指定语言命名空间时沿用插件展示命名空间")
    void inheritsGroupTranslationNamespace() throws Exception {
        var field = new GuiConfigFieldContribution("demo.enabled", "demo", "enabled", GuiConfigFieldType.BOOL, "false", 1);
        var source = new DesktopUiPluginSnapshot("demo", false, "demo", 1, false, "demo-messages", "plugin.name",
                List.of(), List.of(new GuiConfigContribution(
                        List.of(new GuiConfigGroupContribution("demo", "group.name", 1)),
                        List.of(field), List.of())), List.of(), List.of(), List.of());
        DesktopUiHost.ConfigFile file = new DesktopUiHost.ConfigFile() {
            public Map<String, String> readAll(Collection<String> keys) { return Map.of("demo.enabled", "false"); }
            public void writeAll(Map<String, String> values) { throw new AssertionError("unexpected write"); }
            public void removeAll(Collection<String> keys) { throw new AssertionError("unexpected removal"); }
            public DesktopUiHost.ConfigSnapshot snapshot() { return new DesktopUiHost.ConfigSnapshot(false, List.of()); }
            public void restore(DesktopUiHost.ConfigSnapshot snapshot) { throw new AssertionError("unexpected rollback"); }
        };
        try (var model = model(new HashMap<>(), Map.of(
                "pluginConfig", args -> file,
                "snapshotCredentials", args -> new DesktopUiHost.CredentialSnapshot(false, new byte[0])
        ), () -> List.of(source))) {
            var categories = nodes(model).filter(DesktopUiNode.Choice.class::isInstance)
                    .map(DesktopUiNode.Choice.class::cast)
                    .filter(node -> node.id().equals("settings.categories")).findFirst().orElseThrow();
            var group = categories.options().stream().filter(option -> option.id().equals("config.demo"))
                    .findFirst().orElseThrow();
            assertEquals("demo-messages", group.label().namespace());
            assertEquals("group.name", group.label().key());
        }
    }

    @Test
    @DisplayName("保存按当前凭据检查必填，空框沿用、外部删除及显式清除不会误判")
    @SuppressWarnings("unchecked")
    void validatesEffectiveCredentialsBeforeSaving() throws Exception {
        var enabled = new GuiConfigFieldContribution("demo.enabled", "demo", "enabled", GuiConfigFieldType.BOOL, "false", 1);
        var secret = new GuiConfigFieldContribution("demo.secret", "demo", "secret", GuiConfigFieldType.PASSWORD, "", 2)
                .requiredWhen(GuiConfigCondition.isTrue("demo.enabled"));
        var label = new GuiConfigFieldContribution("demo.label", "demo", "label", GuiConfigFieldType.STRING, "kept", 3)
                .requiredWhen(GuiConfigCondition.notBlank("demo.secret"));
        var source = new DesktopUiPluginSnapshot("demo", false, "demo", 1, false, "demo", "demo",
                List.of(), List.of(new GuiConfigContribution(
                        List.of(new GuiConfigGroupContribution("demo", "demo", "demo", 1, true)),
                        List.of(enabled, secret, label), List.of())), List.of(), List.of(), List.of());
        Map<String, String> app = new HashMap<>();
        Map<String, String> plugin = new HashMap<>(Map.of("demo.enabled", "false", "demo.label", "kept"));
        Map<String, String> credentials = new HashMap<>();
        var unreadable = new java.util.concurrent.atomic.AtomicBoolean();
        var writes = new java.util.concurrent.atomic.AtomicInteger();
        DesktopUiHost.ConfigFile file = new DesktopUiHost.ConfigFile() {
            public Map<String, String> readAll(Collection<String> keys) { return Map.copyOf(plugin); }
            public void writeAll(Map<String, String> values) { writes.incrementAndGet(); plugin.putAll(values); }
            public void removeAll(Collection<String> keys) { keys.forEach(plugin::remove); }
            public DesktopUiHost.ConfigSnapshot snapshot() { return new DesktopUiHost.ConfigSnapshot(false, List.of()); }
            public void restore(DesktopUiHost.ConfigSnapshot snapshot) { throw new AssertionError("unexpected rollback"); }
        };
        try (var model = model(app, Map.of(
                "pluginConfig", args -> file,
                "readCredentials", args -> {
                    assertEquals("demo", args[0]);
                    if (unreadable.get()) throw new java.io.UncheckedIOException(new java.io.IOException("unavailable"));
                    return Map.copyOf(credentials);
                },
                "snapshotCredentials", args -> new DesktopUiHost.CredentialSnapshot(false, new byte[0]),
                "updateCredentials", args -> {
                    ((Map<String, String>) args[1]).forEach((key, value) -> {
                        if (value.isBlank()) credentials.remove(key); else credentials.put(key, value);
                    });
                    return null;
                }), () -> List.of(source))) {
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "config.demo.demo.enabled.input", DesktopUiNode.Value.bool(true)));
            select(model, "theme", "dark");
            for (String blank : List.of("", " \t")) {
                dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                        "config.demo.demo.secret.input", DesktopUiNode.Value.text(blank)));
                assertCredentialSaveRejected(model);
                assertEquals(0, writes.get());
                assertTrue(app.isEmpty());
                assertTrue(credentials.isEmpty());
            }
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "config.demo.demo.secret.input", DesktopUiNode.Value.text("fixture-secret")));
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "config.demo.demo.label.input", DesktopUiNode.Value.text("")));
            assertSaveRejected(model, "config.demo.demo.label.row");
            assertTrue(credentials.isEmpty());
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "config.demo.demo.label.input", DesktopUiNode.Value.text("kept")));
            save(model);
            assertEquals("true", plugin.get("demo.enabled"));
            assertEquals("fixture-secret", credentials.get("demo.secret"));
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "config.demo.demo.secret.input", DesktopUiNode.Value.text(" \t")));
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "config.demo.demo.label.input", DesktopUiNode.Value.text("")));
            assertSaveRejected(model, "config.demo.demo.label.row");
            assertEquals("kept", plugin.get("demo.label"));
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "config.demo.demo.label.input", DesktopUiNode.Value.text("updated")));
            save(model);
            assertEquals("fixture-secret", credentials.get("demo.secret"));
            assertEquals("gui.credential.status.saved", text(model, "config.demo.demo.secret.credential-status").key());
            assertFalse(plugin.containsKey("demo.secret"));
            assertFalse(app.containsKey("demo.secret"));
            select(model, "theme", "light");
            save(model);
            assertEquals("fixture-secret", credentials.get("demo.secret"));
            select(model, "theme", "dark");
            unreadable.set(true);
            assertCredentialSaveRejected(model);
            unreadable.set(false);
            credentials.clear();
            assertCredentialSaveRejected(model);
            assertEquals("light", app.get("app.theme"));
            credentials.put("demo.secret", "fixture-secret");
            activate(model, "config.demo.demo.secret.clear.button");
            awaitReady(model);
            assertEquals("fixture-secret", credentials.get("demo.secret"));
            assertCredentialSaveRejected(model);
            assertEquals("fixture-secret", credentials.get("demo.secret"));
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "config.demo.demo.enabled.input", DesktopUiNode.Value.bool(false)));
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "config.demo.demo.label.input", DesktopUiNode.Value.text("")));
            save(model);
            assertEquals("false", plugin.get("demo.enabled"));
            assertEquals("", plugin.get("demo.label"));
            assertTrue(credentials.isEmpty());
        }
    }

    @Test
    @DisplayName("凭据快照和失败回滚共享同一锁，锁前完成的并发轮换不会被覆盖")
    @SuppressWarnings("unchecked")
    void rollbackPreservesConcurrentCredentialRotation() throws Exception {
        var secret = new GuiConfigFieldContribution("demo.secret", "demo", "secret", GuiConfigFieldType.PASSWORD, "", 1);
        var source = new DesktopUiPluginSnapshot("demo", false, "demo", 1, false, "demo", "demo",
                List.of(), List.of(new GuiConfigContribution(
                        List.of(new GuiConfigGroupContribution("demo", "demo", "demo", 1, true)),
                        List.of(secret), List.of())), List.of(), List.of(), List.of());
        var lock = new java.util.concurrent.locks.ReentrantLock();
        var beforeLock = new java.util.concurrent.CountDownLatch(1);
        var rotated = new java.util.concurrent.CountDownLatch(1);
        var rolledBack = new java.util.concurrent.CountDownLatch(1);
        var rotationFailure = new AtomicReference<Throwable>();
        var saving = new java.util.concurrent.atomic.AtomicBoolean();
        var credentials = new HashMap<>(Map.of("demo.refresh", "old"));
        var rotation = new Thread(() -> {
            try {
                assertTrue(beforeLock.await(5, java.util.concurrent.TimeUnit.SECONDS));
                lock.lock();
                try { credentials.put("demo.refresh", "rotated"); }
                finally { lock.unlock(); }
            } catch (Throwable failure) { rotationFailure.set(failure); }
            finally { rotated.countDown(); }
        });
        DesktopUiHost.ConfigFile file = new DesktopUiHost.ConfigFile() {
            public Map<String, String> readAll(Collection<String> keys) { return Map.of(); }
            public void writeAll(Map<String, String> values) { throw new AssertionError("plaintext write"); }
            public void removeAll(Collection<String> keys) { }
            public DesktopUiHost.ConfigSnapshot snapshot() { return new DesktopUiHost.ConfigSnapshot(false, List.of()); }
            public void restore(DesktopUiHost.ConfigSnapshot snapshot) { throw new AssertionError("unexpected rollback"); }
        };
        try (var model = model(new HashMap<>(), Map.of(
                "pluginConfig", args -> file,
                "snapshotCredentials", args -> new DesktopUiHost.CredentialSnapshot(true,
                        credentials.get("demo.refresh").getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                "withCredentialLocks", args -> {
                    try {
                        if (saving.get()) {
                            beforeLock.countDown();
                            assertTrue(rotated.await(5, java.util.concurrent.TimeUnit.SECONDS));
                        }
                        lock.lock();
                        try { ((DesktopUiHost.IoOperation) args[1]).run(); }
                        finally { lock.unlock(); }
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt(); throw new AssertionError(failure);
                    } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
                    return null;
                },
                "updateCredentials", args -> {
                    credentials.putAll((Map<String, String>) args[1]);
                    throw new java.io.UncheckedIOException(new java.io.IOException("fixture write failed"));
                },
                "restoreCredentials", args -> {
                    assertTrue(lock.isHeldByCurrentThread());
                    credentials.clear();
                    credentials.put("demo.refresh", new String(((DesktopUiHost.CredentialSnapshot) args[1]).content(),
                            java.nio.charset.StandardCharsets.UTF_8));
                    rolledBack.countDown();
                    return null;
                }), () -> List.of(source))) {
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "config.demo.demo.secret.input", DesktopUiNode.Value.text("draft")));
            rotation.start();
            saving.set(true);
            activate(model, "config.save");
            assertTrue(rolledBack.await(5, java.util.concurrent.TimeUnit.SECONDS));
            awaitReady(model);
            rotation.join(5000);
            assertFalse(rotation.isAlive());
            assertEquals(null, rotationFailure.get());
            assertEquals(Map.of("demo.refresh", "rotated"), credentials);
            assertEquals(1, pendingCount(model));
        } finally {
            beforeLock.countDown();
            rotation.join(5000);
        }
    }

    @Test
    @DisplayName("重新加载补写普通默认值失败时，不回滚已成功的并发凭据轮换")
    void reloadRollbackPreservesConcurrentCredentialRotation() throws Exception {
        reloadPreservesConcurrentCredentialRotation(true);
    }

    @Test
    @DisplayName("重新加载在同一锁内读取和规划迁移，不用旧明文覆盖已成功轮换的凭据")
    void reloadMigrationPreservesConcurrentCredentialRotation() throws Exception {
        reloadPreservesConcurrentCredentialRotation(false);
    }

    @SuppressWarnings("unchecked")
    private void reloadPreservesConcurrentCredentialRotation(boolean failWrite) throws Exception {
        var secret = new GuiConfigFieldContribution("demo.secret", "demo", "secret", GuiConfigFieldType.PASSWORD, "", 1);
        var ordinary = new GuiConfigFieldContribution("demo.option", "demo", "option", GuiConfigFieldType.STRING, "default", 2);
        var source = new DesktopUiPluginSnapshot("demo", false, "demo", 1, false, "demo", "demo",
                List.of(), List.of(new GuiConfigContribution(
                        List.of(new GuiConfigGroupContribution("demo", "demo", "demo", 1, true)),
                        List.of(secret, ordinary), List.of())), List.of(), List.of(), List.of());
        var sources = new AtomicReference<List<DesktopUiPluginSnapshot>>(List.of());
        var lock = new java.util.concurrent.locks.ReentrantLock();
        var beforeLock = new java.util.concurrent.CountDownLatch(1);
        var rotated = new java.util.concurrent.CountDownLatch(1);
        var completed = new java.util.concurrent.CountDownLatch(1);
        var rotationFailure = new AtomicReference<Throwable>();
        var credentials = new HashMap<String, String>();
        var pluginValues = new HashMap<String, String>();
        if (failWrite) credentials.put("demo.secret", "old");
        else pluginValues.put("demo.secret", "legacy");
        var writes = new java.util.concurrent.atomic.AtomicInteger();
        var rollbacks = new java.util.concurrent.atomic.AtomicInteger();
        DesktopUiHost.ConfigFile application = new DesktopUiHost.ConfigFile() {
            public Map<String, String> readAll(Collection<String> keys) { return Map.of(); }
            public void writeAll(Map<String, String> values) { throw new AssertionError("unexpected application write"); }
            public void removeAll(Collection<String> keys) { throw new AssertionError("unexpected application removal"); }
            public DesktopUiHost.ConfigSnapshot snapshot() { return new DesktopUiHost.ConfigSnapshot(false, List.of()); }
            public void restore(DesktopUiHost.ConfigSnapshot snapshot) { }
        };
        DesktopUiHost.ConfigFile plugin = new DesktopUiHost.ConfigFile() {
            public Map<String, String> readAll(Collection<String> keys) { return Map.copyOf(pluginValues); }
            public void writeAll(Map<String, String> values) throws java.io.IOException {
                writes.incrementAndGet();
                assertEquals(Map.of("demo.option", "default"), values);
                if (failWrite) throw new java.io.IOException("fixture ordinary write failed");
                pluginValues.putAll(values);
            }
            public void removeAll(Collection<String> keys) { keys.forEach(pluginValues::remove); }
            public DesktopUiHost.ConfigSnapshot snapshot() { return new DesktopUiHost.ConfigSnapshot(false, List.of()); }
            public void restore(DesktopUiHost.ConfigSnapshot snapshot) { }
        };
        var rotation = new Thread(() -> {
            try {
                assertTrue(beforeLock.await(5, java.util.concurrent.TimeUnit.SECONDS));
                lock.lock();
                try { credentials.put("demo.secret", "rotated"); }
                finally { lock.unlock(); }
            } catch (Throwable failure) { rotationFailure.set(failure); }
            finally { rotated.countDown(); }
        });
        try (var model = model(new HashMap<>(), Map.of(
                "applicationConfig", args -> application,
                "pluginConfig", args -> plugin,
                "backendSnapshot", args -> new DesktopUiHost.BackendSnapshot(DesktopUiHost.BackendState.RUNNING, null),
                "readCredentials", args -> Map.copyOf(credentials),
                "snapshotCredentials", args -> new DesktopUiHost.CredentialSnapshot(true,
                        credentials.getOrDefault("demo.secret", "").getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                "withCredentialLocks", args -> {
                    assertTrue(Thread.holdsLock(application));
                    beforeLock.countDown();
                    try {
                        assertTrue(rotated.await(5, java.util.concurrent.TimeUnit.SECONDS));
                        lock.lock();
                        try { ((DesktopUiHost.IoOperation) args[1]).run(); }
                        finally { lock.unlock(); }
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt(); throw new AssertionError(failure);
                    } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
                    finally { completed.countDown(); }
                    return null;
                },
                "updateCredentials", args -> { credentials.putAll((Map<String, String>) args[1]); return null; },
                "restoreCredentials", args -> {
                    rollbacks.incrementAndGet();
                    credentials.clear();
                    credentials.put("demo.secret", new String(((DesktopUiHost.CredentialSnapshot) args[1]).content(),
                            java.nio.charset.StandardCharsets.UTF_8));
                    return null;
                }), sources::get)) {
            sources.set(List.of(source));
            rotation.start();
            activate(model, "config.reload");
            assertTrue(completed.await(5, java.util.concurrent.TimeUnit.SECONDS));
            awaitReady(model);
            rotation.join(5000);
            assertFalse(rotation.isAlive());
            assertEquals(null, rotationFailure.get());
            assertEquals(1, writes.get());
            assertEquals(failWrite ? 1 : 0, rollbacks.get());
            assertEquals(Map.of("demo.secret", "rotated"), credentials);
            assertFalse(pluginValues.containsKey("demo.secret"));
            assertEquals("", nodes(model).filter(DesktopUiNode.TextInput.class::isInstance)
                    .map(DesktopUiNode.TextInput.class::cast)
                    .filter(input -> input.id().equals("config.demo.demo.secret.input"))
                    .findFirst().orElseThrow().value());
        } finally {
            beforeLock.countDown();
            rotation.join(5000);
        }
    }

    @Test
    void validationSelectsPreviouslyHiddenGroup() throws Exception {
        var flag = new GuiConfigFieldContribution("fixture.flag", "main", "Flag", GuiConfigFieldType.BOOL, "false", 1);
        var value = new GuiConfigFieldContribution("fixture.value", "secondary", "Value", "", null,
                GuiConfigFieldType.STRING, "", 1, false, null, List.of(),
                List.of(GuiConfigCondition.equalsTo("fixture.flag", "never")), List.of(), null, null)
                .requiredWhen(GuiConfigCondition.isTrue("fixture.flag"));
        try (var model = model(new HashMap<>(), Map.of(
                "validateCoreConfigValue", args -> null,
                "coreConfigGroups", args -> List.of(new GuiConfigGroupContribution("main", "Main", 1),
                        new GuiConfigGroupContribution("secondary", "Secondary", 2)),
                "coreConfigFields", args -> List.of(flag, value)))) {
            var before = (DesktopUiNode.SettingsWorkspace) workspace(model);
            assertFalse(before.categories().options().stream().anyMatch(option -> option.id().equals("config.secondary")));
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "config.app.fixture.flag.input", DesktopUiNode.Value.bool(true)));
            assertSaveRejected(model, "config.app.fixture.value.row");
            var after = (DesktopUiNode.SettingsWorkspace) workspace(model);
            assertEquals(List.of("config.secondary"), after.categories().selectedIds());
            assertEquals(after.invalidRow(), after.locatedRow());
        }
    }

    private static void assertCredentialSaveRejected(ComposeDesktopUiModel model) {
        assertSaveRejected(model, "config.demo.demo.secret.row");
    }

    private static void assertSaveRejected(ComposeDesktopUiModel model, String rowId) {
        activate(model, "config.save");
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            while (model.busy() || nodes(model).filter(DesktopUiNode.SettingsWorkspace.class::isInstance)
                    .map(DesktopUiNode.SettingsWorkspace.class::cast)
                    .noneMatch(workspace -> workspace.invalidRow().equals(rowId))) Thread.sleep(10);
        });
        var workspace = nodes(model).filter(DesktopUiNode.SettingsWorkspace.class::isInstance)
                .map(DesktopUiNode.SettingsWorkspace.class::cast).findFirst().orElseThrow();
        assertEquals(rowId, workspace.invalidRow());
    }

    @Test
    @DisplayName("条件必填拒绝引用缺席字段，健康字段继续显示")
    void rejectsUnavailableRequiredCondition() throws Exception {
        var required = new GuiConfigFieldContribution(
                "demo.value",
                "demo",
                "value",
                GuiConfigFieldType.STRING,
                "",
                1
        ).requiredWhen(GuiConfigCondition.isTrue("missing"));
        var healthy = new GuiConfigFieldContribution(
                "demo.healthy",
                "demo",
                "healthy",
                GuiConfigFieldType.STRING,
                "",
                2
        );
        try (var model = model(new HashMap<>(Map.of("demo.healthy", "")), Map.of(
                "coreConfigGroups", args -> List.of(new GuiConfigGroupContribution("demo", "demo", null, 1, true)),
                "coreConfigFields", args -> List.of(required, healthy)))) {
            assertFalse(nodes(model).anyMatch(node -> node.id().equals("config.app.demo.value.input")));
            assertTrue(nodes(model).anyMatch(node -> node.id().equals("config.app.demo.healthy.input")));
        }
    }

    @Test
    @DisplayName("完整保存草稿检查条件必填，拦截未编辑空值且不写入其它设置")
    void validatesRequiredFieldsBeforeAnyWrite() throws Exception {
        var enabled = new GuiConfigFieldContribution(
                "demo.enabled",
                "demo",
                "enabled",
                GuiConfigFieldType.BOOL,
                "false",
                1
        );
        var value = new GuiConfigFieldContribution(
                "demo.value",
                "demo",
                "value",
                GuiConfigFieldType.STRING,
                "",
                2
        ).requiredWhen(GuiConfigCondition.isTrue("demo.enabled"));
        Map<String, java.util.function.Function<Object[], Object>> fields = Map.of(
                "validateCoreConfigValue", args -> null,
                "coreConfigGroups", args -> List.of(new GuiConfigGroupContribution("demo", "demo", null, 1, true)),
                "coreConfigFields", args -> List.of(enabled, value));
        for (String blank : List.of("", " \t")) {
            Map<String, String> stored = new HashMap<>(Map.of("demo.enabled", "false", "demo.value", blank));
            try (var model = model(stored, fields)) {
                dispatch(model, new DesktopUiNode.Event(
                        DesktopUiNode.EventType.CHANGE,
                        "config.app.demo.enabled.input",
                        DesktopUiNode.Value.bool(true)
                ));
                select(model, "theme", "dark");
                assertTrue(nodes(model).filter(DesktopUiNode.Toggle.class::isInstance)
                        .map(DesktopUiNode.Toggle.class::cast).filter(node -> node.id().equals("config.app.demo.enabled.input"))
                        .findFirst().orElseThrow().selected());
                assertTrue(nodes(model).filter(node -> node.id().equals("config.save"))
                        .map(DesktopUiNode.Button.class::cast).findFirst().orElseThrow().enabled());
                activate(model, "config.save");
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                    while (model.busy() || nodes(model).filter(DesktopUiNode.SettingsWorkspace.class::isInstance)
                            .map(DesktopUiNode.SettingsWorkspace.class::cast)
                            .noneMatch(workspace -> !workspace.invalidRow().isEmpty())) Thread.sleep(10);
                });
                assertEquals(Map.of("demo.enabled", "false", "demo.value", blank), stored);
                var workspace = nodes(model).filter(DesktopUiNode.SettingsWorkspace.class::isInstance)
                        .map(DesktopUiNode.SettingsWorkspace.class::cast).findFirst().orElseThrow();
                assertEquals("config.app.demo.value.row", workspace.invalidRow());
                assertEquals(DesktopUiNode.TextStyle.ERROR, nodes(model)
                        .filter(node -> node.id().equals("config.notice")).map(DesktopUiNode.Text.class::cast)
                        .findFirst().orElseThrow().style());
                assertEquals(workspace.invalidRow(), workspace.locatedRow());
                dispatch(model, new DesktopUiNode.Event(
                        DesktopUiNode.EventType.CHANGE,
                        "config.app.demo.value.input",
                        DesktopUiNode.Value.text("fixture/custom")
                ));
                save(model);
                assertEquals("true", stored.get("demo.enabled"));
                assertEquals("fixture/custom", stored.get("demo.value"));
            }
            stored = new HashMap<>(Map.of("demo.enabled", "false", "demo.value", "fixture/custom"));
            try (var model = model(stored, fields)) {
                dispatch(model, new DesktopUiNode.Event(
                        DesktopUiNode.EventType.CHANGE,
                        "config.app.demo.value.input",
                        DesktopUiNode.Value.text(blank)
                ));
                save(model);
                assertEquals(blank, stored.get("demo.value"));
            }
        }
    }

    @Test
    @DisplayName("首次加载缺项或默认配置时没有未保存更改")
    void startsCleanWithMissingOrDefaultPreferences() throws Exception {
        for (Map<String, String> stored : List.of(
                Map.<String, String>of(),
                Map.of(
                        "app.language", "",
                        "app.gui-provider", "",
                        "app.theme", "system",
                        "app.config-menu-expand-all", "false"
                ),
                Map.of(
                        "app.language", "en-US",
                        "app.gui-provider", "compose",
                        "app.theme", "dark",
                        "app.config-menu-expand-all", "false"
                ),
                Map.of(
                        "app.language", "unknown",
                        "app.gui-provider", "unavailable",
                        "app.theme", "unavailable",
                        "app.config-menu-expand-all", ""
                )
        )) {
            Map<String, String> config = new HashMap<>(stored);
            try (ComposeDesktopUiModel model = model(config)) {
                assertEquals(0, pendingCount(model), stored.toString());
                assertFalse(nodes(model).anyMatch(node -> node.id().equals("settings.impact.effect")));
                save(model);
                assertEquals(stored, config);
                assertFalse(nodes(model).filter(node -> node.id().equals("config.save"))
                        .map(DesktopUiNode.Button.class::cast).findFirst().orElseThrow().enabled());
            }
        }
    }

    @Test
    @DisplayName("进入 Compose 不改写 Swing 展开偏好也不显示该设置")
    void preservesExpandedMenusOnEnteringCompose() throws Exception {
        Map<String, String> stored = new HashMap<>(Map.of(
                "app.config-menu-expand-all", "true",
                "app.theme", "dark",
                "unrelated.value", "keep"
        ));
        try (ComposeDesktopUiModel model = model(stored)) {
            assertEquals("true", stored.get("app.config-menu-expand-all"));
            assertEquals("dark", stored.get("app.theme"));
            assertEquals("keep", stored.get("unrelated.value"));
            assertFalse(nodes(model).anyMatch(node -> node.id().contains("config-menu-expand-all")));
            assertEquals(0, pendingCount(model));
            model.loadConfiguration();
            model.rebuild();
            assertEquals(0, pendingCount(model));
            assertEquals("true", stored.get("app.config-menu-expand-all"));
        }
    }

    @Test
    @DisplayName("界面偏好的编辑与还原准确计数且保存后归零")
    void tracksEditsRevertsAndSave() throws Exception {
        Locale originalLocale = Locale.getDefault();
        Map<String, String> stored = new HashMap<>();
        try (ComposeDesktopUiModel model = model(stored)) {
            select(model, "language", "en-US");
            assertEquals(1, pendingCount(model));
            select(model, "provider", "alternate");
            assertEquals(2, pendingCount(model));
            assertEquals("gui.compose.settings.effect.process", text(model, "settings.impact.effect").key());
            select(model, "theme", "dark");
            assertEquals(3, pendingCount(model));
            model.loadConfiguration();
            model.rebuild();
            assertEquals(3, pendingCount(model));

            select(model, "language", "follow-system");
            select(model, "provider", "compose");
            select(model, "theme", "system");
            assertEquals(0, pendingCount(model));
            save(model);
            assertEquals(Map.of(), stored);

            select(model, "theme", "dark");
            assertEquals(1, pendingCount(model));
            assertEquals("gui.compose.settings.effect.immediate", text(model, "settings.impact.effect").key());
            save(model);
            assertEquals("dark", stored.get("app.theme"));
            assertEquals(0, pendingCount(model));
            model.loadConfiguration();
            model.rebuild();
            assertEquals(0, pendingCount(model));
        } finally {
            Locale.setDefault(originalLocale);
        }
        try (ComposeDesktopUiModel model = model(stored)) {
            assertEquals(0, pendingCount(model));
        }
    }

    @Test
    @DisplayName("重新加载已删除的界面偏好时使用默认基线")
    void reloadsDefaultsAfterStoredPreferencesAreRemoved() throws Exception {
        Map<String, String> stored = new HashMap<>(Map.of("app.theme", "dark"));
        try (ComposeDesktopUiModel model = model(stored)) {
            stored.clear();
            model.loadConfiguration();
            model.rebuild();
            assertEquals(0, pendingCount(model));
            DesktopUiNode.Choice theme = (DesktopUiNode.Choice) nodes(model)
                    .filter(node -> node.id().equals("interface.theme.input"))
                    .findFirst().orElseThrow();
            assertEquals(List.of("system"), theme.selectedIds());
        }
    }

    @Test
    @DisplayName("重新加载前允许保留草稿，确认后恢复文件值且不写配置")
    void confirmsBeforeDiscardingDrafts() throws Exception {
        Map<String, String> stored = new HashMap<>();
        try (ComposeDesktopUiModel model = model(stored)) {
            select(model, "theme", "dark");
            activate(model, "config.reload");
            assertEquals("config.reload.dialog", model.snapshot().document().dialogs().get(0).id());
            assertEquals(1, pendingCount(model));
            activate(model, "config.reload.cancel");
            assertEquals(1, pendingCount(model));
            activate(model, "config.reload");
            activate(model, "config.reload.confirm");
            assertEquals(0, pendingCount(model));
            assertEquals(Map.of(), stored);
            assertEquals(List.of(), model.snapshot().document().dialogs());
        }
    }

    @Test
    @DisplayName("放弃修改恢复语言与主题预览且不写配置")
    void restoresSavedPreviewsWhenDiscarded() throws Exception {
        Locale previous = Locale.getDefault();
        Map<String, String> stored = new HashMap<>(Map.of("app.language", "en-US", "app.theme", "light"));
        try (ComposeDesktopUiModel model = model(stored)) {
            select(model, "language", "follow-system");
            Locale.setDefault(Locale.JAPAN);
            select(model, "theme", "dark");
            assertEquals("dark", model.themePreference());
            assertEquals("light", stored.get("app.theme"));
            activate(model, "config.reload");
            activate(model, "config.reload.confirm");
            assertEquals(Locale.US, Locale.getDefault());
            assertEquals("light", model.themePreference());
            assertEquals(0, pendingCount(model));
            assertEquals(Map.of("app.language", "en-US", "app.theme", "light"), stored);
        } finally { Locale.setDefault(previous); }
    }

    @Test
    void storageMigrationRequiresExplicitConfirmationAndDoesNotSaveSettings() throws Exception {
        var stored = new HashMap<>(Map.of(DesktopUiHost.WORK_STORAGE_SELECTOR, "file:/"));
        var token = java.util.UUID.randomUUID();
        var starts = new java.util.concurrent.atomic.AtomicInteger();
        var migration = new top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration() {
            public Plan preview() { return new Plan(token, "file:/", 0, 0, 1, java.util.List.of()); }
            public Task start(java.util.UUID submitted) {
                assertEquals(token, submitted);
                starts.incrementAndGet();
                return new Task(java.util.UUID.randomUUID(), State.RUNNING, 0, 0, 0, null, "", null, null, null, Map.of());
            }
            public Optional<Task> current() { return Optional.empty(); }
            public Task cancel(java.util.UUID id) { throw new AssertionError(); }
        };
        var field = new GuiConfigFieldContribution(DesktopUiHost.WORK_STORAGE_SELECTOR, "work-storage", "Target", "", null,
                GuiConfigFieldType.ENUM, "file:/", 0, false, top.sywyar.pixivdownload.plugin.api.gui.GuiConfigEffect.PROCESS_RESTART,
                List.of("file:/"), List.of(), List.of(), null, null);
        try (var model = model(stored, Map.of(
                "coreConfigGroups", args -> List.of(new GuiConfigGroupContribution("work-storage", "Storage", 1)),
                "coreConfigFields", args -> List.of(field),
                "workStorageMigration", args -> Optional.of(migration)))) {
            activate(model, "storage.migration.preview");
            DesktopSnapshotAwaiter.awaitEnabled(model, "storage.migration.start");
            assertEquals(0, starts.get());
            activate(model, "storage.migration.dismiss");
            activate(model, "storage.migration.preview");
            DesktopSnapshotAwaiter.awaitEnabled(model, "storage.migration.start");
            activate(model, "storage.migration.start");
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                while (model.busy() || starts.get() == 0) Thread.sleep(10);
            });
            assertEquals(1, starts.get());
            assertEquals(Map.of(DesktopUiHost.WORK_STORAGE_SELECTOR, "file:/"), stored);
        }
    }

    private static void activate(ComposeDesktopUiModel model, String id) {
        dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.ACTIVATE, id, DesktopUiNode.Value.empty()));
    }

    private static void dispatch(ComposeDesktopUiModel model, DesktopUiNode.Event event) {
        synchronized (model) {
            model.dispatch(model.snapshot(), event);
        }
    }

    @Test
    @DisplayName("状态刷新复用设置页，编辑后的草稿和保存绑定仍然有效")
    void statusRefreshReusesSettingsWithoutLosingDraftsOrActions() throws Exception {
        Map<String, String> stored = new HashMap<>();
        try (ComposeDesktopUiModel model = model(stored)) {
            synchronized (model) {
                model.rebuild();
                DesktopUiNode original = workspace(model);
                var securityPage = model.snapshot().document().pages().stream().filter(page -> page.id().equals("security")).findFirst().orElseThrow();
                var aboutPage = model.snapshot().document().pages().stream().filter(page -> page.id().equals("about")).findFirst().orElseThrow();
                model.rebuildStatus();
                assertSame(original, workspace(model));
                assertSame(securityPage, model.snapshot().document().pages().stream().filter(page -> page.id().equals("security")).findFirst().orElseThrow());
                assertSame(aboutPage, model.snapshot().document().pages().stream().filter(page -> page.id().equals("about")).findFirst().orElseThrow());
                select(model, "theme", "dark");
                assertNotSame(original, workspace(model));
                assertEquals(1, pendingCount(model));
                DesktopUiNode edited = workspace(model);
                long interaction = model.snapshot().interactionRevisions().get("interface.theme.input");
                model.rebuildStatus();
                assertSame(edited, workspace(model));
                assertEquals(interaction, model.snapshot().interactionRevisions().get("interface.theme.input"));
            }
            save(model);
            assertEquals("dark", stored.get("app.theme"));
            assertEquals(0, pendingCount(model));
        }
    }

    @Test
    @DisplayName("语言、忙碌状态和插件来源变化使状态刷新中的设置页失效")
    void statusRefreshInvalidatesSettingsForLocaleBusyStateAndSources() throws Exception {
        Locale previous = Locale.getDefault();
        AtomicReference<List<DesktopUiPluginSnapshot>> sources = new AtomicReference<>(List.of());
        try (ComposeDesktopUiModel model = model(new HashMap<>(), Map.of(), sources::get)) {
            synchronized (model) {
                model.rebuild();
                DesktopUiNode original = workspace(model);
                Locale.setDefault(previous.equals(Locale.US) ? Locale.JAPAN : Locale.US);
                model.rebuildStatus();
                assertNotSame(original, workspace(model));
                sources.set(List.of(new DesktopUiPluginSnapshot(
                        "third",
                        false,
                        "third",
                        1,
                        true,
                        null,
                        "",
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of()
                )));
                model.rebuildStatus();
                assertTrue(providerChoice(model).options().stream().anyMatch(option -> option.id().equals("third")));
                long interaction = model.snapshot().interactionRevisions().get("interface.provider.input");
                sources.set(List.of(new DesktopUiPluginSnapshot(
                        "third",
                        false,
                        "third",
                        2,
                        true,
                        null,
                        "",
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of()
                )));
                model.rebuildStatus();
                assertTrue(model.snapshot().interactionRevisions().get("interface.provider.input") > interaction);
                model.setBusy(true);
                model.rebuildStatus();
                assertFalse(providerChoice(model).enabled());
                assertTrue(((DesktopUiNode.SecurityOverview) pageContent(model, "security")).busy());
                model.setBusy(false);
                model.rebuildStatus();
                assertTrue(providerChoice(model).enabled());
                assertFalse(((DesktopUiNode.SecurityOverview) pageContent(model, "security")).busy());
                sources.set(List.of());
                model.rebuildStatus();
                assertFalse(providerChoice(model).options().stream().anyMatch(option -> option.id().equals("third")));
            }
        } finally {
            Locale.setDefault(previous);
        }
    }

    private static DesktopUiNode workspace(ComposeDesktopUiModel model) {
        return nodes(model).filter(node -> node instanceof DesktopUiNode.SettingsWorkspace).findFirst().orElseThrow();
    }

    private static DesktopUiNode pageContent(ComposeDesktopUiModel model, String id) {
        return ((DesktopUiNode.Surface) model.snapshot().document().pages().stream()
                .filter(page -> page.id().equals(id)).findFirst().orElseThrow().content()).content();
    }

    @Test
    void obsoleteSingleChoiceCanBeRepairedAndSaved() throws Exception {
        var stored = new HashMap<>(Map.of("fixture.mode", "retired"));
        var field = new GuiConfigFieldContribution("fixture.mode", "fixture", "Mode", "", null,
                GuiConfigFieldType.ENUM, "only", 1, false, top.sywyar.pixivdownload.plugin.api.gui.GuiConfigEffect.HOT_RELOAD,
                List.of("only"), List.of(), List.of(), null, null);
        try (var model = model(stored, Map.of(
                "coreConfigGroups", args -> List.of(new GuiConfigGroupContribution("fixture", "Fixture", 1)),
                "coreConfigFields", args -> List.of(field), "validateCoreConfigValue", args -> null,
                "guiPostJson", args -> DesktopUiHost.GuiResponse.unreachable()))) {
            var id = "config.app.fixture.mode.input";
            var choice = (DesktopUiNode.Choice) nodes(model).filter(n -> n.id().equals(id)).findFirst().orElseThrow();
            assertTrue(choice.selectedIds().isEmpty());
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.SELECTION, id,
                    DesktopUiNode.Value.selection(choice.options().getFirst().id())));
            assertFalse(nodes(model).anyMatch(n -> n.id().equals(id)));
            assertEquals("retired", stored.get("fixture.mode"));
            save(model);
            assertEquals("only", stored.get("fixture.mode"));
        }
    }

    private static DesktopUiNode.Choice providerChoice(ComposeDesktopUiModel model) {
        return (DesktopUiNode.Choice) nodes(model).filter(node -> node.id().equals("interface.provider.input"))
                .findFirst().orElseThrow();
    }

    private static void select(ComposeDesktopUiModel model, String preference, String value) {
        dispatch(model, new DesktopUiNode.Event(
                DesktopUiNode.EventType.SELECTION,
                "interface." + preference + ".input",
                DesktopUiNode.Value.selection(value)
        ));
    }

    @Test
    @DisplayName("后台操作结束时，忙碌状态解除后立即读到的已是新快照")
    void idleModelAlreadyPublishedItsSnapshot() throws Exception {
        var finishing = new java.util.concurrent.atomic.AtomicBoolean();
        var publishing = new java.util.concurrent.CountDownLatch(1);
        var observed = new java.util.concurrent.CountDownLatch(1);
        try (var model = model(new HashMap<>(), Map.of(), () -> {
            // 结束时的快照停在生成途中，留出时间让测试线程读取忙碌状态。
            if (finishing.getAndSet(false)) {
                publishing.countDown();
                try { observed.await(200, java.util.concurrent.TimeUnit.MILLISECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            return List.of();
        })) {
            model.runBusy(() -> finishing.set(true));
            assertTrue(publishing.await(5, java.util.concurrent.TimeUnit.SECONDS));
            long working = model.snapshot().revision();
            assertFalse(model.busy());
            long idle = model.snapshot().revision();
            observed.countDown();
            assertTrue(idle > working);
        }
    }

    static void save(ComposeDesktopUiModel model) {
        awaitReady(model);
        activate(model, "config.save");
        awaitReady(model);
        assertEquals(0, pendingCount(model));
    }

    static void awaitReady(ComposeDesktopUiModel model) {
        DesktopSnapshotAwaiter.awaitEnabled(model, "config.reload");
    }

    private static int pendingCount(ComposeDesktopUiModel model) {
        return nodes(model).filter(node -> node.id().equals("settings.unsaved-count"))
                .map(DesktopUiNode.Text.class::cast).map(node -> Integer.parseInt(node.text().arguments().get(0))).findFirst().orElse(0);
    }

    private static DesktopUiNode.TextToken text(ComposeDesktopUiModel model, String id) {
        DesktopUiNode.Text text = (DesktopUiNode.Text) nodes(model)
                .filter(node -> node.id().equals(id))
                .findFirst().orElseThrow();
        return text.text();
    }

    private static Stream<DesktopUiNode> nodes(ComposeDesktopUiModel model) {
        return model.snapshot().document().pages().stream()
                .filter(page -> page.id().equals("settings"))
                .flatMap(page -> descendants(page.content()));
    }

    private static Stream<DesktopUiNode> descendants(DesktopUiNode node) {
        return Stream.concat(Stream.of(node), node.childNodes().stream().flatMap(DesktopConfigurationControllerTest::descendants));
    }

    static ComposeDesktopUiModel model(Map<String, String> stored) {
        return model(stored, Map.of());
    }

    static ComposeDesktopUiModel model(Map<String, String> stored,
            Map<String, java.util.function.Function<Object[], Object>> overrides) {
        return model(stored, overrides, List::of);
    }

    static ComposeDesktopUiModel model(Map<String, String> stored,
            Map<String, java.util.function.Function<Object[], Object>> overrides,
            java.util.function.Supplier<List<DesktopUiPluginSnapshot>> sources) {
        DesktopUiHost.ConfigFile config = new DesktopUiHost.ConfigFile() {
            @Override
            public Map<String, String> readAll(Collection<String> keys) {
                Map<String, String> result = new HashMap<>(stored);
                result.keySet().retainAll(keys);
                return result;
            }

            @Override
            public void writeAll(Map<String, String> values) { stored.putAll(values); }

            @Override
            public void removeAll(Collection<String> keys) { keys.forEach(stored::remove); }

            @Override
            public DesktopUiHost.ConfigSnapshot snapshot() {
                return new DesktopUiHost.ConfigSnapshot(false, List.of());
            }

            @Override
            public void restore(DesktopUiHost.ConfigSnapshot snapshot) {
                throw new AssertionError("unexpected rollback");
            }
        };
        DesktopUiHost host = (DesktopUiHost) Proxy.newProxyInstance(
                DesktopUiHost.class.getClassLoader(),
                new Class<?>[]{DesktopUiHost.class},
                (proxy, method, arguments) -> {
                    if (overrides.containsKey(method.getName())) {
                        try { return overrides.get(method.getName()).apply(arguments); }
                        catch (java.io.UncheckedIOException failure) { throw failure.getCause(); }
                    }
                    switch (method.getName()) {
                        case "applicationName": return "PixivDownloader";
                        case "applicationBuildChannel": return DesktopUiHost.BuildChannel.UNKNOWN;
                        case "applicationConfig", "pluginConfig": return config;
                        case "supportsDatabaseFileSelection": return true;
                        case "defaultBackfillOptions": return new DesktopUiHost.BackfillOptions(
                                "data/test.db", "localhost", 8080, false, 1000, 0, false
                        );
                        case "loadImageClassifierSettings": return new DesktopUiHost.ImageClassifierSettings(
                                "", false, "http://localhost:6999", List.of()
                        );
                        case "backendPort": return arguments[0];
                        case "backendUri": return java.net.URI.create("https://app.example.test:8124" + arguments[0]);
                        case "backendSnapshot": return new DesktopUiHost.BackendSnapshot(DesktopUiHost.BackendState.STOPPED, null);
                        case "maintenanceSnapshot": return new DesktopUiHost.MaintenanceSnapshot(false, "", 0, 0, "", 0, 0, 0);
                        case "onboardingState": return new DesktopUiHost.OnboardingSnapshot(true, true, 0, true, true);
                        case "message", "requireSafeConfigKey", "requireSafeConfigValue": return arguments[0];
                        case "visibleLocales": return List.of(new DesktopUiHost.UiLocale("en-US", "English", "_en"));
                        case "matchLocale": return "en-US".equals(arguments[0])
                                ? Optional.of(new DesktopUiHost.UiLocale("en-US", "English", "_en")) : Optional.empty();
                        case "detectSystemLocale": return Locale.US;
                        case "guiGet", "controlCenterSnapshot": return DesktopUiHost.GuiResponse.unreachable();
                        case "withCredentialLocks":
                            ((DesktopUiHost.IoOperation) arguments[1]).run();
                            return null;
                    }
                    Class<?> type = method.getReturnType();
                    if (type == boolean.class) return false;
                    if (type == int.class) return 0;
                    if (type == String.class) return "";
                    if (type == List.class) return List.of();
                    if (type == Map.class) return Map.of();
                    if (type == Set.class) return Set.of();
                    if (type == Optional.class) return Optional.empty();
                    if (type == AutoCloseable.class) return (AutoCloseable) () -> {};
                    throw new AssertionError("unexpected host call: " + method.getName());
                }
        );
        DesktopUiPluginSnapshot provider = new DesktopUiPluginSnapshot(
                "compose", false, "compose", 1, true, null, "",
                List.of(), List.of(), List.of(), List.of(), List.of()
        );
        DesktopUiPluginSnapshot alternate = new DesktopUiPluginSnapshot(
                "alternate", false, "alternate", 1, true, null, "",
                List.of(), List.of(), List.of(), List.of(), List.of()
        );
        ComposeDesktopUiModel model = new ComposeDesktopUiModel(
                8080, ".", Path.of("config.yaml"), "compose", host,
                () -> java.util.stream.Stream.concat(java.util.stream.Stream.of(provider, alternate), sources.get().stream()).toList()
        );
        awaitReady(model);
        return model;
    }
}
