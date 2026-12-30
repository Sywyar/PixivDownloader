package top.sywyar.pixivdownload.gui.panel;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import top.sywyar.pixivdownload.gui.config.ConfigFieldRegistry;
import top.sywyar.pixivdownload.gui.config.ConfigFieldSnapshot;
import top.sywyar.pixivdownload.gui.config.ConfigFieldSpec;
import top.sywyar.pixivdownload.gui.config.FieldType;
import top.sywyar.pixivdownload.gui.config.GuiConfigActionResultRuleSpec;
import top.sywyar.pixivdownload.gui.config.GuiConfigActionSpec;
import top.sywyar.pixivdownload.gui.config.GuiConfigContributionSnapshot;
import top.sywyar.pixivdownload.gui.config.GuiConfigSectionSpec;
import top.sywyar.pixivdownload.gui.i18n.GuiMessages;
import top.sywyar.pixivdownload.guiswing.SwingHost;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiContext;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiHost;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiPluginSnapshot;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigEffect;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionPayloadField;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultArgument;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultCondition;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultOperator;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultSource;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionLayout;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigCondition;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldLayoutContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigGroupContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldType;

import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.JTabbedPane;
import top.sywyar.pixivdownload.gui.config.ConfigGroupSpec;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigGroups;
import java.awt.Component;
import java.awt.Container;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Swing 配置页重启等级")
class ConfigPanelRestartTest {

    @TempDir
    Path tempDir;
    private top.sywyar.pixivdownload.plugin.api.gui.DesktopDatabaseSettings databaseSettings;
    private DesktopWorkStorageMigration storageMigration;
    private List<GuiConfigGroupContribution> coreGroups = List.of();
    private List<GuiConfigSectionContribution> coreSections = List.of();
    private List<GuiConfigFieldContribution> coreFields = List.of();
    private java.util.function.Supplier<DesktopUiHost.GuiResponse> reloadResponse = DesktopUiHost.GuiResponse::unreachable;
    private java.util.function.Consumer<Map<?, ?>> actionPayload = body -> {};
    private boolean requireConfigBeforeCredentialLock;

