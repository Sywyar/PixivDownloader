package top.sywyar.pixivdownload.guicompose.model;

import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiHost;

import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigEffect;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldType;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigGroupContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigGroups;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionLayout;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.Alignment;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.ButtonStyle;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.ChoiceStyle;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.ContainerLayout;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.SelectionMode;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.TextStyle;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.TextToken;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.ToggleStyle;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

import static top.sywyar.pixivdownload.guicompose.model.DesktopUiNodes.*;
import static top.sywyar.pixivdownload.guicompose.model.DesktopConfigurationController.*;
import static top.sywyar.pixivdownload.guicompose.model.DesktopConfigurationFieldView.*;

/**
 * 配置页节点树与交互绑定构建。
 */
final class DesktopConfigurationView {
    private final DesktopConfigurationController model;
    private final ComposeDesktopUiModel owner;
    private final DesktopUiHost host;
    private final Map<String, String> formValues;
    private final DesktopRepositorySettingsController repositories;
    private final Map<FieldKey, String> values;
    final DesktopConfigurationFieldView fields;
    private final Map<String, String> groupCategories = new LinkedHashMap<>();

    private Set<String> lastIdleGroups;
    private String groupToLocate;

    DesktopConfigurationView(DesktopConfigurationController model) {
        this.model = model;
        this.owner = model.owner;
        this.host = model.host;
        this.formValues = model.formValues;
        this.repositories = model.repositories;
        this.values = model.values;
        this.fields = new DesktopConfigurationFieldView(model);
    }

    DesktopUiNode controlCenterPage(
            Map<String, Consumer<List<String>>> nextSelections,
            Map<String, Runnable> nextActions
    ) {
        Map<String, ConfigField> nextBindings = new LinkedHashMap<>();
        DesktopUiNode result = controlCenterConfigPage(
                nextBindings,
                nextSelections,
                nextActions
        );
        model.fieldBindings = Map.copyOf(nextBindings);
        return result;
    }

    private DesktopUiNode controlCenterConfigPage(
            Map<String, ConfigField> nextBindings,
            Map<String, Consumer<List<String>>> nextSelections,
            Map<String, Runnable> nextActions
    ) {
        groupCategories.clear();
        List<DesktopUiNode.Tab> tabs = configTabs(
                nextBindings,
                nextSelections,
                nextActions
        );
        if (!owner.busy()) lastIdleGroups = Set.copyOf(groupCategories.keySet());
        if (groupToLocate != null) {
            String category = groupCategories.get(groupToLocate);
            if (category != null) formValues.put("settings.category", category);
            groupToLocate = null;
        }
        String selectedId = formValues.getOrDefault(
                "settings.category",
                tabs.get(0).id()
        );
        DesktopUiNode.Tab selected = tabs.stream().filter(tab -> tab.id().equals(selectedId)).findFirst().orElse(
                tabs.get(0));
        DesktopUiNode.Choice categories = new DesktopUiNode.Choice(
                "settings.categories", "settings.category", key("desktop.ui.settings.categories.title"), null,
                ChoiceStyle.LIST, SelectionMode.SINGLE,
                tabs.stream().map(tab -> new DesktopUiNode.Option(tab.id(), tab.title(), true)).toList(),
                List.of(selected.id()), true);
        List<DesktopUiNode.SettingLocation> locations = locations(tabs, nextActions);
        return new DesktopUiNode.SettingsWorkspace(
                "settings.workspace", categories, tabs, locations, model.pendingChanges(),
                configFooterNodes(nextActions), formValues.getOrDefault("settings.located", ""),
                model.invalidRow, model.credentialRevision, model.locationRevision);
    }

