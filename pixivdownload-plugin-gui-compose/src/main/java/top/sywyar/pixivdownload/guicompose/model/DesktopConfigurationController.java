package top.sywyar.pixivdownload.guicompose.model;

import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigGroups;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiPluginSnapshot;

import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiHost;

import top.sywyar.pixivdownload.guicompose.model.GuiActionResponseSafety.ActionResult;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigCondition;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigCredentialOrigins;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionPayloadField;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionPayloadType;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultArgument;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultCondition;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultRule;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigEffect;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldType;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigGroupContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigPresetContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionLayout;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiDocument;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.TextStyle;
import top.sywyar.pixivdownload.guicompose.model.document.DesktopUiNode.TextToken;
import top.sywyar.pixivdownload.plugin.api.web.WebRouteContribution;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static top.sywyar.pixivdownload.guicompose.model.GuiActionResponseSafety.sanitizeActionText;
import static top.sywyar.pixivdownload.guicompose.model.DesktopUiNodes.*;

/**
 * 配置字段、插件配置贡献与宿主持久化事务的 Compose 界面控制器。
 */
final class DesktopConfigurationController {
    private static final Logger LOG = LoggerFactory.getLogger(DesktopConfigurationController.class);

    final ComposeDesktopUiModel owner;
    final DesktopUiHost host;
    private final Path configPath;
    final Map<String, String> formValues;
    final DesktopRepositorySettingsController repositories;
    final Map<FieldKey, String> values = new ConcurrentHashMap<>();
    final Map<FieldKey, String> savedValues = new ConcurrentHashMap<>();
    private final Map<FieldKey, Set<String>> draftCredentialScopes = new LinkedHashMap<>();
    private final Map<FieldKey, String> draftOrigins = new LinkedHashMap<>();
    private final Map<PresetGroup, String> selectedPresets = new LinkedHashMap<>();
    private final Map<FieldKey, String> presetMatchValues = new LinkedHashMap<>();
    private final DesktopConfigurationView view;
    private final DesktopConfigurationLoader loader;
    private SettingsPage cachedPage;

    volatile Set<FieldKey> storedCredentialFields = Set.of();
    volatile List<ConfigField> configFields = List.of();
    volatile List<ConfigSection> configSections = List.of();
    final Set<FieldKey> directoryRows = new LinkedHashSet<>();
    volatile boolean debugUnlocked;
    volatile Map<String, ConfigField> fieldBindings = Map.of();
    volatile String configNotice = "";
    volatile TextToken configNoticeToken;
    volatile TextStyle configNoticeStyle = TextStyle.BODY;
    volatile ActionChoices actionChoices;
    private volatile long actionRevision;
    volatile boolean autoStartSupported;
    volatile boolean autoStartEnabled;
    volatile String invalidRow = "";
    long locationRevision;
    volatile long credentialRevision;
    final Map<FieldKey, Long> credentialRevisions = new ConcurrentHashMap<>();
    final Set<FieldKey> clearedCredentials = ConcurrentHashMap.newKeySet();
    final DesktopDatabaseSettingsView database = new DesktopDatabaseSettingsView(this);
    final DesktopStorageMigrationView storageMigration = new DesktopStorageMigrationView(this);
    final DesktopEnvironmentTransferView transfer = new DesktopEnvironmentTransferView(this);

    DesktopConfigurationController(
            ComposeDesktopUiModel owner,
            DesktopUiHost host,
            Path configPath,
            Map<String, String> formValues
    ) {
        this.owner = owner;
        this.host = host;
        this.configPath = configPath;
        this.formValues = formValues;
        this.repositories = new DesktopRepositorySettingsController(
                owner,
                host,
                formValues
        );
        this.view = new DesktopConfigurationView(this);
        this.loader = new DesktopConfigurationLoader(this);
        this.autoStartSupported = host.autoStartSupported();
        this.autoStartEnabled = autoStartSupported && host.autoStartEnabled();
    }

    DesktopUiNode controlCenterPage(
            Map<String, Consumer<List<String>>> nextSelections,
            Map<String, Runnable> nextActions
    ) {
        SettingsPage page = cachedPage;
        if (page == null) {
            Map<String, Consumer<List<String>>> selections = new LinkedHashMap<>();
            Map<String, Runnable> actions = new LinkedHashMap<>();
            DesktopUiNode content = view.controlCenterPage(selections, actions);
            page = new SettingsPage(content, Map.copyOf(selections), Map.copyOf(actions));
            if (!owner.busy()) cachedPage = page;
        }
        nextSelections.putAll(page.selections());
        nextActions.putAll(page.actions());
        return page.content();
    }

    void invalidatePage() {
        cachedPage = null;
    }

    void locateCoreField(String key) {
        configFields.stream().filter(field -> field.key().owner() == null && field.spec().key().equals(key))
                .findFirst().ifPresent(view::locateField);
        invalidatePage();
    }

    void locateRow(String row) {
        formValues.put("settings.located", row);
        locationRevision++;
    }

    // 仅复用状态轮询之间的页面与绑定；交互、语言和来源换代由模型统一失效，不复制表单凭据。
    private record SettingsPage(
            DesktopUiNode content,
            Map<String, Consumer<List<String>>> selections,
            Map<String, Runnable> actions
    ) {
    }

    void coreValueSaved(String key, String value) {
        FieldKey field = new FieldKey(null, key);
        String previous = savedValues.put(field, value);
        values.compute(field, (ignored, draft) ->
                draft == null || Objects.equals(draft, previous) ? value : draft);
        invalidatePage();
    }

    Map<String, String> readCoreValues(java.util.Collection<String> keys) throws java.io.IOException {
        Map<String, String> result = new LinkedHashMap<>();
        for (var field : host.coreConfigFields()) {
            if (keys.contains(field.key()) && field.defaultValue() != null)
                result.put(field.key(), field.defaultValue());
        }
        result.putAll(host.applicationConfig().readAll(keys));
        return result;
    }

    void pluginValueSaved(String pluginId, String key, String value) {
        FieldKey field = new FieldKey(pluginId, key);
        if (Objects.equals(values.get(field), savedValues.get(field))) setDraftValue(field, value);
        savedValues.put(field, value);
        invalidatePage();
    }

    boolean acceptField(String binding, String value) {
        ConfigField field = fieldBindings.get(binding);
        if (field == null) return false;
        ActionChoices choices = actionChoices;
        if (!currentChoices(choices) || !field.key().equals(new FieldKey(
                choices.action().owner(),
                choices.action().spec().resultSummary().selectionFieldKey()
        ))) clearActionChoices();
        boolean pluginCredential = field.owner() != null && field.spec().sensitive();
        String draft = pluginCredential && value.isBlank() ? "" : value;
        setDraftValue(field.key(), draft);
        if (!draft.isEmpty()) clearedCredentials.remove(field.key());
        if (field.owner() == null) database.edited();
        if (invalidRow.equals(DesktopConfigurationFieldView.bindingId(field.key()) + ".row")) invalidRow = "";
        return true;
    }

