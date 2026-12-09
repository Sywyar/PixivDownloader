package top.sywyar.pixivdownload.guicompose.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode;
import top.sywyar.pixivdownload.plugin.api.gui.*;
import top.sywyar.pixivdownload.plugin.api.web.WebRouteContribution;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("Compose 配置动作的显示与选择回填")
class DesktopConfigurationActionTest {
    @Test
    @DisplayName("各配置布局在目标字段内提供候选，连续选择只修改草稿")
    void selectsWithoutSaving() throws Exception {
        for (var layout : GuiConfigSectionLayout.values()) {
            try (var model = model(new AtomicReference<>(List.of(source("demo.value", false, layout))), () -> response())) {
                var action = button(model);
                assertTrue(fieldNodes(model).anyMatch(node -> node.id().equals(action.id())));
                activate(model, action.id());
                await(model);
                var choice = choices(model).findFirst().orElseThrow();
                assertEquals(35, choice.options().size());
                assertEquals(List.of(), choice.selectedIds());
                assertEquals("initial", input(model).value());
                assertTrue(fieldNodes(model).anyMatch(node -> node.id().equals(choice.id())));
                select(model, choice.id(), choice.options().get(34).id());
                assertEquals("test/34+测试", input(model).value());
                assertEquals(List.of("item.34"), choices(model).findFirst().orElseThrow().selectedIds());
                select(model, choice.id(), choice.options().get(2).id());
                assertEquals("test/2+测试", input(model).value());
                assertEquals(List.of("item.2"), choices(model).findFirst().orElseThrow().selectedIds());
                dispatch(model, new DesktopUiNode.Event(
                        DesktopUiNode.EventType.CHANGE,
                        input(model).id(),
                        DesktopUiNode.Value.text("manual")
                ));
                assertEquals("manual", input(model).value());
                assertEquals(35, choices(model).findFirst().orElseThrow().options().size());
                dispatch(model, new DesktopUiNode.Event(
                        DesktopUiNode.EventType.CHANGE,
                        input(model).id(),
                        DesktopUiNode.Value.text("")
                ));
                assertEquals(List.of(), choices(model).findFirst().orElseThrow().selectedIds());
                select(model, choice.id(), "item.1");
                assertEquals("test/1+测试", input(model).value());
                dispatch(model, new DesktopUiNode.Event(
                        DesktopUiNode.EventType.CHANGE,
                        "config.demo.demo.endpoint.input",
                        DesktopUiNode.Value.text("changed")
                ));
                assertTrue(choices(model).findAny().isEmpty());
            }
        }
    }

    @Test
    @DisplayName("错误正文引用与跨 owner 回填目标均不显示动作")
    void rejectsUnsafeDeclarations() throws Exception {
        for (var source : List.of(source("demo.value", true), source("other.value", false))) {
            try (var model = model(new AtomicReference<>(List.of(source)), () -> response())) {
                assertTrue(nodes(model).filter(DesktopUiNode.Button.class::isInstance)
                        .map(DesktopUiNode.Button.class::cast).noneMatch(node -> node.label().key().equals("action.get")));
            }
        }
    }