    private List<DesktopUiNode.Tab> configTabs(
            Map<String, ConfigField> nextBindings,
            Map<String, Consumer<List<String>>> nextSelections,
            Map<String, Runnable> nextActions
    ) {
        Map<String, GuiConfigGroupContribution> groups = new LinkedHashMap<>();
        for (ConfigField field : model.configFields) {
            if (field.group() != null) groups.putIfAbsent(
                    field.group().groupId(),
                    field.group()
            );
        }
        for (ConfigSection section : model.configSections)
            groups.putIfAbsent(section.group().groupId(), section.group());

        Set<FieldKey> claimed = model.configSections.stream().flatMap(section -> section.layouts().stream()).map(
                ConfigLayout::field).collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        Set<String> visibleGroups = new LinkedHashSet<>();
        model.configFields.stream().filter(field -> field.spec().contributesGroupVisibility()).map(
                field -> field.spec().groupId()).forEach(visibleGroups::add);
        model.configSections.stream().filter(ConfigSection::contributesGroupVisibility).map(section -> section.group().groupId()).forEach(
                visibleGroups::add);
        Set<FieldKey> locked = fields.lockedFields();
        Set<FieldKey> rendered = new LinkedHashSet<>();
        List<GuiConfigGroupContribution> orderedGroups = groups.values().stream().filter(GuiConfigGroupContribution::visibleInTabs).filter(group -> !"interface".equals(
                group.groupId())).filter(group -> visibleGroups.contains(group.groupId())).sorted(
                Comparator.comparingInt(GuiConfigGroupContribution::order).thenComparing(
                        GuiConfigGroupContribution::groupId)).toList();

        List<DesktopUiNode.Tab> tabs = new ArrayList<>();
        tabs.add(new DesktopUiNode.Tab(
                "interface",
                key("gui.config.category.interface"),
                fields.interfaceSettings()
        ));
        addConfigCategory(tabs, GuiConfigGroups.WORK_STORAGE, "gui.config.group.work-storage",
                orderedGroups, Set.of(GuiConfigGroups.WORK_STORAGE), claimed, rendered, locked,
                nextBindings, nextSelections, nextActions);
        addConfigCategory(
                tabs,
                "download",
                "gui.config.group.download",
                orderedGroups,
                Set.of(GuiConfigGroups.DOWNLOAD),
                claimed,
                rendered,
                locked,
                nextBindings,
                nextSelections,
                nextActions
        );
        addConfigCategory(
                tabs,
                "runtime-network",
                "gui.config.category.runtime-network",
                orderedGroups,
                Set.of(
                        GuiConfigGroups.SERVER,
                        GuiConfigGroups.DATABASE,
                        GuiConfigGroups.PROXY,
                        GuiConfigGroups.HTTPS,
                        GuiConfigGroups.UPDATE
                ),
                claimed,
                rendered,
                locked,
                nextBindings,
                nextSelections,
                nextActions
        );
        addConfigCategory(
                tabs,
                "access-control",
                "gui.config.category.access-control",
                orderedGroups,
                Set.of(GuiConfigGroups.GUEST_INVITE, GuiConfigGroups.SECURITY),
                claimed,
                rendered,
                locked,
                nextBindings,
                nextSelections,
                nextActions
        );
        addConfigCategory(
                tabs,
                "automation-maintenance",
                "gui.config.category.automation-maintenance",
                orderedGroups,
                Set.of(GuiConfigGroups.SCHEDULE, GuiConfigGroups.MAINTENANCE),
                claimed,
                rendered,
                locked,
                nextBindings,
                nextSelections,
                nextActions
        );
        Set<String> remaining = orderedGroups.stream().map(GuiConfigGroupContribution::groupId).filter(
                id -> !renderedGroup(id)).collect(java.util.stream.Collectors.toCollection(
                LinkedHashSet::new));
        remaining.add(GuiConfigGroups.PLUGINS);
        addPluginConfigCategory(
                tabs,
                orderedGroups,
                remaining,
                claimed,
                rendered,
                locked,
                nextBindings,
                nextSelections,
                nextActions
        );
        return List.copyOf(tabs);
    }

    private boolean keepsGroupVisible(DesktopUiNode node) {
        return switch (node) {
            case DesktopUiNode.Button button -> button.enabled();
            case DesktopUiNode.Link link -> link.enabled();
            case DesktopUiNode.Toggle toggle -> toggle.enabled();
            case DesktopUiNode.TextInput input -> input.enabled();
            case DesktopUiNode.NumberInput number -> number.enabled();
            case DesktopUiNode.Choice choice -> choice.enabled() && choice.options().stream()
                    .anyMatch(option -> option.enabled() && (choice.selectionMode() == SelectionMode.MULTIPLE
                            || !choice.selectedIds().contains(option.id())));
            case DesktopUiNode.Table table -> table.enabled() && !table.rows().isEmpty();
            case DesktopUiNode.Tree tree -> tree.enabled() && !tree.items().isEmpty();
            case DesktopUiNode.Text text -> text.style() == TextStyle.WARNING || text.style() == TextStyle.ERROR;
            case DesktopUiNode.Surface surface -> surface.actionId() != null || surface.style() == DesktopUiNode.SurfaceStyle.WARNING
                    || surface.style() == DesktopUiNode.SurfaceStyle.ERROR || keepsGroupVisible(surface.content());
            case DesktopUiNode.Form form -> form.rows().stream().anyMatch(row -> row.id().equals(model.invalidRow)
                    || keepsGroupVisible(row.content()) || row.trailing() != null && keepsGroupVisible(row.trailing()));
            case DesktopUiNode.Icon icon -> switch (icon.tone()) {
                case WARNING, ERROR -> true;
                default -> false;
            };
            case DesktopUiNode.Progress ignored -> true;
            default -> node.childNodes().stream().anyMatch(this::keepsGroupVisible);
        };
    }