    boolean acceptForm(String binding, String value) {
        if (transfer.accept(binding, value)) return true;
        if (!binding.startsWith("interface.") && !binding.startsWith("config.market."))
            return false;
        formValues.put(binding, value);
        repositories.acceptForm(binding, value);
        if ("interface.language".equals(binding)) applyLocale(value);
        return true;
    }

    void unlockDebug() {
        if (debugUnlocked) return;
        debugUnlocked = true;
        configNoticeStyle = TextStyle.BODY;
        configNotice = "";
        configNoticeToken = key("gui.config.notice.debug-unlocked");
        owner.rebuild();
    }

    void applyPreset(ConfigSection section, List<ConfigPreset> options, ConfigPreset preset) {
        clearActionChoices();
        options.forEach(option -> selectedPresets.remove(PresetGroup.of(section, option)));
        selectedPresets.put(PresetGroup.of(section, preset), preset.spec().presetId());
        preset.spec().values().forEach((key, value) -> setDraftValue(new FieldKey(preset.owner(), key), value));
        configNotice = "";
        configNoticeToken = null;
        owner.rebuild();
    }

    String selectedPresetId(ConfigSection section, ConfigPreset preset) {
        return selectedPresets.get(PresetGroup.of(section, preset));
    }

    String presetMatchValue(FieldKey field) {
        return presetMatchValues.getOrDefault(field, "");
    }

    private void rememberPresetInputs() {
        selectedPresets.clear();
        presetMatchValues.clear();
        for (var section : configSections) {
            for (var preset : section.presets()) {
                if (preset.spec().matchFieldKey() == null) continue;
                var key = new FieldKey(preset.owner(), preset.spec().matchFieldKey());
                presetMatchValues.put(key, values.getOrDefault(key, ""));
            }
        }
    }

    private record PresetGroup(String owner, String section, String card) {
        static PresetGroup of(ConfigSection section, ConfigPreset preset) {
            return new PresetGroup(preset.owner(), section.id(), preset.cardId());
        }
    }

    private void setDraftValue(FieldKey field, String value) {
        values.put(field, value);
        invalidateCredentialDrafts(field, false);
    }

    private void invalidateCredentialDrafts(FieldKey address, boolean finishEditing) {
        var credentials = draftCredentialScopes.get(address);
        if (credentials == null) return;
        String current = values.getOrDefault(address, "");
        // 输入过程中的无效地址可能只是同源路径替换的中间状态。
        if (!finishEditing && !GuiConfigCredentialOrigins.sameOrigin(current, current)) return;
        String previous = draftOrigins.put(address, current);
        if (!GuiConfigCredentialOrigins.originChanged(previous, current)) return;
        for (String key : credentials) {
            var credential = new FieldKey(address.owner(), key);
            clearedCredentials.remove(credential);
            if (!values.getOrDefault(credential, "").isEmpty()) {
                values.put(credential, "");
                credentialRevisions.merge(credential, 1L, Long::sum);
            }
        }
    }

    void runConfigAction(ConfigAction action) {
        action.spec().payloadFields().stream().map(GuiConfigActionPayloadField::credentialOriginFieldKey)
                .filter(Objects::nonNull).forEach(key -> invalidateCredentialDrafts(new FieldKey(action.owner(), key), true));
        configNoticeStyle = TextStyle.BODY;
        clearActionChoices();
        long revision = actionRevision;
        var source = actionSource(action);
        configNotice = "";
        configNoticeToken = action.sendingNotice() == null ? appToken(
                "gui.config.action.notice.sending",
                action.spec().actionId()
        ) : action.sendingNotice().token();
        owner.runBusy(() -> {
            try {
                Map<String, Object> payload = actionPayload(action);
                DesktopUiHost.GuiResponse response = host.guiPostJson(
                        action.spec().endpoint(),
                        payload,
                        action.readTimeoutMillis(),
                        action.owner()
                );
                configNoticeToken = actionNotice(action, response);
                configNoticeStyle = response.is2xx() ? TextStyle.BODY : TextStyle.ERROR;
                List<String> options = ActionResult.from(response, action.spec().resultSummary())
                        .selectionValues(action.spec().resultSummary());
                if (!options.isEmpty() && revision == actionRevision && source != null
                        && source.equals(actionSource(action))) {
                    actionChoices = new ActionChoices(action, source, revision, options);
                }
            } catch (Exception failure) {
                configNoticeStyle = TextStyle.ERROR;
                configNoticeToken = appToken(
                        "gui.config.action.notice.failed",
                        action.spec().actionId(),
                        safeMessage(failure)
                );
            }
        });
    }

    synchronized void clearActionChoices() {
        actionRevision++;
        actionChoices = null;
    }

    private DesktopUiPluginSnapshot.Fingerprint actionSource(ConfigAction action) {
        return owner.currentSources().stream().filter(source -> source.id().equals(action.owner()))
                .map(DesktopUiPluginSnapshot::fingerprint).findFirst().orElse(null);
    }

    boolean currentChoices(ActionChoices choices) {
        return choices != null && choices.revision() == actionRevision
                && choices.source().equals(actionSource(choices.action()));
    }

    void selectActionValue(ActionChoices choices, String value) {
        if (!currentChoices(choices) || !choices.options().contains(value)) return;
        FieldKey key = new FieldKey(choices.action().owner(), choices.action().spec().resultSummary().selectionFieldKey());
        ConfigField field = view.fields.field(key);
        if (field == null || field.spec().sensitive() || field.spec().type() != GuiConfigFieldType.STRING
                || !visible(field) || !enabled(field) || view.fields.lockedFields().contains(key)) return;
        try {
            host.requireSafeConfigValue(value);
        } catch (java.io.IOException failure) {
            clearActionChoices();
            configNoticeStyle = TextStyle.ERROR;
            configNoticeToken = appToken("gui.config.action.notice.failed", choices.action().spec().actionId(), "");
            owner.rebuild();
            return;
        }
        setDraftValue(key, value);
        owner.rebuild();
    }

    record ActionChoices(
            ConfigAction action,
            DesktopUiPluginSnapshot.Fingerprint source,
            long revision,
            List<String> options
    ) {}

    private Map<String, Object> actionPayload(ConfigAction action) throws Exception {
        Map<FieldKey, String> draft = Map.copyOf(values);
        Map<String, Object> payload = new LinkedHashMap<>();
        Map<String, String> credentials = null;
        for (GuiConfigActionPayloadField mapping : action.spec().payloadFields()) {
            String value;
            if (mapping.fieldKey() == null) {
                value = mapping.literalValue();
            } else {
                FieldKey key = new FieldKey(action.owner(), mapping.fieldKey());
                ConfigField field = view.fields.field(key);
                value = draft.getOrDefault(key, "");
                if (field != null && field.spec().sensitive() && value.isBlank()
                        && !clearedCredentials.contains(key)) {
                    if (mapping.credentialOriginFieldKey() != null) {
                        var addressKey = new FieldKey(action.owner(), mapping.credentialOriginFieldKey());
                        var address = view.fields.field(addressKey);
                        value = mapping.readSavedCredential(host, action.owner(), draft.get(addressKey),
                                address == null ? null : address.spec().defaultValue());
                    } else {
                        if (credentials == null) credentials = host.readCredentials(action.owner());
                        value = credentials.getOrDefault(mapping.fieldKey(), "");
                    }
                }
            }
            putPayload(
                    payload,
                    mapping.payloadPath(),
                    value,
                    mapping.valueType()
            );
        }
        return payload;
    }

