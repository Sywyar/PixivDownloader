package top.sywyar.pixivdownload.gui.config;

import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigGroups;
import top.sywyar.pixivdownload.gui.i18n.GuiMessages;
import top.sywyar.pixivdownload.guiswing.SwingHost;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigCondition;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigConditionOperator;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionPayloadField;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultArgument;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultCondition;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultRule;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldLayoutContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldType;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigGroupContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigPresetContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionNoticeContribution;
import top.sywyar.pixivdownload.plugin.api.web.AccessPolicy;
import top.sywyar.pixivdownload.plugin.api.web.HttpMethod;
import top.sywyar.pixivdownload.plugin.api.web.WebRouteContribution;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiPluginSnapshot;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiText;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Aggregates GUI configuration fields from active plugins into a classloader-aware immutable snapshot.
 */
public final class GuiConfigContributionAggregator {

    private static final String CORE_OWNER = "core";

    private GuiConfigContributionAggregator() {
    }

    public static GuiConfigContributionSnapshot fromRegisteredPlugins(
            List<DesktopUiPluginSnapshot> registeredPlugins) {
        if (registeredPlugins == null || registeredPlugins.isEmpty()) {
            return GuiConfigContributionSnapshot.empty();
        }

        List<GuiConfigContributionDiagnostic> diagnostics = new ArrayList<>();
        Map<String, GroupEntry> customGroups = new LinkedHashMap<>();
        List<PluginContributions> contributions = new ArrayList<>();

        for (DesktopUiPluginSnapshot registered : registeredPlugins) {
            if (registered == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic("unknown", null,
                        "null registered plugin while aggregating GUI config contributions"));
                continue;
            }
            List<GuiConfigContribution> pluginContributions;
            try {
                pluginContributions = registered.configContributions();
            } catch (RuntimeException e) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), null,
                        "GUI config contribution threw: " + safeMessage(e)));
                continue;
            }
            if (pluginContributions == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), null,
                        "GUI config contribution list is null"));
                continue;
            }
            PluginTextResolver textResolver = new PluginTextResolver(registered);
            List<WebRouteContribution> routes = captureRoutes(registered, diagnostics);
            List<GuiConfigContribution> valid = new ArrayList<>();
            for (GuiConfigContribution contribution : pluginContributions) {
                if (contribution == null) {
                    diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), null,
                            "null GUI config contribution"));
                    continue;
                }
                valid.add(contribution);
                registerGroups(registered, textResolver, contribution, customGroups, diagnostics);
            }
            if (!valid.isEmpty()) {
                contributions.add(new PluginContributions(
                        registered, textResolver, List.copyOf(valid), routes));
            }
        }

        registerDefaultGroups(contributions, customGroups, diagnostics);
        List<AcceptedField> accepted = enforceFieldReferenceOwnership(
                collectFields(contributions, customGroups, diagnostics), diagnostics);
        Map<String, TrustedField> trustedFields = trustedFields(accepted);
        List<GuiConfigSectionSpec> sections =
                collectSections(contributions, customGroups, trustedFields, diagnostics);
        List<ConfigFieldSpec> fields = accepted.stream()
                .sorted(Comparator
                        .comparingInt(AcceptedField::groupOrder)
                        .thenComparingInt(AcceptedField::fieldOrder)
                        .thenComparing(AcceptedField::pluginId)
                        .thenComparing(AcceptedField::key))
                .map(AcceptedField::spec)
                .toList();

        List<ConfigGroupSpec> groups = customGroups.values().stream()
                .map(GroupEntry::spec)
                .toList();
        return new GuiConfigContributionSnapshot(groups, fields, sections, diagnostics);
    }

    private static void registerDefaultGroups(
            List<PluginContributions> contributions,
            Map<String, GroupEntry> customGroups,
            List<GuiConfigContributionDiagnostic> diagnostics
    ) {
        // 先尊重所有显式声明；无效声明不能通过名称回退重新接纳。
        Set<String> declaredGroups = contributions.stream()
                .flatMap(plugin -> plugin.contributions().stream())
                .flatMap(contribution -> contribution.groups().stream())
                .filter(Objects::nonNull)
                .map(group -> normalize(group.groupId()))
                .collect(Collectors.toSet());
        for (PluginContributions plugin : contributions.stream()
                .sorted(Comparator.comparing(item -> item.registered().id())).toList()) {
            DesktopUiPluginSnapshot registered = plugin.registered();
            List<String> missingGroups = plugin.contributions().stream()
                    .flatMap(contribution -> Stream.concat(
                            contribution.fields().stream().filter(Objects::nonNull).map(GuiConfigFieldContribution::groupId),
                            contribution.sections().stream().filter(Objects::nonNull).map(GuiConfigSectionContribution::groupId)
                    ))
                    .map(GuiConfigContributionAggregator::normalize)
                    .filter(Objects::nonNull)
                    .filter(id -> !declaredGroups.contains(id) && !customGroups.containsKey(id)
                            && !ConfigFieldRegistry.hasGroupId(id))
                    .distinct().toList();
            if (missingGroups.isEmpty()) continue;
            String label;
            try {
                label = SwingHost.context().resolveText(registered.displayName());
            } catch (RuntimeException failure) {
                diagnostics.add(new GuiConfigContributionDiagnostic(
                        registered.id(),
                        null,
                        "GUI config group display name resolution failed: " + safeMessage(failure)
                ));
                continue;
            }
            // 分组可由多个活动插件共享；按 owner 排序使名称不依赖发现顺序。
            for (String id : missingGroups) {
                customGroups.put(id, new GroupEntry(
                        registered.id(),
                        new ConfigGroupSpec(id, label, 10_000, true)
                ));
            }
        }
    }

    private static void registerGroups(DesktopUiPluginSnapshot registered,
                                       PluginTextResolver textResolver,
                                       GuiConfigContribution contribution,
                                       Map<String, GroupEntry> customGroups,
                                       List<GuiConfigContributionDiagnostic> diagnostics) {
        for (GuiConfigGroupContribution group : contribution.groups()) {
            if (group == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), null,
                        "null GUI config group contribution"));
                continue;
            }
            String groupId = normalize(group.groupId());
            if (groupId == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), null,
                        "GUI config group id is blank"));
                continue;
            }
            if (ConfigFieldRegistry.hasGroupId(groupId)) {
                continue;
            }
            if (normalize(group.labelKey()) == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), null,
                        "GUI config group label key is blank: " + groupId));
                continue;
            }
            GroupEntry existing = customGroups.get(groupId);
            if (existing != null && !existing.pluginId().equals(registered.id())) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), null,
                        "duplicate GUI config group id '" + groupId + "' from plugin '" + registered.id()
                                + "' conflicts with plugin '" + existing.pluginId() + "'"));
                continue;
            }
            String label = textResolver.groupText(groupId, group.i18nNamespace(), group.labelKey(), diagnostics);
            if (label == null) {
                continue;
            }
            customGroups.put(groupId, new GroupEntry(registered.id(),
                    new ConfigGroupSpec(groupId, label, group.order(), group.visibleInTabs())));
        }
    }

    private static List<WebRouteContribution> captureRoutes(
            DesktopUiPluginSnapshot registered,
            List<GuiConfigContributionDiagnostic> diagnostics) {
        try {
            List<WebRouteContribution> routes = registered.routes();
            if (routes == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), null,
                        "GUI config plugin route contribution list is null; actions are disabled"));
                return List.of();
            }
            List<WebRouteContribution> accepted = new ArrayList<>();
            for (WebRouteContribution route : routes) {
                if (route == null) {
                    diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), null,
                            "null route contribution while binding GUI config actions"));
                    continue;
                }
                accepted.add(route);
            }
            return List.copyOf(accepted);
        } catch (RuntimeException e) {
            diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), null,
                    "GUI config plugin routes threw; actions are disabled: " + safeMessage(e)));
            return List.of();
        }
    }

    private static List<AcceptedField> collectFields(List<PluginContributions> contributions,
                                                     Map<String, GroupEntry> customGroups,
                                                     List<GuiConfigContributionDiagnostic> diagnostics) {
        Map<String, String> ownerByKey = new LinkedHashMap<>();
        for (String key : ConfigFieldRegistry.coreFieldKeys()) {
            ownerByKey.put(key, CORE_OWNER);
        }
        List<AcceptedField> accepted = new ArrayList<>();

        for (PluginContributions pluginContributions : contributions) {
            DesktopUiPluginSnapshot registered = pluginContributions.registered();
            PluginTextResolver textResolver = pluginContributions.textResolver();
            for (GuiConfigContribution contribution : pluginContributions.contributions()) {
                for (GuiConfigFieldContribution field : contribution.fields()) {
                    AcceptedField acceptedField = toField(registered, textResolver, field, customGroups, diagnostics);
                    if (acceptedField == null) {
                        continue;
                    }
                    String key = acceptedField.key();
                    String existingOwner = ownerByKey.get(key);
                    if (existingOwner != null) {
                        diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), key,
                                duplicateMessage(key, registered.id(), existingOwner)));
                        if (!CORE_OWNER.equals(existingOwner)) {
                            accepted.removeIf(item -> item.key().equals(key));
                        }
                        continue;
                    }
                    ownerByKey.put(key, registered.id());
                    accepted.add(acceptedField);
                }
            }
        }
        return accepted;
    }

    private static List<AcceptedField> enforceFieldReferenceOwnership(
            List<AcceptedField> candidates,
            List<GuiConfigContributionDiagnostic> diagnostics) {
        List<AcceptedField> accepted = new ArrayList<>(candidates);
        Set<String> diagnosed = new HashSet<>();
        boolean changed;
        do {
            changed = false;
            Map<String, TrustedField> trusted = trustedFields(accepted);
            List<AcceptedField> rejected = new ArrayList<>();
            for (AcceptedField field : accepted) {
                String invalidReference = invalidConditionReference(field, trusted);
                if (invalidReference == null) {
                    continue;
                }
                rejected.add(field);
                if (diagnosed.add(field.pluginId() + "\u0000" + field.key())) {
                    TrustedField target = trusted.get(invalidReference);
                    String reason = target == null
                            ? "unavailable field"
                            : "field owned by '" + target.ownerPluginId() + "'";
                    diagnostics.add(new GuiConfigContributionDiagnostic(field.pluginId(), field.key(),
                            "GUI config field condition references " + reason + " '" + invalidReference
                                    + "'; only fields owned by the same plugin may be referenced"));
                }
            }
            if (!rejected.isEmpty()) {
                accepted.removeAll(rejected);
                changed = true;
            }
        } while (changed);
        return List.copyOf(accepted);
    }

    private static String invalidConditionReference(AcceptedField field, Map<String, TrustedField> trustedFields) {
        List<GuiConfigCondition> conditions = new ArrayList<>();
        conditions.addAll(field.enabledWhenConditions());
        conditions.addAll(field.visibleWhenConditions());
        conditions.addAll(field.requiredWhenConditions());
        for (GuiConfigCondition condition : conditions) {
            TrustedField target = trustedFields.get(condition.key());
            if (target == null || !field.pluginId().equals(target.ownerPluginId())) {
                return condition.key();
            }
        }
        return null;
    }

    private static Map<String, TrustedField> trustedFields(List<AcceptedField> accepted) {
        Map<String, TrustedField> trusted = new LinkedHashMap<>();
        for (ConfigFieldSpec coreField : ConfigFieldRegistry.allFields()) {
            trusted.put(coreField.key(), new TrustedField(coreField.ownerPluginId(), coreField.type()));
        }
        for (AcceptedField field : accepted) {
            trusted.put(field.key(), new TrustedField(field.pluginId(), field.spec().type()));
        }
        return Map.copyOf(trusted);
    }

    private static AcceptedField toField(DesktopUiPluginSnapshot registered,
                                         PluginTextResolver textResolver,
                                         GuiConfigFieldContribution field,
                                         Map<String, GroupEntry> customGroups,
                                         List<GuiConfigContributionDiagnostic> diagnostics) {
        if (field == null) {
            diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), null,
                    "null GUI config field contribution"));
            return null;
        }
        String key = normalize(field.key());
        if (key == null) {
            diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), null,
                    "GUI config field key is blank"));
            return null;
        }
        String groupId = normalize(field.groupId());
        if (groupId == null) {
            diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), key,
                    "GUI config field group id is blank"));
            return null;
        }
        if (!ConfigFieldRegistry.hasGroupId(groupId) && !customGroups.containsKey(groupId)) {
            diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), key,
                    "GUI config field references unknown group id '" + groupId + "'"));
            return null;
        }
        String labelKey = normalize(field.labelKey());
        if (labelKey == null) {
            diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), key,
                    "GUI config field label key is blank"));
            return null;
        }
        if (field.type() == null) {
            diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), key,
                    "GUI config field type is null"));
            return null;
        }
        if ((field.type() == GuiConfigFieldType.ENUM && field.enumValues().isEmpty())
                || (field.type() == GuiConfigFieldType.MULTI_ENUM
                && !GuiConfigFieldType.validMultiSelection(field.defaultValue(), field.enumValues()))) {
            diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), key,
                    "GUI config enum field has no enum values"));
            return null;
        }
        if (!validConditions(field.enabledWhen()) || !validConditions(field.visibleWhen())
                || !validConditions(field.requiredWhen())) {
            diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), key,
                    "GUI config field contains an invalid condition"));
            return null;
        }
        if (field.minValue() != null && field.maxValue() != null && field.minValue() > field.maxValue()) {
            diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), key,
                    "GUI config field minValue is greater than maxValue"));
            return null;
        }

        String label = textResolver.fieldText(key, field.i18nNamespace(), labelKey, "label", diagnostics);
        if (label == null) {
            return null;
        }
        String helpKey = normalize(field.helpKey());
        String help = "";
        if (helpKey != null) {
            help = textResolver.fieldText(key, field.i18nNamespace(), helpKey, "help", diagnostics);
            if (help == null) {
                return null;
            }
        }
        String groupLabel = ConfigFieldRegistry.groupLabel(groupId)
                .orElseGet(() -> customGroups.get(groupId).spec().label());
        FieldType type = mapFieldType(field.type(), field.sensitive());
        ConfigFieldSpec.Builder builder = ConfigFieldSpec.builder(key, label, type, groupLabel)
                .groupId(groupId)
                .ownerPluginId(registered.id())
                .defaultValue(field.defaultValue())
                .help(help)
                .enabledWhen(predicate(field.enabledWhen()))
                .visibleWhen(predicate(field.visibleWhen()))
                .visibleWhenConditions(field.visibleWhen())
                .validator(validator(field))
                .requiredValueMissing((snapshot, stored) -> field.missingRequiredValue(snapshot.values(), stored))
                .contributesGroupVisibility(field.contributesGroupVisibility());
        if (field.type() == GuiConfigFieldType.ENUM || field.type() == GuiConfigFieldType.MULTI_ENUM) {
            builder.enumValues(field.enumValues().toArray(String[]::new));
            Map<String, String> enumValueLabels = enumValueLabels(
                    registered, textResolver, key, field, diagnostics);
            if (enumValueLabels == null) {
                return null;
            }
            builder.enumValueLabels(enumValueLabels);
        }
        builder.effect(field.effect());
        int groupOrder = ConfigFieldRegistry.groupOrder(groupId)
                .orElseGet(() -> customGroups.get(groupId).spec().order());
        return new AcceptedField(registered.id(), key, builder.build(), groupOrder, field.order(),
                field.enabledWhen(), field.visibleWhen(), field.requiredWhen());
    }

    private static Map<String, String> enumValueLabels(DesktopUiPluginSnapshot registered,
                                                       PluginTextResolver textResolver,
                                                       String fieldKey,
                                                       GuiConfigFieldContribution field,
                                                       List<GuiConfigContributionDiagnostic> diagnostics) {
        if (field.enumValueLabelKeys().isEmpty()) {
            return Map.of();
        }
        Set<String> allowedValues = new HashSet<>(field.enumValues());
        Map<String, String> labels = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : field.enumValueLabelKeys().entrySet()) {
            String value = normalize(entry.getKey());
            String labelKey = normalize(entry.getValue());
            if (value == null || labelKey == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), fieldKey,
                        "GUI config enum value label contains blank value or label key"));
                continue;
            }
            if (!allowedValues.contains(value)) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), fieldKey,
                        "GUI config enum value label references unknown value '" + value + "'"));
                continue;
            }
            String label = textResolver.fieldText(fieldKey, field.i18nNamespace(), labelKey,
                    "enum value label", diagnostics);
            if (label == null) {
                return null;
            }
            labels.put(value, label);
        }
        return Map.copyOf(labels);
    }

    private static List<GuiConfigSectionSpec> collectSections(List<PluginContributions> contributions,
                                                              Map<String, GroupEntry> customGroups,
                                                              Map<String, TrustedField> trustedFields,
                                                              List<GuiConfigContributionDiagnostic> diagnostics) {
        Map<String, String> ownerBySectionId = new LinkedHashMap<>();
        Map<String, GuiConfigSectionSpec> mergedBySectionId = new LinkedHashMap<>();
        List<GuiConfigSectionSpec> accepted = new ArrayList<>();
        for (PluginContributions pluginContributions : contributions) {
            DesktopUiPluginSnapshot registered = pluginContributions.registered();
            PluginTextResolver textResolver = pluginContributions.textResolver();
            for (GuiConfigContribution contribution : pluginContributions.contributions()) {
                for (GuiConfigSectionContribution section : contribution.sections()) {
                    GuiConfigSectionSpec spec = toSection(
                            registered, textResolver, section, customGroups, trustedFields,
                            pluginContributions.routes(), diagnostics);
                    if (spec == null) {
                        continue;
                    }
                    String existingOwner = ownerBySectionId.get(spec.sectionId());
                    GuiConfigSectionSpec existingSpec = mergedBySectionId.get(spec.sectionId());
                    if (existingOwner != null && canMerge(existingSpec, spec)) {
                        GuiConfigSectionSpec merged = mergeSections(existingSpec, spec);
                        mergedBySectionId.put(spec.sectionId(), merged);
                        accepted.removeIf(item -> item.sectionId().equals(spec.sectionId()));
                        accepted.add(merged);
                        continue;
                    }
                    if (existingOwner != null) {
                        diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), spec.sectionId(),
                                "duplicate GUI config section id '" + spec.sectionId() + "' from plugin '"
                                        + registered.id() + "' conflicts with plugin '" + existingOwner + "'"));
                        accepted.removeIf(item -> item.sectionId().equals(spec.sectionId()));
                        mergedBySectionId.remove(spec.sectionId());
                        continue;
                    }
                    ownerBySectionId.put(spec.sectionId(), registered.id());
                    mergedBySectionId.put(spec.sectionId(), spec);
                    accepted.add(spec);
                }
            }
        }
        return accepted.stream()
                .sorted(Comparator
                        .comparingInt(GuiConfigSectionSpec::groupOrder)
                        .thenComparingInt(GuiConfigSectionSpec::order)
                        .thenComparing(GuiConfigSectionSpec::pluginId)
                        .thenComparing(GuiConfigSectionSpec::sectionId))
                .toList();
    }

    private static boolean canMerge(GuiConfigSectionSpec existing, GuiConfigSectionSpec incoming) {
        return existing != null
                && incoming != null
                && existing.mergeable()
                && incoming.mergeable()
                && existing.sectionId().equals(incoming.sectionId())
                && existing.groupId().equals(incoming.groupId())
                && existing.layout() == incoming.layout();
    }

    private static GuiConfigSectionSpec mergeSections(GuiConfigSectionSpec existing, GuiConfigSectionSpec incoming) {
        List<GuiConfigFieldLayoutSpec> fieldLayouts = new ArrayList<>();
        fieldLayouts.addAll(existing.fieldLayouts());
        fieldLayouts.addAll(incoming.fieldLayouts());
        List<GuiConfigActionSpec> actions = new ArrayList<>();
        actions.addAll(existing.actions());
        actions.addAll(incoming.actions());
        List<GuiConfigPresetSpec> presets = new ArrayList<>();
        presets.addAll(existing.presets());
        presets.addAll(incoming.presets());
        List<GuiConfigSectionNoticeSpec> notices = new ArrayList<>();
        notices.addAll(existing.notices());
        notices.addAll(incoming.notices());
        Set<String> owners = new java.util.LinkedHashSet<>(existing.ownerPluginIds());
        owners.addAll(incoming.ownerPluginIds());
        return new GuiConfigSectionSpec(
                existing.pluginId(),
                existing.sectionId(),
                existing.groupId(),
                existing.group(),
                existing.groupOrder(),
                firstNonBlank(existing.title(), incoming.title()),
                firstNonBlank(existing.help(), incoming.help()),
                firstNonBlank(existing.layoutLabel(), incoming.layoutLabel()),
                firstNonBlank(existing.layoutHelp(), incoming.layoutHelp()),
                firstNonBlank(existing.presetLabel(), incoming.presetLabel()),
                firstNonBlank(existing.presetHelp(), incoming.presetHelp()),
                mergeNotices(notices),
                existing.layout(),
                Math.min(existing.order(), incoming.order()),
                sortFieldLayouts(fieldLayouts),
                sortActions(actions),
                sortPresets(presets),
                true,
                existing.contributesGroupVisibility() || incoming.contributesGroupVisibility(),
                owners);
    }

    private static List<GuiConfigSectionNoticeSpec> mergeNotices(List<GuiConfigSectionNoticeSpec> notices) {
        Map<String, GuiConfigSectionNoticeSpec> byId = new LinkedHashMap<>();
        notices.stream()
                .sorted(Comparator
                        .comparingInt(GuiConfigSectionNoticeSpec::order)
                        .thenComparing(GuiConfigSectionNoticeSpec::noticeId)
                        .thenComparing(GuiConfigSectionNoticeSpec::text))
                .forEach(notice -> byId.merge(notice.noticeId(), notice, (first, next) ->
                        first.style().compareTo(next.style()) >= 0 ? first : next));
        return List.copyOf(byId.values());
    }

    private static String firstNonBlank(String first, String second) {
        return first == null || first.isBlank() ? (second == null ? "" : second) : first;
    }

    private static List<GuiConfigFieldLayoutSpec> sortFieldLayouts(List<GuiConfigFieldLayoutSpec> layouts) {
        return layouts.stream()
                .sorted(Comparator
                        .comparingInt(GuiConfigFieldLayoutSpec::order)
                        .thenComparing(GuiConfigFieldLayoutSpec::fieldKey))
                .toList();
    }

    private static List<GuiConfigActionSpec> sortActions(List<GuiConfigActionSpec> actions) {
        return actions.stream()
                .sorted(Comparator
                        .comparingInt(GuiConfigActionSpec::order)
                        .thenComparing(GuiConfigActionSpec::actionId))
                .toList();
    }

    private static List<GuiConfigPresetSpec> sortPresets(List<GuiConfigPresetSpec> presets) {
        return presets.stream()
                .sorted(Comparator
                        .comparingInt(GuiConfigPresetSpec::order)
                        .thenComparing(GuiConfigPresetSpec::presetId))
                .toList();
    }

    private static GuiConfigSectionSpec toSection(DesktopUiPluginSnapshot registered,
                                                  PluginTextResolver textResolver,
                                                  GuiConfigSectionContribution section,
                                                  Map<String, GroupEntry> customGroups,
                                                  Map<String, TrustedField> trustedFields,
                                                  List<WebRouteContribution> routes,
                                                  List<GuiConfigContributionDiagnostic> diagnostics) {
        if (section == null) {
            diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), null,
                    "null GUI config section contribution"));
            return null;
        }
        String sectionId = normalize(section.sectionId());
        if (sectionId == null) {
            diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), null,
                    "GUI config section id is blank"));
            return null;
        }
        String groupId = normalize(section.groupId());
        if (groupId == null) {
            diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                    "GUI config section group id is blank"));
            return null;
        }
        if (!ConfigFieldRegistry.hasGroupId(groupId) && !customGroups.containsKey(groupId)) {
            diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                    "GUI config section references unknown group id '" + groupId + "'"));
            return null;
        }
        if (section.layout() == null) {
            diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                    "GUI config section layout is null"));
            return null;
        }

        String title = optionalText(textResolver, sectionId, "section", "title",
                section.i18nNamespace(), section.titleKey(), diagnostics);
        if (title == null) {
            return null;
        }
        String help = optionalText(textResolver, sectionId, "section", "help",
                section.i18nNamespace(), section.helpKey(), diagnostics);
        if (help == null) {
            return null;
        }
        String layoutLabel = optionalText(textResolver, sectionId, "section", "layout label",
                section.i18nNamespace(), section.layoutLabelKey(), diagnostics);
        if (layoutLabel == null) {
            return null;
        }
        String layoutHelp = optionalText(textResolver, sectionId, "section", "layout help",
                section.i18nNamespace(), section.layoutHelpKey(), diagnostics);
        if (layoutHelp == null) {
            return null;
        }
        String presetLabel = optionalText(textResolver, sectionId, "section", "preset label",
                section.i18nNamespace(), section.presetLabelKey(), diagnostics);
        if (presetLabel == null) {
            return null;
        }
        String presetHelp = optionalText(textResolver, sectionId, "section", "preset help",
                section.i18nNamespace(), section.presetHelpKey(), diagnostics);
        if (presetHelp == null) {
            return null;
        }
        List<GuiConfigFieldLayoutSpec> fieldLayouts = fieldLayoutSpecs(
                registered, textResolver, sectionId, section.fieldLayouts(), trustedFields, diagnostics);
        List<GuiConfigActionSpec> actions = actionSpecs(
                registered, textResolver, sectionId, section.actions(), trustedFields, routes, diagnostics);
        List<GuiConfigPresetSpec> presets = presetSpecs(
                registered, textResolver, sectionId, section.presets(), trustedFields, diagnostics);
        List<GuiConfigSectionNoticeSpec> notices = noticeSpecs(
                registered, textResolver, sectionId, section.notices(), diagnostics);

        String groupLabel = ConfigFieldRegistry.groupLabel(groupId)
                .orElseGet(() -> customGroups.get(groupId).spec().label());
        int groupOrder = ConfigFieldRegistry.groupOrder(groupId)
                .orElseGet(() -> customGroups.get(groupId).spec().order());
        String scopedId = GuiConfigGroups.WORK_STORAGE.equals(groupId) ? registered.id() + "/" + sectionId : sectionId;
        return new GuiConfigSectionSpec(registered.id(), scopedId, groupId, groupLabel,
                groupOrder, title, help, layoutLabel, layoutHelp, presetLabel, presetHelp, notices,
                section.layout(), section.order(), fieldLayouts, actions, presets,
                section.mergeable(), section.contributesGroupVisibility());
    }

    private static List<GuiConfigSectionNoticeSpec> noticeSpecs(DesktopUiPluginSnapshot registered,
                                                                PluginTextResolver textResolver,
                                                                String sectionId,
                                                                List<GuiConfigSectionNoticeContribution> notices,
                                                                List<GuiConfigContributionDiagnostic> diagnostics) {
        Map<String, String> ownerByNoticeId = new LinkedHashMap<>();
        List<GuiConfigSectionNoticeSpec> accepted = new ArrayList<>();
        for (GuiConfigSectionNoticeContribution notice : notices) {
            if (notice == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "null GUI config section notice contribution"));
                continue;
            }
            String noticeId = normalize(notice.noticeId());
            if (noticeId == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "GUI config section notice id is blank"));
                continue;
            }
            String textKey = normalize(notice.textKey());
            if (textKey == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "GUI config section notice text key is blank: " + noticeId));
                continue;
            }
            String text = textResolver.sectionNoticeText(sectionId, notice.i18nNamespace(), textKey, diagnostics);
            if (text == null) {
                continue;
            }
            if (ownerByNoticeId.putIfAbsent(noticeId, registered.id()) != null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "duplicate GUI config section notice id '" + noticeId
                                + "' in section '" + sectionId + "'"));
                accepted.removeIf(item -> item.noticeId().equals(noticeId));
                continue;
            }
            accepted.add(new GuiConfigSectionNoticeSpec(noticeId, text, notice.style(), notice.order()));
        }
        return accepted.stream()
                .sorted(Comparator
                        .comparingInt(GuiConfigSectionNoticeSpec::order)
                        .thenComparing(GuiConfigSectionNoticeSpec::noticeId))
                .toList();
    }

    private static List<GuiConfigFieldLayoutSpec> fieldLayoutSpecs(DesktopUiPluginSnapshot registered,
                                                                   PluginTextResolver textResolver,
                                                                   String sectionId,
                                                                   List<GuiConfigFieldLayoutContribution> layouts,
                                                                   Map<String, TrustedField> trustedFields,
                                                                   List<GuiConfigContributionDiagnostic> diagnostics) {
        List<GuiConfigFieldLayoutSpec> accepted = new ArrayList<>();
        for (GuiConfigFieldLayoutContribution layout : layouts) {
            if (layout == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "null GUI config field layout contribution"));
                continue;
            }
            String fieldKey = normalize(layout.fieldKey());
            if (fieldKey == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "GUI config field layout field key is blank"));
                continue;
            }
            if (!sameOwnerField(registered.id(), fieldKey, trustedFields)) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        fieldReferenceMessage("field layout", fieldKey, registered.id(), trustedFields)));
                continue;
            }
            String cardLabel = optionalText(textResolver, sectionId, "field layout",
                    "card label", layout.i18nNamespace(), layout.cardLabelKey(), diagnostics);
            if (cardLabel == null) {
                continue;
            }
            accepted.add(new GuiConfigFieldLayoutSpec(
                    fieldKey, normalize(layout.cardId()), cardLabel, layout.order(), registered.id()));
        }
        return sortFieldLayouts(accepted);
    }

    private static List<GuiConfigActionSpec> actionSpecs(DesktopUiPluginSnapshot registered,
                                                         PluginTextResolver textResolver,
                                                         String sectionId,
                                                         List<GuiConfigActionContribution> actions,
                                                         Map<String, TrustedField> trustedFields,
                                                         List<WebRouteContribution> routes,
                                                         List<GuiConfigContributionDiagnostic> diagnostics) {
        Map<String, String> ownerByActionId = new LinkedHashMap<>();
        List<GuiConfigActionSpec> accepted = new ArrayList<>();
        for (GuiConfigActionContribution action : actions) {
            if (action == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "null GUI config action contribution"));
                continue;
            }
            String actionId = normalize(action.actionId());
            if (actionId == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "GUI config action id is blank"));
                continue;
            }
            String labelKey = normalize(action.labelKey());
            if (labelKey == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "GUI config action label key is blank: " + actionId));
                continue;
            }
            String endpoint = normalize(action.endpoint());
            if (endpoint == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "GUI config action endpoint is blank: " + actionId));
                continue;
            }
            if (!validGuiEndpoint(endpoint)) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "GUI config action endpoint must be a relative /api/gui/ path segment: " + actionId));
                continue;
            }
            if (!hasExactGuiPostRoute(routes, endpoint)) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "GUI config action endpoint '" + endpoint
                                + "' is not bound to an exact GUI POST route published by plugin '"
                                + registered.id() + "': " + actionId));
                continue;
            }
            String label = textResolver.actionText(sectionId, action.i18nNamespace(), labelKey,
                    "label", diagnostics);
            if (label == null) {
                continue;
            }
            String help = optionalText(textResolver, sectionId, "action", "help",
                    action.i18nNamespace(), action.helpKey(), diagnostics);
            if (help == null) {
                continue;
            }
            String sendingNotice = optionalText(textResolver, sectionId, "action", "sending notice",
                    action.i18nNamespace(), action.sendingNoticeKey(), diagnostics);
            if (sendingNotice == null) {
                continue;
            }
            List<GuiConfigActionPayloadField> payloadFields = validPayloadFields(
                    registered, sectionId, action.payloadFields(), trustedFields, diagnostics);
            if (payloadFields == null) {
                continue;
            }
            if (!validResultSummary(action.resultSummary())) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "GUI config action result summary contains an unsafe or invalid JSON path: " + actionId));
                continue;
            }
            if (action.resultSummary() != null && !action.resultSummary().selectionFieldKey().isBlank()) {
                String target = action.resultSummary().selectionFieldKey();
                if (!sameOwnerField(registered.id(), target, trustedFields)
                        || trustedFields.get(target).type() != FieldType.STRING) {
                    diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                            "GUI config selection must target an owned non-sensitive text field: " + actionId));
                    continue;
                }
            }
            List<GuiConfigActionResultRuleSpec> resultRules =
                    actionResultRules(registered, textResolver, sectionId, action.resultRules(),
                            action.resultSummary() != null, diagnostics);
            if (resultRules == null) {
                continue;
            }
            if (ownerByActionId.putIfAbsent(actionId, registered.id()) != null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "duplicate GUI config action id '" + actionId + "' in section '" + sectionId + "'"));
                accepted.removeIf(item -> item.actionId().equals(actionId));
                continue;
            }
            accepted.add(new GuiConfigActionSpec(actionId, label, help, normalize(action.cardId()), endpoint,
                    action.readTimeoutMillis() <= 0 ? 30_000 : action.readTimeoutMillis(),
                    action.order(), payloadFields, sendingNotice, resultRules, action.resultSummary(),
                    registered.id()));
        }
        return sortActions(accepted);
    }

    private static List<GuiConfigActionResultRuleSpec> actionResultRules(
            DesktopUiPluginSnapshot registered,
            PluginTextResolver textResolver,
            String sectionId,
            List<GuiConfigActionResultRule> rules,
            boolean hasSummary,
            List<GuiConfigContributionDiagnostic> diagnostics) {
        List<GuiConfigActionResultRuleSpec> accepted = new ArrayList<>();
        for (GuiConfigActionResultRule rule : rules) {
            if (rule == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "null GUI config action result rule"));
                continue;
            }
            String noticeKey = normalize(rule.noticeKey());
            if (noticeKey == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "GUI config action result rule notice key is blank"));
                continue;
            }
            if (!validActionResultConditions(rule.conditions(), hasSummary)
                    || !validActionResultArguments(rule.arguments(), hasSummary)) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "GUI config action result rule contains an unsafe or invalid condition or argument"));
                return null;
            }
            String notice = textResolver.actionText(sectionId, rule.i18nNamespace(), noticeKey,
                    "result notice", diagnostics);
            if (notice == null) {
                continue;
            }
            accepted.add(new GuiConfigActionResultRuleSpec(
                    notice, rule.order(), rule.conditions(), rule.arguments()));
        }
        return accepted.stream()
                .sorted(Comparator.comparingInt(GuiConfigActionResultRuleSpec::order))
                .toList();
    }

    private static boolean validActionResultConditions(List<GuiConfigActionResultCondition> conditions,
                                                       boolean hasSummary) {
        if (conditions == null) {
            return true;
        }
        return conditions.stream()
                .allMatch(condition -> condition != null
                        && condition.source() != null
                        && condition.operator() != null
                        && validActionResultReference(condition.source(), condition.path(), hasSummary));
    }

    private static boolean validActionResultArguments(List<GuiConfigActionResultArgument> arguments,
                                                      boolean hasSummary) {
        if (arguments == null) {
            return true;
        }
        return arguments.stream()
                .allMatch(argument -> argument != null
                        && argument.source() != null
                        && validActionResultReference(argument.source(), argument.path(), hasSummary));
    }

    private static List<GuiConfigActionPayloadField> validPayloadFields(DesktopUiPluginSnapshot registered,
                                                                        String sectionId,
                                                                        List<GuiConfigActionPayloadField> payloadFields,
                                                                        Map<String, TrustedField> trustedFields,
                                                                        List<GuiConfigContributionDiagnostic> diagnostics) {
        if (!top.sywyar.pixivdownload.plugin.api.gui.GuiConfigCredentialOrigins.validScopedPayload(payloadFields, key -> {
            if (!sameOwnerField(registered.id(), key, trustedFields)) return null;
            return switch (trustedFields.get(key).type()) {
                case STRING -> GuiConfigFieldType.STRING;
                case PASSWORD -> GuiConfigFieldType.PASSWORD;
                default -> GuiConfigFieldType.BOOL;
            };
        })) {
            diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                    "Scoped credential requires a valid same-owner string origin in the action payload"));
            return null;
        }
        List<GuiConfigActionPayloadField> accepted = new ArrayList<>();
        for (GuiConfigActionPayloadField field : payloadFields) {
            if (field == null
                    || normalize(field.payloadPath()) == null
                    || (normalize(field.fieldKey()) == null && field.literalValue().isBlank())) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "GUI config action payload field contains blank path and no field key or literal value"));
                return null;
            }
            String fieldKey = normalize(field.fieldKey());
            if (fieldKey != null && !sameOwnerField(registered.id(), fieldKey, trustedFields)) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        fieldReferenceMessage("action payload", fieldKey, registered.id(), trustedFields)));
                return null;
            }
            accepted.add(field);
        }
        return List.copyOf(accepted);
    }

    private static boolean validGuiEndpoint(String endpoint) {
        return endpoint != null
                && !endpoint.isBlank()
                && !endpoint.startsWith("/")
                && !endpoint.contains("://")
                && !endpoint.contains("?")
                && !endpoint.contains("#")
                && !endpoint.contains("\\")
                && java.util.Arrays.stream(endpoint.split("/"))
                .allMatch(part -> !part.isBlank() && !".".equals(part) && !"..".equals(part));
    }

    private static boolean hasExactGuiPostRoute(List<WebRouteContribution> routes, String endpoint) {
        String fullPath = "/api/gui/" + endpoint;
        return routes.stream().anyMatch(route -> fullPath.equals(route.pathPattern())
                && route.accessPolicy() == AccessPolicy.GUI
                && route.acceptsMethod(HttpMethod.POST));
    }

    private static boolean validResultSummary(top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultSummary summary) {
        return summary == null
                || (GuiConfigActionResultSafety.isSafeJsonPath(summary.arrayPath(), false)
                && GuiConfigActionResultSafety.isSafeJsonPath(summary.labelPath(), false)
                && GuiConfigActionResultSafety.isSafeJsonPath(summary.statusPath(), true)
                && GuiConfigActionResultSafety.isSafeJsonPath(summary.detailPath(), true));
    }

    private static boolean validActionResultReference(
            top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultSource source,
            String path,
            boolean hasSummary) {
        return switch (source) {
            case JSON -> GuiConfigActionResultSafety.isSafeJsonPath(path, false);
            case SUMMARY -> hasSummary && normalize(path) == null;
            case REACHABLE, HTTP_2XX, HTTP_STATUS, HTTP_STATUS_TEXT -> normalize(path) == null;
        };
    }

    private static List<GuiConfigPresetSpec> presetSpecs(DesktopUiPluginSnapshot registered,
                                                         PluginTextResolver textResolver,
                                                         String sectionId,
                                                         List<GuiConfigPresetContribution> presets,
                                                         Map<String, TrustedField> trustedFields,
                                                         List<GuiConfigContributionDiagnostic> diagnostics) {
        Map<String, String> ownerByPresetId = new LinkedHashMap<>();
        List<GuiConfigPresetSpec> accepted = new ArrayList<>();
        for (GuiConfigPresetContribution preset : presets) {
            if (preset == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "null GUI config preset contribution"));
                continue;
            }
            String presetId = normalize(preset.presetId());
            if (presetId == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "GUI config preset id is blank"));
                continue;
            }
            String labelKey = normalize(preset.labelKey());
            if (labelKey == null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "GUI config preset label key is blank: " + presetId));
                continue;
            }
            String label = textResolver.presetText(sectionId, preset.i18nNamespace(), labelKey,
                    "label", diagnostics);
            if (label == null) {
                continue;
            }
            String help = optionalText(textResolver, sectionId, "preset", "help",
                    preset.i18nNamespace(), preset.helpKey(), diagnostics);
            if (help == null) {
                continue;
            }
            if (!validPresetReferences(registered.id(), sectionId, preset, trustedFields, diagnostics)) {
                continue;
            }
            if (ownerByPresetId.putIfAbsent(presetId, registered.id()) != null) {
                diagnostics.add(new GuiConfigContributionDiagnostic(registered.id(), sectionId,
                        "duplicate GUI config preset id '" + presetId + "' in section '" + sectionId + "'"));
                accepted.removeIf(item -> item.presetId().equals(presetId));
                continue;
            }
            accepted.add(new GuiConfigPresetSpec(presetId, label, help, normalize(preset.cardId()), preset.order(),
                    normalize(preset.matchFieldKey()), preset.matchValue(), preset.values(), preset.lockedFieldKeys(),
                    preset.matchMode(), registered.id()));
        }
        return sortPresets(accepted);
    }

    private static boolean validPresetReferences(
            String pluginId,
            String sectionId,
            GuiConfigPresetContribution preset,
            Map<String, TrustedField> trustedFields,
            List<GuiConfigContributionDiagnostic> diagnostics) {
        String matchFieldKey = normalize(preset.matchFieldKey());
        if (matchFieldKey != null
                && !validPresetField(pluginId, sectionId, "match", matchFieldKey, trustedFields, diagnostics)) {
            return false;
        }
        for (String fieldKey : preset.values().keySet()) {
            if (!validPresetField(pluginId, sectionId, "value", fieldKey, trustedFields, diagnostics)) {
                return false;
            }
        }
        for (String fieldKey : preset.lockedFieldKeys()) {
            if (!validPresetField(pluginId, sectionId, "lock", fieldKey, trustedFields, diagnostics)) {
                return false;
            }
        }
        return true;
    }

    private static boolean validPresetField(
            String pluginId,
            String sectionId,
            String role,
            String fieldKey,
            Map<String, TrustedField> trustedFields,
            List<GuiConfigContributionDiagnostic> diagnostics) {
        String normalized = normalize(fieldKey);
        if (normalized == null || !sameOwnerField(pluginId, normalized, trustedFields)) {
            diagnostics.add(new GuiConfigContributionDiagnostic(pluginId, sectionId,
                    fieldReferenceMessage("preset " + role, normalized, pluginId, trustedFields)));
            return false;
        }
        TrustedField field = trustedFields.get(normalized);
        if (field.type() == FieldType.PASSWORD) {
            diagnostics.add(new GuiConfigContributionDiagnostic(pluginId, sectionId,
                    "GUI config preset " + role + " must not reference sensitive/PASSWORD field '"
                            + normalized + "'"));
            return false;
        }
        return true;
    }

    private static boolean sameOwnerField(
            String ownerPluginId,
            String fieldKey,
            Map<String, TrustedField> trustedFields) {
        TrustedField field = trustedFields.get(fieldKey);
        return field != null && ownerPluginId.equals(field.ownerPluginId());
    }

    private static String fieldReferenceMessage(
            String role,
            String fieldKey,
            String expectedOwner,
            Map<String, TrustedField> trustedFields) {
        TrustedField actual = fieldKey == null ? null : trustedFields.get(fieldKey);
        if (actual == null) {
            return "GUI config " + role + " references unavailable field '" + fieldKey + "'";
        }
        return "GUI config " + role + " references field '" + fieldKey + "' owned by '"
                + actual.ownerPluginId() + "'; expected owner '" + expectedOwner + "'";
    }

    private static String optionalText(PluginTextResolver textResolver,
                                       String diagnosticKey,
                                       String ownerType,
                                       String role,
                                       String namespace,
                                       String key,
                                       List<GuiConfigContributionDiagnostic> diagnostics) {
        String normalized = normalize(key);
        if (normalized == null) {
            return "";
        }
        return textResolver.text(diagnosticKey, ownerType, role, namespace, normalized, diagnostics);
    }

    private static String duplicateMessage(String key, String pluginId, String existingOwner) {
        if (CORE_OWNER.equals(existingOwner)) {
            return "duplicate GUI config key '" + key + "' from plugin '" + pluginId + "' conflicts with core";
        }
        return "duplicate GUI config key '" + key + "' from plugin '" + pluginId
                + "' conflicts with plugin '" + existingOwner + "'";
    }

    static FieldType mapFieldType(GuiConfigFieldType type, boolean sensitive) {
        if (sensitive || type == GuiConfigFieldType.PASSWORD) {
            return FieldType.PASSWORD;
        }
        return switch (type) {
            case PATH_DIR -> FieldType.PATH_DIR;
            case PATH_FILE -> FieldType.PATH_FILE;
            case PORT -> FieldType.PORT;
            case BOOL -> FieldType.BOOL;
            case INT -> FieldType.INT;
            case STRING, TIME, PASSWORD, DIRECTORY_TEMPLATE -> FieldType.STRING;
            case PATH_TEMPLATES -> FieldType.PATH_TEMPLATES;
            case ENUM -> FieldType.ENUM;
            case MULTI_ENUM -> FieldType.MULTI_ENUM;
        };
    }

    private static ConfigFieldSpec.Validator validator(GuiConfigFieldContribution field) {
        if (field.type() == GuiConfigFieldType.DIRECTORY_TEMPLATE) {
            return value -> {
                try {
                    top.sywyar.pixivdownload.guiswing.SwingHost.host().validateDirectoryTemplate(value);
                    return null;
                } catch (java.io.IOException invalid) { return invalid.getMessage(); }
            };
        }
        if (field.type() == GuiConfigFieldType.PORT) {
            return value -> {
                try {
                    int port = Integer.parseInt(value);
                    return port >= 1 && port <= 65535 ? null : GuiMessages.get("gui.config.validation.port-range");
                } catch (NumberFormatException e) {
                    return GuiMessages.get("gui.config.validation.valid-port");
                }
            };
        }
        if (field.type() != GuiConfigFieldType.INT || (field.minValue() == null && field.maxValue() == null)) {
            return value -> null;
        }
        return value -> {
            try {
                int parsed = Integer.parseInt(value);
                if (field.minValue() != null && parsed < field.minValue()) {
                    return field.minValue() == 1
                            ? GuiMessages.get("gui.config.validation.positive-int")
                            : GuiMessages.get("gui.config.validation.non-negative-int");
                }
                if (field.maxValue() != null && parsed > field.maxValue()) {
                    return GuiMessages.get("gui.config.validation.valid-int");
                }
                return null;
            } catch (NumberFormatException e) {
                return GuiMessages.get("gui.config.validation.valid-int");
            }
        };
    }

    static Predicate<ConfigSnapshot> predicate(List<GuiConfigCondition> conditions) {
        List<GuiConfigCondition> safe = conditions == null ? List.of() : List.copyOf(conditions);
        return snapshot -> {
            for (GuiConfigCondition condition : safe) {
                if (!matches(snapshot, condition)) {
                    return false;
                }
            }
            return true;
        };
    }

    private static boolean matches(ConfigSnapshot snapshot, GuiConfigCondition condition) {
        GuiConfigConditionOperator operator = condition.operator();
        return switch (operator) {
            case TRUE -> snapshot.isTrue(condition.key());
            case FALSE -> !snapshot.isTrue(condition.key());
            case EQUALS -> snapshot.equals(condition.key(), condition.value() == null ? "" : condition.value());
            case NOT_EQUALS -> !snapshot.equals(condition.key(), condition.value() == null ? "" : condition.value());
            case BLANK -> snapshot.get(condition.key()).isBlank();
            case NOT_BLANK -> snapshot.notBlank(condition.key());
        };
    }

    private static boolean validConditions(List<GuiConfigCondition> conditions) {
        if (conditions == null) {
            return true;
        }
        for (GuiConfigCondition condition : conditions) {
            if (condition == null || normalize(condition.key()) == null || condition.operator() == null) {
                return false;
            }
        }
        return true;
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String safeMessage(Throwable error) {
        if (error == null) {
            return "unknown";
        }
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    private record GroupEntry(String pluginId, ConfigGroupSpec spec) {
    }

    private record PluginContributions(DesktopUiPluginSnapshot registered,
                                       PluginTextResolver textResolver,
                                       List<GuiConfigContribution> contributions,
                                       List<WebRouteContribution> routes) {
    }

    private record AcceptedField(String pluginId, String key, ConfigFieldSpec spec,
                                 int groupOrder, int fieldOrder,
                                 List<GuiConfigCondition> enabledWhenConditions,
                                 List<GuiConfigCondition> visibleWhenConditions,
                                 List<GuiConfigCondition> requiredWhenConditions) {
        private AcceptedField {
            enabledWhenConditions = enabledWhenConditions == null
                    ? List.of()
                    : List.copyOf(enabledWhenConditions);
            visibleWhenConditions = visibleWhenConditions == null
                    ? List.of()
                    : List.copyOf(visibleWhenConditions);
        }
    }

    private record TrustedField(String ownerPluginId, FieldType type) {
    }

    private static final class PluginTextResolver {
        private final DesktopUiPluginSnapshot registered;

        private PluginTextResolver(DesktopUiPluginSnapshot registered) {
            this.registered = registered;
        }

        String groupText(String groupId, String explicitNamespace, String key,
                         List<GuiConfigContributionDiagnostic> diagnostics) {
            return text(groupId, "group", "label", explicitNamespace, key, diagnostics);
        }

        String fieldText(String fieldKey, String explicitNamespace, String key, String role,
                         List<GuiConfigContributionDiagnostic> diagnostics) {
            return text(fieldKey, "field", role, explicitNamespace, key, diagnostics);
        }

        String actionText(String sectionId, String explicitNamespace, String key, String role,
                          List<GuiConfigContributionDiagnostic> diagnostics) {
            return text(sectionId, "action", role, explicitNamespace, key, diagnostics);
        }

        String sectionNoticeText(String sectionId, String explicitNamespace, String key,
                                 List<GuiConfigContributionDiagnostic> diagnostics) {
            return text(sectionId, "section notice", "text", explicitNamespace, key, diagnostics);
        }

        String presetText(String sectionId, String explicitNamespace, String key, String role,
                          List<GuiConfigContributionDiagnostic> diagnostics) {
            return text(sectionId, "preset", role, explicitNamespace, key, diagnostics);
        }

        private String text(
                String diagnosticKey,
                String ownerType,
                String role,
                String explicitNamespace,
                String key,
                List<GuiConfigContributionDiagnostic> diagnostics
        ) {
            String namespace = normalize(explicitNamespace);
            if (namespace == null) namespace = registered.displayNamespace();
            try {
                return SwingHost.context().resolveText(
                        new DesktopUiText(namespace, key, key, List.of()));
            } catch (RuntimeException failure) {
                diagnostics.add(new GuiConfigContributionDiagnostic(
                        registered.id(),
                        diagnosticKey,
                        "GUI config " + ownerType + " " + role
                                + " text resolution failed for key '" + key + "': "
                                + safeMessage(failure)
                ));
                return null;
            }
        }
    }
}