    private List<DesktopUiNode> configFooterNodes(Map<String, Runnable> nextActions) {
        List<DesktopUiNode> bottom = new ArrayList<>();
        int pendingChanges = model.pendingConfigurationChangeCount();
        List<DesktopUiNode> actions = new ArrayList<>();
        nextActions.put("config.save", model::saveConfiguration);
        actions.add(new DesktopUiNode.Button("config.save", "config.save", key(model.databaseChanged()
                ? "gui.config.database.migrate" : "gui.button.save"), null,
                ButtonStyle.PRIMARY, !owner.busy() && pendingChanges > 0));
        if (pendingChanges > 0) {
            actions.add(new DesktopUiNode.Text("settings.unsaved-count",
                    appToken("gui.config.notice.unsaved-count", pendingChanges), TextStyle.BODY, true, false));
            nextActions.put("config.reload", model::reloadConfiguration);
            actions.add(new DesktopUiNode.Button("config.discard", "config.reload",
                    composeToken("gui.compose.settings.discard"), null, ButtonStyle.NORMAL, !owner.busy()));
            actions.add(effectNode("settings.impact", model.pendingConfigurationEffect()));
        }
        bottom.add(new DesktopUiNode.Separator("settings.save.separator", DesktopUiNode.Axis.HORIZONTAL));
        actions.addAll(model.transfer.buttons(nextActions));
        actions.add(new DesktopUiNode.Group("config.maintenance", composeToken("gui.compose.settings.maintenance"),
                row("config.maintenance.actions",
                        button("config.open", "config.open", "gui.button.open-config", !owner.busy(), nextActions, model::openConfigFile),
                        button("config.reset", "config.reset", "gui.button.reset-defaults", !owner.busy(), nextActions, model::requestConfigurationReset),
                        button("config.reload", "config.reload", "desktop.ui.action.reload", !owner.busy(), nextActions, model::reloadConfiguration)), true));
        bottom.add(new DesktopUiNode.Container("config.actions", ContainerLayout.FLOW, 1, 12, Alignment.START, actions));
        if (model.configNoticeToken != null) {
            bottom.add(new DesktopUiNode.Text(
                    "config.notice.plugin",
                    model.configNoticeToken,
                    model.configNoticeStyle,
                    true,
                    true
            ));
        } else if (!model.configNotice.isBlank()) {
            bottom.add(new DesktopUiNode.Text("config.notice", DesktopUiNode.TextToken.raw(model.configNotice),
                    model.configNoticeStyle, true, true));
        }
        return List.copyOf(bottom);
    }

    private static boolean renderedGroup(String id) {
        return Set.of(
                GuiConfigGroups.WORK_STORAGE, GuiConfigGroups.DOWNLOAD,
                GuiConfigGroups.SERVER,
                GuiConfigGroups.DATABASE,
                GuiConfigGroups.PROXY,
                GuiConfigGroups.HTTPS,
                GuiConfigGroups.UPDATE,
                GuiConfigGroups.GUEST_INVITE,
                GuiConfigGroups.SECURITY,
                GuiConfigGroups.SCHEDULE,
                GuiConfigGroups.MAINTENANCE
        ).contains(id);
    }

    private void addConfigCategory(
            List<DesktopUiNode.Tab> tabs,
            String id,
            String label,
            List<GuiConfigGroupContribution> groups,
            Set<String> groupIds,
            Set<FieldKey> claimed,
            Set<FieldKey> rendered,
            Set<FieldKey> locked,
            Map<String, ConfigField> nextBindings,
            Map<String, Consumer<List<String>>> nextSelections,
            Map<String, Runnable> nextActions
    ) {
        List<DesktopUiNode> content = new ArrayList<>();
        for (GuiConfigGroupContribution group : groups) {
            if (!groupIds.contains(group.groupId())) continue;
            List<DesktopUiNode> nodes = configGroupNodes(
                    group,
                    claimed,
                    rendered,
                    locked,
                    nextBindings,
                    nextSelections,
                    nextActions
            );
            if (nodes.isEmpty()) continue;
            groupCategories.put(group.groupId(), id);
            content.add(new DesktopUiNode.Group(
                    "config.category." + id + "." + safeId(group.groupId()),
                    token(group.i18nNamespace(), group.labelKey(), group.groupId()),
                    new DesktopUiNode.Container(
                            "config.category." + id + "." + safeId(group.groupId()) + ".content",
                            ContainerLayout.COLUMN,
                            1,
                            0,
                            Alignment.STRETCH,
                            nodes
                    )
            ));
        }
        if (id.equals("access-control")) {
            content.add(new DesktopUiNode.Button("config.program-keys", "security.program-keys",
                    DesktopProgramKeysController.label("keys.title"), DesktopProgramKeysController.label("keys.description"),
                    ButtonStyle.NORMAL, !owner.busy()));
        }
        if (content.size() == 1 && content.get(0) instanceof DesktopUiNode.Group group
                && group.title().namespace() == null && group.title().key().equals(label)) {
            content.set(0, group.content());
        }
        if (!content.isEmpty()) tabs.add(new DesktopUiNode.Tab(
                id,
                key(label),
                scroll(
                        "config.category." + id + ".scroll",
                        new DesktopUiNode.Surface(
                                "config.category." + id + ".padding",
                                DesktopUiNode.SurfaceStyle.PLAIN,
                                DesktopUiNode.Insets.all(8),
                                true,
                                column("config.category." + id + ".content", content)
                        )
                )
        ));
    }