    @SuppressWarnings("unchecked")
    private static void putPayload(
            Map<String, Object> root,
            String path,
            String value,
            GuiConfigActionPayloadType type
    ) {
        String[] parts = path.split("\\.");
        Map<String, Object> current = root;
        for (int i = 0; i < parts.length - 1; i++) {
            Object child = current.computeIfAbsent(
                    parts[i],
                    ignored -> new LinkedHashMap<String, Object>()
            );
            if (!(child instanceof Map<?, ?>))
                throw new IllegalArgumentException("Conflicting action payload path");
            current = (Map<String, Object>) child;
        }
        String leaf = parts[parts.length - 1];
        Object converted = switch (type) {
            case INT -> parseInt(value, 0);
            case BOOLEAN -> Boolean.parseBoolean(value);
            case STRING, ORIGIN_SCOPED_CREDENTIAL -> nullToEmpty(value);
        };
        if (current.putIfAbsent(leaf, converted) != null) {
            throw new IllegalArgumentException("Duplicate action payload path");
        }
    }

    private TextToken actionNotice(
            ConfigAction action,
            DesktopUiHost.GuiResponse response
    ) {
        ActionResult result = ActionResult.from(
                response,
                action.spec().resultSummary()
        );
        for (GuiConfigActionResultRule rule : action.spec().resultRules().stream().sorted(Comparator.comparingInt(
                GuiConfigActionResultRule::order)).toList()) {
            if (rule.conditions().stream().allMatch(condition -> matches(
                    result,
                    condition
            ))) {
                List<String> arguments = rule.arguments().stream().map(argument -> argumentValue(
                        result,
                        argument
                )).toList();
                String namespace = rule.i18nNamespace() == null ? action.namespace() : rule.i18nNamespace();
                return token(
                        namespace,
                        rule.noticeKey(),
                        rule.noticeKey(),
                        arguments
                );
            }
        }
        if (!response.reachable()) {
            return appToken(
                    "gui.config.action.notice.unreachable",
                    action.spec().actionId()
            );
        }
        if (response.is2xx()) {
            return appToken("gui.config.action.notice.success", action.spec().actionId());
        }
        return appToken(
                "gui.config.action.notice.failed",
                action.spec().actionId(),
                "HTTP " + response.status()
        );
    }

    private static boolean matches(
            ActionResult result,
            GuiConfigActionResultCondition condition
    ) {
        String actual = result.value(condition.source(), condition.path());
        return switch (condition.operator()) {
            case TRUE -> Boolean.parseBoolean(actual);
            case FALSE -> !Boolean.parseBoolean(actual);
            case EQUALS -> actual.equals(condition.value());
            case NOT_EQUALS -> !actual.equals(condition.value());
            case GREATER_THAN -> parseInt(actual, 0) > parseInt(condition.value(), 0);
            case CONTAINS -> actual.contains(condition.value());
            case BLANK -> actual.isBlank();
            case NOT_BLANK -> !actual.isBlank();
        };
    }

    private static String argumentValue(
            ActionResult result,
            GuiConfigActionResultArgument argument
    ) {
        String value = result.value(argument.source(), argument.path());
        return value.isBlank() ? sanitizeActionText(argument.defaultValue()) : value;
    }

    void saveConfiguration() {
        draftCredentialScopes.keySet().forEach(key -> invalidateCredentialDrafts(key, true));
        owner.runBusy(() -> saveConfiguration(false));
    }

    boolean databaseChanged() {
        return changedConfigurationFields().stream().anyMatch(field -> field.owner() == null
                && top.sywyar.pixivdownload.plugin.api.gui.DesktopDatabaseSettings.CONNECTION_KEYS.contains(field.spec().key()));
    }

