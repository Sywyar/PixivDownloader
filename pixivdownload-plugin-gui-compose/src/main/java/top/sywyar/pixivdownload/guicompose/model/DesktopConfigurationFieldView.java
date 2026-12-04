package top.sywyar.pixivdownload.guicompose.model;

import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiPluginSnapshot;

import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiHost;

import top.sywyar.pixivdownload.plugin.api.gui.GuiThemeContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigEffect;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldType;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionLayout;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.ChoiceStyle;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.InputKind;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.SelectionMode;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.TextStyle;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.TextToken;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.ToggleStyle;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static top.sywyar.pixivdownload.guicompose.model.DesktopConfigurationController.*;
import static top.sywyar.pixivdownload.guicompose.model.DesktopUiNodes.*;

/**
 * 配置字段、界面偏好与生效级别的节点构建。
 */
final class DesktopConfigurationFieldView {
    private static final Logger LOG = LoggerFactory.getLogger(DesktopConfigurationFieldView.class);
    private static final String APP_OWNER = "app";

    private final DesktopConfigurationController model;
    private final ComposeDesktopUiModel owner;
    private final DesktopUiHost host;
    private final Map<FieldKey, String> values;

    DesktopConfigurationFieldView(DesktopConfigurationController model) {
        this.model = model;
        this.owner = model.owner;
        this.host = model.host;
        this.values = model.values;
    }

    DesktopUiNode interfaceSettings() {
        List<DesktopUiNode.Option> locales = new ArrayList<>();
        locales.add(new DesktopUiNode.Option(
                "follow-system",
                key("gui.interface.language.option.follow-system"),
                true
        ));
        host.visibleLocales().forEach(locale -> locales.add(new DesktopUiNode.Option(
                safeId(locale.tag()),
                TextToken.raw(locale.nativeName()),
                true
        )));

        List<DesktopUiNode.Option> providers = new ArrayList<>();
        for (DesktopUiPluginSnapshot source : owner.currentSources().stream().sorted(Comparator.comparing(
                DesktopUiPluginSnapshot::id)).toList()) {
            try {
                if (source.desktopUiProvider() && validId(source.id())) {
                    providers.add(new DesktopUiNode.Option(
                            source.id(),
                            pluginToken(source, source.displayNameKey(), source.id()),
                            true
                    ));
                }
            } catch (RuntimeException ignored) {
                // 单个无效的可选 provider 不会移除设置页。
            }
        }

        String selectedProvider = model.selectedProvider();
        List<DesktopUiNode.Option> themes = themeOptions(selectedProvider);
        String configuredTheme = model.selected("app.theme", "system");
        String selectedTheme = themes.stream().anyMatch(theme -> theme.id().equals(configuredTheme)) ? configuredTheme : "system";

        List<DesktopUiNode> nodes = new ArrayList<>();
        nodes.add(formField(
                "interface.language",
                key("gui.interface.language.label"),
                key("gui.interface.language.help"),
                choice(
                        "interface.language.input",
                        "interface.language",
                        "gui.interface.language.label",
                        null,
                        locales,
                        model.selected("app.language", "follow-system"),
                        !owner.busy()
                ),
                GuiConfigEffect.HOT_RELOAD
        ));
        nodes.add(formField(
                "interface.provider",
                key("gui.interface.provider.label"),
                key("gui.interface.provider.help"),
                choice(
                        "interface.provider.input",
                        "interface.provider",
                        "gui.interface.provider.label",
                        null,
                        providers,
                        selectedProvider,
                        !providers.isEmpty() && !owner.busy()
                ),
                GuiConfigEffect.PROCESS_RESTART
        ));
        nodes.add(formField(
                "interface.theme",
                key("gui.interface.theme.label"),
                key("gui.interface.theme.help"),
                choice(
                        "interface.theme.input",
                        "interface.theme",
                        "gui.interface.theme.label",
                        null,
                        themes,
                        selectedTheme,
                        !owner.busy()
                ),
                GuiConfigEffect.HOT_RELOAD
        ));
        return scroll(
                "interface.scroll",
                new DesktopUiNode.Surface(
                        "interface.padding",
                        DesktopUiNode.SurfaceStyle.PLAIN,
                        DesktopUiNode.Insets.all(8),
                        true,
                        column("interface.content", nodes)
                )
        );
    }