    private DesktopUiNode.Tab configGroupTab(
            GuiConfigGroupContribution group,
            List<DesktopUiNode> nodes
    ) {
        String id = "config." + safeId(group.groupId());
        groupCategories.put(group.groupId(), id);
        return new DesktopUiNode.Tab(
                id,
                token(group.i18nNamespace(), group.labelKey(), group.groupId()),
                configGroupContent(id, nodes)
        );
    }

    private void addPluginConfigCategory(
            List<DesktopUiNode.Tab> tabs,
            List<GuiConfigGroupContribution> groups,
            Set<String> groupIds,
            Set<FieldKey> claimed,
            Set<FieldKey> rendered,
            Set<FieldKey> locked,
            Map<String, ConfigField> nextBindings,
            Map<String, Consumer<List<String>>> nextSelections,
            Map<String, Runnable> nextActions
    ) {
        List<DesktopUiNode.Tab> scopes = new ArrayList<>();
        List<DesktopUiNode.Tab> pluginTabs = new ArrayList<>();
        for (GuiConfigGroupContribution group : groups) {
            if (!groupIds.contains(group.groupId())) continue;
            List<DesktopUiNode> nodes = configGroupNodes(
                    group,
                    claimed,
                    rendered,
                    locked,
                    nextBindings,
                    nextSelections,
                    nextActions
            );
            if (nodes.isEmpty()) continue;
            if (GuiConfigGroups.PLUGINS.equals(group.groupId())) {
                groupCategories.put(group.groupId(), "plugin-market-settings");
                scopes.add(new DesktopUiNode.Tab(
                        "plugin-market-settings",
                        key("gui.config.scope.plugin-market-settings"),
                        configGroupContent("config.category.plugins.market", nodes)
                ));
            } else {
                pluginTabs.add(configGroupTab(group, nodes));
            }
        }
        tabs.addAll(scopes);
        tabs.addAll(pluginTabs);
    }

    private List<DesktopUiNode.SettingLocation> locations(
            List<DesktopUiNode.Tab> tabs,
            Map<String, Runnable> actions
    ) {
        Map<String, DesktopUiNode.SettingLocation> result = new LinkedHashMap<>();
        for (DesktopUiNode.Tab tab : tabs) collectLocations(tab.content(), tab.id(), List.of(), result, actions);
        Map<FieldKey, List<TextToken>> sectionTerms = new LinkedHashMap<>();
        for (ConfigSection section : model.configSections) {
            for (ConfigLayout layout : section.layouts()) {
                var terms = sectionTerms.computeIfAbsent(layout.field(), ignored -> new ArrayList<>());
                if (section.title() != null) terms.add(section.title().token());
                if (section.help() != null) terms.add(section.help().token());
                if (layout.cardLabel() != null) terms.add(layout.cardLabel().token());
            }
        }
        for (ConfigField field : model.configFields) {
            String category = groupCategories.get(field.spec().groupId());
            if (category == null || !model.visible(field)) continue;
            String row = bindingId(field.key()) + ".row";
            addLocation(result, actions, row, category,
                    token(field.namespace(), field.spec().labelKey(), field.spec().key()),
                    optionalToken(field.namespace(), field.spec().helpKey()),
                    sectionTerms.getOrDefault(field.key(), List.of()), () -> locateField(field));
        }
        return List.copyOf(result.values());
    }

    private void collectLocations(
            DesktopUiNode node,
            String category,
            List<TextToken> context,
            Map<String, DesktopUiNode.SettingLocation> result,
            Map<String, Runnable> actions
    ) {
        List<TextToken> terms;
        if (node instanceof DesktopUiNode.Group group) {
            terms = new ArrayList<>(context);
            terms.add(group.title());
        } else terms = context;
        if (node instanceof DesktopUiNode.Form form) {
            for (DesktopUiNode.FormRow row : form.rows()) {
                addLocation(result, actions, row.id(), category, row.label(), row.help(), terms, () -> {
                    formValues.put("settings.category", category);
                    model.locateRow(row.id());
                });
            }
        }
        node.childNodes().forEach(child -> collectLocations(child, category, terms, result, actions));
    }

    private void addLocation(
            Map<String, DesktopUiNode.SettingLocation> result,
            Map<String, Runnable> actions,
            String row,
            String category,
            TextToken label,
            TextToken help,
            List<TextToken> searchTerms,
            Runnable locate
    ) {
        String id = row + ".locate";
        actions.put(id, () -> { locate.run(); owner.rebuild(); });
        Set<TextToken> terms = new LinkedHashSet<>(searchTerms);
        var rendered = result.get(row);
        if (rendered != null) {
            terms.add(rendered.label());
            if (rendered.help() != null) terms.add(rendered.help());
            terms.addAll(rendered.searchTerms());
        }
        terms.remove(label);
        terms.remove(help);
        result.put(row, new DesktopUiNode.SettingLocation(row, category, label, help,
                new DesktopUiNode.Button(id, id, label, null, ButtonStyle.NORMAL, true), List.copyOf(terms)));
    }