    private void saveConfiguration(boolean symbolicRootPinned) {
        List<ConfigField> changed = changedConfigurationFields();
        boolean repositoriesChanged = repositories.changed();
        Map<String, String> interfaceValues = pendingInterfaceValues();
        boolean interfaceChanged = interfaceValues.entrySet().stream().anyMatch(entry -> !Objects.equals(
                entry.getValue(),
                savedValues.get(new FieldKey(null, entry.getKey()))
        ));
        if (!repositories.loaded()) {
            setConfigNotice(host.message(
                    "gui.config.market.repo.read-failed",
                    repositories.loadFailure()
            ), TextStyle.ERROR);
            return;
        }
        try {
            invalidRow = "";
            validate(changed);
            if (changed.isEmpty() && !repositoriesChanged && !interfaceChanged) {
                setConfigNotice(host.message("gui.config.notice.saved-no-change"));
                return;
            }
            ConfigField rootField = changed.stream().filter(field -> field.owner() == null && "download.root-folder".equals(
                    field.spec().key())).findFirst().orElse(null);
            if (!symbolicRootPinned && rootField != null) {
                String path = symbolicRootPathToPin(
                        savedValues.get(rootField.key()),
                        values.get(rootField.key())
                );
                if (path != null) {
                    showSymbolicRootPinDialog(path);
                    return;
                }
            }
            if (databaseChanged() && host.databaseSettings().isPresent()) {
                var submitted = Map.copyOf(values);
                var submittedClears = Set.copyOf(clearedCredentials);
                var submittedInterface = Map.copyOf(interfaceValues);
                var submittedRepositories = List.copyOf(repositories.entries());
                database.prepareMigration(() -> submitted.equals(values)
                        && submittedClears.equals(clearedCredentials)
                        && submittedInterface.equals(pendingInterfaceValues())
                        && submittedRepositories.equals(repositories.entries()), () -> {
                    try { persist(
                        changed.stream().filter(field -> field.owner() != null
                                || !top.sywyar.pixivdownload.plugin.api.gui.DesktopDatabaseSettings.CONNECTION_KEYS.contains(field.spec().key())).toList(),
                        repositoriesChanged, interfaceChanged ? interfaceValues : Map.of()); }
                    catch (GuiConfigCredentialOrigins.DraftOriginConflict conflict) { throw conflict; }
                    catch (Exception failure) { throw new java.io.IOException("CONFIG_SAVE_FAILED"); }
                });
                return;
            }
            Map<String, String> persistedCore = persist(
                    changed,
                    repositoriesChanged,
                    interfaceChanged ? interfaceValues : Map.of()
            );
            Set<String> hotKeys = new LinkedHashSet<>();
            boolean backendRestart = repositoriesChanged;
            boolean processRestart = interfaceChanged && !Objects.equals(
                    interfaceValues.get(
                            "app.gui-provider"),
                    savedProviderId()
            );
            for (ConfigField field : changed) {
                switch (field.spec().effect()) {
                    case HOT_RELOAD -> hotKeys.add(field.spec().key());
                    case BACKEND_RESTART -> backendRestart = true;
                    case PROCESS_RESTART -> processRestart = true;
                }
                if (field.spec().sensitive()) {
                    values.put(field.key(), "");
                    Set<FieldKey> stored = new LinkedHashSet<>(storedCredentialFields);
                    if (clearedCredentials.contains(field.key())) stored.remove(field.key());
                    else stored.add(field.key());
                    storedCredentialFields = Set.copyOf(stored);
                } else {
                    savedValues.put(field.key(), values.get(field.key()));
                }
            }
            for (ConfigField field : configFields) {
                if (field.owner() != null || !persistedCore.containsKey(field.spec().key())) continue;
                String value = persistedCore.get(field.spec().key());
                if (field.spec().sensitive()) {
                    values.put(field.key(), "");
                    Set<FieldKey> stored = new LinkedHashSet<>(storedCredentialFields);
                    if (value.isEmpty()) stored.remove(field.key()); else stored.add(field.key());
                    storedCredentialFields = Set.copyOf(stored);
                } else coreValueSaved(field.spec().key(), value);
            }
            clearedCredentials.clear();
            database.refresh();
            if (repositoriesChanged) repositories.markSaved();
            if (interfaceChanged) {
                interfaceValues.forEach((key, value) -> savedValues.put(
                        new FieldKey(null, key),
                        value
                ));
            }
            credentialRevision++;
            Map<String, String> savedCore = new LinkedHashMap<>();
            for (ConfigField field : changed) {
                if (field.owner() == null && !field.spec().sensitive())
                    savedCore.put(field.spec().key(), values.get(field.key()));
            }
            savedCore.putAll(interfaceValues);
            owner.coreConfigValuesSaved(savedCore);
            boolean hotReloaded = hotKeys.isEmpty() || host.guiPostJson(
                    "config/reload",
                    Map.of("changedKeys", List.copyOf(hotKeys)),
                    5_000
            ).is2xx();
            if (processRestart) {
                setConfigNotice(host.message("gui.config.notice.saved-process"), TextStyle.SUCCESS);
                showConfigurationRestartDialog(true);
            } else if (backendRestart) {
                setConfigNotice(host.message("gui.config.notice.saved"), TextStyle.SUCCESS);
                showConfigurationRestartDialog(false);
            } else {
                setConfigNotice(host.message(hotReloaded ? "gui.config.notice.saved-hot" : "gui.config.notice.saved-hot-failed"),
                        hotReloaded ? TextStyle.SUCCESS : TextStyle.WARNING);
            }
        } catch (GuiConfigCredentialOrigins.DraftOriginConflict conflict) {
            setConfigNotice(host.message("desktop.ui.config.credential-origin-changed"), TextStyle.ERROR);
        } catch (Exception failure) {
            setConfigNotice(host.message(
                    "gui.config.dialog.save-failed.message",
                    safeMessage(failure)
            ), TextStyle.ERROR);
        }
    }

    private List<ConfigField> changedConfigurationFields() {
        return configFields.stream().filter(field -> !field.spec().sensitive() ? !Objects.equals(
                values.get(field.key()),
                savedValues.get(field.key())
        ) : clearedCredentials.contains(field.key()) || (field.owner() == null
                ? !values.getOrDefault(field.key(), "").isEmpty()
                : !values.getOrDefault(field.key(), "").isBlank())).toList();
    }

    private static GuiConfigEffect strongestEffect(List<GuiConfigEffect> effects) {
        if (effects.contains(GuiConfigEffect.PROCESS_RESTART))
            return GuiConfigEffect.PROCESS_RESTART;
        if (effects.contains(GuiConfigEffect.BACKEND_RESTART))
            return GuiConfigEffect.BACKEND_RESTART;
        return GuiConfigEffect.HOT_RELOAD;
    }

    int pendingConfigurationChangeCount() {
        int count = changedConfigurationFields().size();
        if (repositories.changed()) count++;
        for (Map.Entry<String, String> entry : pendingInterfaceValues().entrySet()) {
            if (!Objects.equals(
                    entry.getValue(),
                    savedValues.get(new FieldKey(null, entry.getKey()))
            )) count++;
        }
        return count;
    }

    List<DesktopUiNode.SettingChange> pendingChanges() {
        List<DesktopUiNode.SettingChange> changes = new ArrayList<>();
        for (ConfigField field : changedConfigurationFields()) {
            boolean secret = field.spec().sensitive();
            changes.add(new DesktopUiNode.SettingChange(
                    DesktopConfigurationFieldView.bindingId(field.key()) + ".row",
                    token(field.namespace(), field.spec().labelKey(), field.spec().key()),
                    secret ? composeText("gui.compose.settings.secret-hidden") : changeValue(savedValues.getOrDefault(field.key(), "")),
                    secret ? clearedCredentials.contains(field.key()) ? key("gui.credential.status.clear-pending")
                            : composeText("gui.compose.settings.secret-replaced") : changeValue(values.getOrDefault(field.key(), "")),
                    DesktopConfigurationFieldView.effectNode("change", field.spec().effect()).text()));
        }
        Map<String, String> labels = Map.of(
                "app.language", "language", "app.gui-provider", "provider",
                "app.theme", "theme");
        pendingInterfaceValues().forEach((key, value) -> {
            String before = savedValues.getOrDefault(new FieldKey(null, key), "");
            if (!Objects.equals(before, value)) changes.add(new DesktopUiNode.SettingChange(
                    "interface." + labels.get(key) + ".row", key("gui.interface." + labels.get(key) + ".label"),
                    changeValue(before), changeValue(value), DesktopConfigurationFieldView.effectNode("change",
                    key.equals("app.gui-provider") ? GuiConfigEffect.PROCESS_RESTART : GuiConfigEffect.HOT_RELOAD).text()));
        });
        if (repositories.changed()) changes.add(new DesktopUiNode.SettingChange("config.market.repositories",
                key("gui.config.scope.plugin-market-settings"), null, null,
                DesktopConfigurationFieldView.effectNode("change", GuiConfigEffect.BACKEND_RESTART).text()));
        return List.copyOf(changes);
    }

    private static TextToken changeValue(String value) {
        return TextToken.raw(value.isBlank() ? "—" : value);
    }

    private static TextToken composeText(String key) {
        return new TextToken("gui-compose", key, "", List.of());
    }