    List<DesktopUiNode.Option> themeOptions(String providerId) {
        Map<String, DesktopUiNode.Option> themes = new LinkedHashMap<>();
        themes.put(
                "system",
                new DesktopUiNode.Option(
                        "system",
                        key("gui.interface.theme.option.system"),
                        true
                )
        );
        themes.put(
                "light",
                new DesktopUiNode.Option("light", key("gui.interface.theme.option.light"), true)
        );
        themes.put(
                "dark",
                new DesktopUiNode.Option("dark", key("gui.interface.theme.option.dark"), true)
        );
        DesktopUiPluginSnapshot source = owner.currentSources().stream().filter(candidate -> candidate.id().equals(
                providerId)).filter(candidate -> candidate.desktopUiProvider()).findFirst().orElse(
                null);
        if (source == null) return List.copyOf(themes.values());
        try {
            List<GuiThemeContribution> contributions = source.themes();
            if (contributions == null) return List.copyOf(themes.values());
            Set<String> providerThemeIds = new LinkedHashSet<>();
            for (GuiThemeContribution contribution : contributions) {
                if (contribution == null || !validId(contribution.themeId()) || Set.of(
                        "system",
                        "light",
                        "dark"
                ).contains(contribution.themeId())) continue;
                String id = contribution.themeId();
                if (!providerThemeIds.add(id)) {
                    themes.remove(id);
                    continue;
                }
                themes.put(
                        id,
                        new DesktopUiNode.Option(
                                id,
                                TextToken.raw(contribution.displayName(Locale.getDefault())),
                                true
                        )
                );
            }
        } catch (RuntimeException failure) {
            LOG.warn(
                    "Ignored invalid desktop UI themes from provider '{}': {}",
                    providerId,
                    failure.toString()
            );
        }
        return List.copyOf(themes.values());
    }