    void locateField(ConfigField field) {
        groupToLocate = field.spec().groupId();
        for (ConfigSection section : model.configSections) {
            if (section.layout() == GuiConfigSectionLayout.DIRECTORY_TEMPLATES
                    && section.layouts().stream().skip(1).anyMatch(layout -> layout.field().equals(field.key()))) {
                model.directoryRows.add(field.key());
            }
            if (section.layout() != GuiConfigSectionLayout.CARD_SWITCHER) continue;
            section.layouts().stream().filter(layout -> layout.field().equals(field.key()))
                    .filter(layout -> layout.cardId() != null).findFirst().ifPresent(layout ->
                            formValues.put("config.section." + safeId(section.id()) + ".card.selection", layout.cardId()));
        }
        model.locateRow(bindingId(field.key()) + ".row");
    }

    private static TextToken composeToken(String key) {
        return new TextToken("gui-compose", key, "", List.of());
    }

    private static DesktopUiNode configGroupContent(
            String id,
            List<DesktopUiNode> nodes
    ) {
        return scroll(
                id + ".scroll",
                new DesktopUiNode.Surface(
                        id + ".padding",
                        DesktopUiNode.SurfaceStyle.PLAIN,
                        DesktopUiNode.Insets.all(8),
                        true,
                        new DesktopUiNode.Container(
                                id + ".content",
                                ContainerLayout.COLUMN,
                                1,
                                0,
                                Alignment.STRETCH,
                                nodes
                        )
                )
        );
    }

    private List<DesktopUiNode> configGroupNodes(
            GuiConfigGroupContribution group,
            Set<FieldKey> claimed,
            Set<FieldKey> rendered,
            Set<FieldKey> locked,
            Map<String, ConfigField> nextBindings,
            Map<String, Consumer<List<String>>> nextSelections,
            Map<String, Runnable> nextActions
    ) {
        List<DesktopUiNode> nodes = new ArrayList<>();
        model.configSections.stream().filter(section -> group.groupId().equals(section.group().groupId()))
                .filter(section -> model.selectedProvider(group.groupId(), section.owner())).sorted(
                Comparator.comparingInt(ConfigSection::order).thenComparing(ConfigSection::id)).map(
                section -> configSectionNode(
                        section,
                        rendered,
                        locked,
                        nextBindings,
                        nextSelections,
                        nextActions
                )).forEach(nodes::add);
        model.configFields.stream().filter(field -> group.groupId().equals(field.spec().groupId())).filter(
                field -> !claimed.contains(field.key())).filter(model::visible).sorted(Comparator.comparingInt(
                field -> field.spec().order())).filter(field -> rendered.add(field.key())).map(field -> fields.configFieldNode(
                        field,
                        locked,
                        nextBindings,
                        nextSelections,
                        nextActions
                )).forEach(nodes::add);
        if (GuiConfigGroups.SERVER.equals(group.groupId())) {
            String binding = "config.autostart";
            String helpKey = model.autoStartSupported ? "gui.config.field.autostart.help" : "gui.config.field.autostart.unsupported.help";
            nextSelections.put(
                    binding,
                    values -> model.updateAutoStart(Boolean.parseBoolean(first(values)))
            );
            nodes.add(new DesktopUiNode.Form(
                    "config.autostart.form",
                    DesktopUiNode.FormStyle.RESPONSIVE,
                    key("gui.punctuation.colon"),
                    List.of(new DesktopUiNode.FormRow(
                            "config.autostart.row",
                            key("gui.config.field.autostart.label"),
                            key(helpKey),
                            new DesktopUiNode.Toggle(
                                    "config.autostart.input",
                                    binding,
                                    key("gui.config.field.autostart.label"),
                                    key(helpKey),
                                    ToggleStyle.CHECKBOX,
                                    model.autoStartEnabled,
                                    model.autoStartSupported && !owner.busy()
                            ),
                            null
                    ))
            ));
        }
        if (GuiConfigGroups.PLUGINS.equals(group.groupId())) {
            nodes.add(repositories.section(nextActions));
        }
        if (GuiConfigGroups.WORK_STORAGE.equals(group.groupId())) {
            nodes.addAll(model.storageMigration.nodes(nextActions));
        }
        if (GuiConfigGroups.DATABASE.equals(group.groupId())) {
            nodes.addAll(model.database.nodes(nextActions));
        }
        boolean keepWhileBusy = owner.busy() && (lastIdleGroups == null || lastIdleGroups.contains(group.groupId()));
        return keepWhileBusy || nodes.stream().anyMatch(this::keepsGroupVisible) ? nodes : List.of();
    }