    @Test
    @DisplayName("地址与凭据按声明联动，切回本地库和重新加载均隐藏字段")
    void connectionFieldsFollowSelectionAndReload() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            var config = installHost(Map.of("database.provider", "remote"),
                    new DesktopUiHost.UiLocale("en-US", "English", ""));
            String group = "Database";
            var specs = new java.util.ArrayList<ConfigFieldSpec>();
            specs.add(ConfigFieldSpec.builder("database.provider", "Provider", FieldType.ENUM, group)
                    .enumValues("file", "remote").build());
            for (String key : List.of("jdbc-url", "username", "password")) {
                specs.add(ConfigFieldSpec.builder("database." + key, key,
                                key.equals("password") ? FieldType.PASSWORD : FieldType.STRING, group)
                        .visibleWhen(snapshot -> snapshot.equals("database.provider", "remote")).build());
            }
            var panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    new ConfigFieldSnapshot(List.of(group), specs, List.of()), null, null, new LinkedHashMap<>());
            assertThat(fieldRow(panel, "database.jdbc-url").isVisible()).isTrue();
            panel.setFieldValue("database.jdbc-url", "draft-target");
            panel.setFieldValue("database.provider", "file");
            for (String key : List.of("jdbc-url", "username", "password"))
                assertThat(fieldRow(panel, "database." + key).isVisible()).isFalse();
            panel.setFieldValue("database.provider", "remote");
            assertThat(fieldRow(panel, "database.jdbc-url").isVisible()).isTrue();
            assertThat(panel.currentFieldValue("database.jdbc-url")).isEqualTo("draft-target");
            config.values.put("database.provider", "file");
            panel.reloadFromDisk();
            assertThat(fieldRow(panel, "database.jdbc-url").isVisible()).isFalse();
        });
    }

    @Test
    @DisplayName("存储位于界面和下载之间，切页保留目标与插件配置草稿")
    void storageTabGroupsPluginAndHostFields() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            installHost(Map.of(), new DesktopUiHost.UiLocale("en-US", "English", "en"));
            String general = GuiConfigGroups.DOWNLOAD;
            String storage = GuiConfigGroups.WORK_STORAGE;
            var groups = List.of(new ConfigGroupSpec(general, general, 0, true), new ConfigGroupSpec(storage, storage, 1, true));
            var fields = List.of(ConfigFieldSpec.builder("fixture.parallel", "Parallel", FieldType.INT, general).build(),
                    ConfigFieldSpec.builder("download.storage-location", "Storage", FieldType.ENUM, storage)
                            .enumValues("file:/", "cloud://fixture", "cloud://other").defaultValue("file:/").build(),
                    ConfigFieldSpec.builder("fixture.region", "Region", FieldType.STRING, storage).groupId(storage).ownerPluginId("fixture").build(),
                    ConfigFieldSpec.builder("other.bucket", "Bucket", FieldType.STRING, storage).groupId(storage).ownerPluginId("other").build());
            var section = new GuiConfigSectionSpec("fixture", "fixture.settings", storage, storage, 1,
                    "Cloud settings", "", "", "", "", "", List.of(), GuiConfigSectionLayout.FIELD_LIST, 1,
                    List.of(new top.sywyar.pixivdownload.gui.config.GuiConfigFieldLayoutSpec("fixture.region", null, "", 1, "fixture")),
                    List.of(), List.of(), false, true);
            var panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    ConfigFieldSnapshot.withGroupSpecs(groups, fields, List.of(section), List.of()), null, null, new LinkedHashMap<>());
            var top = (JTabbedPane) ((java.awt.BorderLayout) panel.getLayout()).getLayoutComponent(java.awt.BorderLayout.CENTER);
            int storageIndex = top.indexOfTab("Work storage");
            int downloadIndex = top.indexOfTab(GuiMessages.get("gui.config.group.download"));
            assertThat(storageIndex).isEqualTo(top.indexOfTab(GuiMessages.get("gui.config.category.interface")) + 1);
            assertThat(downloadIndex).isEqualTo(storageIndex + 1);
            top.setSelectedIndex(storageIndex);
            var page = (Container) top.getSelectedComponent();
            assertThat(fieldRow(page, "download.storage-location")).isNotNull();
            var region = fieldRow(page, "fixture.region");
            var other = fieldRow(page, "other.bucket");
            var sectionBody = findLabel(page, "Cloud settings").getParent();
            assertThat(sectionBody.isVisible()).isFalse();
            assertThat(region.isVisible()).isFalse();
            assertThat(other.isVisible()).isFalse();
            assertThat(fieldRow(page, "fixture.parallel")).isNull();
            panel.setFieldValue("download.storage-location", "cloud://fixture");
            assertThat(sectionBody.isVisible()).isTrue();
            assertThat(region.isVisible()).isTrue();
            panel.setFieldValue("fixture.region", "cn-shanghai");
            panel.setFieldValue("download.storage-location", "cloud://other");
            assertThat(sectionBody.isVisible()).isFalse();
            assertThat(region.isVisible()).isFalse();
            assertThat(other.isVisible()).isTrue();
            panel.setFieldValue("download.storage-location", "cloud://fixture");
            top.setSelectedIndex(downloadIndex);
            var download = (Container) top.getSelectedComponent();
            assertThat(download).isNotInstanceOf(JTabbedPane.class);
            assertThat(fieldRow(download, "fixture.parallel")).isNotNull();
            assertThat(fieldRow(download, "fixture.region")).isNull();
            top.setSelectedComponent(page);
            assertThat(panel.currentFieldValue("fixture.region")).isEqualTo("cn-shanghai");
            assertThat(panel.currentFieldValue("download.storage-location")).isEqualTo("cloud://fixture");
        });
    }

    @Test
    @DisplayName("宿主声明的存储目标不属于任何插件，切换存储后仍可见，插件分区只跟随自己的存储")
    void hostStorageSectionStaysVisibleBesidePluginSections() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            String storage = GuiConfigGroups.WORK_STORAGE;
            coreGroups = List.of(new GuiConfigGroupContribution(storage, "gui.config.group.work-storage", 1));
            coreSections = List.of(new GuiConfigSectionContribution("work-storage-destination", storage, "", "", null,
                    GuiConfigSectionLayout.FIELD_LIST, -10,
                    List.of(new GuiConfigFieldLayoutContribution(DesktopUiHost.WORK_STORAGE_SELECTOR, 0)), List.of(), List.of()));
            coreFields = List.of(new GuiConfigFieldContribution(DesktopUiHost.WORK_STORAGE_SELECTOR, storage,
                    "storage.label", "storage.help", null, GuiConfigFieldType.ENUM, "file:/", 1, false,
                    GuiConfigEffect.PROCESS_RESTART, List.of("file:/", "cloud://fixture", "cloud://other"),
                    List.of(), List.of(), null, null, true, Map.of()));
            installHost(Map.of(), new DesktopUiHost.UiLocale("en-US", "English", "en"));
            var plugin = new GuiConfigSectionSpec("fixture", "fixture/settings", storage, "Work storage", 1,
                    "Cloud settings", "", "", "", "", "", List.of(), GuiConfigSectionLayout.FIELD_LIST, 1,
                    List.of(new top.sywyar.pixivdownload.gui.config.GuiConfigFieldLayoutSpec("fixture.region", null, "", 1, "fixture")),
                    List.of(), List.of(), false, true);
            var region = ConfigFieldSpec.builder("fixture.region", "Region", FieldType.STRING, "Work storage")
                    .groupId(storage).ownerPluginId("fixture").build();
            var contributions = new GuiConfigContributionSnapshot(List.of(), List.of(region), List.of(plugin), List.of());

            var panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    ConfigFieldRegistry.snapshot(contributions), null, null, new LinkedHashMap<>());

            var tabs = (JTabbedPane) ((java.awt.BorderLayout) panel.getLayout()).getLayoutComponent(java.awt.BorderLayout.CENTER);
            var page = (Container) tabs.getComponentAt(tabs.indexOfTab("Work storage"));
            var destination = fieldRow(page, DesktopUiHost.WORK_STORAGE_SELECTOR);
            var pluginSection = findLabel(page, "Cloud settings").getParent();
            for (var selected : List.of("file:/", "cloud://fixture", "cloud://other", "file:/")) {
                panel.setFieldValue(DesktopUiHost.WORK_STORAGE_SELECTOR, selected);
                for (Component shown = destination; shown != page; shown = shown.getParent()) {
                    assertThat(shown.isVisible()).as("%s ancestor %s", selected, shown.getClass()).isTrue();
                }
                assertThat(pluginSection.isVisible()).as(selected).isEqualTo(selected.equals("cloud://fixture"));
            }
        });
    }

    @Test
    @DisplayName("后端提供迁移时，即使只剩本地目标也可显式迁移")
    void singleLocalDestinationStillOffersMigration() throws Exception {
        var inspected = new java.util.concurrent.CountDownLatch(1);
        storageMigration = new DesktopWorkStorageMigration() {
            public Optional<Task> current() { return Optional.empty(); }
            public Plan preview() { inspected.countDown(); return new Plan(java.util.UUID.randomUUID(), "file:/", 1, 1, 0,
                    List.of(new Source("cloud://fixture", 1))); }
            public Task start(java.util.UUID token) { throw new AssertionError("未确认的迁移"); }
            public Task cancel(java.util.UUID id) { throw new AssertionError(); }
        };
        SwingUtilities.invokeAndWait(() -> {
            installHost(Map.of(), new DesktopUiHost.UiLocale("en-US", "English", "en"));
            String group = GuiConfigGroups.WORK_STORAGE;
            var selector = ConfigFieldSpec.builder(DesktopUiHost.WORK_STORAGE_SELECTOR, "Storage", FieldType.ENUM, group)
                    .enumValues("file:/").defaultValue("file:/").build();
            var panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    ConfigFieldSnapshot.withGroupSpecs(List.of(new ConfigGroupSpec(group, group, 1, true)),
                            List.of(selector), List.of(), List.of()), null, null, new LinkedHashMap<>());
            var tabs = (JTabbedPane) ((java.awt.BorderLayout) panel.getLayout()).getLayoutComponent(java.awt.BorderLayout.CENTER);
            assertThat(tabs.indexOfTab("Work storage")).isNotNegative();
            var button = findButton(panel, "storage.migration.title");
            assertThat(button.isEnabled()).isTrue();
            assertThat(inspected.getCount()).isEqualTo(1);
            button.doClick(0);
        });
        assertThat(inspected.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    }

    @Test
    @DisplayName("单一目标只在还有可编辑的子项时显示，恢复可编辑后保留草稿")
    void singleStorageChoiceFollowsEditableChildren() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            installHost(Map.of(), new DesktopUiHost.UiLocale("en-US", "English", "en"));
            String storage = GuiConfigGroups.WORK_STORAGE;
            String download = GuiConfigGroups.DOWNLOAD;
            var groups = List.of(new ConfigGroupSpec(download, download, 0, true),
                    new ConfigGroupSpec(storage, storage, 1, true));
            for (var destination : List.of("file:/", "cloud://fixture")) {
                var fields = List.of(
                        ConfigFieldSpec.builder("allow", "Allow edits", FieldType.BOOL, download).defaultValue("true").build(),
                        ConfigFieldSpec.builder(DesktopUiHost.WORK_STORAGE_SELECTOR, "Storage", FieldType.ENUM, storage)
                                .enumValues(destination).defaultValue(destination).build(),
                        ConfigFieldSpec.builder("fixture.region", "Region", FieldType.STRING, storage)
                                .groupId(storage).ownerPluginId("fixture").enabledWhen(s -> s.equals("allow", "true")).build());
                var panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                        ConfigFieldSnapshot.withGroupSpecs(groups, fields, List.of(), List.of()), null, null, new LinkedHashMap<>());
                var tabs = (JTabbedPane) ((java.awt.BorderLayout) panel.getLayout()).getLayoutComponent(java.awt.BorderLayout.CENTER);
                String title = "Work storage";
                if (destination.equals("file:/")) {
                    assertThat(tabs.indexOfTab(title)).isNegative();
                    continue;
                }
                assertThat(tabs.indexOfTab(title)).isNotNegative();
                panel.setFieldValue("fixture.region", "eu-west-2");
                panel.setFieldValue("allow", "false");
                assertThat(tabs.indexOfTab(title)).isNegative();
                panel.setFieldValue("allow", "true");
                assertThat(tabs.indexOfTab(title)).isNotNegative();
                assertThat(panel.currentFieldValue("fixture.region")).isEqualTo("eu-west-2");
            }
        });
    }

    @Test
    @DisplayName("自定义组选项固定时仍显示区块外的可编辑字段，最后一个字段隐藏后移除空的上级菜单")
    void singlePluginChoicePrunesEmptyMenuAncestors() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            installHost(Map.of(), new DesktopUiHost.UiLocale("en-US", "English", "en"));
            String group = "fixture.driver";
            var groups = List.of(new ConfigGroupSpec(group, group, 1, true),
                    new ConfigGroupSpec("download", "download", 0, true));
            var fields = List.of(
                    ConfigFieldSpec.builder("allow", "Allow edits", FieldType.BOOL, "download").defaultValue("true").build(),
                    ConfigFieldSpec.builder("fixture.driver", "Driver", FieldType.ENUM, group).ownerPluginId("fixture")
                            .enumValues("only").defaultValue("only").build(),
                    ConfigFieldSpec.builder("fixture.path", "Path", FieldType.STRING, group).ownerPluginId("fixture")
                            .visibleWhen(s -> s.equals("allow", "true")).build());
            var section = new GuiConfigSectionSpec("fixture", "mode", group, group, 1, "Mode", "", "", "", "", "",
                    List.of(), GuiConfigSectionLayout.FIELD_LIST, 1,
                    List.of(new top.sywyar.pixivdownload.gui.config.GuiConfigFieldLayoutSpec("fixture.driver", null, "", 1, "fixture")),
                    List.of(), List.of(), false, true);
            var panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    ConfigFieldSnapshot.withGroupSpecs(groups, fields, List.of(section), List.of()), null, null, new LinkedHashMap<>());
            var tabs = (JTabbedPane) ((java.awt.BorderLayout) panel.getLayout()).getLayoutComponent(java.awt.BorderLayout.CENTER);
            String plugins = GuiMessages.get("gui.config.group.plugins");
            assertThat(tabs.indexOfTab(plugins)).isNotNegative();
            assertThat(fieldRow(tabs, "fixture.path")).isNotNull();
            panel.setFieldValue("allow", "false");
            assertThat(tabs.indexOfTab(plugins)).isNegative();
            panel.setFieldValue("allow", "true");
            assertThat(tabs.indexOfTab(plugins)).isNotNegative();
        });
    }

    @Test
    @DisplayName("只剩一个选项时仍可修复并保存失效的配置值")
    void soleChoiceRemainsAvailableToRepairStoredValue() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            var config = installHost(Map.of("fixture.mode", "retired"));
            String group = "Fixture";
            var field = ConfigFieldSpec.builder("fixture.mode", "Mode", FieldType.ENUM, group)
                    .enumValues("only").defaultValue("only").effect(GuiConfigEffect.HOT_RELOAD).build();
            var panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    new ConfigFieldSnapshot(List.of(group), List.of(field), List.of()), null, null, new LinkedHashMap<>());
            assertThat(fieldRow(panel, field.key())).isNotNull();
            assertThat(panel.currentFieldValue(field.key())).isEqualTo("retired");
            panel.setFieldValue(field.key(), "only");
            assertThat(fieldRow(panel, field.key())).isNull();
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(config.values.get(field.key())).isEqualTo("only");
        });
    }

    @Test
    void warningsAndActionsKeepAReadOnlyGroupVisible() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            installHost(Map.of());
            String group = "fixture.driver";
            var groups = List.of(new ConfigGroupSpec(group, group, 1, true));
            for (var style : top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionNoticeStyle.values()) {
                for (boolean withAction : List.of(false, true)) {
                    var notice = new top.sywyar.pixivdownload.gui.config.GuiConfigSectionNoticeSpec("state", "State", style, 1);
                    var action = new top.sywyar.pixivdownload.gui.config.GuiConfigActionSpec("probe", "Probe", "", null,
                            "probe", 1000, 1, List.of(), "", List.of(), null, "fixture");
                    var section = new GuiConfigSectionSpec("fixture", "status", group, group, 1, "Status", "", "", "", "", "",
                            List.of(notice), GuiConfigSectionLayout.FIELD_LIST, 1, List.of(),
                            withAction ? List.of(action) : List.of(), List.of(), false, true);
                    var panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                            ConfigFieldSnapshot.withGroupSpecs(groups, List.of(), List.of(section), List.of()), null, null, new LinkedHashMap<>());
                    boolean expected = withAction || style != top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionNoticeStyle.HINT;
                    assertThat(findLabel(panel, "State") != null).isEqualTo(expected);
                    if (withAction) assertThat(findButton(panel, "Probe").isEnabled()).isTrue();
                }
            }
        });
    }

    @Test
    @DisplayName("保存时被禁用的字段校验失败，应重新显示该字段")
    void disabledFieldWithValidationErrorReappears() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            installHost(Map.of());
            String group = "Fixture";
            var field = ConfigFieldSpec.builder("fixture.value", "Value", FieldType.STRING, group)
                    .enabledWhen(snapshot -> false).requiredValueMissing((snapshot, stored) -> true).build();
            var panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    new ConfigFieldSnapshot(List.of(group), List.of(field), List.of()), null, null, new LinkedHashMap<>());
            assertThat(fieldRow(panel, field.key())).isNull();
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            var tabs = (JTabbedPane) ((java.awt.BorderLayout) panel.getLayout()).getLayoutComponent(java.awt.BorderLayout.CENTER);
            assertThat(fieldRow((Container) tabs.getSelectedComponent(), field.key())).isNotNull();
        });
    }

    private static Container fieldRow(Container root, String key) {
        for (Component child : root.getComponents()) {
            if (child instanceof JComponent component
                    && key.equals(component.getClientProperty("pixivdownload.guiConfig.fieldRowKey")))
                return component;
            if (child instanceof Container container) {
                var found = fieldRow(container, key);
                if (found != null) return found;
            }
        }
        return null;
    }

    @Test
    @DisplayName("重新加载保留数据库草稿和迁移动作，匹配最新保存值后恢复保存")
    void databaseSaveLabelFollowsDraft() throws Exception {
        databaseSettings = new top.sywyar.pixivdownload.plugin.api.gui.DesktopDatabaseSettings() {
            public List<ProviderChoice> providers() { return List.of(); }
            public Map<String, String> prepare(Map<String, String> values) { throw new AssertionError(); }
            public CheckResult check(Map<String, String> values) { throw new AssertionError(); }
            public State state() { return new State("", "", List.of(), false); }
            public java.net.URI migrationGuide() { return java.net.URI.create("https://example.invalid/guide"); }
        };
        SwingUtilities.invokeAndWait(() -> {
            var config = installHost(Map.of("database.jdbc-url", "saved-target", "database.password", "stored-secret"),
                    new DesktopUiHost.UiLocale("en-US", "English", "en"));
            var group = top.sywyar.pixivdownload.plugin.api.gui.GuiConfigGroups.DATABASE;
            var field = ConfigFieldSpec.builder("database.jdbc-url", "URL", FieldType.STRING, group).build();
            var password = ConfigFieldSpec.builder("database.password", "Password", FieldType.PASSWORD, group).build();
            var panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    ConfigFieldSnapshot.withGroupSpecs(List.of(new top.sywyar.pixivdownload.gui.config.ConfigGroupSpec(
                            group, group, 0, true)), List.of(field, password), List.of(), List.of()), null, null,
                    () -> false, () -> false, () -> false, () -> false);
            var save = findButton(panel, GuiMessages.get("gui.button.save"));
            panel.setFieldValue("database.jdbc-url", "draft-target");
            assertThat(save.getText()).isEqualTo("gui.config.database.migrate");
            panel.reloadFromDisk();
            assertThat(panel.currentFieldValue("database.jdbc-url")).isEqualTo("draft-target");
            assertThat(save.getText()).isEqualTo("gui.config.database.migrate");
            panel.setFieldValue("database.jdbc-url", "saved-target");
            assertThat(save.getText()).isEqualTo(GuiMessages.get("gui.button.save"));
            panel.setFieldValue("database.jdbc-url", "draft-target");
            config.values.put("database.jdbc-url", "external-target");
            panel.reloadFromDisk();
            assertThat(panel.currentFieldValue("database.jdbc-url")).isEqualTo("draft-target");
            assertThat(save.getText()).isEqualTo("gui.config.database.migrate");
            config.values.put("database.jdbc-url", "draft-target");
            panel.reloadFromDisk();
            assertThat(save.getText()).isEqualTo(GuiMessages.get("gui.button.save"));
            assertThat(panel.currentFieldValue("database.password")).isEmpty();
            panel.setFieldValue("database.password", "new-secret");
            panel.reloadFromDisk();
            assertThat(panel.currentFieldValue("database.password")).isEqualTo("new-secret");
            assertThat(save.getText()).isEqualTo("gui.config.database.migrate");
            panel.setFieldValue("database.password", "");
            assertThat(save.getText()).isEqualTo(GuiMessages.get("gui.button.save"));
            findButton(fieldRow(panel, "database.password"), GuiMessages.get("gui.button.clear-credential")).doClick(0);
            assertThat(save.getText()).isEqualTo("gui.config.database.migrate");
            panel.reloadFromDisk();
            assertThat(save.getText()).isEqualTo("gui.config.database.migrate");
            assertThat(config.values).containsEntry("database.password", "stored-secret");
        });
    }

    @Test
    @DisplayName("新提示重新计时，旧提示到期不隐藏新提示，移除面板清除提示")
    void noticeLifetimeFollowsLatestMessage() throws Exception {
        var panel = new java.util.concurrent.atomic.AtomicReference<ConfigPanel>();
        var notice = new java.util.concurrent.atomic.AtomicReference<JLabel>();
        SwingUtilities.invokeAndWait(() -> {
            installHost(Map.of(), new DesktopUiHost.UiLocale("en-US", "English", "en"));
            panel.set(preferencePanel(new LinkedHashMap<>()));
            panel.get().showNotice("First notice");
            notice.set(findLabel(panel.get(), "  First notice"));
            assertThat(notice.get()).isNotNull();
        });
        try {
            Thread.sleep(6_000);
            SwingUtilities.invokeAndWait(() -> panel.get().showNotice("Second notice"));
            Thread.sleep(5_000);
            SwingUtilities.invokeAndWait(() -> {
                assertThat(notice.get().getText()).isEqualTo("  Second notice");
                assertThat(notice.get().isVisible()).isTrue();
            });
            Thread.sleep(6_000);
            SwingUtilities.invokeAndWait(() -> {
                assertThat(notice.get().isVisible()).isFalse();
                panel.get().showNotice("Final notice");
                panel.get().removeNotify();
                assertThat(notice.get().isVisible()).isFalse();
            });
        } finally {
            SwingUtilities.invokeAndWait(() -> panel.get().removeNotify());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("热重载迟到结果不能覆盖新提示或恢复已移除面板的提示")
    void staleReloadNoticeIsIgnored(boolean removePanel) throws Exception {
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var finished = new java.util.concurrent.CountDownLatch(1);
        var overwritten = new java.util.concurrent.CountDownLatch(1);
        var worker = new java.util.concurrent.atomic.AtomicReference<SwingWorker<Boolean, Void>>();
        var panel = new java.util.concurrent.atomic.AtomicReference<ConfigPanel>();
        var notice = new java.util.concurrent.atomic.AtomicReference<JLabel>();
        reloadResponse = () -> {
            started.countDown();
            try {
                assertThat(release.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                return new DesktopUiHost.GuiResponse(true, 200, null, "", false);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        };
        try {
            SwingUtilities.invokeAndWait(() -> {
                installHost(Map.of("fixture.hot", "before"),
                        new DesktopUiHost.UiLocale("en-US", "English", "en"));
                String group = "Fixture";
                var field = ConfigFieldSpec.builder("fixture.hot", "Hot fixture", FieldType.STRING, group)
                        .effect(GuiConfigEffect.HOT_RELOAD).build();
                panel.set(new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                        new ConfigFieldSnapshot(List.of(group), List.of(field), List.of()), null, null,
                        () -> false, () -> false, () -> false, () -> false) {
                    @Override
                    SwingWorker<Boolean, Void> hotReloadTask(GuiConfigEffect effect, Set<String> keys) {
                        var task = super.hotReloadTask(effect, keys);
                        worker.set(task);
                        task.addPropertyChangeListener(event -> {
                            if (event.getNewValue() == SwingWorker.StateValue.DONE) finished.countDown();
                        });
                        return task;
                    }
                });
                panel.get().setFieldValue("fixture.hot", "after");
                findButton(panel.get(), GuiMessages.get("gui.button.save")).doClick(0);
                notice.set(findLabel(panel.get(), "  " + GuiMessages.get("gui.config.notice.hot-reloading")));
                assertThat(notice.get()).isNotNull();
            });
            assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            SwingUtilities.invokeAndWait(() -> {
                if (removePanel) panel.get().removeNotify();
                else panel.get().showNotice("Latest notice");
                notice.get().addPropertyChangeListener("text", event -> overwritten.countDown());
            });
            release.countDown();
            assertThat(finished.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(worker.get().get()).isTrue();
            assertThat(overwritten.getCount()).isOne();
            SwingUtilities.invokeAndWait(() -> {
                if (!removePanel) assertThat(notice.get().getText()).isEqualTo("  Latest notice");
                assertThat(notice.get().isVisible()).isEqualTo(!removePanel);
            });
        } finally {
            release.countDown();
            SwingUtilities.invokeAndWait(() -> {
                if (panel.get() != null) panel.get().removeNotify();
            });
        }
    }

    private static JLabel findLabel(Container root, String text) {
        for (Component component : root.getComponents()) {
            if (component instanceof JLabel label && text.equals(label.getText())) return label;
            if (component instanceof Container child) {
                JLabel found = findLabel(child, text);
                if (found != null) return found;
            }
        }
        return null;
    }

    @Test
    @DisplayName("迁移核验不占用 EDT，新草稿不被覆盖，宿主派生键随重试保存")
    void preparesDatabaseSettingsInBackground() throws Exception {
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var finished = new java.util.concurrent.CountDownLatch(1);
        var onEdt = new java.util.concurrent.atomic.AtomicBoolean(true);
        databaseSettings = new top.sywyar.pixivdownload.plugin.api.gui.DesktopDatabaseSettings() {
            @Override public List<ProviderChoice> providers() { return List.of(); }
            @Override public Map<String, String> prepare(Map<String, String> values) throws java.io.IOException {
                onEdt.set(SwingUtilities.isEventDispatchThread());
                started.countDown();
                try {
                    if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new java.io.IOException("fixture timed out");
                } catch (InterruptedException failure) { throw new java.io.IOException(failure); }
                var prepared = new LinkedHashMap<>(values);
                prepared.put("database.engine", "postgresql");
                return prepared;
            }
            @Override public CheckResult check(Map<String, String> values) { throw new AssertionError(); }
            @Override public State state() { return new State("", "", List.of(), false); }
            @Override public java.net.URI migrationGuide() { return java.net.URI.create("https://example.test/guide"); }
        };
        var panel = new java.util.concurrent.atomic.AtomicReference<ConfigPanel>();
        var file = new java.util.concurrent.atomic.AtomicReference<MemoryConfigFile>();
        SwingUtilities.invokeAndWait(() -> {
            file.set(installHost(Map.of("database.username", "original")));
            var field = ConfigFieldSpec.builder("database.username", "Username", FieldType.STRING, "Database")
                    .effect(GuiConfigEffect.PROCESS_RESTART).build();
            panel.set(new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    new ConfigFieldSnapshot(List.of("Database"), List.of(field), List.of()), null, null,
                    () -> false, () -> false, () -> false, () -> false));
            var save = findButton(panel.get(), GuiMessages.get("gui.button.save"));
            save.addPropertyChangeListener("enabled", change -> {
                if (Boolean.TRUE.equals(change.getNewValue())) finished.countDown();
            });
            panel.get().setFieldValue("database.username", "first draft");
            save.doClick(0);
        });
        try {
            assertThat(started.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(onEdt).isFalse();
            SwingUtilities.invokeAndWait(() -> {
                assertThat(findButton(panel.get(), GuiMessages.get("gui.button.save")).isEnabled()).isFalse();
                panel.get().setFieldValue("database.username", "new draft");
                assertThat(file.get().writes).isZero();
            });
        } finally { release.countDown(); }
        assertThat(finished.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        var saved = new java.util.concurrent.CountDownLatch(1);
        SwingUtilities.invokeAndWait(() -> {
            assertThat(file.get().values).containsEntry("database.username", "original");
            assertThat(panel.get().currentFieldValue("database.username")).isEqualTo("new draft");
            var save = findButton(panel.get(), GuiMessages.get("gui.button.save"));
            save.addPropertyChangeListener("enabled", change -> {
                if (Boolean.TRUE.equals(change.getNewValue())) saved.countDown();
            });
            save.doClick(0);
        });
        assertThat(saved.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        SwingUtilities.invokeAndWait(() -> assertThat(file.get().values)
                .containsEntry("database.username", "new draft")
                .containsEntry("database.engine", "postgresql"));
    }

    @Test
    @DisplayName("市场在 Swing 预检后更新密码，空输入保存保留锁内最新秘密且不占用 EDT")
    void passwordKeepDoesNotRestoreConcurrentOldSecret() throws Exception {
        var prepared = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        var saved = new java.util.concurrent.CountDownLatch(1);
        var file = new java.util.concurrent.atomic.AtomicReference<MemoryConfigFile>();
        var calls = new AtomicInteger();
        databaseSettings = new top.sywyar.pixivdownload.plugin.api.gui.DesktopDatabaseSettings() {
            public List<ProviderChoice> providers() { return List.of(); }
            public Map<String, String> prepare(Map<String, String> values) throws java.io.IOException {
                assertThat(SwingUtilities.isEventDispatchThread()).isFalse();
                var result = new LinkedHashMap<>(values);
                assertThat(result).doesNotContainKey("database.password");
                result.put("database.password", file.get().values.get("database.password"));
                if (calls.incrementAndGet() == 1) {
                    prepared.countDown();
                    try {
                        if (!resume.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw new java.io.IOException("fixture timed out");
                    } catch (InterruptedException failure) { throw new java.io.IOException(failure); }
                } else assertThat(Thread.holdsLock(file.get())).isTrue();
                return result;
            }
            public CheckResult check(Map<String, String> values) { throw new AssertionError(); }
            public State state() { return new State("", "", List.of(), false); }
            public java.net.URI migrationGuide() { return java.net.URI.create("https://example.invalid/guide"); }
        };
        SwingUtilities.invokeAndWait(() -> {
            file.set(installHost(Map.of("database.username", "before", "database.password", "old-secret")));
            var fields = List.of(
                    ConfigFieldSpec.builder("database.username", "Username", FieldType.STRING, "Database").build(),
                    ConfigFieldSpec.builder("database.password", "Password", FieldType.PASSWORD, "Database").build());
            var panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    new ConfigFieldSnapshot(List.of("Database"), fields, List.of()), null, null,
                    () -> false, () -> false, () -> false, () -> false);
            panel.setFieldValue("database.username", "after");
            var save = findButton(panel, GuiMessages.get("gui.button.save"));
            save.addPropertyChangeListener("enabled", change -> {
                if (Boolean.TRUE.equals(change.getNewValue())) saved.countDown();
            });
            save.doClick(0);
        });
        try {
            assertThat(prepared.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            file.get().withWriteLock(() -> file.get().writeAll(Map.of("database.password", "market-secret")));
        } finally { resume.countDown(); }
        assertThat(saved.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThat(calls).hasValue(2);
        assertThat(file.get().values).containsEntry("database.password", "market-secret").containsEntry("database.username", "after");
        assertThat(file.get().writesOnEdt).isFalse();
    }

    @Test
    @DisplayName("后台停止时主库密码不回填，编辑保留空格，清除只在保存后生效且要求进程重启")
    void savesCoreDatabasePasswordWithoutEchoingIt() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            MemoryConfigFile config = installHost(Map.of("database.username", "before", "database.password", "stored-secret"));
            AtomicInteger processRestarts = new AtomicInteger();
            AtomicInteger backendRestarts = new AtomicInteger();
            var fields = List.of(
                    ConfigFieldSpec.builder("database.username", "Username", FieldType.STRING, "Database")
                            .effect(GuiConfigEffect.PROCESS_RESTART).build(),
                    ConfigFieldSpec.builder("database.password", "Password", FieldType.PASSWORD, "Database")
                            .effect(GuiConfigEffect.PROCESS_RESTART).build());
            ConfigPanel panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    new ConfigFieldSnapshot(List.of("Database"), fields, List.of()), null, null,
                    () -> { backendRestarts.incrementAndGet(); return false; }, () -> false,
                    () -> { processRestarts.incrementAndGet(); return false; }, () -> false);
            assertThat(panel.currentFieldValue("database.password")).isEmpty();
            panel.setFieldValue("database.username", "after");
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(config.values).containsEntry("database.password", "stored-secret");
            panel.setFieldValue("database.password", " spaced secret ");
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(config.values).containsEntry("database.password", " spaced secret ");
            assertThat(panel.currentFieldValue("database.password")).isEmpty();
            panel.setFieldValue("database.password", "spaced secret");
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(processRestarts).hasValue(3);
            panel.setFieldValue("database.password", "   ");
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            panel.requestCredentialClear("database.password");
            assertThat(config.values).containsEntry("database.password", "   ");
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(config.values).containsEntry("database.password", "");
            assertThat(processRestarts).hasValue(5);
            assertThat(backendRestarts).hasValue(0);
        });
    }

    @Test
    @DisplayName("刷新保留草稿且保存不覆盖外部修改，缺项读取不补写")
    void preservesDraftsAndExternalConfiguration() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            MemoryConfigFile config = installHost(Map.of("fixture.proxy", "saved-proxy"));
            var fields = new ConfigFieldSnapshot(List.of("Fixture"), List.of(
                    ConfigFieldSpec.builder("fixture.proxy", "Proxy", FieldType.STRING, "Fixture")
                            .defaultValue("default-proxy").build(),
                    ConfigFieldSpec.builder("fixture.other", "Other", FieldType.STRING, "Fixture")
                            .defaultValue("default-other").build()), List.of());
            var panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    fields, null, null, () -> false, () -> false, () -> false, () -> false);
            assertThat(config.values).containsOnlyKeys("fixture.proxy");
            panel.setFieldValue("fixture.other", "draft");
            config.values.put("fixture.proxy", "wizard-proxy");
            panel.reloadFromDisk();
            assertThat(panel.currentFieldValue("fixture.proxy")).isEqualTo("wizard-proxy");
            assertThat(panel.currentFieldValue("fixture.other")).isEqualTo("draft");
            config.values.put("fixture.proxy", "external-proxy");
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(config.values).containsEntry("fixture.proxy", "external-proxy")
                    .containsEntry("fixture.other", "draft");
            assertThat(panel.currentFieldValue("fixture.proxy")).isEqualTo("external-proxy");
        });
    }

    @Test
    @DisplayName("凭据必填识别新输入和已存值，显式清除或外部删除后拒绝保存")
    void requiredCredentialsUseCurrentStorage() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Map<String, String> credentials = new LinkedHashMap<>();
            MemoryConfigFile plugin = new MemoryConfigFile(Map.of("demo.enabled", "false"));
            var required = new GuiConfigFieldContribution("demo.secret", "demo", "secret", GuiConfigFieldType.PASSWORD, "", 2)
                    .requiredWhen(GuiConfigCondition.isTrue("demo.enabled"));
            var enabled = new GuiConfigFieldContribution("demo.enabled", "demo", "enabled", GuiConfigFieldType.BOOL, "false", 1);
            var source = new DesktopUiPluginSnapshot("demo", false, "demo", 1, false, "demo", "",
                    List.of(), List.of(new GuiConfigContribution(List.of(), List.of(enabled, required))), List.of(), List.of(), List.of());
            MemoryConfigFile config = installHost(Map.of(), new DesktopUiHost.UiLocale("en-US", "English", "en"),
                    plugin, credentials, List.of(source));
            String group = "Fixture";
            var fields = List.of(
                    ConfigFieldSpec.builder("demo.enabled", "Enabled", FieldType.BOOL, group)
                            .ownerPluginId("demo").defaultValue("false").build(),
                    ConfigFieldSpec.builder("demo.secret", "Secret", FieldType.PASSWORD, group)
                            .ownerPluginId("demo")
                            .requiredValueMissing((snapshot, stored) -> required.missingRequiredValue(snapshot.values(), stored)).build());
            ConfigPanel panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    new ConfigFieldSnapshot(List.of(group), fields, List.of()), null, null,
                    () -> false, () -> false, () -> false, () -> false);
            panel.setFieldValue("demo.enabled", "true");
            for (String blank : List.of("", " \t")) {
                panel.setFieldValue("demo.secret", blank);
                findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
                assertThat(plugin.writes).isZero();
                assertThat(config.writes).isZero();
                assertThat(credentials).isEmpty();
            }
            panel.setFieldValue("demo.secret", "fixture-secret");
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(plugin.values).containsEntry("demo.enabled", "true").doesNotContainKey("demo.secret");
            assertThat(credentials).containsEntry("demo.secret", "fixture-secret");
            assertThat(panel.currentFieldValue("demo.secret")).isEmpty();
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(credentials).containsEntry("demo.secret", "fixture-secret");
            int writes = plugin.writes;
            credentials.clear();
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(plugin.writes).isEqualTo(writes);
            credentials.put("demo.secret", "fixture-secret");
            panel.requestCredentialClear("demo.secret");
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(plugin.writes).isEqualTo(writes);
            assertThat(credentials).containsEntry("demo.secret", "fixture-secret");
            panel.setFieldValue("demo.enabled", "false");
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(plugin.values).containsEntry("demo.enabled", "false");
            assertThat(credentials).isEmpty();
        });
    }

    @Test
    @DisplayName("Swing 动作按实际草稿来源回填凭据，并展示安全摘要或独立提示")
    void scopedActionCredentialsAndNotice() throws Exception {
        var input = new java.util.concurrent.atomic.AtomicReference<ConfigPanel>();
        var response = new java.util.concurrent.atomic.AtomicReference<DesktopUiHost.GuiResponse>();
        var sent = new java.util.concurrent.LinkedBlockingQueue<Map<?, ?>>();
        var expected = new java.util.concurrent.atomic.AtomicReference<String>();
        String saved = "http://127.0.0.1:17901/v1";
        String changed = "http://127.0.0.1:17902/v1";
        reloadResponse = response::get;
        actionPayload = payload -> sent.add(Map.copyOf(payload));
        var button = new java.util.concurrent.atomic.AtomicReference<JButton>();
        SwingUtilities.invokeAndWait(() -> {
            installHost(Map.of(), new DesktopUiHost.UiLocale("en-US", "English", "en"),
                    new MemoryConfigFile(Map.of("demo.url", saved)), new LinkedHashMap<>(Map.of("demo.key", "fixture-old")));
            String group = "Fixture";
            var fields = List.of(
                    ConfigFieldSpec.builder("demo.url", "URL", FieldType.STRING, group).ownerPluginId("demo").build(),
                    ConfigFieldSpec.builder("demo.key", "Key", FieldType.PASSWORD, group).ownerPluginId("demo").build());
            var rules = List.of(
                    new GuiConfigActionResultRuleSpec("Unreachable", 10,
                            List.of(GuiConfigActionResultCondition.reachable(false)), List.of()),
                    new GuiConfigActionResultRuleSpec("Busy", 20,
                            List.of(GuiConfigActionResultCondition.jsonEquals("code", "busy")), List.of()),
                    new GuiConfigActionResultRuleSpec("Failed. {0}", 30,
                            List.of(new GuiConfigActionResultCondition(GuiConfigActionResultSource.JSON, "notice",
                                    GuiConfigActionResultOperator.NOT_BLANK, "")),
                            List.of(GuiConfigActionResultArgument.json("notice"))),
                    new GuiConfigActionResultRuleSpec("Fallback", 40, List.of(), List.of()));
            var action = new GuiConfigActionSpec("demo.test", "Probe", "", null, "demo-test", 10_000, 1,
                    List.of(new GuiConfigActionPayloadField("baseUrl", "demo.url"),
                            GuiConfigActionPayloadField.originScopedCredential("apiKey", "demo.key", "demo.url")),
                    "", rules, null, "demo");
            var section = new GuiConfigSectionSpec("demo", "demo.settings", group, group, 1,
                    "", "", "", "", "", "", List.of(), GuiConfigSectionLayout.FIELD_LIST,
                    1, List.of(), List.of(action), List.of(), false, true);
            var panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    new ConfigFieldSnapshot(List.of(group), fields, List.of(section), List.of()), null, null,
                    () -> false, () -> false, () -> false, () -> false);
            input.set(panel);
            panel.addNotify();
            button.set(findButton(panel, "Probe"));
        });
        try {
            for (var row : List.of(
                    List.of(saved.replace("/v1", "/alt"), "", "fixture-old", "rejected", "Content filtered", "Failed. Content filtered"),
                    List.of(changed, "", "", "rejected", "HTTP 403 Access denied", "Failed. HTTP 403 Access denied"),
                    List.of(changed, "fixture-new", "fixture-new", "failed", "HTTP 408 Timed out", "Failed. HTTP 408 Timed out"),
                    List.of(changed, "", "", "failed", "", "Fallback"),
                    List.of(changed, "", "", "busy", "ignored", "Busy"),
                    List.of(changed, "", "", "unreachable", "", "Unreachable"))) {
                response.set(row.get(3).equals("unreachable") ? DesktopUiHost.GuiResponse.unreachable()
                        : new DesktopUiHost.GuiResponse(true, 200, DesktopUiHost.GuiValue.of(Map.of(
                                "success", false, "code", row.get(3), "notice", row.get(4),
                                "error", "upstream-raw-marker")), "", false));
                SwingUtilities.invokeAndWait(() -> {
                    input.get().setFieldValue("demo.url", row.get(0));
                    input.get().setFieldValue("demo.key", row.get(1));
                    button.get().doClick(0);
                });
                assertThat(sent.poll(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isEqualTo(Map.of("baseUrl", row.get(0), "apiKey", row.get(2)));
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                do {
                    SwingUtilities.invokeAndWait(() -> expected.set(
                            findLabel(input.get(), "  " + row.get(5)) == null ? null : row.get(5)));
                    if (expected.get() == null) Thread.sleep(10);
                } while (expected.get() == null && System.nanoTime() < deadline);
                assertThat(expected.get()).isEqualTo(row.get(5));
            }
        } finally {
            SwingUtilities.invokeAndWait(() -> input.get().removeNotify());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("Swing 按保存后的凭据校验并在重开后只回填当前来源")
    void scopedCredentialRemainsBoundAfterSaveAndReopen(boolean required) throws Exception {
        String saved = "http://127.0.0.1:17901/v1";
        String changed = "http://127.0.0.1:17902/v1";
        var plugin = new MemoryConfigFile(Map.of("demo.url", saved));
        var credentials = new LinkedHashMap<>(Map.of("demo.key", "fixture-old"));
        var sent = new java.util.concurrent.LinkedBlockingQueue<Map<?, ?>>();
        actionPayload = payload -> sent.add(Map.copyOf(payload));
        var mapping = List.of(new GuiConfigActionPayloadField("baseUrl", "demo.url"),
                GuiConfigActionPayloadField.originScopedCredential("apiKey", "demo.key", "demo.url"));
        var action = new GuiConfigActionContribution("demo.test", "Probe", "demo-test", 1, mapping);
        var modelAction = new GuiConfigActionContribution("demo.models", "Models", "demo-models", 2, mapping);
        var section = new GuiConfigSectionContribution("demo.settings", "Fixture", "", "", null,
                GuiConfigSectionLayout.FIELD_LIST, 1, List.of(), List.of(action, modelAction), List.of());
        var credentialField = new GuiConfigFieldContribution("demo.key", "Fixture", "Key", GuiConfigFieldType.PASSWORD, "", 2);
        var declaredKey = required ? credentialField.requiredWhen(GuiConfigCondition.notBlank("demo.url")) : credentialField;
        var declaration = new GuiConfigContribution(List.of(), List.of(
                new GuiConfigFieldContribution("demo.url", "Fixture", "URL", GuiConfigFieldType.STRING, "", 1),
                declaredKey), List.of(section));
        var source = new DesktopUiPluginSnapshot("demo", false, "demo", 1, false, "demo", "",
                List.of(), List.of(declaration), List.of(), List.of(), List.of());
        var actionSpec = new GuiConfigActionSpec("demo.test", "Probe", "", null, "demo-test", 10_000, 1,
                mapping, "", List.of(), null, "demo");
        var modelSpec = new GuiConfigActionSpec("demo.models", "Models", "", null, "demo-models", 10_000, 2,
                mapping, "", List.of(), null, "demo");
        var presetSpecs = List.of(
                new top.sywyar.pixivdownload.gui.config.GuiConfigPresetSpec("first", "First", "", null,
                        1, "demo.url", saved, Map.of("demo.url", saved)),
                new top.sywyar.pixivdownload.gui.config.GuiConfigPresetSpec("second", "Second", "", null,
                        2, "demo.url", changed, Map.of("demo.url", changed)),
                new top.sywyar.pixivdownload.gui.config.GuiConfigPresetSpec("alias", "Alias", "", null,
                        3, "demo.url", changed, Map.of("demo.url", changed)),
                new top.sywyar.pixivdownload.gui.config.GuiConfigPresetSpec("custom", "Custom", "", null,
                        4, null, "", Map.of()));
        var locale = new DesktopUiHost.UiLocale("en-US", "English", "en");
        installHost(Map.of(), locale, plugin, credentials, List.of(source));
        String group = "Fixture";
        var fields = List.of(
                ConfigFieldSpec.builder("demo.url", "URL", FieldType.STRING, group).ownerPluginId("demo").build(),
                ConfigFieldSpec.builder("demo.key", "Key", FieldType.PASSWORD, group).ownerPluginId("demo")
                        .requiredValueMissing((draft, stored) -> declaredKey.missingRequiredValue(draft.values(), stored)).build());
        var spec = new GuiConfigSectionSpec("demo", "demo.settings", group, group, 1,
                "", "", "", "", "", "", List.of(), GuiConfigSectionLayout.FIELD_LIST,
                1, List.of(), List.of(actionSpec, modelSpec), presetSpecs, false, true);
        var snapshot = new ConfigFieldSnapshot(List.of(group), fields, List.of(spec), List.of());
        var reopened = new java.util.concurrent.atomic.AtomicReference<ConfigPanel>();
        String sameOrigin = saved.replace("/v1", "/other");
        for (String edit : List.of("preset", "manual", "same-origin")) {
            boolean remains = edit.equals("same-origin");
            String destination = remains ? sameOrigin : changed;
            var panel = new java.util.concurrent.atomic.AtomicReference<ConfigPanel>();
            try {
                SwingUtilities.invokeAndWait(() -> {
                    var settings = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                            snapshot, null, null, () -> false, () -> false, () -> false, () -> false) {
                        @Override public boolean isShowing() { return false; }
                    };
                    settings.addNotify();
                    panel.set(settings);
                    var combo = fixturePreset(settings);
                    assertThat(combo.getSelectedIndex()).isZero();
                    settings.setFieldValue("demo.key", "fixture-draft");
                    if (edit.equals("preset")) {
                        combo.setSelectedIndex(1);
                        assertThat(settings.currentFieldValue("demo.url")).isEqualTo(changed);
                        combo.setSelectedIndex(2);
                        settings.updateEnabledStates();
                        assertThat(combo.getSelectedIndex()).isEqualTo(2);
                    } else {
                        combo.setSelectedIndex(3);
                        assertThat(settings.currentFieldValue("demo.url")).isEqualTo(saved);
                        settings.updateEnabledStates();
                        var input = findAddressInput(settings, saved);
                        assertThat(input).isNotNull();
                        assertThat(input.isEnabled()).isTrue();
                        input.setText(destination);
                        settings.updateEnabledStates();
                        assertThat(combo.getSelectedIndex()).isEqualTo(3);
                    }
                    findButton(settings, "Probe").doClick(0);
                    findButton(settings, "Models").doClick(0);
                    findButton(settings, GuiMessages.get("gui.button.save")).doClick(0);
                    assertThat(plugin.values.get("demo.url")).isEqualTo(!remains && required ? saved : destination);
                    assertThat(credentials.getOrDefault("demo.key", ""))
                            .isEqualTo(remains ? "fixture-draft" : required ? "fixture-old" : "");
                });
                for (int call = 0; call < 2; call++) {
                    assertThat(sent.poll(5, java.util.concurrent.TimeUnit.SECONDS))
                            .isEqualTo(Map.of("baseUrl", destination, "apiKey", remains ? "fixture-draft" : ""));
                }
            } finally {
                SwingUtilities.invokeAndWait(() -> {
                    if (panel.get() != null) panel.get().removeNotify();
                });
            }
            plugin.values.put("demo.url", saved);
            credentials.put("demo.key", "fixture-old");
        }
        for (String externalAddress : List.of(changed, sameOrigin)) {
            SwingUtilities.invokeAndWait(() -> {
                var panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                        snapshot, null, null, () -> false, () -> false, () -> false, () -> false);
                plugin.values.put("demo.url", externalAddress);
                credentials.put("demo.key", "fixture-external");
                panel.setFieldValue("demo.key", "fixture-draft");
                findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
                assertThat(plugin.values).containsEntry("demo.url", externalAddress);
                if (externalAddress.equals(changed)) {
                    assertThat(credentials).containsEntry("demo.key", "fixture-external");
                    assertThat(findLabel(panel, "  desktop.ui.config.credential-origin-changed")).isNotNull();
                    panel.setFieldValue("demo.url", sameOrigin);
                    findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
                }
                assertThat(plugin.values).containsEntry("demo.url", sameOrigin);
                assertThat(credentials).containsEntry("demo.key", "fixture-draft");
                plugin.values.put("demo.url", saved);
                credentials.put("demo.key", "fixture-old");
            });
        }
        for (var row : List.of(List.of(sameOrigin, "", "fixture-old"),
                List.of(changed, "", ""), List.of(changed, "fixture-new", "fixture-new"))) {
            boolean rejected = required && row.get(0).equals(changed) && row.get(1).isEmpty();
            String expectedAddress = rejected ? sameOrigin : row.get(0);
            String expectedKey = rejected ? "fixture-old" : row.get(2);
            try {
                SwingUtilities.invokeAndWait(() -> {
                    installHost(Map.of(), locale, plugin, credentials, List.of(source));
                    var panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                            snapshot, null, null, () -> false, () -> false, () -> false, () -> false);
                    panel.setFieldValue("demo.url", row.get(0));
                    panel.setFieldValue("demo.key", row.get(1));
                    findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
                    if (rejected) findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
                    assertThat(plugin.values).containsEntry("demo.url", expectedAddress);
                    assertThat(credentials.getOrDefault("demo.key", "")).isEqualTo(expectedKey);
                    var fresh = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                            snapshot, null, null, () -> false, () -> false, () -> false, () -> false);
                    fresh.addNotify();
                    reopened.set(fresh);
                    findButton(fresh, "Probe").doClick(0);
                });
                assertThat(sent.poll(5, java.util.concurrent.TimeUnit.SECONDS))
                        .isEqualTo(Map.of("baseUrl", expectedAddress, "apiKey", expectedKey));
            } finally {
                SwingUtilities.invokeAndWait(() -> {
                    var fresh = reopened.getAndSet(null);
                    if (fresh != null) fresh.removeNotify();
                });
            }
        }
    }

    @Test
    @DisplayName("统一保存按完整草稿检查条件必填，失败不落盘且关闭条件后允许空值")
    void requiredValuesUseTheWholeDraft() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            MemoryConfigFile config = installHost(
                    Map.of("demo.enabled", "false", "demo.value", ""),
                    new DesktopUiHost.UiLocale("en-US", "English", "en")
            );
            var required = new GuiConfigFieldContribution(
                    "demo.value",
                    "demo",
                    "value",
                    GuiConfigFieldType.STRING,
                    "",
                    2
            ).requiredWhen(GuiConfigCondition.isTrue("demo.enabled"));
            String group = "Fixture";
            var fields = List.of(
                    ConfigFieldSpec.builder("demo.enabled", "Enabled", FieldType.BOOL, group)
                            .defaultValue("false").build(),
                    ConfigFieldSpec.builder("demo.value", "Value", FieldType.STRING, group)
                            .requiredValueMissing((snapshot, stored) -> required.missingRequiredValue(snapshot.values(), stored)).build()
            );
            ConfigPanel panel = new ConfigPanel(
                    tempDir.resolve("config.yaml"),
                    6999,
                    path -> path,
                    new ConfigFieldSnapshot(List.of(group), fields, List.of()),
                    null,
                    null,
                    () -> false,
                    () -> false,
                    () -> false,
                    () -> false
            );
            panel.setFieldValue("demo.enabled", "true");
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(config.writes).isZero();
            panel.setFieldValue("demo.value", " \t");
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(config.writes).isZero();
            panel.setFieldValue("demo.value", "fixture/custom");
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(config.values).containsEntry("demo.enabled", "true").containsEntry("demo.value", "fixture/custom");
            panel.setFieldValue("demo.enabled", "false");
            panel.setFieldValue("demo.value", "");
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(config.values).containsEntry("demo.enabled", "false").containsEntry("demo.value", "");
        });
    }

    @Test
    @DisplayName("遗留凭据迁移遵循配置锁顺序，空白保留凭据，必填按保存后的值校验")
    void legacyCredentialAndRequiredFieldsUseTheEffectiveSavedState() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            requireConfigBeforeCredentialLock = true;
            String group = "Fixture";
            var plugin = new MemoryConfigFile(Map.of("demo.url", "https://fixture.invalid", "demo.label", "existing"));
            var credentials = new LinkedHashMap<String, String>();
            var declared = List.of(
                    new GuiConfigFieldContribution("demo.url", group, "URL", GuiConfigFieldType.STRING, "", 1),
                    new GuiConfigFieldContribution("demo.key", group, "Key", GuiConfigFieldType.PASSWORD, "", 2)
                            .requiredWhen(GuiConfigCondition.notBlank("demo.url")),
                    new GuiConfigFieldContribution("demo.label", group, "Label", GuiConfigFieldType.STRING, "", 3)
                            .requiredWhen(GuiConfigCondition.notBlank("demo.key")));
            var source = new DesktopUiPluginSnapshot("demo", false, "demo", 1, false, "demo", "",
                    List.of(), List.of(new GuiConfigContribution(List.of(), declared)), List.of(), List.of(), List.of());
            var application = installHost(Map.of("demo.key", "fixture-old"),
                    new DesktopUiHost.UiLocale("en-US", "English", "en"), plugin, credentials, List.of(source));
            var fields = List.of(
                    ConfigFieldSpec.builder("demo.url", "URL", FieldType.STRING, group).ownerPluginId("demo").build(),
                    ConfigFieldSpec.builder("demo.key", "Key", FieldType.PASSWORD, group).ownerPluginId("demo").build(),
                    ConfigFieldSpec.builder("demo.label", "Label", FieldType.STRING, group).ownerPluginId("demo").build());
            var panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    new ConfigFieldSnapshot(List.of(group), fields, List.of()), null, null,
                    () -> false, () -> false, () -> false, () -> false);
            assertThat(application.values).doesNotContainKey("demo.key");
            assertThat(credentials).containsEntry("demo.key", "fixture-old");

            var save = findButton(panel, GuiMessages.get("gui.button.save"));
            panel.setFieldValue("demo.key", " \t");
            panel.setFieldValue("demo.label", "");
            save.doClick(0);
            assertThat(plugin.values).containsEntry("demo.label", "existing");
            panel.setFieldValue("demo.label", "updated");
            save.doClick(0);
            assertThat(plugin.values).containsEntry("demo.label", "updated");
            assertThat(credentials).containsEntry("demo.key", "fixture-old");
            assertThat(findLabel(panel, GuiMessages.get("gui.credential.status.saved"))).isNotNull();

            panel.setFieldValue("demo.key", "fixture-new");
            panel.setFieldValue("demo.label", "");
            save.doClick(0);
            assertThat(credentials).containsEntry("demo.key", "fixture-old");
            assertThat(plugin.values).containsEntry("demo.label", "updated");

            findButton(panel, GuiMessages.get("gui.button.clear-credential")).doClick(0);
            save.doClick(0);
            assertThat(credentials).containsEntry("demo.key", "fixture-old");
            panel.setFieldValue("demo.url", "");
            save.doClick(0);
            assertThat(plugin.values).containsEntry("demo.label", "");
            assertThat(credentials).isEmpty();
            assertThat(findLabel(panel, GuiMessages.get("gui.credential.status.not-saved"))).isNotNull();
        });
    }

    @Test
    @DisplayName("完整重启字段不会误走后端重启")
    void processRestartSettingUsesFullApplicationRestart() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            MemoryConfigFile config = installHost(Map.of(
                    "fixture.restart", "before",
                    "app.language", "follow-system",
                    "app.gui-provider", "gui-swing",
                    "app.theme", "system",
                    "app.config-menu-expand-all", "false"));
            AtomicInteger backendConfirmations = new AtomicInteger();
            AtomicInteger backendRestarts = new AtomicInteger();
            AtomicInteger processConfirmations = new AtomicInteger();
            AtomicInteger processRestarts = new AtomicInteger();
            String group = "Fixture";
            ConfigFieldSpec field = ConfigFieldSpec.builder(
                            "fixture.restart", "Restart fixture", FieldType.STRING, group)
                    .defaultValue("before")
                    .effect(GuiConfigEffect.PROCESS_RESTART)
                    .build();
            ConfigPanel panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    new ConfigFieldSnapshot(List.of(group), List.of(field), List.of()),
                    null, null,
                    () -> backendConfirmations.incrementAndGet() == 1,
                    () -> backendRestarts.incrementAndGet() == 1,
                    () -> processConfirmations.incrementAndGet() == 1,
                    () -> processRestarts.incrementAndGet() == 1);
            panel.setFieldValue("fixture.restart", "after");

            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);

            assertThat(processConfirmations).hasValue(1);
            assertThat(processRestarts).hasValue(1);
            assertThat(backendConfirmations).hasValue(0);
            assertThat(backendRestarts).hasValue(0);
            assertThat(config.values).containsEntry("fixture.restart", "after");
        });
    }

    @Test
    @DisplayName("桌面 UI 提供者只由统一保存入口持久化并请求完整重启")
    void providerSelectionUsesUnifiedSaveAndFullRestart() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            MemoryConfigFile config = installHost(Map.of(
                    "app.language", "follow-system",
                    "app.gui-provider", "gui-swing",
                    "app.theme", "moonlight",
                    "app.config-menu-expand-all", "false"));
            AtomicInteger backendRestarts = new AtomicInteger();
            AtomicInteger processRestarts = new AtomicInteger();
            ConfigPanel panel = new ConfigPanel(tempDir.resolve("config.yaml"), 6999, path -> path,
                    new ConfigFieldSnapshot(List.of(), List.of(), List.of()),
                    null, null,
                    () -> false,
                    () -> backendRestarts.incrementAndGet() == 1,
                    () -> true,
                    () -> processRestarts.incrementAndGet() == 1);
            JComboBox<?> provider = preferenceControl(
                    panel, InterfacePreferencesPanel.GUI_PROVIDER_CONFIG_KEY, JComboBox.class);
            Object compose = null;
            for (int index = 0; index < provider.getItemCount(); index++) {
                Object option = provider.getItemAt(index);
                if (option instanceof InterfacePreferencesPanel.ProviderOption value
                        && "gui-compose".equals(value.id())) {
                    compose = option;
                    break;
                }
            }
            provider.setSelectedItem(compose);

            assertThat(config.values).containsEntry("app.gui-provider", "gui-swing");
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);

            assertThat(config.values)
                    .containsEntry("app.gui-provider", "gui-compose")
                    .containsEntry("app.theme", "system");
            assertThat(processRestarts).hasValue(1);
            assertThat(backendRestarts).hasValue(0);
        });
    }

    @Test
    @DisplayName("缺项空值和不可用偏好自动回退后保存不改写也不提示重启")
    void fallbackPreferencesRemainUnchangedOnSave() throws Exception {
        for (Map<String, String> stored : List.of(
                Map.<String, String>of(),
                Map.of(
                        "app.language",
                        "",
                        "app.gui-provider",
                        "",
                        "app.theme",
                        "",
                        "app.config-menu-expand-all",
                        ""
                ),
                Map.of(
                        "app.language",
                        "unknown",
                        "app.gui-provider",
                        "removed-ui",
                        "app.theme",
                        "unavailable",
                        "app.config-menu-expand-all",
                        "false"
                ),
                Map.of(
                        "app.language",
                        "zh-cn",
                        "app.gui-provider",
                        " gui-swing ",
                        "app.theme",
                        "dark",
                        "app.config-menu-expand-all",
                        "TRUE"
                )
        )) {
            SwingUtilities.invokeAndWait(() -> {
                MemoryConfigFile config = installHost(stored);
                AtomicInteger restarts = new AtomicInteger();
                ConfigPanel panel = preferencePanel(restarts);

                findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);

                assertThat(config.values).isEqualTo(stored);
                assertThat(config.writes).isZero();
                assertThat(restarts).hasValue(0);
            });
        }
    }

    @Test
    @DisplayName("提供者还原后不写配置而实际切换保存回退主题且不重复提示重启")
    void providerRevertAndSaveKeepAnIndependentBaseline() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Map<String, String> stored = Map.of(
                    "app.language",
                    "unknown",
                    "app.gui-provider",
                    "removed-ui",
                    "app.theme",
                    "unavailable"
            );
            MemoryConfigFile config = installHost(stored);
            AtomicInteger restarts = new AtomicInteger();
            ConfigPanel panel = preferencePanel(restarts);
            selectProvider(panel, "gui-compose");
            selectProvider(panel, "gui-swing");
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(config.values).isEqualTo(stored);
            assertThat(config.writes).isZero();
            assertThat(restarts).hasValue(0);

            selectProvider(panel, "gui-compose");
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(config.values).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "app.language",
                    "unknown",
                    "app.gui-provider",
                    "gui-compose",
                    "app.theme",
                    "system"
            ));
            assertThat(config.writes).isEqualTo(1);
            assertThat(restarts).hasValue(1);

            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(config.writes).isEqualTo(1);
            assertThat(restarts).hasValue(1);
        });
    }

    @Test
    @DisplayName("面板重建保留偏好草稿且只持久化实际修改的偏好")
    void rebuiltPanelKeepsDraftSeparateFromSavedPreferences() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Map<String, String> stored = Map.of(
                    "app.gui-provider",
                    "removed-ui",
                    "app.theme",
                    "unavailable"
            );
            MemoryConfigFile config = installHost(stored);
            Map<String, String> draft = new LinkedHashMap<>();
            ConfigPanel first = preferencePanel(draft);
            JCheckBox expand = preferenceControl(
                    first,
                    InterfacePreferencesPanel.EXPAND_ALL_CONFIG_KEY,
                    JCheckBox.class
            );
            expand.doClick(0);
            expand.doClick(0);
            findButton(first, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(config.writes).isZero();

            expand.doClick(0);
            ConfigPanel rebuilt = preferencePanel(draft);
            assertThat(preferenceControl(
                    rebuilt,
                    InterfacePreferencesPanel.EXPAND_ALL_CONFIG_KEY,
                    JCheckBox.class
            ).isSelected()).isTrue();
            findButton(rebuilt, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(config.values).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "app.gui-provider",
                    "removed-ui",
                    "app.theme",
                    "unavailable",
                    "app.config-menu-expand-all",
                    "true"
            ));
            assertThat(config.writes).isEqualTo(1);
            assertThat(draft).isEmpty();

            ConfigPanel saved = preferencePanel(draft);
            findButton(saved, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(config.writes).isEqualTo(1);
        });
    }

    private ConfigPanel preferencePanel(AtomicInteger restarts) {
        return new ConfigPanel(
                tempDir.resolve("config.yaml"),
                6999,
                path -> path,
                new ConfigFieldSnapshot(List.of(), List.of(), List.of()),
                null,
                null,
                () -> { restarts.incrementAndGet(); return false; },
                () -> false,
                () -> { restarts.incrementAndGet(); return false; },
                () -> false
        );
    }

    @Test
    @DisplayName("隐藏的证书配置无修改保存时保持原值且保留隐藏前的编辑")
    void hiddenCertificateFieldsPreserveValuesAndEdits() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Map<String, String> stored = Map.of(
                    "ssl.type",
                    "pem",
                    "server.ssl.key-store-type",
                    "JKS",
                    "server.ssl.key-store",
                    "certificate.jks",
                    "server.ssl.key-store-password",
                    "fixture-password"
            );
            MemoryConfigFile config = installHost(stored);
            String group = "Certificates";
            List<ConfigFieldSpec> fields = List.of(
                    ConfigFieldSpec.builder(
                                    "ssl.type",
                                    "Type",
                                    FieldType.ENUM,
                                    group
                            )
                            .enumValues("pem", "jks").defaultValue("pem").build(),
                    ConfigFieldSpec.builder(
                                    "server.ssl.key-store-type",
                                    "Store type",
                                    FieldType.STRING,
                                    group
                            )
                            .defaultValue("JKS").visibleWhen(snapshot -> snapshot.equals("ssl.type", "jks")).build(),
                    ConfigFieldSpec.builder(
                                    "server.ssl.key-store",
                                    "Store",
                                    FieldType.PATH_FILE,
                                    group
                            )
                            .visibleWhen(snapshot -> snapshot.equals("ssl.type", "jks")).build(),
                    ConfigFieldSpec.builder(
                                    "server.ssl.key-store-password",
                                    "Password",
                                    FieldType.PASSWORD,
                                    group
                            )
                            .visibleWhen(snapshot -> snapshot.equals("ssl.type", "jks")).build()
            );
            AtomicInteger restarts = new AtomicInteger();
            ConfigPanel panel = new ConfigPanel(
                    tempDir.resolve("config.yaml"),
                    6999,
                    path -> path,
                    new ConfigFieldSnapshot(List.of(group), fields, List.of()),
                    null,
                    null,
                    () -> { restarts.incrementAndGet(); return false; },
                    () -> false,
                    () -> { restarts.incrementAndGet(); return false; },
                    () -> false
            );

            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(config.values).isEqualTo(stored);
            assertThat(restarts).hasValue(0);

            panel.setFieldValue("ssl.type", "jks");
            panel.setFieldValue("server.ssl.key-store", "updated.jks");
            panel.setFieldValue("ssl.type", "pem");
            panel.updateEnabledStates();
            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            Map<String, String> edited = new LinkedHashMap<>(stored);
            edited.put("server.ssl.key-store", "updated.jks");
            assertThat(config.values).isEqualTo(edited);
            assertThat(restarts).hasValue(1);

            findButton(panel, GuiMessages.get("gui.button.save")).doClick(0);
            assertThat(restarts).hasValue(1);
        });
    }

    private ConfigPanel preferencePanel(Map<String, String> draft) {
        return new ConfigPanel(
                tempDir.resolve("config.yaml"),
                6999,
                path -> path,
                new ConfigFieldSnapshot(List.of(), List.of(), List.of()),
                null,
                null,
                draft
        );
    }

    private static void selectProvider(ConfigPanel panel, String providerId) {
        JComboBox<?> combo = preferenceControl(
                panel,
                InterfacePreferencesPanel.GUI_PROVIDER_CONFIG_KEY,
                JComboBox.class
        );
        for (int index = 0; index < combo.getItemCount(); index++) {
            if (combo.getItemAt(index) instanceof InterfacePreferencesPanel.ProviderOption option
                    && providerId.equals(option.id())) {
                combo.setSelectedItem(option);
                return;
            }
        }
        throw new AssertionError("provider not found: " + providerId);
    }

    @SuppressWarnings("unchecked")
    private MemoryConfigFile installHost(Map<String, String> values) {
        return installHost(values, new DesktopUiHost.UiLocale("zh-CN", "简体中文", ""));
    }

    private MemoryConfigFile installHost(Map<String, String> values, DesktopUiHost.UiLocale locale) {
        return installHost(values, locale, null, new LinkedHashMap<>());
    }

    private MemoryConfigFile installHost(Map<String, String> values, DesktopUiHost.UiLocale locale,
                                         MemoryConfigFile plugin, Map<String, String> credentials) {
        return installHost(values, locale, plugin, credentials, List.of());
    }

    @SuppressWarnings("unchecked")
    private MemoryConfigFile installHost(Map<String, String> values, DesktopUiHost.UiLocale locale,
                                         MemoryConfigFile plugin, Map<String, String> credentials,
                                         List<DesktopUiPluginSnapshot> additionalSnapshots) {
        MemoryConfigFile config = new MemoryConfigFile(values);
        DesktopUiHost host = (DesktopUiHost) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{DesktopUiHost.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "applicationConfig" -> config;
                    case "workStorageProvider" -> Optional.ofNullable(java.net.URI.create((String) args[0]).getHost());
                    case "databaseSettings" -> Optional.ofNullable(databaseSettings);
                    case "workStorageMigration" -> Optional.ofNullable(storageMigration);
                    case "pluginConfig" -> plugin == null ? config : plugin;
                    case "coreConfigGroups" -> coreGroups;
                    case "coreConfigSections" -> coreSections;
                    case "coreConfigFields" -> coreFields;
                    case "visibleLocales" -> List.of(locale);
                    case "matchLocale" -> Optional.of(locale).filter(ignored ->
                            args != null && args.length > 0 && locale.tag().equalsIgnoreCase(String.valueOf(args[0])));
                    case "resolveLocale" -> new DesktopUiHost.UiLocaleResolution(locale, List.of(locale));
                    case "detectSystemLocale" -> Locale.SIMPLIFIED_CHINESE;
                    case "requireSafeConfigKey", "requireSafeConfigValue" -> args[0];
                    case "validatedConfigKeys" -> Set.copyOf((Collection<String>) args[0]);
                    case "validatedConfigValues" -> Map.copyOf((Map<String, String>) args[0]);
                    case "withCredentialLocks" -> {
                        if (requireConfigBeforeCredentialLock) assertThat(Thread.holdsLock(config)).isTrue();
                        ((DesktopUiHost.IoOperation) args[1]).run();
                        yield null;
                    }
                    case "message" -> "gui.config.group.work-storage".equals(args[0]) ? "Work storage" : args[0];
                    case "guiGet" -> DesktopUiHost.GuiResponse.unreachable();
                    case "guiPostJson" -> {
                        actionPayload.accept((Map<?, ?>) args[1]);
                        yield reloadResponse.get();
                    }
                    case "autoStartSupported", "autoStartEnabled", "launchedFromExecutable",
                         "currentVersionNightly", "supportsManagedFfmpegInstall" -> false;
                    case "defaultProxyPort", "minimumPasswordLength", "recommendedPasswordLength" -> 1;
                    case "applicationName", "applicationVersion", "projectUrl", "releasesUrl",
                         "defaultUpdateManifestUrl", "defaultNightlyUpdateManifestUrl", "guiToken",
                         "guiTokenHeader", "defaultProxyHost", "defaultMaintenanceTime" -> "test";
                    case "reservedPluginRepositoryIds" -> Set.of();
                    case "readCredentials" -> Map.copyOf(credentials);
                    case "snapshotCredentials" -> new DesktopUiHost.CredentialSnapshot(false, new byte[0]);
                    case "updateCredentials" -> {
                        ((Map<String, String>) args[1]).forEach((key, value) -> {
                            if (value.isBlank()) credentials.remove(key); else credentials.put(key, value);
                        });
                        yield null;
                    }
                    case "toString" -> "TestDesktopUiHost";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultValue(method.getReturnType());
                });
        DesktopUiPluginSnapshot swing = new DesktopUiPluginSnapshot(
                "gui-swing", true, "gui-swing", 1L, true,
                null, "", List.of(), List.of(), List.of(), List.of(), List.of());
        DesktopUiPluginSnapshot compose = new DesktopUiPluginSnapshot(
                "gui-compose", true, "gui-compose", 1L, true,
                null, "", List.of(), List.of(), List.of(), List.of(), List.of());
        List<DesktopUiPluginSnapshot> snapshots = java.util.stream.Stream.concat(
                java.util.stream.Stream.of(swing, compose), additionalSnapshots.stream()).toList();
        SwingHost.install(new DesktopUiContext(
                false, 6999, ".", tempDir.resolve("config.yaml"), "gui-swing", host,
                snapshots, () -> snapshots, text -> text.fallback(), () -> "system"));
        return config;
    }

    private static <T extends JComponent> T preferenceControl(
            Container root, String preferenceKey, Class<T> type) {
        for (Component component : root.getComponents()) {
            if (type.isInstance(component)
                    && preferenceKey.equals(((JComponent) component).getClientProperty(
                    InterfacePreferencesPanel.PREFERENCE_KEY_PROPERTY))) {
                return type.cast(component);
            }
            if (component instanceof Container child) {
                try {
                    return preferenceControl(child, preferenceKey, type);
                } catch (AssertionError ignored) {
                    // Continue with the next sibling.
                }
            }
        }
        throw new AssertionError("preference control not found: " + preferenceKey);
    }

    private static Object defaultValue(Class<?> type) {
        if (type == Optional.class) return Optional.empty();
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0F;
        if (type == double.class) return 0D;
        return null;
    }

    private static javax.swing.JTextField findAddressInput(Container root, String currentValue) {
        for (Component child : root.getComponents()) {
            if (child instanceof javax.swing.JTextField input && currentValue.equals(input.getText())) return input;
            if (child instanceof Container nested) {
                var match = findAddressInput(nested, currentValue);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static JComboBox<?> fixturePreset(Container root) {
        for (Component child : root.getComponents()) {
            if (child instanceof JComboBox<?> combo && combo.getItemCount() == 4
                    && combo.getItemAt(0) instanceof top.sywyar.pixivdownload.gui.config.GuiConfigPresetSpec) return combo;
            if (child instanceof Container nested) {
                var match = fixturePreset(nested);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static JButton findButton(Container root, String text) {
        for (Component component : root.getComponents()) {
            if (component instanceof JButton button && text.equals(button.getText())) {
                return button;
            }
            if (component instanceof Container child) {
                JButton found = findButtonOrNull(child, text);
                if (found != null) return found;
            }
        }
        throw new AssertionError("button not found: " + text);
    }

    private static JButton findButtonOrNull(Container root, String text) {
        for (Component component : root.getComponents()) {
            if (component instanceof JButton button && text.equals(button.getText())) return button;
            if (component instanceof Container child) {
                JButton found = findButtonOrNull(child, text);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static final class MemoryConfigFile implements DesktopUiHost.ConfigFile {
        private final Map<String, String> values = new LinkedHashMap<>();
        private int writes;
        private boolean writesOnEdt;

        private MemoryConfigFile(Map<String, String> values) {
            this.values.putAll(values);
        }

        @Override
        public Map<String, String> readAll(Collection<String> keys) {
            Map<String, String> result = new LinkedHashMap<>();
            keys.forEach(key -> {
                if (values.containsKey(key)) result.put(key, values.get(key));
            });
            return result;
        }

        @Override public void writeAll(Map<String, String> updates) {
            writes++;
            writesOnEdt |= SwingUtilities.isEventDispatchThread();
            values.putAll(updates);
        }
        @Override public void removeAll(Collection<String> keys) { keys.forEach(values::remove); }
        @Override public DesktopUiHost.ConfigSnapshot snapshot() {
            return new DesktopUiHost.ConfigSnapshot(true, List.of());
        }
        @Override public void restore(DesktopUiHost.ConfigSnapshot snapshot) { }
    }
}
