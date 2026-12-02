package top.sywyar.pixivdownload.guicompose.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode;
import top.sywyar.pixivdownload.plugin.api.gui.*;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class SettingsContributionTest {
    @Test
    @DisplayName("预设和手动清空字段可预览空值，保存时不写入显示占位符")
    void previewsBlankChangesWithoutChangingStoredValues() throws Exception {
        for (String blank : List.of("", "  ")) {
            var group = new GuiConfigGroupContribution("sample", "sample.title", "sample", 1, true);
            var fields = List.of(
                    new GuiConfigFieldContribution("sample.address", "sample", "sample.address.label", GuiConfigFieldType.STRING, "", 1),
                    new GuiConfigFieldContribution("sample.optional", "sample", "sample.optional.label", GuiConfigFieldType.STRING, "", 2));
            var preset = new GuiConfigPresetContribution("example", "sample.preset", "", "sample", null, 1,
                    null, "", Map.of("sample.address", "preset-value", "sample.optional", blank), List.of(), null);
            var section = new GuiConfigSectionContribution(
                    "sample.connection", "sample", "", "", "sample", GuiConfigSectionLayout.FIELD_LIST, 1,
                    List.of(new GuiConfigFieldLayoutContribution("sample.address", "", "", 1),
                            new GuiConfigFieldLayoutContribution("sample.optional", "", "", 2)),
                    List.of(), List.of(preset));
            var source = new DesktopUiPluginSnapshot("sample", false, "sample", 1, false, "sample", "sample.title",
                    List.of(), List.of(new GuiConfigContribution(List.of(group), fields, List.of(section))), List.of(), List.of(), List.of());
            Map<String, String> stored = new HashMap<>(Map.of("sample.address", blank, "sample.optional", "previous-value"));
            DesktopUiHost.ConfigFile plugin = (DesktopUiHost.ConfigFile) Proxy.newProxyInstance(
                    DesktopUiHost.ConfigFile.class.getClassLoader(), new Class<?>[]{DesktopUiHost.ConfigFile.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        case "readAll" -> Map.copyOf(stored);
                        case "snapshot" -> new DesktopUiHost.ConfigSnapshot(false, List.of());
                        case "writeAll" -> {
                            ((Map<?, ?>) args[0]).forEach((key, value) -> stored.put((String) key, (String) value));
                            yield null;
                        }
                        default -> throw new AssertionError("unexpected config call: " + method.getName());
                    });
            try (var model = DesktopConfigurationControllerTest.model(new HashMap<>(),
                    Map.of("pluginConfig", args -> plugin), () -> List.of(source))) {
                var choice = nodes(workspace(model)).filter(DesktopUiNode.Choice.class::isInstance)
                        .map(DesktopUiNode.Choice.class::cast).filter(node -> node.id().endsWith(".preset.input"))
                        .findFirst().orElseThrow();
                dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.SELECTION,
                        choice.id(), DesktopUiNode.Value.selection(choice.options().get(0).id())));
                var changes = workspace(model).changes();
                assertEquals(2, changes.size());
                var address = changes.stream().filter(change -> change.rowId().equals("config.sample.sample.address.row")).findFirst().orElseThrow();
                var optional = changes.stream().filter(change -> change.rowId().equals("config.sample.sample.optional.row")).findFirst().orElseThrow();
                assertEquals("—", address.before().fallback());
                assertEquals("preset-value", address.after().fallback());
                assertEquals("previous-value", optional.before().fallback());
                assertEquals("—", optional.after().fallback());

                dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.ACTIVATE, "config.save", DesktopUiNode.Value.empty()));
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                    while (model.busy() || !workspace(model).changes().isEmpty()) Thread.sleep(10);
                });
                assertEquals(Map.of("sample.address", "preset-value", "sample.optional", blank), stored);
                dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.ACTIVATE, "config.restart.later", DesktopUiNode.Value.empty()));
                dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                        "config.sample.sample.address.input", DesktopUiNode.Value.text(blank)));
                assertEquals(1, workspace(model).changes().size());
                assertEquals("preset-value", workspace(model).changes().get(0).before().fallback());
                assertEquals("—", workspace(model).changes().get(0).after().fallback());
            }
        }
    }

    @Test
    @DisplayName("搜索可定位未选中的插件分组，秘密不进入摘要且保存失败保留草稿")
    void locatesContributedCardsWithoutExposingSecrets() throws Exception {
        var group = new GuiConfigGroupContribution("sample", "sample.title", "sample", 1, true);
        var fields = List.of(
                new GuiConfigFieldContribution("sample.address", "sample", "sample.address.label", GuiConfigFieldType.STRING, "local", 1),
                new GuiConfigFieldContribution("sample.secret", "sample", "sample.secret.label", GuiConfigFieldType.PASSWORD, "", 2),
                new GuiConfigFieldContribution("sample.other-secret", "sample", "sample.other-secret.label", GuiConfigFieldType.PASSWORD, "", 3));
        var section = new GuiConfigSectionContribution("sample.connection", "sample", GuiConfigSectionLayout.CARD_SWITCHER, 1,
                List.of(new GuiConfigFieldLayoutContribution("sample.address", "first", "sample.first", 1),
                        new GuiConfigFieldLayoutContribution("sample.secret", "second", "sample.second", 2)));
        var source = new DesktopUiPluginSnapshot("sample", false, "sample", 1, false, "sample", "sample.title",
                List.of(), List.of(new GuiConfigContribution(List.of(group), fields, List.of(section))), List.of(), List.of(), List.of());
        DesktopUiHost.ConfigFile plugin = (DesktopUiHost.ConfigFile) Proxy.newProxyInstance(
                DesktopUiHost.ConfigFile.class.getClassLoader(), new Class<?>[]{DesktopUiHost.ConfigFile.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("readAll")) return Map.of("sample.address", "local");
                    throw new AssertionError("unexpected plugin write");
                });
        try (var model = DesktopConfigurationControllerTest.model(new HashMap<>(), Map.of(
                "pluginConfig", args -> plugin,
                "readCredentials", args -> Map.of("sample.secret", "stored-secret-must-stay-private"),
                "updateCredentials", args -> fail("clearing the draft must not write credentials"),
                "requireSafeConfigValue", args -> {
                    if (args[0].equals("new-secret-must-stay-private")) throw new IllegalArgumentException("invalid input");
                    return args[0];
                }
        ), () -> List.of(source))) {
            var workspace = workspace(model);
            var secret = workspace.locations().stream().filter(item -> item.rowId().equals("config.sample.sample.secret.row")).findFirst().orElseThrow();
            assertFalse(nodes(workspace).anyMatch(node -> node.id().equals("config.sample.sample.secret.input")));
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.ACTIVATE,
                    secret.locate().id(), DesktopUiNode.Value.empty()));
            assertEquals(List.of("config.sample"), workspace(model).categories().selectedIds());
            assertTrue(nodes(workspace(model)).anyMatch(node -> node.id().equals("config.sample.sample.secret.input")));
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "config.sample.sample.secret.input", DesktopUiNode.Value.text("new-secret-must-stay-private")));
            assertEquals(1, workspace(model).changes().size());
            assertFalse(workspace(model).toString().contains("must-stay-private"));
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.ACTIVATE, "config.save", DesktopUiNode.Value.empty()));
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                while (model.busy() || workspace(model).invalidRow().isEmpty()) Thread.sleep(10);
            });
            assertEquals(1, workspace(model).changes().size());
            assertEquals(secret.rowId(), workspace(model).invalidRow());
            assertFalse(workspace(model).toString().contains("must-stay-private"));
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                    "config.sample.sample.other-secret.input", DesktopUiNode.Value.text("other-private-draft")));
            long revision = workspace(model).credentialRevision();
            dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.ACTIVATE,
                    "config.sample.sample.secret.clear.button", DesktopUiNode.Value.empty()));
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                while (model.busy() || workspace(model).changes().size() != 2) Thread.sleep(10);
            });
            assertEquals(revision, workspace(model).credentialRevision());
            assertEquals("", workspace(model).invalidRow());
            var changes = workspace(model).changes();
            assertTrue(changes.stream().anyMatch(change -> secret.rowId().equals(change.rowId())
                    && "gui.credential.status.clear-pending".equals(change.after().key())));
            assertTrue(changes.stream().anyMatch(change -> "config.sample.sample.other-secret.row".equals(change.rowId())));
            var inputs = nodes(workspace(model)).filter(DesktopUiNode.TextInput.class::isInstance)
                    .map(DesktopUiNode.TextInput.class::cast).toList();
            assertEquals(1, inputs.stream().filter(input -> input.id().equals("config.sample.sample.secret.input")).findFirst().orElseThrow().stateRevision());
            assertEquals(0, inputs.stream().filter(input -> input.id().equals("config.sample.sample.other-secret.input")).findFirst().orElseThrow().stateRevision());
            assertFalse(workspace(model).toString().contains("other-private-draft"));
        }
    }

    @Test
    @DisplayName("显式自定义和同地址预设在刷新与编辑后保留，重载才按存储值重新匹配")
    void keepsExplicitPresetSelectionUntilReload() throws Exception {
        for (boolean url : List.of(false, true)) {
            String address = url ? "https://first.invalid/v1" : "smtp.first.invalid";
            String other = url ? "https://second.invalid/v1" : "smtp.second.invalid";
            String unknown = url ? "https://custom.invalid/v1" : "smtp.custom.invalid";
            var fields = List.of(
                    new GuiConfigFieldContribution("sample.address", "sample", "sample.address", GuiConfigFieldType.STRING, "", 1),
                    new GuiConfigFieldContribution("sample.port", "sample", "sample.port", GuiConfigFieldType.STRING, "", 2),
                    new GuiConfigFieldContribution("sample.security", "sample", "sample.security", GuiConfigFieldType.STRING, "", 3));
            var first = preset("first", address, "465", url);
            var second = preset("second", other, "587", url);
            var alias = preset("alias", other, "587", url);
            var custom = new GuiConfigPresetContribution("custom", "sample.custom", 4, Map.of());
            var section = new GuiConfigSectionContribution("sample.connection", "sample", "", "", "sample",
                    GuiConfigSectionLayout.FIELD_LIST, 1, fields.stream()
                    .map(field -> new GuiConfigFieldLayoutContribution(field.key(), null, "", field.order())).toList(),
                    List.of(), List.of(first, second, alias, custom));
            var group = new GuiConfigGroupContribution("sample", "sample.title", "sample", 1, true);
            var source = new DesktopUiPluginSnapshot("sample", false, "sample", 1, false, "sample", "sample.title",
                    List.of(), List.of(new GuiConfigContribution(List.of(group), fields, List.of(section))),
                    List.of(), List.of(), List.of());
            var stored = new HashMap<>(Map.of("sample.address", address, "sample.port", "465", "sample.security", "tls"));
            DesktopUiHost.ConfigFile plugin = (DesktopUiHost.ConfigFile) Proxy.newProxyInstance(
                    DesktopUiHost.ConfigFile.class.getClassLoader(), new Class<?>[]{DesktopUiHost.ConfigFile.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("readAll")) return Map.copyOf(stored);
                        throw new AssertionError("unexpected config call: " + method.getName());
                    });
            try (var model = DesktopConfigurationControllerTest.model(new HashMap<>(),
                    Map.of("pluginConfig", args -> plugin), () -> List.of(source))) {
                assertPreset(model, "first", address, false);
                selectPreset(model, "second");
                assertPreset(model, "second", other, false);
                selectPreset(model, "alias");
                assertPreset(model, "alias", other, false);
                selectPreset(model, "custom");
                assertPreset(model, "custom", other, true);
                changeAddress(model, url ? address + "/" : address);
                assertPreset(model, "custom", url ? address + "/" : address, true);
                if (url) {
                    changeAddress(model, address + "/local");
                    assertPreset(model, "custom", address + "/local", true);
                }
                model.loadConfiguration();
                model.rebuild();
                assertPreset(model, "first", address, false);
                stored.put("sample.address", unknown);
                model.loadConfiguration();
                model.rebuild();
                assertPreset(model, "custom", unknown, true);
                changeAddress(model, url ? other + "/" : other);
                assertPreset(model, "custom", url ? other + "/" : other, true);
            }
        }
    }

    private static GuiConfigPresetContribution preset(String id, String address, String port, boolean url) {
        return new GuiConfigPresetContribution(id, "sample." + id, "", "sample", null, 1, "sample.address",
                address, Map.of("sample.address", address, "sample.port", port, "sample.security", "tls"),
                List.of("sample.address", "sample.port", "sample.security"),
                url ? GuiConfigPresetMatchMode.TRIMMED_TRAILING_SLASH_IGNORE_CASE : GuiConfigPresetMatchMode.EQUALS_IGNORE_CASE);
    }

    private static void selectPreset(ComposeDesktopUiModel model, String preset) {
        var choice = presetChoice(model);
        var id = choice.options().stream().filter(option -> option.label().key().equals("sample." + preset))
                .findFirst().orElseThrow().id();
        dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.SELECTION, choice.id(), DesktopUiNode.Value.selection(id)));
    }

    private static void changeAddress(ComposeDesktopUiModel model, String address) {
        dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                "config.sample.sample.address.input", DesktopUiNode.Value.text(address)));
    }

    private static void assertPreset(ComposeDesktopUiModel model, String preset, String address, boolean editable) {
        var choice = presetChoice(model);
        assertEquals(List.of("sample." + preset), choice.options().stream()
                .filter(option -> choice.selectedIds().contains(option.id())).map(option -> option.label().key()).toList());
        var fields = nodes(workspace(model)).filter(DesktopUiNode.TextInput.class::isInstance)
                .map(DesktopUiNode.TextInput.class::cast).filter(input -> input.id().startsWith("config.sample.sample.")).toList();
        assertEquals(3, fields.size());
        assertTrue(fields.stream().allMatch(input -> input.enabled() == editable));
        assertEquals(address, fields.stream().filter(input -> input.id().endsWith(".address.input")).findFirst().orElseThrow().value());
    }

    private static DesktopUiNode.Choice presetChoice(ComposeDesktopUiModel model) {
        return nodes(workspace(model)).filter(DesktopUiNode.Choice.class::isInstance).map(DesktopUiNode.Choice.class::cast)
                .filter(node -> node.id().endsWith(".preset.input")).findFirst().orElseThrow();
    }

    private static void dispatch(ComposeDesktopUiModel model, DesktopUiNode.Event event) {
        synchronized (model) {
            model.dispatch(model.snapshot(), event);
        }
    }

    private static DesktopUiNode.SettingsWorkspace workspace(ComposeDesktopUiModel model) {
        return model.snapshot().document().pages().stream().filter(page -> page.id().equals("settings"))
                .flatMap(page -> nodes(page.content())).filter(DesktopUiNode.SettingsWorkspace.class::isInstance)
                .map(DesktopUiNode.SettingsWorkspace.class::cast).findFirst().orElseThrow();
    }

    private static Stream<DesktopUiNode> nodes(DesktopUiNode node) {
        return Stream.concat(Stream.of(node), node.childNodes().stream().flatMap(SettingsContributionTest::nodes));
    }
}