    private DesktopUiNode configSectionNode(
            ConfigSection section,
            Set<FieldKey> rendered,
            Set<FieldKey> locked,
            Map<String, ConfigField> nextBindings,
            Map<String, Consumer<List<String>>> nextSelections,
            Map<String, Runnable> nextActions
    ) {
        String base = "config.section." + safeId(section.id());
        List<DesktopUiNode> nodes = new ArrayList<>();
        if (section.layout() != GuiConfigSectionLayout.CARD_SWITCHER) {
            nodes.addAll(configNoticeNodes(base, section.notices(), null));
        }
        if (section.layout() == GuiConfigSectionLayout.DIRECTORY_TEMPLATES
                && section.actions().isEmpty() && section.presets().isEmpty()
                && section.layouts().stream().allMatch(layout -> fields.field(layout.field()) != null
                    && fields.field(layout.field()).spec().type() == GuiConfigFieldType.DIRECTORY_TEMPLATE)) {
            var templates = new DesktopDirectoryTemplatesView(model, fields).build(
                    section,
                    rendered,
                    locked,
                    nextBindings,
                    nextSelections,
                    nextActions
            );
            if (nodes.isEmpty()) return templates;
            nodes.add(templates);
            return column(base + ".with-notices", nodes);
        }
        if (section.title() != null) {
            nodes.add(new DesktopUiNode.Text(
                    base + ".title",
                    section.title().token(),
                    TextStyle.HEADING,
                    true,
                    true
            ));
        }
        if (section.help() != null) {
            nodes.add(new DesktopUiNode.Text(
                    base + ".help",
                    section.help().token(),
                    TextStyle.BODY,
                    true,
                    true
            ));
        }
        if (section.layout() == GuiConfigSectionLayout.CARD_SWITCHER) {
            Map<String, List<ConfigLayout>> cards = new LinkedHashMap<>();
            section.layouts().stream().filter(layout -> layout.cardId() != null).forEach(layout -> cards.computeIfAbsent(
                    layout.cardId(),
                    ignored -> new ArrayList<>()
            ).add(layout));
            if (!cards.isEmpty()) {
                nodes.addAll(presetNodes(
                        base,
                        section,
                        section.presets().stream().filter(preset -> preset.cardId() == null).toList(),
                        nextSelections
                ));
                String binding = base + ".card.selection";
                String selectedCard = formValues.getOrDefault(binding, cards.keySet().iterator().next());
                if (!cards.containsKey(selectedCard))
                    selectedCard = cards.keySet().iterator().next();
                List<DesktopUiNode.Option> options = new ArrayList<>();
                for (Map.Entry<String, List<ConfigLayout>> entry : cards.entrySet()) {
                    String cardId = entry.getKey();
                    LocalizedText label = entry.getValue().stream().map(ConfigLayout::cardLabel).filter(
                            Objects::nonNull).findFirst().orElse(LocalizedText.raw(cardId));
                    options.add(new DesktopUiNode.Option(cardId, label.token(), true));
                }
                nextSelections.put(
                        binding,
                        values -> {
                            String value = first(values);
                            if (cards.containsKey(value)) {
                                formValues.put(binding, value);
                                owner.rebuild();
                            }
                        }
                );
                TextToken layoutLabel = section.layoutLabel() == null ? key(
                        "gui.config.section.card.label") : section.layoutLabel().token();
                TextToken layoutHelp = section.layoutHelp() == null ? key(
                        "gui.config.section.card.help") : section.layoutHelp().token();
                nodes.add(new DesktopUiNode.Form(
                        base + ".card.selector.form",
                        DesktopUiNode.FormStyle.RESPONSIVE,
                        key("gui.punctuation.colon"),
                        List.of(new DesktopUiNode.FormRow(
                                base + ".card.selector.row",
                                layoutLabel,
                                layoutHelp,
                                new DesktopUiNode.Choice(
                                        base + ".card.selector",
                                        binding,
                                        layoutLabel,
                                        layoutHelp,
                                        ChoiceStyle.COMBO_BOX,
                                        SelectionMode.SINGLE,
                                        options,
                                        List.of(selectedCard),
                                        !owner.busy()
                                ),
                                null
                        ))
                ));
                nodes.addAll(configNoticeNodes(base, section.notices(), selectedCard));
                nodes.addAll(sectionContent(
                        section,
                        selectedCard,
                        cards.get(selectedCard),
                        rendered,
                        locked,
                        nextBindings,
                        nextSelections,
                        nextActions
                ));
                appendActionNodes(
                        nodes,
                        base,
                        section.actions().stream().filter(action -> action.cardId() == null).toList(),
                        nextSelections,
                        nextActions
                );
            } else {
                nodes.addAll(configNoticeNodes(base, section.notices(), null));
                nodes.addAll(sectionContent(
                        section,
                        null,
                        section.layouts(),
                        rendered,
                        locked,
                        nextBindings,
                        nextSelections,
                        nextActions
                ));
            }
        } else if (section.layout() == GuiConfigSectionLayout.COMPACT_GRID) {
            nodes.addAll(presetNodes(
                    base,
                    section,
                    section.presets().stream().filter(preset -> preset.cardId() == null).toList(),
                    nextSelections
            ));
            List<DesktopUiNode> compact = new ArrayList<>();
            List<DesktopUiNode> normal = new ArrayList<>();
            List<GuiConfigEffect> compactEffects = new ArrayList<>();
            for (ConfigLayout layout : section.layouts()) {
                ConfigField field = fields.field(layout.field());
                if (field == null || !model.visible(field) || !rendered.add(field.key())) continue;
                if (field.spec().type() == GuiConfigFieldType.BOOL) {
                    String binding = bindingId(field.key());
                    nextBindings.put(binding, field);
                    compact.add(new DesktopUiNode.Toggle(
                            binding + ".input",
                            binding,
                            token(field.namespace(), field.spec().labelKey(), field.spec().key()),
                            optionalToken(field.namespace(), field.spec().helpKey()),
                            ToggleStyle.CHECKBOX,
                            Boolean.parseBoolean(values.getOrDefault(
                                    field.key(),
                                    field.spec().defaultValue()
                            )),
                            !owner.busy() && model.enabled(field) && !locked.contains(field.key())
                    ));
                    compactEffects.add(field.spec().effect());
                } else {
                    normal.add(fields.configFieldNode(
                            field,
                            locked,
                            nextBindings,
                            nextSelections,
                            nextActions
                    ));
                }
            }
            if (!compact.isEmpty()) {
                TextToken layoutLabel = section.layoutLabel() == null ? key(
                        "gui.config.section.compact.label") : section.layoutLabel().token();
                TextToken layoutHelp = section.layoutHelp() == null ? key(
                        "gui.config.section.compact.help") : section.layoutHelp().token();
                nodes.add(new DesktopUiNode.Form(
                        base + ".grid.form",
                        DesktopUiNode.FormStyle.RESPONSIVE,
                        key("gui.punctuation.colon"),
                        List.of(new DesktopUiNode.FormRow(
                                base + ".grid.row",
                                layoutLabel,
                                layoutHelp,
                                new DesktopUiNode.Container(
                                        base + ".grid",
                                        ContainerLayout.GRID,
                                        2,
                                        8,
                                        Alignment.START,
                                        compact
                                ),
                                effectNode(base + ".grid", strongestEffect(compactEffects))
                        ))
                ));
            }
            nodes.addAll(normal);
            appendActionNodes(
                    nodes,
                    base,
                    section.actions().stream().filter(action -> action.cardId() == null).toList(),
                    nextSelections,
                    nextActions
            );
        } else {
            nodes.addAll(sectionContent(
                    section,
                    null,
                    section.layouts(),
                    rendered,
                    locked,
                    nextBindings,
                    nextSelections,
                    nextActions
            ));
        }
        return column(base, nodes);
    }

