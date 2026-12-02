package top.sywyar.pixivdownload.gui;

import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiPluginSnapshot;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionPayloadType;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigCredentialOrigins;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionLayout;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionNoticeContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionNoticeStyle;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/** Projects settings declarations onto the capabilities of the active desktop provider. */
final class DesktopConfigCompatibility {
    static final String NAMESPACE = "desktop-host";
    static final String UPGRADE_KEY = "desktop.ui.config.scoped-credential-upgrade";

    private DesktopConfigCompatibility() {}

    static List<DesktopUiPluginSnapshot> forProvider(List<DesktopUiPluginSnapshot> plugins, boolean supportsScopes) {
        return supportsScopes ? plugins : plugins.stream().map(DesktopConfigCompatibility::restrict).toList();
    }

    private static DesktopUiPluginSnapshot restrict(DesktopUiPluginSnapshot plugin) {
        var scopes = GuiConfigCredentialOrigins.fields(plugin.configContributions());
        // Old providers cannot safely save a scoped address or edit its credential.
        var blocked = new LinkedHashSet<>(scopes.keySet());
        scopes.values().forEach(blocked::addAll);
        var fields = plugin.configContributions().stream().flatMap(config -> config.fields().stream()).toList();
        boolean expanded;
        do {
            expanded = false;
            for (var field : fields) {
                if (Stream.of(field.requiredWhen(), field.enabledWhen(), field.visibleWhen()).flatMap(List::stream)
                        .anyMatch(condition -> blocked.contains(condition.key()))) {
                    expanded |= blocked.add(field.key());
                }
            }
        } while (expanded);

        var contributions = plugin.configContributions().stream().map(config -> {
            var sectionViews = config.sections().stream().map(section -> restrictSection(section, blocked)).toList();
            if (sectionViews.equals(config.sections()) && config.fields().stream().noneMatch(field -> blocked.contains(field.key()))) {
                return config;
            }
            return new GuiConfigContribution(config.groups(),
                    config.fields().stream().filter(field -> !blocked.contains(field.key())).toList(),
                    sectionViews, config.capabilities(), config.optionRequirements().stream()
                            .filter(option -> !blocked.contains(option.fieldKey())).toList());
        }).toList();
        if (contributions.equals(plugin.configContributions())) return plugin;
        return new DesktopUiPluginSnapshot(plugin.id(), plugin.builtIn(), plugin.packageId(), plugin.generation(),
                plugin.desktopUiProvider(), plugin.displayNamespace(), plugin.displayNameKey(), plugin.themes(),
                contributions, plugin.onboardingSteps(), plugin.routes(), plugin.navigation());
    }

    private static GuiConfigSectionContribution restrictSection(GuiConfigSectionContribution section, Set<String> blocked) {
        var layouts = section.fieldLayouts().stream().filter(layout -> !blocked.contains(layout.fieldKey())).toList();
        var actions = section.actions().stream()
                .filter(action -> action.payloadFields().stream().noneMatch(field ->
                        field.valueType() == GuiConfigActionPayloadType.ORIGIN_SCOPED_CREDENTIAL
                                || blocked.contains(field.fieldKey())))
                .filter(action -> action.resultSummary() == null || !blocked.contains(action.resultSummary().selectionFieldKey()))
                .toList();
        var presets = section.presets().stream()
                .filter(preset -> !blocked.contains(preset.matchFieldKey())
                        && preset.values().keySet().stream().noneMatch(blocked::contains)
                        && preset.lockedFieldKeys().stream().noneMatch(blocked::contains))
                .toList();
        if (layouts.equals(section.fieldLayouts()) && actions.equals(section.actions()) && presets.equals(section.presets())) {
            return section;
        }
        var notices = new ArrayList<>(section.notices());
        notices.add(new GuiConfigSectionNoticeContribution(
                "host-scoped-credential-upgrade", UPGRADE_KEY, NAMESPACE, GuiConfigSectionNoticeStyle.HINT, 0));
        var layout = layouts.isEmpty() && actions.isEmpty() && presets.isEmpty()
                ? GuiConfigSectionLayout.FIELD_LIST : section.layout();
        return new GuiConfigSectionContribution(section.sectionId(), section.groupId(), section.titleKey(),
                section.helpKey(), section.i18nNamespace(), section.layoutLabelKey(), section.layoutHelpKey(),
                section.presetLabelKey(), section.presetHelpKey(), notices, layout, section.order(),
                layouts, actions, presets, section.mergeable(), true);
    }
}