    GuiConfigEffect pendingConfigurationEffect() {
        List<GuiConfigEffect> effects = changedConfigurationFields().stream().map(field -> field.spec().effect()).collect(
                java.util.stream.Collectors.toCollection(ArrayList::new));
        if (repositories.changed()) effects.add(GuiConfigEffect.BACKEND_RESTART);
        Map<String, String> interfaceValues = pendingInterfaceValues();
        if (interfaceValues.entrySet().stream().anyMatch(entry -> !Objects.equals(
                entry.getValue(),
                savedValues.get(new FieldKey(null, entry.getKey()))
        ))) {
            effects.add(Objects.equals(
                    interfaceValues.get("app.gui-provider"),
                    savedProviderId()
            ) ? GuiConfigEffect.HOT_RELOAD : GuiConfigEffect.PROCESS_RESTART);
        }
        return strongestEffect(effects);
    }

    private String symbolicRootPathToPin(String oldValue, String newValue) {
        try {
            String oldRoot = host.normalizeRootFolder(oldValue);
            if (Path.of(oldRoot).isAbsolute()) return null;
            Path oldAbsolute = Path.of(oldRoot).toAbsolutePath().normalize();
            Path newAbsolute = Path.of(host.normalizeRootFolder(newValue)).toAbsolutePath().normalize();
            if (oldAbsolute.equals(newAbsolute)) return null;
        } catch (RuntimeException ignored) {
            return null;
        }

        DesktopUiHost.GuiResponse response = host.guiGet("path-prefixes", 10_000);
        if (!response.reachable() || !response.is2xx() || response.body() == null) {
            LOG.warn(host.message("gui.config.log.symbolic-pin.status-unavailable"));
            return null;
        }
        try {
            DesktopUiHost.GuiValue body = response.body();
            if (!body.path("symbolicReferenced").asBoolean(false)) return null;
            for (DesktopUiHost.GuiValue prefix : body.path("prefixes")) {
                if (prefix.path("symbolic").asBoolean(false)) {
                    String path = prefix.path("path").asText("");
                    return path.isBlank() ? null : path;
                }
            }
        } catch (RuntimeException failure) {
            LOG.warn(
                    host.message("gui.config.log.symbolic-pin.status-unavailable"),
                    failure
            );
        }
        return null;
    }

    private void showSymbolicRootPinDialog(String path) {
        owner.showDialog(
                "config.symbolic-pin",
                "gui.config.symbolic-pin.title",
                DesktopUiDocument.DialogStyle.WARNING,
                (nextActions, dismissAction, dismiss) -> dialogContent(
                        "config.symbolic-pin.content",
                        new DesktopUiNode.Text(
                                "config.symbolic-pin.message",
                                appToken("gui.config.symbolic-pin.message", path),
                                TextStyle.BODY,
                                true,
                                false
                        ),
                        row(
                                "config.symbolic-pin.actions",
                                button(
                                        "config.symbolic-pin.confirm",
                                        "config.symbolic-pin.confirm",
                                        "desktop.ui.action.confirm",
                                        !owner.busy(),
                                        nextActions,
                                        () -> pinSymbolicRootAndSave(path)
                                ),
                                button(
                                        "config.symbolic-pin.cancel",
                                        "config.symbolic-pin.cancel",
                                        "desktop.ui.action.cancel",
                                        !owner.busy(),
                                        nextActions,
                                        () -> {
                                            owner.closeDialog();
                                            setConfigNotice(host.message(
                                                    "gui.config.symbolic-pin.cancelled"));
                                            owner.rebuild();
                                        }
                                )
                        )
                ),
                620,
                0
        );
    }

    private void pinSymbolicRootAndSave(String path) {
        owner.closeDialog();
        owner.runBusy(() -> {
            String reason = "gui.migrate-dir.error.unreachable";
            try {
                DesktopUiHost.GuiResponse response = host.guiPostJson(
                        "path-prefixes/pin",
                        Map.of("path", path),
                        15_000
                );
                if (response.reachable() && response.is2xx() && response.body() != null && response.body().path(
                        "success").asBoolean(false)) {
                    saveConfiguration(true);
                    return;
                }
                if (response.body() != null) reason = DesktopDirectoryMigrationController.reasonKey(
                        response.body().path("errors").path(0).path("reason").asText(""));
                String detail = response.reachable() ? Integer.toString(response.status()) : "unreachable";
                LOG.warn(host.message("gui.config.log.symbolic-pin.failed", detail));
            } catch (RuntimeException failure) {
                LOG.warn(
                        host.message("gui.config.log.symbolic-pin.failed", safeMessage(failure)),
                        failure
                );
            }
            owner.showDialog(
                    "config.symbolic-pin.failed",
                    "gui.dialog.error.title",
                    appToken("gui.config.symbolic-pin.failed", host.message(reason)),
                    DesktopUiDocument.DialogStyle.ERROR
            );
        });
    }

    private void showConfigurationRestartDialog(boolean processRestart) {
        String title = processRestart ? "gui.action.restart-application" : "gui.action.restart-service";
        String message = processRestart ? "gui.config.dialog.process-restart-required.message" : "gui.status.dialog.restart.confirm.message";
        owner.showDialog(
                "config.restart",
                title,
                DesktopUiDocument.DialogStyle.QUESTION,
                (nextActions, dismissAction, dismiss) -> dialogContent(
                        "config.restart.content",
                        text("config.restart.message", message, TextStyle.BODY),
                        row(
                                "config.restart.actions",
                                button(
                                        "config.restart.confirm",
                                        "config.restart.confirm",
                                        title,
                                        true,
                                        nextActions,
                                        processRestart ? this::restartApplicationAfterConfigSave : this::restartBackendAfterConfigSave
                                ),
                                button(
                                        "config.restart.later",
                                        dismissAction,
                                        "gui.action.restart-later",
                                        true,
                                        nextActions,
                                        dismiss
                                )
                        )
                ),
                500,
                0
        );
    }

    private void restartApplicationAfterConfigSave() {
        owner.closeDialog();
        owner.runBusy(() -> {
            boolean accepted = host.restartApplication();
            setConfigNotice(host.message(accepted ? "gui.config.notice.process-restarting" : "desktop.ui.action.failed"),
                    accepted ? TextStyle.BODY : TextStyle.ERROR);
        });
    }

    private void restartBackendAfterConfigSave() {
        owner.closeDialog();
        try {
            boolean accepted = host.restartBackend(owner::rebuild);
            setConfigNotice(host.message(accepted ? "gui.config.notice.restarting" : "gui.message.backend-busy"),
                    accepted ? TextStyle.BODY : TextStyle.WARNING);
        } catch (RuntimeException failure) {
            LOG.warn(
                    host.message("gui.status.log.restart-request.failed", safeMessage(failure)),
                    failure
            );
            setConfigNotice(host.message("gui.message.backend-busy"), TextStyle.ERROR);
        }
        owner.rebuild();
    }

    private Map<String, String> persist(
            List<ConfigField> changed,
            boolean repositoriesChanged,
            Map<String, String> interfaceValues
    ) throws Exception {
        Map<FieldKey, String> draft = Map.copyOf(values);
        Map<String, String> result = new LinkedHashMap<>();
        host.applicationConfig().withWriteLock(() -> result.putAll(persistLocked(changed, repositoriesChanged, interfaceValues, draft)));
        return result;
    }