    private static List<DesktopUiNode> configNoticeNodes(
            String base,
            List<ConfigNotice> notices,
            String selectedCard
    ) {
        return notices.stream().filter(notice -> notice.cardIds().isEmpty() || notice.cardIds().contains(
                selectedCard)).map(notice -> (DesktopUiNode) new DesktopUiNode.Text(
                        base + ".notice." + safeId(notice.id()),
                        notice.text().token(),
                        switch (notice.style()) {
                            case HINT -> TextStyle.CAPTION;
                            case WARNING -> TextStyle.WARNING;
                            case ERROR -> TextStyle.ERROR;
                        },
                        true,
                        true
                )).toList();
    }

    private static GuiConfigEffect strongestEffect(List<GuiConfigEffect> effects) {
        if (effects.contains(GuiConfigEffect.PROCESS_RESTART))
            return GuiConfigEffect.PROCESS_RESTART;
        if (effects.contains(GuiConfigEffect.BACKEND_RESTART))
            return GuiConfigEffect.BACKEND_RESTART;
        return GuiConfigEffect.HOT_RELOAD;
    }

    private List<DesktopUiNode> sectionContent(
            ConfigSection section,
            String cardId,
            List<ConfigLayout> layouts,
            Set<FieldKey> rendered,
            Set<FieldKey> locked,
            Map<String, ConfigField> nextBindings,
            Map<String, Consumer<List<String>>> nextSelections,
            Map<String, Runnable> nextActions
    ) {
        String base = "config.section." + safeId(section.id()) + (cardId == null ? "" : ".card." + safeId(
                cardId));
        List<DesktopUiNode> nodes = new ArrayList<>();
        List<ConfigPreset> presets = section.presets().stream().filter(preset -> Objects.equals(
                cardId,
                preset.cardId()
        )).toList();
        nodes.addAll(presetNodes(
                base,
                section,
                presets,
                nextSelections
        ));
        for (ConfigLayout layout : layouts) {
            ConfigField field = fields.field(layout.field());
            if (field != null && model.visible(field) && rendered.add(field.key())) {
                nodes.add(fields.configFieldNode(
                        field,
                        locked,
                        nextBindings,
                        nextSelections,
                        nextActions
                ));
            }
        }
        List<ConfigAction> actions = section.actions().stream().filter(action -> Objects.equals(
                cardId,
                action.cardId()
        )).toList();
        appendActionNodes(nodes, base, actions, nextSelections, nextActions);
        return nodes;
    }