    DesktopUiNode configFieldNode(
            ConfigField field,
            Set<FieldKey> locked,
            Map<String, ConfigField> nextBindings,
            Map<String, Consumer<List<String>>> nextSelections,
            Map<String, Runnable> nextActions
    ) {
        String binding = bindingId(field.key());
        GuiConfigFieldContribution spec = field.spec();
        String value = values.getOrDefault(field.key(), spec.defaultValue());
        TextToken label = token(field.namespace(), spec.labelKey(), spec.key());
        TextToken help = optionalToken(field.namespace(), spec.helpKey());
        boolean enabled = model.enabled(field) && !locked.contains(field.key()) && !owner.busy();
        String nodeId = binding + ".input";
        DesktopUiNode node = switch (spec.type()) {
            case BOOL -> new DesktopUiNode.Toggle(
                    nodeId,
                    binding,
                    label,
                    help,
                    ToggleStyle.CHECKBOX,
                    Boolean.parseBoolean(value),
                    enabled
            );
            case INT, PORT -> new DesktopUiNode.TextInput(
                    nodeId,
                    binding,
                    label,
                    null,
                    InputKind.NUMBER,
                    value,
                    12,
                    1,
                    enabled
            );
            case TIME -> new DesktopUiNode.TextInput(
                    nodeId,
                    binding,
                    label,
                    help,
                    InputKind.TIME,
                    value,
                    5,
                    1,
                    enabled
            );
            case ENUM, MULTI_ENUM -> {
                List<DesktopUiNode.Option> options = new ArrayList<>();
                for (int index = 0; index < spec.enumValues().size(); index++) {
                    String option = spec.enumValues().get(index);
                    options.add(new DesktopUiNode.Option(
                            "option." + index,
                            enumToken(field, option),
                            true
                    ));
                }
                boolean multiple = spec.type() == GuiConfigFieldType.MULTI_ENUM;
                List<String> selectedValues = multiple ? java.util.Arrays.asList(value.split(",", -1)) : List.of(value);
                List<String> selectedOptions = new ArrayList<>();
                for (int index = 0; index < spec.enumValues().size(); index++) {
                    if (selectedValues.contains(spec.enumValues().get(index))) selectedOptions.add("option." + index);
                }
                nextSelections.put(
                        binding,
                        selectedIds -> {
                            if (multiple) {
                                List<String> selection = new ArrayList<>();
                                for (int index = 0; index < spec.enumValues().size(); index++) {
                                    if (selectedIds.contains("option." + index)) selection.add(spec.enumValues().get(index));
                                }
                                if (!selection.isEmpty()) values.put(field.key(), String.join(",", selection));
                                owner.rebuild();
                                return;
                            }
                            String selectedId = first(selectedIds);
                            int index = selectedId.startsWith("option.") ? parseInt(
                                    selectedId.substring("option.".length()),
                                    -1
                            ) : -1;
                            if (index >= 0 && index < spec.enumValues().size()) {
                                values.put(field.key(), spec.enumValues().get(index));
                                if (field.owner() == null) model.database.edited();
                                if (field.affectsConditions() || spec.enumValues().size() == 1) owner.rebuild();
                            }
                        }
                );
                yield new DesktopUiNode.Choice(
                        nodeId,
                        binding,
                        label,
                        help,
                        ChoiceStyle.COMBO_BOX,
                        multiple ? SelectionMode.MULTIPLE : SelectionMode.SINGLE,
                        options,
                        selectedOptions,
                        enabled
                );
            }
            case PATH_TEMPLATES -> {
                String action = binding + ".edit";
                nextActions.put(action, () -> {
                    if (enabled) owner.importPresets.open(value, updated -> { values.put(field.key(), updated); owner.rebuild(); });
                });
                String guide = binding + ".guide";
                nextActions.put(guide + ".open", () -> owner.openUri(host.message("local-import.guide-url")));
                yield column(nodeId + ".controls",
                        new DesktopUiNode.Button(nodeId, action,
                                key("local-import.presets-count", host.parseLocalImportPresets(value).size()), help, DesktopUiNode.ButtonStyle.NORMAL, enabled),
                        new DesktopUiNode.Link(guide, guide + ".open", key("local-import.guide"), null, true));
            }
            case PATH_DIR, PATH_FILE, STRING, PASSWORD, DIRECTORY_TEMPLATE -> new DesktopUiNode.TextInput(
                    nodeId,
                    binding,
                    label,
                    help,
                    switch (spec.type()) {
                case PATH_DIR -> InputKind.DIRECTORY;
                case PATH_FILE -> InputKind.FILE;
                case PASSWORD -> InputKind.PASSWORD;
                default -> InputKind.TEXT;
            },
                    spec.sensitive() ? "" : value,
                    32,
                    1,
                    enabled
            );
        };
        if (spec.type() != GuiConfigFieldType.ENUM && spec.type() != GuiConfigFieldType.MULTI_ENUM) nextBindings.put(binding, field);
        if (node instanceof DesktopUiNode.TextInput input && spec.sensitive()) {
            node = new DesktopUiNode.TextInput(input.id(), input.bindingId(), input.label(), input.help(),
                    InputKind.PASSWORD, "", input.columns(), input.rows(), input.enabled(), model.credentialRevisions.getOrDefault(field.key(), 0L));
        }
        if (spec.sensitive()) {
            String actionId = binding + ".clear";
            node = new DesktopUiNode.Dock(
                    binding + ".credential",
                    4,
                    null,
                    node,
                    text(
                            binding + ".credential-status",
                            model.clearedCredentials.contains(field.key()) ? "gui.credential.status.clear-pending"
                                    : model.storedCredentialFields.contains(field.key()) ? "gui.credential.status.saved" : "gui.credential.status.not-saved",
                            TextStyle.CAPTION
                    ),
                    null,
                    button(
                            binding + ".clear.button",
                            actionId,
                            "desktop.ui.config.clear-secret",
                            !owner.busy(),
                            nextActions,
                            () -> model.clearCredential(field)
                    )
            );
        }
        return formField(
                binding,
                label,
                help,
                node,
                spec.effect()
        );
    }

    static DesktopUiNode.Form formField(
            String id,
            TextToken label,
            TextToken help,
            DesktopUiNode field,
            GuiConfigEffect effect
    ) {
        return new DesktopUiNode.Form(
                id + ".form",
                DesktopUiNode.FormStyle.RESPONSIVE,
                key("gui.punctuation.colon"),
                List.of(new DesktopUiNode.FormRow(
                        id + ".row",
                        label,
                        help,
                        field,
                        effectNode(id, effect)
                ))
        );
    }

    static DesktopUiNode.Text effectNode(String id, GuiConfigEffect effect) {
        String key = switch (effect) {
            case HOT_RELOAD -> "gui.compose.settings.effect.immediate";
            case BACKEND_RESTART -> "gui.compose.settings.effect.backend";
            case PROCESS_RESTART -> "gui.compose.settings.effect.process";
        };
        return new DesktopUiNode.Text(
                id + ".effect",
                new TextToken("gui-compose", key, "", List.of()),
                TextStyle.CAPTION,
                false,
                false
        );
    }