    private Map<String, String> persistLocked(
            List<ConfigField> changed,
            boolean repositoriesChanged,
            Map<String, String> interfaceValues,
            Map<FieldKey, String> draft
    ) throws java.io.IOException {
        Map<DesktopUiHost.ConfigFile, Map<String, String>> normal = new LinkedHashMap<>();
        Map<String, Map<String, String>> pluginValues = new LinkedHashMap<>();
        Map<String, Map<String, String>> secrets = new LinkedHashMap<>();
        for (ConfigField field : changed) {
            String value = host.requireSafeConfigValue(clearedCredentials.contains(field.key())
                    ? "" : draft.getOrDefault(field.key(), ""));
            if (field.spec().sensitive() && field.owner() != null) {
                secrets.computeIfAbsent(
                        field.owner(),
                        ignored -> new LinkedHashMap<>()
                ).put(host.requireSafeConfigKey(field.spec().key()), value);
            } else {
                Map<String, String> target = field.owner() == null
                        ? normal.computeIfAbsent(host.applicationConfig(), ignored -> new LinkedHashMap<>())
                        : pluginValues.computeIfAbsent(field.owner(), ignored -> new LinkedHashMap<>());
                target.put(host.requireSafeConfigKey(field.spec().key()), value);
            }
        }
        pluginValues.forEach((plugin, entries) -> normal.put(host.pluginConfig(plugin), entries));
        DesktopUiHost.ConfigFile applicationConfig = host.applicationConfig();
        if (!interfaceValues.isEmpty()) {
            Map<String, String> applicationValues = normal.computeIfAbsent(
                    applicationConfig,
                    ignored -> new LinkedHashMap<>()
            );
            for (Map.Entry<String, String> entry : interfaceValues.entrySet()) {
                applicationValues.put(
                        host.requireSafeConfigKey(entry.getKey()),
                        host.requireSafeConfigValue(entry.getValue())
                );
            }
        }
        if (repositoriesChanged) {
            host.readPluginRepositories(applicationConfig);
            normal.computeIfAbsent(applicationConfig, ignored -> new LinkedHashMap<>());
        }
        var databaseSettings = host.databaseSettings();
        if (databaseSettings.isPresent() && normal.containsKey(applicationConfig)) {
            normal.put(applicationConfig, databaseSettings.get().prepare(normal.get(applicationConfig)));
        }
        Map<DesktopUiHost.ConfigFile, DesktopUiHost.ConfigSnapshot> snapshots = new LinkedHashMap<>();
        for (DesktopUiHost.ConfigFile file : normal.keySet()) snapshots.put(
                file,
                file.snapshot()
        );
        var retired = GuiConfigCredentialOrigins.saveDraft(host, owner.currentSources(), pluginValues, secrets,
                (plugin, key) -> draft.get(new FieldKey(plugin, key)), () -> {
                    Map<String, DesktopUiHost.CredentialSnapshot> credentialSnapshots = new LinkedHashMap<>();
                    for (String owner : secrets.keySet())
                        credentialSnapshots.put(owner, host.snapshotCredentials(owner));
                    try {
                        for (Map.Entry<DesktopUiHost.ConfigFile, Map<String, String>> entry : normal.entrySet()) {
                            if (!entry.getValue().isEmpty())
                                entry.getKey().writeAll(entry.getValue());
                        }
                        for (Map.Entry<String, Map<String, String>> entry : secrets.entrySet()) {
                            host.updateCredentials(entry.getKey(), entry.getValue());
                        }
                        if (repositoriesChanged) {
                            host.writePluginRepositories(applicationConfig, repositories.entries());
                        }
                    } catch (Exception failure) {
                        for (Map.Entry<DesktopUiHost.ConfigFile, DesktopUiHost.ConfigSnapshot> entry : snapshots.entrySet()) {
                            try {
                                entry.getKey().restore(entry.getValue());
                            } catch (Exception rollback) {
                                failure.addSuppressed(rollback);
                            }
                        }
                        for (Map.Entry<String, DesktopUiHost.CredentialSnapshot> entry : credentialSnapshots.entrySet()) {
                            try {
                                host.restoreCredentials(entry.getKey(), entry.getValue());
                            } catch (Exception rollback) {
                                failure.addSuppressed(rollback);
                            }
                        }
                        throw failure;
                    }
                }
        );
        if (!retired.isEmpty()) {
            var stored = new LinkedHashSet<>(storedCredentialFields);
            retired.forEach((plugin, keys) -> keys.forEach(key -> stored.remove(new FieldKey(plugin, key))));
            storedCredentialFields = Set.copyOf(stored);
        }
        return normal.getOrDefault(applicationConfig, Map.of());
    }

    private void validate(List<ConfigField> fields) throws Exception {
        Set<ConfigField> changed = Set.copyOf(fields);
        Map<String, Map<String, String>> drafts = new LinkedHashMap<>();
        for (ConfigField field : configFields) {
            drafts.computeIfAbsent(field.owner(), ignored -> new LinkedHashMap<>())
                    .put(field.spec().key(), values.getOrDefault(field.key(), field.spec().defaultValue()));
        }
        var plugins = owner.currentSources();
        Map<String, Set<String>> missingByOwner = new LinkedHashMap<>();
        for (ConfigField field : configFields) {
            try {
                GuiConfigFieldContribution spec = field.spec();
                String plugin = field.owner();
                boolean missing;
                if (plugin == null) {
                    missing = spec.missingRequiredValue(drafts.get(null));
                } else {
                    if (!missingByOwner.containsKey(plugin)) {
                        var cleared = clearedCredentials.stream().filter(key -> plugin.equals(key.owner()))
                                .map(FieldKey::key).collect(java.util.stream.Collectors.toSet());
                        missingByOwner.put(plugin, GuiConfigCredentialOrigins.missingRequiredFields(
                                host, plugins, plugin, drafts.get(plugin), cleared));
                    }
                    missing = missingByOwner.get(plugin).contains(spec.key());
                }
                if (missing) {
                    throw new IllegalArgumentException(host.message("desktop.ui.config.required"));
                }
                if (!changed.contains(field)) continue;
                String value = values.getOrDefault(field.key(), "");
                host.requireSafeConfigKey(spec.key());
                host.requireSafeConfigValue(value);
                if (field.owner() == null) {
                    host.validateCoreConfigValue(spec.key(), value);
                }
                if (spec.type() == GuiConfigFieldType.DIRECTORY_TEMPLATE) host.validateDirectoryTemplate(value);
                if (spec.type() == GuiConfigFieldType.PORT) {
                    int port = Integer.parseInt(value);
                    if (port < 1 || port > 65_535) throw new IllegalArgumentException(spec.key());
                }
                if (spec.type() == GuiConfigFieldType.INT) {
                    int number = Integer.parseInt(value);
                    if (spec.minValue() != null && number < spec.minValue())
                        throw new IllegalArgumentException(spec.key());
                    if (spec.maxValue() != null && number > spec.maxValue())
                        throw new IllegalArgumentException(spec.key());
                }
                if (spec.type() == GuiConfigFieldType.ENUM && !spec.enumValues().contains(value)) {
                    throw new IllegalArgumentException(spec.key());
                }
                if (spec.type() == GuiConfigFieldType.MULTI_ENUM
                        && !GuiConfigFieldType.validMultiSelection(value, spec.enumValues())) {
                    throw new IllegalArgumentException(spec.key());
                }
                if (spec.key().startsWith("maintenance.") && spec.key().endsWith(".time") && !host.validMaintenanceTime(value)) {
                    throw new IllegalArgumentException(spec.key());
                }
            } catch (Exception failure) {
                ConfigField invalid = field;
                if (failure instanceof java.io.IOException && field.owner() != null && !missingByOwner.containsKey(field.owner())) {
                    invalid = configFields.stream().filter(candidate -> field.owner().equals(candidate.owner())
                            && candidate.spec().sensitive()).findFirst().orElse(field);
                }
                invalidRow = DesktopConfigurationFieldView.bindingId(invalid.key()) + ".row";
                view.locateField(invalid);
                throw failure;
            }
        }
    }