    @Test
    @DisplayName("Compose 动作按实际草稿来源回填凭据，并展示安全摘要或独立提示")
    void scopedActionCredentialsAndNotice() throws Exception {
        String saved = "http://127.0.0.1:17901/v1";
        String changed = "http://127.0.0.1:17902/v1";
        var sent = new AtomicReference<Map<?, ?>>();
        var response = new AtomicReference<DesktopUiHost.GuiResponse>();
        DesktopUiHost.ConfigFile file = new DesktopUiHost.ConfigFile() {
            public Map<String, String> readAll(Collection<String> keys) {
                return Map.of("demo.value", saved, "demo.endpoint", "");
            }
            public void writeAll(Map<String, String> values) {}
            public void removeAll(Collection<String> keys) { fail("probe must not remove fields"); }
            public DesktopUiHost.ConfigSnapshot snapshot() { return new DesktopUiHost.ConfigSnapshot(false, List.of()); }
            public void restore(DesktopUiHost.ConfigSnapshot snapshot) { fail("unexpected restore"); }
        };
        try (var model = DesktopConfigurationControllerTest.model(new HashMap<>(), Map.of(
                "pluginConfig", args -> file,
                "readCredentials", args -> Map.of("demo.key", "fixture-old"),
                "guiPostJson", args -> {
                    sent.set(Map.copyOf((Map<?, ?>) args[1]));
                    return response.get();
                }), () -> List.of(scopedSource()))) {
            for (var row : List.of(
                    List.of(saved.replace("/v1", "/alt"), "", "fixture-old", "rejected", "Content filtered", "notice.detail"),
                    List.of(changed, "", "", "rejected", "HTTP 403 Access denied", "notice.detail"),
                    List.of(changed, "fixture-new", "fixture-new", "failed", "HTTP 408 Timed out", "notice.detail"),
                    List.of(changed, "", "", "failed", "", "notice.fallback"),
                    List.of(changed, "", "", "busy", "ignored", "notice.busy"),
                    List.of(changed, "", "", "unreachable", "", "notice.unreachable"))) {
                sent.set(null);
                response.set(row.get(3).equals("unreachable") ? DesktopUiHost.GuiResponse.unreachable()
                        : new DesktopUiHost.GuiResponse(true, 200, DesktopUiHost.GuiValue.of(Map.of(
                                "success", false, "code", row.get(3), "notice", row.get(4),
                                "error", "upstream-raw-marker")), "", false));
                dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                        input(model).id(), DesktopUiNode.Value.text(row.get(0))));
                dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                        "config.demo.demo.key.input", DesktopUiNode.Value.text(row.get(1))));
                activate(model, button(model).id());
                await(model);
                assertEquals(Map.of("baseUrl", row.get(0), "apiKey", row.get(2)), sent.get());
                var notice = nodes(model).filter(node -> node.id().equals("config.notice.plugin"))
                        .map(DesktopUiNode.Text.class::cast).findFirst().orElseThrow().text();
                assertEquals(row.get(5), notice.key());
                assertEquals(row.get(5).equals("notice.detail") ? List.of(row.get(4)) : List.of(), notice.arguments());
            }
        }
    }

    @Test
    @DisplayName("Compose 允许免密换源并在重开后只回填当前来源")
    void optionalScopedCredentialRemainsBoundAfterSaveAndReopen() throws Exception {
        scopedCredentialRemainsBoundAfterSaveAndReopen(false);
    }

    @Test
    @DisplayName("Compose 必填规则不使用换源时会清退的凭据")
    void requiredScopedCredentialUsesTheSavedEffectiveState() throws Exception {
        scopedCredentialRemainsBoundAfterSaveAndReopen(true);
    }

    @SuppressWarnings("unchecked")
    private void scopedCredentialRemainsBoundAfterSaveAndReopen(boolean required) throws Exception {
        String original = "http://127.0.0.1:17901/v1";
        String switched = "http://127.0.0.1:17902/v1";
        var config = new HashMap<>(Map.of("demo.value", original));
        var credentials = new HashMap<>(Map.of("demo.key", "fixture-old"));
        var sent = new AtomicReference<Map<?, ?>>();
        var reloaded = new AtomicReference<Map<?, ?>>();
        DesktopUiHost.ConfigFile file = new DesktopUiHost.ConfigFile() {
            public Map<String, String> readAll(Collection<String> keys) {
                var result = new HashMap<>(config);
                result.keySet().retainAll(keys);
                return result;
            }
            public void writeAll(Map<String, String> values) { config.putAll(values); }
            public void removeAll(Collection<String> keys) { keys.forEach(config::remove); }
            public DesktopUiHost.ConfigSnapshot snapshot() { return new DesktopUiHost.ConfigSnapshot(true, List.of()); }
            public void restore(DesktopUiHost.ConfigSnapshot snapshot) { fail("unexpected restore"); }
        };
        Map<String, java.util.function.Function<Object[], Object>> overrides = Map.of(
                "pluginConfig", args -> file,
                "readCredentials", args -> Map.copyOf(credentials),
                "snapshotCredentials", args -> new DesktopUiHost.CredentialSnapshot(false, null),
                "updateCredentials", args -> {
                    ((Map<String, String>) args[1]).forEach((key, value) -> {
                        if (value.isBlank()) credentials.remove(key); else credentials.put(key, value);
                    });
                    return null;
                },
                "message", args -> "gui.config.dialog.save-failed.message".equals(args[0])
                        && args.length == 2 && args[1] instanceof Object[] values
                        ? args[0] + " " + Arrays.toString(values) : args[0],
                "guiPostJson", args -> {
                    if ("config/reload".equals(args[0])) {
                        reloaded.set(Map.copyOf((Map<?, ?>) args[1]));
                        return new DesktopUiHost.GuiResponse(true, 200, null, "", false);
                    }
                    sent.set(Map.copyOf((Map<?, ?>) args[1]));
                    return DesktopUiHost.GuiResponse.unreachable();
                });
        String sameOrigin = original.replace("/v1", "/alt");
        var declaration = scopedSource(required);
        for (String edit : List.of("preset", "manual", "same-origin")) {
            boolean remains = edit.equals("same-origin");
            String destination = remains ? sameOrigin : switched;
            try (var model = DesktopConfigurationControllerTest.model(new HashMap<>(), overrides, () -> List.of(declaration))) {
                setText(model, "config.demo.demo.key.input", "fixture-draft");
                if (edit.equals("preset")) {
                    var choice = nodes(model).filter(DesktopUiNode.Choice.class::isInstance).map(DesktopUiNode.Choice.class::cast)
                            .filter(node -> node.id().endsWith(".preset.input")).findFirst().orElseThrow();
                    select(model, choice.id(), choice.options().getFirst().id());
                } else {
                    setText(model, input(model).id(), destination);
                }
                assertEquals(destination, input(model).value());
                var probe = nodes(model).filter(DesktopUiNode.Button.class::isInstance).map(DesktopUiNode.Button.class::cast)
                        .filter(node -> "action.probe".equals(node.label().key())).findFirst().orElseThrow();
                for (String action : List.of(button(model).id(), probe.id())) {
                    sent.set(null);
                    activate(model, action);
                    await(model);
                    assertEquals(Map.of("baseUrl", destination, "apiKey", remains ? "fixture-draft" : ""), sent.get());
                }
                if (!remains && required) {
                    activate(model, "config.save");
                    DesktopSnapshotAwaiter.await(model, ignored -> !model.busy() && nodes(model)
                            .filter(node -> node.id().equals("config.notice"))
                            .map(DesktopUiNode.Text.class::cast)
                            .anyMatch(notice -> notice.style() == DesktopUiNode.TextStyle.ERROR));
                } else DesktopConfigurationControllerTest.save(model);
                assertEquals(!remains && required ? original : destination, config.get("demo.value"));
                assertEquals(remains ? "fixture-draft" : required ? "fixture-old" : "", credentials.getOrDefault("demo.key", ""));
            }
            config.put("demo.value", original);
            credentials.put("demo.key", "fixture-old");
        }
        for (String externalAddress : List.of(switched, sameOrigin)) {
            try (var model = DesktopConfigurationControllerTest.model(
                    new HashMap<>(), overrides, () -> List.of(declaration))) {
                DesktopConfigurationControllerTest.awaitReady(model);
                try (var editor = DesktopConfigurationControllerTest.model(
                        new HashMap<>(), overrides, () -> List.of(declaration))) {
                    setText(editor, input(editor).id(), externalAddress);
                    setText(editor, "config.demo.demo.key.input", "fixture-external");
                    DesktopConfigurationControllerTest.save(editor);
                }
                if (externalAddress.equals(switched) && !required) {
                    reloaded.set(null);
                    activate(model, "config.demo.demo.key.clear.button");
                    assertEquals("fixture-external", credentials.get("demo.key"));
                    activate(model, "config.save");
                    awaitOriginConflict(model);
                    assertEquals("fixture-external", credentials.get("demo.key"));
                    assertEquals(switched, config.get("demo.value"));
                    assertNull(reloaded.get());
                }
                dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                        "config.demo.demo.key.input", DesktopUiNode.Value.text("fixture-draft")));
                if (externalAddress.equals(switched)) {
                    activate(model, "config.save");
                    awaitOriginConflict(model);
                    assertEquals(switched, config.get("demo.value"));
                    assertEquals("fixture-external", credentials.get("demo.key"));
                    dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                            input(model).id(), DesktopUiNode.Value.text(sameOrigin)));
                }
                DesktopConfigurationControllerTest.save(model);
                assertEquals(sameOrigin, config.get("demo.value"));
                assertEquals("fixture-draft", credentials.get("demo.key"));
            }
            config.put("demo.value", original);
            credentials.put("demo.key", "fixture-old");
        }
        for (var row : List.of(List.of(sameOrigin, "", "fixture-old"),
                List.of(switched, "", ""), List.of(switched, "fixture-new", "fixture-new"))) {
            boolean rejected = required && row.get(0).equals(switched) && row.get(1).isEmpty();
            String expectedAddress = rejected ? sameOrigin : row.get(0);
            String expectedKey = rejected ? "fixture-old" : row.get(2);
            try (var model = DesktopConfigurationControllerTest.model(
                    new HashMap<>(), overrides, () -> List.of(declaration))) {
                dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                        input(model).id(), DesktopUiNode.Value.text(row.get(0))));
                dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE,
                        "config.demo.demo.key.input", DesktopUiNode.Value.text(row.get(1))));
                if (rejected) {
                    for (int attempt = 0; attempt < 2; attempt++) {
                        activate(model, "config.save");
                        DesktopSnapshotAwaiter.await(model, ignored -> !model.busy() && nodes(model)
                                .filter(node -> node.id().equals("config.notice"))
                                .map(DesktopUiNode.Text.class::cast)
                                .anyMatch(notice -> notice.style() == DesktopUiNode.TextStyle.ERROR));
                    }
                } else DesktopConfigurationControllerTest.save(model);
            }
            assertEquals(expectedAddress, config.get("demo.value"));
            assertEquals(expectedKey, credentials.getOrDefault("demo.key", ""));
            sent.set(null);
            try (var model = DesktopConfigurationControllerTest.model(
                    new HashMap<>(), overrides, () -> List.of(declaration))) {
                activate(model, button(model).id());
                await(model);
                assertEquals(Map.of("baseUrl", expectedAddress, "apiKey", expectedKey), sent.get());
            }
        }
        config.put("demo.value", original);
        credentials.put("demo.key", "fixture-original");
        reloaded.set(null);
        try (var model = DesktopConfigurationControllerTest.model(
                new HashMap<>(), overrides, () -> List.of(declaration))) {
            DesktopConfigurationControllerTest.awaitReady(model);
            String clear = "config.demo.demo.key.clear.button";
            activate(model, clear);
            assertEquals("fixture-original", credentials.get("demo.key"));
            assertNull(reloaded.get());
            activate(model, button(model).id());
            await(model);
            assertEquals(Map.of("baseUrl", original, "apiKey", ""), sent.get());

            activate(model, "config.reload");
            activate(model, "config.reload.confirm");
            assertEquals("fixture-original", credentials.get("demo.key"));
            assertNull(reloaded.get());
            activate(model, button(model).id());
            await(model);
            assertEquals(Map.of("baseUrl", original, "apiKey", "fixture-original"), sent.get());

            activate(model, clear);
            if (required) {
                activate(model, "config.save");
                DesktopSnapshotAwaiter.await(model, ignored -> !model.busy() && nodes(model)
                        .filter(node -> node.id().equals("config.notice"))
                        .map(DesktopUiNode.Text.class::cast)
                        .anyMatch(notice -> notice.style() == DesktopUiNode.TextStyle.ERROR
                                && notice.text().fallback().contains("desktop.ui.config.required")));
                assertEquals("fixture-original", credentials.get("demo.key"));
                assertNull(reloaded.get());
            } else {
                DesktopConfigurationControllerTest.save(model);
                assertFalse(credentials.containsKey("demo.key"));
                assertEquals(Map.of("changedKeys", List.of("demo.key")), reloaded.get());
            }
        }
    }

    private static void setText(ComposeDesktopUiModel model, String id, String value) {
        dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.CHANGE, id, DesktopUiNode.Value.text(value)));
    }

    private static void awaitOriginConflict(ComposeDesktopUiModel model) {
        DesktopSnapshotAwaiter.await(model, ignored -> !model.busy() && nodes(model)
                .filter(node -> node.id().equals("config.notice"))
                .map(DesktopUiNode.Text.class::cast)
                .anyMatch(notice -> "desktop.ui.config.credential-origin-changed".equals(notice.text().fallback())));
    }

    private static DesktopUiPluginSnapshot scopedSource() {
        return scopedSource(false);
    }

    private static DesktopUiPluginSnapshot scopedSource(boolean required) {
        var key = new GuiConfigFieldContribution("demo.key", "demo", "field.key", "", GuiConfigFieldType.PASSWORD, "", 2,
                true, GuiConfigEffect.HOT_RELOAD);
        var fields = List.of(
                new GuiConfigFieldContribution("demo.value", "demo", "field.value", GuiConfigFieldType.STRING, "", 1),
                required ? key.requiredWhen(top.sywyar.pixivdownload.plugin.api.gui.GuiConfigCondition.notBlank("demo.value")) : key);
        var action = new GuiConfigActionContribution("demo.get", "action.get", "", "demo",
                null, "demo-get", 10_000, 1, List.of(new GuiConfigActionPayloadField("baseUrl", "demo.value"),
                GuiConfigActionPayloadField.originScopedCredential("apiKey", "demo.key", "demo.value")),
                "", List.of(
                new GuiConfigActionResultRule("notice.unreachable", "demo", 10,
                        List.of(GuiConfigActionResultCondition.reachable(false)), List.of()),
                new GuiConfigActionResultRule("notice.busy", "demo", 20,
                        List.of(GuiConfigActionResultCondition.jsonEquals("code", "busy")), List.of()),
                new GuiConfigActionResultRule("notice.detail", "demo", 30,
                        List.of(new GuiConfigActionResultCondition(GuiConfigActionResultSource.JSON, "notice",
                                GuiConfigActionResultOperator.NOT_BLANK, "")),
                        List.of(GuiConfigActionResultArgument.json("notice"))),
                new GuiConfigActionResultRule("notice.fallback", "demo", 40, List.of(), List.of())), null);
        var probe = new GuiConfigActionContribution("demo.probe", "action.probe", "", "demo",
                null, "demo-probe", 10_000, 2, action.payloadFields(), "", List.of(), null);
        var preset = new GuiConfigPresetContribution("fixture", "fixture.preset", 1,
                Map.of("demo.value", "http://127.0.0.1:17902/v1"));
        var section = new GuiConfigSectionContribution("demo.settings", "demo", "", "", "demo",
                GuiConfigSectionLayout.FIELD_LIST, 1, List.of(
                new GuiConfigFieldLayoutContribution("demo.value", null, "", 1),
                new GuiConfigFieldLayoutContribution("demo.key", null, "", 2)), List.of(action, probe), List.of(preset));
        return new DesktopUiPluginSnapshot("demo", false, "demo", 1, false, "demo", "plugin.name",
                List.of(), List.of(new GuiConfigContribution(List.of(), fields, List.of(section))),
                List.of(), List.of(WebRouteContribution.gui("/api/gui/demo-get"),
                        WebRouteContribution.gui("/api/gui/demo-probe")), List.of());
    }

    @Test
    @DisplayName("请求期间重新加载配置或撤回来源会丢弃迟到候选")
    void discardsStaleResponses() throws Exception {
        for (boolean withdraw : List.of(false, true)) {
            var sources = new AtomicReference<>(List.of(source("demo.value", false)));
            var started = new CountDownLatch(1);
            var finish = new CountDownLatch(1);
            try (var model = model(sources, () -> {
                started.countDown();
                assertTrue(finish.await(5, TimeUnit.SECONDS));
                return response();
            })) {
                activate(model, button(model).id());
                assertTrue(started.await(5, TimeUnit.SECONDS));
                if (withdraw) sources.set(List.of());
                else {
                    model.loadConfiguration();
                    model.rebuild();
                }
                finish.countDown();
                await(model);
                assertTrue(choices(model).findAny().isEmpty());
                if (!withdraw) assertEquals("initial", input(model).value());
            } finally { finish.countDown(); }
        }
    }

    @Test
    void groupVisibilityUsesActionsAndNoticeSeverity() throws Exception {
        for (var style : GuiConfigSectionNoticeStyle.values()) {
            for (boolean withAction : List.of(false, true)) {
                var notice = new GuiConfigSectionNoticeContribution("diagnostic", "notice.text", "demo", style, 1);
                var action = new GuiConfigActionContribution("probe", "action.probe", "", "demo", null,
                        "demo-probe", 1000, 1, List.of(), "", List.of(), null);
                var section = new GuiConfigSectionContribution("demo.settings", "demo", "section.title", "", "demo",
                        "", "", "", "", List.of(notice), GuiConfigSectionLayout.FIELD_LIST, 1, List.of(),
                        withAction ? List.of(action) : List.of(), List.of(), false, true);
                var plugin = new DesktopUiPluginSnapshot("demo", false, "demo", 1, false, "demo", "demo", List.of(),
                        List.of(new GuiConfigContribution(List.of(new GuiConfigGroupContribution("demo", "demo", 1)),
                                List.of(), List.of(section))), List.of(), List.of(WebRouteContribution.gui("/api/gui/demo-probe")), List.of());
                try (var model = model(new AtomicReference<>(List.of(plugin)), DesktopUiHost.GuiResponse::unreachable)) {
                    boolean expected = withAction || style != GuiConfigSectionNoticeStyle.HINT;
                    var visible = (java.util.function.BooleanSupplier) () -> nodes(model)
                            .anyMatch(node -> node.id().contains(".notice.diagnostic"));
                    assertEquals(expected, visible.getAsBoolean());
                    model.setBusy(true);
                    model.rebuild();
                    assertEquals(expected, visible.getAsBoolean());
                    model.setBusy(false);
                    model.rebuild();
                    if (withAction) {
                        var probe = nodes(model).filter(DesktopUiNode.Button.class::isInstance)
                                .map(DesktopUiNode.Button.class::cast).filter(b -> b.label().key().equals("action.probe"))
                                .findFirst().orElseThrow();
                        assertTrue(probe.enabled());
                    }
                }
            }
        }
    }

    @Test
    void soleModelResultRequiresExplicitSelection() throws Exception {
        var response = new DesktopUiHost.GuiResponse(true, 200,
                DesktopUiHost.GuiValue.of(Map.of("items", List.of(Map.of("id", "available")))), "", false);
        try (var model = model(new AtomicReference<>(List.of(source("demo.value", false))), () -> response)) {
            activate(model, button(model).id());
            await(model);
            var choice = choices(model).findFirst().orElseThrow();
            assertTrue(choice.selectedIds().isEmpty());
            assertEquals("initial", input(model).value());
            select(model, choice.id(), choice.options().getFirst().id());
            assertEquals("available", input(model).value());
        }
    }

    static ComposeDesktopUiModel model(AtomicReference<List<DesktopUiPluginSnapshot>> sources,
                                               Response response) {
        DesktopUiHost.ConfigFile file = new DesktopUiHost.ConfigFile() {
            public Map<String, String> readAll(Collection<String> keys) { return Map.of("demo.value", "initial", "demo.endpoint", ""); }
            public void writeAll(Map<String, String> values) { fail("selection must not save"); }
            public void removeAll(Collection<String> keys) { fail("selection must not remove"); }
            public DesktopUiHost.ConfigSnapshot snapshot() { return new DesktopUiHost.ConfigSnapshot(false, List.of()); }
            public void restore(DesktopUiHost.ConfigSnapshot snapshot) { fail("unexpected restore"); }
        };
        return DesktopConfigurationControllerTest.model(new HashMap<>(), Map.of(
                "pluginConfig", args -> file,
                "guiPostJson", args -> {
                    try { return response.get(); } catch (Exception e) { throw new AssertionError(e); }
                }), sources::get);
    }

    static DesktopUiPluginSnapshot source(String target, boolean unsafe) {
        return source(target, unsafe, GuiConfigSectionLayout.FIELD_LIST);
    }

    private static DesktopUiPluginSnapshot source(String target, boolean unsafe, GuiConfigSectionLayout layout) {
        var field = new GuiConfigFieldContribution("demo.value", "demo", "field.value",
                GuiConfigFieldType.STRING, "initial", 1);
        var action = new GuiConfigActionContribution("demo.get", "action.get", "", "demo",
                null, "demo-get", 10_000, 1, List.of(new GuiConfigActionPayloadField("value", "demo.value")),
                "", List.of(new GuiConfigActionResultRule("notice.result", "demo", 1, List.of(),
                unsafe ? List.of(GuiConfigActionResultArgument.json("error")) : List.of())),
                GuiConfigActionResultSummary.allItems("items", "id", "").selectInto(target));
        var section = new GuiConfigSectionContribution(
                "demo.settings",
                "demo",
                "",
                "",
                "demo",
                layout,
                1,
                List.of(new GuiConfigFieldLayoutContribution(
                        "demo.value",
                        layout == GuiConfigSectionLayout.CARD_SWITCHER ? "demo.card" : null,
                        "",
                        1
                )),
                List.of(action),
                List.of()
        );
        return new DesktopUiPluginSnapshot("demo", false, "demo", 1, false, "demo", "plugin.name",
                List.of(), List.of(new GuiConfigContribution(List.of(), List.of(field,
                        new GuiConfigFieldContribution("demo.endpoint", "demo", "field.endpoint",
                                GuiConfigFieldType.STRING, "", 2)), List.of(section))),
                List.of(), List.of(WebRouteContribution.gui("/api/gui/demo-get")), List.of());
    }

    static DesktopUiHost.GuiResponse response() {
        return new DesktopUiHost.GuiResponse(true, 200, DesktopUiHost.GuiValue.of(Map.of("items",
                java.util.stream.IntStream.range(0, 35).mapToObj(i -> Map.of("id", "test/" + i + "+测试")).toList())), "", false);
    }

    private static DesktopUiNode.Button button(ComposeDesktopUiModel model) {
        return nodes(model).filter(DesktopUiNode.Button.class::isInstance).map(DesktopUiNode.Button.class::cast)
                .filter(node -> node.label().key().equals("action.get")).findFirst().orElseThrow();
    }

    private static DesktopUiNode.TextInput input(ComposeDesktopUiModel model) {
        return nodes(model).filter(DesktopUiNode.TextInput.class::isInstance).map(DesktopUiNode.TextInput.class::cast)
                .filter(node -> node.bindingId().equals("config.demo.demo.value")).findFirst().orElseThrow();
    }

    private static Stream<DesktopUiNode.Choice> choices(ComposeDesktopUiModel model) {
        return nodes(model).filter(DesktopUiNode.Choice.class::isInstance).map(DesktopUiNode.Choice.class::cast)
                .filter(node -> node.label().key().equals("action.get"));
    }

    private static Stream<DesktopUiNode> nodes(ComposeDesktopUiModel model) {
        return model.snapshot().document().pages().stream().flatMap(page -> descendants(page.content()));
    }

    private static Stream<DesktopUiNode> fieldNodes(ComposeDesktopUiModel model) {
        return nodes(model).filter(DesktopUiNode.Form.class::isInstance).map(DesktopUiNode.Form.class::cast)
                .flatMap(form -> form.rows().stream()).filter(row -> row.id().equals("config.demo.demo.value.row"))
                .flatMap(row -> descendants(row.content()));
    }

    private static Stream<DesktopUiNode> descendants(DesktopUiNode node) {
        return Stream.concat(Stream.of(node), node.childNodes().stream().flatMap(DesktopConfigurationActionTest::descendants));
    }

    private static void activate(ComposeDesktopUiModel model, String id) {
        dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.ACTIVATE, id, DesktopUiNode.Value.empty()));
    }

    private static void select(ComposeDesktopUiModel model, String id, String value) {
        dispatch(model, new DesktopUiNode.Event(DesktopUiNode.EventType.SELECTION, id, DesktopUiNode.Value.selection(value)));
    }

    private static void dispatch(ComposeDesktopUiModel model, DesktopUiNode.Event event) {
        synchronized (model) { model.dispatch(model.snapshot(), event); }
    }

    private static void await(ComposeDesktopUiModel model) {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            while (model.busy() || nodes(model).filter(DesktopUiNode.Button.class::isInstance)
                    .map(DesktopUiNode.Button.class::cast)
                    .anyMatch(node -> node.label().key().equals("action.get") && !node.enabled())) {
                Thread.sleep(10);
            }
        });
    }

    interface Response { DesktopUiHost.GuiResponse get() throws Exception; }
}