    private List<DesktopUiNode> presetNodes(
            String base,
            ConfigSection section,
            List<ConfigPreset> presets,
            Map<String, Consumer<List<String>>> nextSelections
    ) {
        if (presets.isEmpty()) return List.of();
        String binding = base + ".preset";
        ConfigPreset selected = fields.selectedPreset(section, presets);
        List<DesktopUiNode.Option> options = presets.stream().map(preset -> new DesktopUiNode.Option(
                presetOptionId(preset),
                preset.label().token(),
                true
        )).toList();
        nextSelections.put(
                binding,
                values -> presets.stream().filter(preset -> presetOptionId(preset).equals(first(
                        values))).findFirst().ifPresent(preset -> model.applyPreset(section, presets, preset))
        );
        LocalizedText label = section.presetLabel() == null ? LocalizedText.app(
                "gui.config.section.preset.label") : section.presetLabel();
        TextToken help = section.presetHelp() == null ? key("gui.config.section.preset.help") : section.presetHelp().token();
        DesktopUiNode.Choice choice = new DesktopUiNode.Choice(
                base + ".preset.input",
                binding,
                label.token(),
                help,
                ChoiceStyle.COMBO_BOX,
                SelectionMode.SINGLE,
                options,
                selected == null ? List.of() : List.of(presetOptionId(selected)),
                !owner.busy()
        );
        return List.of(new DesktopUiNode.Form(
                base + ".preset.form",
                DesktopUiNode.FormStyle.RESPONSIVE,
                key("gui.punctuation.colon"),
                List.of(new DesktopUiNode.FormRow(
                        base + ".preset.row",
                        label.token(),
                        help,
                        choice,
                        null
                ))
        ));
    }

    private void appendActionNodes(
            List<DesktopUiNode> nodes,
            String base,
            List<ConfigAction> configActions,
            Map<String, Consumer<List<String>>> nextSelections,
            Map<String, Runnable> nextActions
    ) {
        int index = 0;
        for (ConfigAction action : configActions) {
            String id = base + ".action." + index++ + "." + safeId(action.owner() + "." + action.spec().actionId());
            String target = id + ".run";
            nextActions.put(target, () -> model.runConfigAction(action));
            var button = new DesktopUiNode.Button(
                    id,
                    target,
                    action.label().token(),
                    action.help() == null ? null : action.help().token(),
                    ButtonStyle.NORMAL,
                    !owner.busy()
            );
            var summary = action.spec().resultSummary();
            FieldKey fieldKey = summary == null || summary.selectionFieldKey() == null ? null
                    : new FieldKey(action.owner(), summary.selectionFieldKey());
            DesktopUiNode.Choice selection = null;
            var choices = model.actionChoices;
            if (model.currentChoices(choices) && choices.action().equals(action)) {
                String binding = id + ".selection";
                nextSelections.put(binding, selected -> {
                    int position = parseInt(first(selected).replaceFirst("^item\\.", ""), -1);
                    if (position >= 0 && position < choices.options().size())
                        model.selectActionValue(choices, choices.options().get(position));
                });
                int selectedIndex = choices.options().indexOf(values.get(fieldKey));
                selection = new DesktopUiNode.Choice(
                        binding,
                        binding,
                        action.label().token(),
                        action.help() == null ? null : action.help().token(),
                        ChoiceStyle.COMBO_BOX,
                        SelectionMode.SINGLE,
                        java.util.stream.IntStream.range(0, choices.options().size()).mapToObj(position -> new DesktopUiNode.Option(
                                "item." + position,
                                TextToken.raw(GuiActionResponseSafety.sanitizeActionText(choices.options().get(position))),
                                true
                        )).toList(),
                        selectedIndex < 0 ? List.of() : List.of("item." + selectedIndex),
                        !owner.busy()
                );
            }
            if (!attachFieldAction(nodes, fieldKey, button, selection)) {
                nodes.add(button);
                if (selection != null) nodes.add(selection);
            }
        }
    }

    private static boolean attachFieldAction(
            List<DesktopUiNode> nodes,
            FieldKey fieldKey,
            DesktopUiNode.Button button,
            DesktopUiNode.Choice selection
    ) {
        if (fieldKey == null) return false;
        String rowId = bindingId(fieldKey) + ".row";
        for (int i = 0; i < nodes.size(); i++) {
            if (!(nodes.get(i) instanceof DesktopUiNode.Form form) || form.rows().size() != 1) continue;
            var row = form.rows().get(0);
            if (!row.id().equals(rowId)) continue;
            nodes.set(i, new DesktopUiNode.Form(
                    form.id(),
                    form.formStyle(),
                    form.labelSuffix(),
                    List.of(new DesktopUiNode.FormRow(
                            row.id(),
                            row.label(),
                            row.help(),
                            new DesktopUiNode.Dock(
                                    button.id() + ".field",
                                    8,
                                    null,
                                    row.content(),
                                    selection,
                                    null,
                                    button
                            ),
                            row.trailing()
                    ))
            ));
            return true;
        }
        return false;
    }

}