    void clearCredential(ConfigField field) {
        if (!field.spec().sensitive()) return;
        values.put(field.key(), "");
        boolean core = field.owner() == null;
        if (core || storedCredentialFields.contains(field.key())) clearedCredentials.add(field.key());
        credentialRevisions.merge(field.key(), 1L, Long::sum);
        clearActionChoices();
        if (core) database.edited();
        if (invalidRow.equals(DesktopConfigurationFieldView.bindingId(field.key()) + ".row")) invalidRow = "";
        owner.rebuild();
    }

    void updateAutoStart(boolean enabled) {
        if (!autoStartSupported || enabled == autoStartEnabled) return;
        owner.runBusy(() -> {
            try {
                host.setAutoStartEnabled(enabled);
                autoStartEnabled = enabled;
                setConfigNotice(host.message(enabled ? "gui.config.autostart.notice.enabled" : "gui.config.autostart.notice.disabled"),
                        TextStyle.SUCCESS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                LOG.warn(
                        host.message(
                                "gui.config.log.autostart.apply-failed",
                                enabled,
                                safeMessage(interrupted)
                        ),
                        interrupted
                );
                setConfigNotice(host.message("desktop.ui.tools.operation-failed"), TextStyle.ERROR);
            } catch (Exception failure) {
                LOG.warn(
                        host.message(
                                "gui.config.log.autostart.apply-failed",
                                enabled,
                                safeMessage(failure)
                        ),
                        failure
                );
                setConfigNotice(host.message("desktop.ui.tools.operation-failed"), TextStyle.ERROR);
            }
        });
    }

    void openConfigFile() {
        owner.runBusy(() -> {
            try {
                host.openLocalPath(configPath);
            } catch (Exception failure) {
                LOG.warn(
                        host.message(
                                "gui.config.log.open-file-failed",
                                configPath,
                                safeMessage(failure)
                        ),
                        failure
                );
                owner.showDialog(
                        "config.open-failed",
                        "gui.dialog.error.title",
                        "desktop.ui.tools.operation-failed",
                        DesktopUiDocument.DialogStyle.ERROR
                );
            }
        });
    }

    void requestConfigurationReset() {
        owner.showDialog(
                "config.reset.dialog",
                "gui.config.dialog.reset-confirm.title",
                DesktopUiDocument.DialogStyle.QUESTION,
                (nextActions, dismissAction, dismiss) -> dialogContent(
                        "config.reset.content",
                        text(
                                "config.reset.message",
                                "gui.config.dialog.reset-confirm.message",
                                TextStyle.BODY
                        ),
                        row(
                                "config.reset.actions",
                                button(
                                        "config.reset.confirm",
                                        "config.reset.confirm",
                                        "gui.button.reset-defaults",
                                        true,
                                        nextActions,
                                        () -> {
                                            owner.closeDialog();
                                            resetConfiguration();
                                        }
                                ),
                                button(
                                        "config.reset.cancel",
                                        dismissAction,
                                        "desktop.ui.action.cancel",
                                        true,
                                        nextActions,
                                        dismiss
                                )
                        )
                ),
                480,
                0
        );
    }

    private void resetConfiguration() {
        for (ConfigField field : configFields) setDraftValue(
                field.key(),
                field.spec().defaultValue()
        );
        rememberPresetInputs();
        setConfigNotice("");
        owner.rebuild();
    }

    void reloadConfiguration() {
        if (pendingConfigurationChangeCount() == 0) {
            discardAndReloadConfiguration();
            return;
        }
        owner.showDialog(
                "config.reload.dialog", "desktop.ui.action.reload", DesktopUiDocument.DialogStyle.QUESTION,
                (nextActions, dismissAction, dismiss) -> dialogContent(
                        "config.reload.content",
                        new DesktopUiNode.Text("config.reload.message",
                                new TextToken("gui-compose", "gui.compose.settings.reload-warning", "", List.of()),
                                TextStyle.BODY, true, false),
                        row("config.reload.actions",
                                button("config.reload.cancel", dismissAction, "desktop.ui.action.cancel",
                                        true, nextActions, dismiss),
                                button("config.reload.confirm", "config.reload.confirm", "desktop.ui.action.reload",
                                        true, nextActions, () -> {
                                            owner.closeDialog();
                                            discardAndReloadConfiguration();
                                        }))
                ), 480, 0
        );
    }

    private void discardAndReloadConfiguration() {
        clearedCredentials.clear();
        database.edited();
        List.of("interface.language", "interface.provider", "interface.theme")
                .forEach(formValues::remove);
        invalidRow = "";
        credentialRevision++;
        load();
        setConfigNotice("");
        applyLocale(selected("app.language", "follow-system"));
    }

    private Map<String, String> pendingInterfaceValues() {
        return normalizeInterfaceValues(Map.of(
                "app.language",
                selected("app.language", "follow-system"),
                "app.gui-provider",
                selectedProvider(),
                "app.theme",
                selected("app.theme", "system")
        ));
    }

    Map<String, String> normalizeInterfaceValues(Map<String, String> preferences) {
        String language = preferences.getOrDefault("app.language", "follow-system");
        if (!"follow-system".equals(language) && host.matchLocale(language).isEmpty())
            language = "follow-system";
        Set<String> availableProviders = owner.currentSources().stream().filter(source -> source.desktopUiProvider()).map(
                DesktopUiPluginSnapshot::id).collect(java.util.stream.Collectors.toSet());
        String provider = preferences.getOrDefault("app.gui-provider", owner.selectedProviderId());
        if (!availableProviders.contains(provider)) provider = owner.selectedProviderId();
        Set<String> availableThemes = view.fields.themeOptions(provider).stream().map(DesktopUiNode.Option::id).collect(
                java.util.stream.Collectors.toSet());
        String theme = preferences.getOrDefault("app.theme", "system");
        if (!availableThemes.contains(theme)) theme = "system";
        return Map.of(
                "app.language",
                language,
                "app.gui-provider",
                provider,
                "app.theme",
                theme
        );
    }

    private void applyLocale(String tag) {
        if (tag == null || tag.isBlank() || "follow-system".equals(tag)) host.detectSystemLocale();
        else host.matchLocale(tag).ifPresent(locale -> Locale.setDefault(locale.toLocale()));
        owner.rebuild();
    }

    synchronized void load() {
        loader.load();
        rememberPresetInputs();
        draftCredentialScopes.clear();
        draftOrigins.clear();
        for (var source : owner.currentSources()) {
            GuiConfigCredentialOrigins.fields(source.configContributions()).forEach((address, credentials) -> {
                var field = new FieldKey(source.id(), address);
                if (view.fields.field(field) != null) {
                    draftCredentialScopes.put(field, credentials);
                    draftOrigins.put(field, values.getOrDefault(field, ""));
                }
            });
        }
    }

    String themePreference() {
        return selected("app.theme", "system");
    }

    DesktopUiHost.FfmpegProxy proxySettings() {
        try {
            Map<String, String> values = readCoreValues(List.of(
                    "proxy.enabled",
                    "proxy.host",
                    "proxy.port"
            ));
            boolean enabled = Boolean.parseBoolean(values.getOrDefault(
                    "proxy.enabled",
                    "false"
            ));
            String proxyHost = values.getOrDefault("proxy.host", host.defaultProxyHost());
            int proxyPort = Integer.parseInt(values.getOrDefault("proxy.port", Integer.toString(host.defaultProxyPort())).trim());
            return new DesktopUiHost.FfmpegProxy(
                    enabled,
                    proxyHost,
                    proxyPort
            );
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    boolean selectedProvider(String group, String plugin) {
        if (plugin == null || !GuiConfigGroups.WORK_STORAGE.equals(group)) return true;
        String selector = values.get(new FieldKey(null, DesktopUiHost.WORK_STORAGE_SELECTOR));
        return host.workStorageProvider(selector).filter(plugin::equals).isPresent();
    }

    boolean visible(ConfigField field) {
        return (field.group() == null || field.group().visibleInTabs()) && selectedProvider(field.spec().groupId(), field.owner()) && (!"debug.enabled".equals(field.spec().key()) || debugUnlocked) && conditions(
                field,
                field.spec().visibleWhen()
        );
    }

    boolean enabled(ConfigField field) {
        return conditions(field, field.spec().enabledWhen());
    }

    private boolean conditions(
            ConfigField field,
            List<GuiConfigCondition> conditions
    ) {
        if (conditions == null) return true;
        for (GuiConfigCondition condition : conditions) {
            if (condition == null || condition.operator() == null) return false;
            String actual = values.getOrDefault(
                    new FieldKey(field.owner(), condition.key()),
                    ""
            );
            String expected = condition.value() == null ? "" : condition.value();
            boolean matches = switch (condition.operator()) {
                case TRUE -> Boolean.parseBoolean(actual);
                case FALSE -> !Boolean.parseBoolean(actual);
                case EQUALS -> actual.equals(expected);
                case NOT_EQUALS -> !actual.equals(expected);
                case BLANK -> actual.isBlank();
                case NOT_BLANK -> !actual.isBlank();
            };
            if (!matches) return false;
        }
        return true;
    }

    String selected(String key, String fallback) {
        return formValues.getOrDefault(
                "interface." + switch (key) {
                    case "app.language" -> "language";
                    case "app.gui-provider" -> "provider";
                    case "app.theme" -> "theme";
                    default -> key;
                },
                savedValues.getOrDefault(new FieldKey(null, key), fallback)
        );
    }

    String selectedProvider() {
        String selected = selected("app.gui-provider", owner.selectedProviderId());
        return selected == null || selected.isBlank() ? owner.selectedProviderId() : selected;
    }

    private String savedProviderId() {
        String saved = savedValues.get(new FieldKey(null, "app.gui-provider"));
        return saved == null || saved.isBlank() ? owner.selectedProviderId() : saved;
    }

    private void setConfigNotice(String value) {
        setConfigNotice(value, TextStyle.BODY);
    }

    private void setConfigNotice(String value, TextStyle style) {
        configNoticeStyle = style;
        configNotice = nullToEmpty(value);
        configNoticeToken = null;
    }

    record PluginConfig(
            String owner,
            String namespace,
            String displayNameKey,
            List<GuiConfigContribution> contributions,
            List<WebRouteContribution> routes
    ) {
    }

    record LocalizedText(String namespace, String key, String fallback) {
        TextToken token() {
            return DesktopUiNodes.token(namespace, key, fallback);
        }

        static LocalizedText key(String namespace, String key) {
            return new LocalizedText(namespace, key, key);
        }

        static LocalizedText optional(String namespace, String key) {
            return key == null || key.isBlank() ? null : key(namespace, key);
        }

        static LocalizedText app(String key) {
            return key(null, key);
        }

        static LocalizedText raw(String text) {
            return new LocalizedText(null, "", text);
        }
    }

    record ConfigLayout(
            FieldKey field,
            String cardId,
            LocalizedText cardLabel,
            int order
    ) {
    }

    record ConfigNotice(
            String id,
            LocalizedText text,
            Set<String> cardIds,
            top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionNoticeStyle style,
            int order
    ) {
    }

    record ConfigAction(
            String owner,
            String namespace,
            GuiConfigActionContribution spec,
            LocalizedText label,
            LocalizedText help,
            LocalizedText sendingNotice,
            int readTimeoutMillis
    ) {
        String cardId() {
            return spec.cardId();
        }
    }

    record ConfigPreset(
            String owner,
            String namespace,
            GuiConfigPresetContribution spec,
            LocalizedText label,
            LocalizedText help
    ) {
        String cardId() {
            return spec.cardId();
        }
    }

    record ConfigSection(
            String id,
            String owner,
            GuiConfigGroupContribution group,
            GuiConfigSectionLayout layout,
            int order,
            boolean mergeable,
            boolean contributesGroupVisibility,
            LocalizedText title,
            LocalizedText help,
            LocalizedText layoutLabel,
            LocalizedText layoutHelp,
            LocalizedText presetLabel,
            LocalizedText presetHelp,
            List<ConfigLayout> layouts,
            List<ConfigAction> actions,
            List<ConfigPreset> presets,
            List<ConfigNotice> notices
    ) {
    }

    record FieldKey(String owner, String key) {
        FieldKey {
            key = key == null ? "" : key.trim();
            owner = owner == null || owner.isBlank() ? null : owner.trim();
        }
    }

    record ConfigField(
            FieldKey key,
            String owner,
            GuiConfigFieldContribution spec,
            GuiConfigGroupContribution group,
            String namespace,
            boolean affectsConditions
    ) {
    }
}