    ConfigField field(FieldKey key) {
        return model.configFields.stream().filter(candidate -> candidate.key().equals(key)).findFirst().orElse(
                null);
    }

    Set<FieldKey> lockedFields() {
        Set<FieldKey> locked = new LinkedHashSet<>();
        for (ConfigSection section : model.configSections) {
            Map<String, List<ConfigPreset>> groups = new LinkedHashMap<>();
            for (ConfigPreset preset : section.presets()) {
                String card = section.layout() == GuiConfigSectionLayout.CARD_SWITCHER ? nullToEmpty(
                        preset.cardId()) : "";
                groups.computeIfAbsent(card, ignored -> new ArrayList<>()).add(preset);
            }
            for (List<ConfigPreset> presets : groups.values()) {
                ConfigPreset selected = selectedPreset(section, presets);
                if (selected != null) {
                    selected.spec().lockedFieldKeys().stream().map(key -> new FieldKey(
                            selected.owner(),
                            key
                    )).forEach(locked::add);
                }
            }
        }
        return Set.copyOf(locked);
    }

    ConfigPreset selectedPreset(ConfigSection section, List<ConfigPreset> presets) {
        for (ConfigPreset preset : presets) {
            if (preset.spec().presetId().equals(model.selectedPresetId(section, preset))) return preset;
        }
        ConfigPreset fallback = null;
        for (ConfigPreset preset : presets) {
            if (preset.spec().values().isEmpty() && fallback == null) fallback = preset;
            if (preset.spec().matchFieldKey() == null) continue;
            String actual = model.presetMatchValue(new FieldKey(preset.owner(), preset.spec().matchFieldKey()));
            String expected = preset.spec().matchValue();
            boolean matches = switch (preset.spec().matchMode()) {
                case EQUALS_IGNORE_CASE -> actual.equalsIgnoreCase(expected);
                case TRIMMED_TRAILING_SLASH_IGNORE_CASE ->
                        trimTrailingSlashes(actual).equalsIgnoreCase(trimTrailingSlashes(expected));
            };
            if (matches) return preset;
        }
        return fallback;
    }

    private TextToken enumToken(ConfigField field, String option) {
        if (field.key().owner() == null && field.spec().key().equals(DesktopUiHost.WORK_STORAGE_SELECTOR) && option.contains("://")) {
            String id = option.substring(option.indexOf("://") + 3);
            for (var source : owner.currentSources()) {
                if (source.id().equals(id)) return pluginToken(source, source.displayNameKey(), option);
            }
        }
        String labelKey = field.spec().enumValueLabelKeys().get(option);
        return labelKey == null ? TextToken.raw(option) : token(
                field.namespace(),
                labelKey,
                option
        );
    }

    private static TextToken pluginToken(
            DesktopUiPluginSnapshot source,
            String key,
            String fallback
    ) {
        return token(source.displayNamespace(), key, fallback);
    }

    private static String trimTrailingSlashes(String value) {
        String result = nullToEmpty(value).trim();
        while (result.endsWith("/")) result = result.substring(0, result.length() - 1);
        return result;
    }

    static TextToken optionalToken(String namespace, String key) {
        return key == null || key.isBlank() ? null : token(namespace, key, key);
    }

    static String bindingId(FieldKey key) {
        return "config." + safeId(key.owner() == null ? APP_OWNER : key.owner()) + "." + safeId(key.key());
    }

    static String presetOptionId(ConfigPreset preset) {
        return "preset." + safeId(preset.owner()) + "." + safeId(preset.spec().presetId());
    }

    static String first(List<String> values) {
        return values == null || values.isEmpty() ? "" : nullToEmpty(values.get(0));
    }

    static DesktopUiNode.Choice choice(
            String id,
            String binding,
            String label,
            String help,
            List<DesktopUiNode.Option> options,
            String selected,
            boolean enabled
    ) {
        List<String> selectedIds = options.stream().anyMatch(option -> option.id().equals(selected)) ? List.of(
                selected) : List.of();
        return new DesktopUiNode.Choice(
                id,
                binding,
                key(label),
                help == null ? null : key(help),
                ChoiceStyle.COMBO_BOX,
                SelectionMode.SINGLE,
                options,
                selectedIds,
                enabled
        );
    }
}
