package top.sywyar.pixivdownload.gui;

import top.sywyar.pixivdownload.common.AppInfo;
import top.sywyar.pixivdownload.common.AppVersion;
import top.sywyar.pixivdownload.common.GuiTokenProvider;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.config.ProxyConfig;
import top.sywyar.pixivdownload.config.http.ServerAddressProvider;
import top.sywyar.pixivdownload.config.http.LocalGuiWebServerCustomizer;
import top.sywyar.pixivdownload.core.db.DatabaseTarget;
import top.sywyar.pixivdownload.core.work.directory.WorkDirectoryTemplate;
import top.sywyar.pixivdownload.config.credential.PluginCredentialStore;
import top.sywyar.pixivdownload.ffmpeg.FfmpegInstaller;
import top.sywyar.pixivdownload.ffmpeg.FfmpegLocator;
import top.sywyar.pixivdownload.i18n.MessageBundles;
import top.sywyar.pixivdownload.maintenance.MaintenanceStatusHolder;
import top.sywyar.pixivdownload.migration.JsonToSqliteMigration;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiHost;
import top.sywyar.pixivdownload.plugin.api.gui.RepositoryConfigEntry;
import top.sywyar.pixivdownload.plugin.api.gui.TrustedKeyConfigEntry;
import top.sywyar.pixivdownload.plugin.signature.PluginTrustStores;
import top.sywyar.pixivdownload.tools.ArtworksBackFill;
import top.sywyar.pixivdownload.update.UpdateConfig;

import javax.sql.DataSource;
import java.io.IOException;
import java.awt.datatransfer.StringSelection;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 应用拥有的稳定桌面界面宿主契约实现。 */
final class AppDesktopUiHost implements DesktopUiHost {
    @Override
    public void saveLocalImportPresets(String value) throws IOException {
        var entries = parseLocalImportPresets(value);
        applicationConfig().withWriteLock(() -> {
            applicationConfig().writeAll(Map.of("local-import.presets", value));
            try {
                BackendLifecycleManager.requiredBean(top.sywyar.pixivdownload.core.importing.LocalImportConfig.class)
                        .setPresets(value);
            } catch (IllegalStateException unavailable) {
                // 后端未运行时，下一次启动从已保存配置读取。
            }
        });
        org.slf4j.LoggerFactory.getLogger(AppDesktopUiHost.class)
                .info("Local import presets saved: count={}", entries.size());
    }
    @Override
    public List<top.sywyar.pixivdownload.plugin.api.gui.importing.LocalArtworkImports.Preset> parseLocalImportPresets(String value) {
        return top.sywyar.pixivdownload.core.importing.LocalImportConfig.parse(value);
    }
    @Override
    public String formatLocalImportPresets(List<top.sywyar.pixivdownload.plugin.api.gui.importing.LocalArtworkImports.Preset> presets) {
        String value = tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(presets);
        parseLocalImportPresets(value);
        return value;
    }
    @Override
    public Optional<top.sywyar.pixivdownload.plugin.api.gui.importing.LocalArtworkImports> localArtworkImports() {
        try {
            return Optional.of(BackendLifecycleManager.requiredBean(top.sywyar.pixivdownload.core.importing.LocalImportService.class));
        } catch (IllegalStateException unavailable) { return Optional.empty(); }
    }
    @Override
    public List<top.sywyar.pixivdownload.plugin.api.gui.importing.DesktopFileImportTool> fileImportTools() {
        try {
            return BackendLifecycleManager.requiredBean(top.sywyar.pixivdownload.gui.importing.DesktopFileImportToolRegistry.class).tools();
        } catch (IllegalStateException unavailable) {
            return List.of();
        }
    }

    @Override
    public top.sywyar.pixivdownload.plugin.api.gui.importing.DesktopFileImportTool.Source fileImportTool(
            top.sywyar.pixivdownload.plugin.api.gui.importing.DesktopFileImportTool.Identity identity) {
        try {
            return BackendLifecycleManager.requiredBean(top.sywyar.pixivdownload.gui.importing.DesktopFileImportToolRegistry.class).source(identity);
        } catch (IllegalStateException unavailable) {
            throw new top.sywyar.pixivdownload.plugin.api.gui.importing.DesktopFileImportTool.OperationException(
                    top.sywyar.pixivdownload.plugin.api.gui.DesktopUiText.key("gui.message.backend-busy"));
        }
    }

    @Override
    public List<top.sywyar.pixivdownload.plugin.api.gui.media.DesktopMediaTool> mediaTools() {
        try {
            return BackendLifecycleManager.requiredBean(top.sywyar.pixivdownload.gui.media.DesktopMediaToolRegistry.class).tools();
        } catch (IllegalStateException unavailable) {
            return List.of();
        }
    }

    @Override
    public top.sywyar.pixivdownload.plugin.api.gui.media.DesktopMediaTool.Source mediaTool(
            top.sywyar.pixivdownload.plugin.api.gui.media.DesktopMediaTool.Identity identity) {
        return new DesktopMediaToolHistorySource(identity,
                BackendLifecycleManager.requiredBean(top.sywyar.pixivdownload.gui.media.DesktopMediaToolRegistry.class).source(identity),
                toolHistory);
    }

    private final DesktopUiLocalApiClient localApiClient;
    private final ConfigFile applicationConfig;
    private final int startupPort;
    private final Supplier<DataSource> backfillDataSource;
    private String[] startupArguments = new String[0];
    private top.sywyar.pixivdownload.plugin.runtime.bootstrap.PluginBootstrapSession pluginSession;
    private DatabaseTarget processDatabaseTarget;
    private final top.sywyar.pixivdownload.plugin.api.gui.DesktopDatabaseSettings databaseSettings;
    private final DesktopUiOnboardingState onboardingState = new DesktopUiOnboardingState();
    private final DesktopToolHistory toolHistory = DesktopToolHistory.shared();
    private final Optional<top.sywyar.pixivdownload.startup.DesktopStartupCacheService> startupCache =
            StartupCacheOperations.service();

    @Override public Optional<top.sywyar.pixivdownload.plugin.api.gui.DesktopStartupCache> startupCache() {
        return startupCache.map(value -> value);
    }

    @Override public boolean startupCacheTraining() {
        return Boolean.getBoolean(top.sywyar.pixivdownload.startup.StartupCacheTraining.TRAINING_PROPERTY);
    }

    void checkStartupCache() { startupCache.ifPresent(value -> value.startAutomatically()); }
    private volatile java.util.concurrent.atomic.AtomicReference<BackfillTask> backfillObservation =
            new java.util.concurrent.atomic.AtomicReference<>();
    private boolean migrationRunning;
    private final DesktopWindowStateStore windowState = new DesktopWindowStateStore(RuntimeFiles.guiStateDirectory());

    AppDesktopUiHost(int serverPort) {
        this(serverPort, yamlConfig(RuntimeFiles.resolveConfigYamlPath()));
    }

    AppDesktopUiHost(int serverPort, String[] startupArguments,
                     top.sywyar.pixivdownload.plugin.runtime.bootstrap.PluginBootstrapSession pluginSession,
                     DatabaseTarget processDatabaseTarget) {
        this(serverPort, yamlConfig(RuntimeFiles.resolveConfigYamlPath()),
                () -> BackendLifecycleManager.requiredBean(DataSource.class), pluginSession, processDatabaseTarget);
        this.startupArguments = startupArguments.clone();
    }

    AppDesktopUiHost(int serverPort, ConfigFile applicationConfig) {
        this(serverPort, applicationConfig, () -> BackendLifecycleManager.requiredBean(DataSource.class));
    }

    AppDesktopUiHost(int serverPort, ConfigFile applicationConfig, Supplier<DataSource> backfillDataSource) {
        this(serverPort, applicationConfig, backfillDataSource, null, null);
    }

    AppDesktopUiHost(int serverPort, ConfigFile applicationConfig, Supplier<DataSource> backfillDataSource,
                     top.sywyar.pixivdownload.plugin.runtime.bootstrap.PluginBootstrapSession pluginSession,
                     DatabaseTarget processDatabaseTarget) {
        this.localApiClient = new DesktopUiLocalApiClient(AppDesktopUiHost::localGuiConnection);
        this.applicationConfig = applicationConfig;
        this.startupPort = serverPort;
        this.backfillDataSource = java.util.Objects.requireNonNull(backfillDataSource, "backfillDataSource");
        this.pluginSession = pluginSession;
        this.processDatabaseTarget = processDatabaseTarget;
        this.databaseSettings = new top.sywyar.pixivdownload.gui.config.DatabaseSettingsService(
                applicationConfig,
                () -> DatabaseTarget.configurationEnvironment(this.startupArguments),
                () -> BackendLifecycleManager.isRunning()
                        ? Optional.of(BackendLifecycleManager.requiredBean(DatabaseTarget.class)) : Optional.empty(),
                () -> this.pluginSession == null ? List.of() : this.pluginSession.databaseProviders(), this.pluginSession);
    }

    void resetIncompleteOnboardingState(String rootFolder) {
        var state = onboardingState.snapshot(rootFolder);
        if (!state.complete() && !state.setupComplete()) onboardingState.clear();
    }

    @Override public String applicationName(){return top.sywyar.pixivdownload.common.AppInfo.NAME;}
    @Override public String projectUrl(){return top.sywyar.pixivdownload.common.AppInfo.GITHUB_URL;}
    @Override public String releasesUrl(){return top.sywyar.pixivdownload.common.AppInfo.RELEASES_URL;}
    @Override public String defaultUpdateManifestUrl(){return top.sywyar.pixivdownload.update.UpdateConfig.DEFAULT_MANIFEST_URL;}
    @Override public String defaultNightlyUpdateManifestUrl(){return top.sywyar.pixivdownload.update.UpdateConfig.DEFAULT_NIGHTLY_MANIFEST_URL;}
    @Override public ConfigFile applicationConfig(){return applicationConfig;}
    private top.sywyar.pixivdownload.plugin.api.gui.DesktopEnvironmentTransfer environmentTransfer;

    void configureEnvironmentTransfer(
            java.util.function.Supplier<List<top.sywyar.pixivdownload.plugin.api.gui.DesktopUiPluginSnapshot>> plugins,
            boolean structuredCredentialPreview) {
        environmentTransfer = new top.sywyar.pixivdownload.transfer.EnvironmentTransferService(this, plugins,
                () -> top.sywyar.pixivdownload.gui.bootstrap.ApplicationRestartService.forBootstrap().requestRestart(),
                pluginSession, startupArguments, structuredCredentialPreview);
    }

    @Override public Optional<top.sywyar.pixivdownload.plugin.api.gui.DesktopEnvironmentTransfer> environmentTransfer() {
        return Optional.ofNullable(environmentTransfer);
    }
    @Override public Optional<top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration> workStorageMigration() {
        try {
            return Optional.of(BackendLifecycleManager.requiredBean(top.sywyar.pixivdownload.gui.config.StorageMigrationJobs.class));
        } catch (IllegalStateException stopped) { return Optional.empty(); }
    }

    @Override public Optional<top.sywyar.pixivdownload.plugin.api.gui.DesktopDatabaseSettings> databaseSettings() {
        return Optional.of(databaseSettings);
    }
    @Override public List<top.sywyar.pixivdownload.plugin.api.gui.GuiConfigGroupContribution> coreConfigGroups() {
        return DesktopCoreConfigCatalog.groups();
    }
    @Override public List<top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionContribution> coreConfigSections() {
        return DesktopCoreConfigCatalog.sections();
    }
    private Supplier<List<String>> storageSelectors = List::of;

    @Override public Optional<String> workStorageProvider(String selector) {
        if (selector == null || selector.isBlank()) return Optional.empty();
        try {
            var ref = new top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference(java.net.URI.create(selector), "selector");
            return Optional.ofNullable(top.sywyar.pixivdownload.core.asset.storage.WorkStorage.providerId(ref.location()));
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    AppDesktopUiHost withStorageSelectors(Supplier<List<String>> choices) {
        storageSelectors = choices;
        return this;
    }

    @Override public List<top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldContribution> coreConfigFields() {
        var choices = new java.util.ArrayList<>(storageSelectors.get());
        try {
            String saved = applicationConfig.read(DesktopUiHost.WORK_STORAGE_SELECTOR);
            if (saved != null && !saved.isBlank()) choices.add(saved);
        } catch (IOException failure) {
            org.slf4j.LoggerFactory.getLogger(AppDesktopUiHost.class)
                    .warn("Could not read the configured work storage selector: {}", failure.getClass().getSimpleName());
        }
        return DesktopCoreConfigCatalog.fields(this, choices);
    }
    @Override public List<RepositoryConfigEntry> readPluginRepositories(ConfigFile configFile) throws IOException {
        return new top.sywyar.pixivdownload.gui.config.PluginRepositoryConfigEditor(configFile).read();
    }
    @Override public void writePluginRepositories(ConfigFile configFile, List<RepositoryConfigEntry> entries)
            throws IOException {
        var editor = new top.sywyar.pixivdownload.gui.config.PluginRepositoryConfigEditor(configFile);
        var saved = editor.read();
        boolean hasChangedDescriptors = entries.stream().anyMatch(entry ->
                entry.extraFields().containsKey("descriptor-url") && saved.stream().noneMatch(previous ->
                        previous.id().equalsIgnoreCase(entry.id())
                                && java.util.Objects.equals(previous.extraFields().get("descriptor-url"),
                                        entry.extraFields().get("descriptor-url"))
                                && java.util.Objects.equals(previous.extraFields().get("descriptor-sha256"),
                                        entry.extraFields().get("descriptor-sha256"))));
        try {
            if (hasChangedDescriptors) repositoryImports().writeDraft(configFile, entries);
            else editor.write(entries);
        } catch (top.sywyar.pixivdownload.plugin.catalog.error.PluginCatalogException failure) {
            throw new IOException(message(failure.messageKey()), failure);
        }
    }
    @Override public top.sywyar.pixivdownload.plugin.api.gui.RepositoryImportPreview previewPluginRepository(
            String descriptorUrl) throws IOException {
        try {
            return repositoryImports().preview(descriptorUrl);
        } catch (top.sywyar.pixivdownload.plugin.catalog.error.PluginCatalogException failure) {
            throw new IOException(message(failure.messageKey()), failure);
        }
    }

    @Override public RepositoryConfigEntry preparePluginRepository(
            String descriptorUrl, String expectedSha256, boolean trustConfirmed) throws IOException {
        try {
            return repositoryImports().prepare(descriptorUrl, expectedSha256, trustConfirmed);
        } catch (top.sywyar.pixivdownload.plugin.catalog.error.PluginCatalogException failure) {
            throw new IOException(message(failure.messageKey()), failure);
        }
    }

    private top.sywyar.pixivdownload.plugin.catalog.repository.PluginRepositoryImportService repositoryImports() throws IOException {
        try {
            return BackendLifecycleManager.requiredBean(
                    top.sywyar.pixivdownload.plugin.catalog.repository.PluginRepositoryImportService.class);
        } catch (IllegalStateException unavailable) {
            throw new IOException(message("gui.config.market.repo.import.backend-required"), unavailable);
        }
    }

    @Override public TrustedKeyConfigEntry officialPluginRepositoryKey() {
        var key = PluginTrustStores.builtInOfficialPluginRoot();
        return TrustedKeyConfigEntry.create(key.keyId(), key.algorithm(), key.publicKeySpkiBase64(),
                key.state().name(), key.publisher(), key.trustLabel());
    }
    @Override public ConfigFile pluginConfig(String pluginId){return propertiesConfig(RuntimeFiles.peekPluginConfigPath(pluginId));}
    @Override public java.util.List<UiLocale> visibleLocales(){
        return top.sywyar.pixivdownload.i18n.LocaleCatalog.defaultCatalog().visibleLocales().stream().map(AppDesktopUiHost::mapLocale).toList();
    }
    @Override public java.util.Optional<UiLocale> matchLocale(String tag){
        return top.sywyar.pixivdownload.i18n.LocaleCatalog.defaultCatalog().match(tag).map(AppDesktopUiHost::mapLocale);
    }
    @Override public UiLocaleResolution resolveLocale(java.util.Locale requested){
        var catalog=top.sywyar.pixivdownload.i18n.LocaleCatalog.defaultCatalog();
        var target=catalog.resolve(requested);
        return new UiLocaleResolution(mapLocale(target),catalog.fallbackChain(target).stream().map(AppDesktopUiHost::mapLocale).toList());
    }
    @Override public java.util.Locale detectSystemLocale(){return top.sywyar.pixivdownload.i18n.SystemLocaleDetector.detectAndApply();}
    @Override public String stripTrailingPathSeparators(String value){return top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixCodec.stripTrailingSeparators(value);}
    @Override public String defaultProxyHost(){return top.sywyar.pixivdownload.config.ProxyConfig.DEFAULT_HOST;}
    @Override public int defaultProxyPort(){return top.sywyar.pixivdownload.config.ProxyConfig.DEFAULT_PORT;}
    @Override public int minimumPasswordLength(){return top.sywyar.pixivdownload.setup.SetupService.MIN_PASSWORD_LENGTH;}
    @Override public int recommendedPasswordLength(){return top.sywyar.pixivdownload.setup.SetupService.RECOMMENDED_PASSWORD_LENGTH;}
    @Override public String defaultMaintenanceTime(){return top.sywyar.pixivdownload.maintenance.MaintenanceProperties.DEFAULT_TIME;}
    @Override public boolean validMaintenanceTime(String value){return top.sywyar.pixivdownload.maintenance.MaintenanceProperties.parseTime(value).isPresent();}
    @Override public java.util.Set<String> reservedPluginRepositoryIds(){
        return java.util.Set.of(top.sywyar.pixivdownload.plugin.catalog.repository.PluginRepository.OFFICIAL_ID,
                top.sywyar.pixivdownload.plugin.catalog.repository.PluginRepository.LEGACY_CONFIGURED_ID,
                top.sywyar.pixivdownload.plugin.catalog.repository.PluginRepository.COMMUNITY_ID);
    }
    @Override public java.util.Set<String> validatedConfigKeys(java.util.Collection<String> keys)throws java.io.IOException{
        return top.sywyar.pixivdownload.gui.config.ConfigFileEditor.validatedKeySet(keys);
    }
    @Override public java.util.Map<String,String> validatedConfigValues(java.util.Map<String,String> values)throws java.io.IOException{
        return top.sywyar.pixivdownload.gui.config.ConfigFileEditor.validatedValues(values);
    }
    @Override public String requireSafeConfigKey(String key)throws java.io.IOException{return top.sywyar.pixivdownload.gui.config.ConfigFileEditor.requireSafeKey(key);}
    @Override public String requireSafeConfigValue(String value)throws java.io.IOException{return top.sywyar.pixivdownload.gui.config.ConfigFileEditor.requireSafeValue(value);}
    @Override public void validateCoreConfigValue(String key, String value) throws IOException {
        if (FfmpegLocator.CONFIG_KEY.equals(key)) FfmpegLocator.validateConfiguredPath(value);
        try {
            top.sywyar.pixivdownload.core.appconfig.DownloadConfig.validateValue(key, value);
        } catch (top.sywyar.pixivdownload.core.work.directory.DirectoryTemplateException failure) {
            throw new IOException(message("directory-template." + failure.reason(), failure.variable()), failure);
        }
    }
    @Override public void validateDirectoryTemplate(String value) throws IOException {
        try {
            if (value != null && !value.isBlank()) top.sywyar.pixivdownload.core.work.directory.WorkDirectoryTemplate.parse(value);
        } catch (top.sywyar.pixivdownload.core.work.directory.DirectoryTemplateException failure) {
            throw new IOException(message("directory-template." + failure.reason(), failure.variable()), failure);
        }
    }
    @Override public void validateDownloadTemplateRoot(String root) throws IOException {
        templateForSelectedRoot(root);
    }
    private String templateForSelectedRoot(String root) throws IOException {
        String current = applicationConfig.read("download.root-folder");
        if (current == null) current = top.sywyar.pixivdownload.core.appconfig.DownloadConfig.DEFAULT_TEMPLATE;
        try {
            return WorkDirectoryTemplate.parse(current)
                    .withFixedPrefix(RuntimeFiles.normalizeLiteralRoot(WorkDirectoryTemplate.selectedRoot(root)));
        } catch (top.sywyar.pixivdownload.core.work.directory.DirectoryTemplateException invalid) {
            throw new IOException(message("directory-template." + invalid.reason(), invalid.variable()), invalid);
        } catch (IllegalArgumentException invalid) {
            throw new IOException(message("directory-template.path"), invalid);
        }
    }
    @Override public String saveDownloadTemplateRoot(String root) throws IOException {
        String[] saved = new String[1];
        applicationConfig.withWriteLock(() -> {
            saved[0] = templateForSelectedRoot(root);
            applicationConfig.write("download.root-folder", saved[0]);
        });
        return saved[0];
    }
    private static UiLocale mapLocale(top.sywyar.pixivdownload.i18n.LocaleDescriptor descriptor){
        return new UiLocale(descriptor.tag(),descriptor.nativeName(),descriptor.resourceSuffix());
    }
    private static ConfigFile yamlConfig(java.nio.file.Path path) {
        return new top.sywyar.pixivdownload.gui.config.ConfigFileEditor(path).asConfigFile();
    }
    private static ConfigFile propertiesConfig(java.nio.file.Path path){
        var editor=new top.sywyar.pixivdownload.gui.config.PropertiesConfigFileEditor(path);
        return new ConfigFile(){
            @Override public java.util.Map<String,String> readAll(java.util.Collection<String> keys)throws java.io.IOException{return editor.readAll(keys);}
            @Override public void writeAll(java.util.Map<String,String> values)throws java.io.IOException{editor.writeAll(values);}
            @Override public void removeAll(java.util.Collection<String> keys)throws java.io.IOException{editor.removeAll(keys);}
            @Override public ConfigSnapshot snapshot()throws java.io.IOException{var snapshot=editor.snapshot();return new ConfigSnapshot(snapshot.existed(),snapshot.lines());}
            @Override public void restore(ConfigSnapshot snapshot)throws java.io.IOException{
                editor.restore(new top.sywyar.pixivdownload.gui.config.PropertiesConfigFileEditor.FileSnapshot(snapshot.existed(),snapshot.lines()));
            }
        };
    }
    private final PluginCredentialStore credentialStore = new PluginCredentialStore();

    @Override public String message(String code, Object... arguments) { return MessageBundles.get(code, arguments); }
    @Override public String applicationVersion() { return AppVersion.getDevelopmentDisplayVersion(); }
    @Override public boolean launchedFromExecutable() { return AppInfo.isLaunchedFromExe(); }
    @Override public boolean currentVersionNightly() { return UpdateConfig.isCurrentVersionNightly(); }
    @Override public BuildChannel applicationBuildChannel() {
        String marker = AppVersion.getBuildChannelMarker();
        if (marker == null) return BuildChannel.UNKNOWN;
        return switch (marker.trim()) {
            case "local" -> BuildChannel.LOCAL;
            case "release" -> BuildChannel.RELEASE;
            case "nightly" -> BuildChannel.NIGHTLY;
            default -> BuildChannel.UNKNOWN;
        };
    }
    @Override public boolean developmentMode() {
        return top.sywyar.pixivdownload.plugin.runtime.artifact.PluginDevelopmentArtifacts.enabled();
    }
    private static LocalGuiWebServerCustomizer.Connection localGuiConnection() {
        return BackendLifecycleManager.requiredBean(LocalGuiWebServerCustomizer.class).connection();
    }

    @Override public String guiToken() {
        try {
            return localGuiConnection().token();
        } catch (IllegalStateException unavailable) {
            return null;
        }
    }
    @Override public String guiTokenHeader() { return GuiTokenProvider.HEADER_NAME; }
    @Override public Path dataDirectory() { return RuntimeFiles.dataDirectory(); }
    @Override public Optional<WindowStateSnapshot> loadWindowState() { return windowState.load(); }
    @Override public boolean saveWindowState(WindowStateSnapshot state) { return windowState.save(state); }
    @Override public List<ToolHistoryEntry> toolHistory() { return toolHistory.entries(); }
    @Override public void recordToolHistory(ToolId toolId, ToolOutcome outcome, long startedAtEpochMs,
            Integer processedCount, Integer changedCount, Integer failedCount, Path logPath) {
        toolHistory.record(toolId, outcome, startedAtEpochMs, processedCount, changedCount, failedCount, logPath);
    }
    @Override public Path pluginsDirectory() { return RuntimeFiles.pluginsDirectory(); }
    @Override public Path resolvePluginConfigPath(String id, String extension) { return RuntimeFiles.resolvePluginConfigPath(id, extension); }
    @Override public Path resolveImageClassifierPath(String rootFolder) { return RuntimeFiles.resolveImageClassifierPath(rootFolder); }
    @Override public Path resolveSetupConfigPath(String rootFolder) { return RuntimeFiles.resolveSetupConfigPath(rootFolder); }
    @Override public String readDownloadRootFromConfig(Path path, String fallback) { return RuntimeFiles.readDownloadRootFromConfig(path, fallback); }
    @Override public String normalizeRootFolder(String rootFolder) { return RuntimeFiles.normalizeRootFolder(rootFolder); }
    @Override public void openExternalUri(java.net.URI uri) throws Exception {
        DesktopShellOpen.openExternalUri(uri);
    }
    @Override public void openLocalPath(Path path) throws Exception {
        DesktopShellOpen.openLocalPath(path);
    }
    @Override public void copyText(String text) {
        java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
    }

    @Override public BackendSnapshot backendSnapshot() { return map(BackendLifecycleManager.snapshot()); }
    @Override public AutoCloseable subscribeBackend(Consumer<BackendSnapshot> consumer) {
        BackendLifecycleManager.Listener listener = value -> consumer.accept(map(value));
        BackendLifecycleManager.addListener(listener);
        return () -> BackendLifecycleManager.removeListener(listener);
    }
    @Override public boolean startBackend(Runnable afterStart) { return BackendLifecycleManager.startAsync(afterStart); }
    @Override public boolean stopBackend(Runnable afterStop, Consumer<Throwable> onFailure) {
        return BackendLifecycleManager.stopAsync(afterStop, onFailure);
    }
    @Override public boolean restartBackend(Runnable afterRestart) { return BackendLifecycleManager.restartAsync(afterRestart); }
    @Override public void requestApplicationExit() {
        GuiLauncher.requestApplicationExit();
    }
    @Override public boolean autoStartSupported() { return AutoStartManager.isSupported(); }
    @Override public boolean autoStartEnabled() { return AutoStartManager.isEnabled(); }
    @Override public void setAutoStartEnabled(boolean enabled) throws IOException, InterruptedException { AutoStartManager.setEnabled(enabled); }

    @Override public Map<String, String> readCredentials(String owner) throws IOException { return credentialStore.readAll(owner); }
    @Override public void updateCredentials(String owner, Map<String, String> updates) throws IOException { credentialStore.update(owner, updates); }
    @Override public void withCredentialLocks(Collection<String> owners, IoOperation operation) throws IOException {
        credentialStore.withOwnerLocks(owners, operation::run);
    }
    @Override public CredentialSnapshot snapshotCredentials(String owner) throws IOException {
        PluginCredentialStore.Snapshot value = credentialStore.snapshot(owner);
        return new CredentialSnapshot(value.existed(), value.content());
    }
    @Override public void restoreCredentials(String owner, CredentialSnapshot snapshot) throws IOException {
        credentialStore.restore(owner, new PluginCredentialStore.Snapshot(snapshot.existed(), snapshot.content()));
    }

    @Override public Optional<FfmpegInstallation> locateFfmpeg() {
        return FfmpegLocator.locateForStatus().map(value -> new FfmpegInstallation(value.ffmpegPath(), value.ffprobePath(),
                value.homeDir(), map(value.source())));
    }
    @Override public Path managedFfmpegDirectory() { return FfmpegLocator.managedToolsDir(); }
    @Override public Path prepareManagedFfmpegDirectory() throws IOException {
        Path directory = managedFfmpegDirectory();
        FfmpegInstaller.requirePlainManagedDirectory(directory);
        return directory;
    }
    @Override public boolean supportsManagedFfmpegInstall() { return FfmpegInstaller.supportsManagedDownload(); }
    @Override public FfmpegInstallation installManagedFfmpeg(FfmpegProxy proxy, FfmpegProgressListener listener)
            throws IOException, InterruptedException {
        var value = FfmpegInstaller.installManaged(new FfmpegInstaller.ProxySettings(proxy.enabled(), proxy.host(), proxy.port()),
                (stage, current, total) -> listener.onProgress(map(stage), current, total));
        return new FfmpegInstallation(value.ffmpegPath(), value.ffprobePath(), value.homeDir(), map(value.source()));
    }

    private static FfmpegSource map(top.sywyar.pixivdownload.ffmpeg.FfmpegInstallation.Source source) {
        return switch (source) {
            case CUSTOM -> FfmpegSource.CUSTOM;
            case MANAGED -> FfmpegSource.MANAGED;
            case BUNDLED -> FfmpegSource.BUNDLED;
            case SYSTEM -> FfmpegSource.SYSTEM;
        };
    }

    private static FfmpegInstallStage map(FfmpegInstaller.ProgressStage stage) {
        return switch (stage) {
            case CONNECTING -> FfmpegInstallStage.CONNECTING;
            case DOWNLOADING -> FfmpegInstallStage.DOWNLOADING;
            case EXTRACTING, INSTALLING -> FfmpegInstallStage.EXTRACTING;
            case COMPLETED -> FfmpegInstallStage.COMPLETED;
        };
    }

    @Override public MaintenanceSnapshot maintenanceSnapshot() {
        if (BackendLifecycleManager.inStartupTransactions())
            return new MaintenanceSnapshot(true, "startup", 1, 1, "path-prefix-repair", 0L, 0, 0);
        var value = MaintenanceStatusHolder.snapshot();
        return new MaintenanceSnapshot(value.active(), value.trigger(), value.index(), value.total(), value.taskName(),
                value.taskStartedAt(), value.unitsDone(), value.unitsTotal());
    }
    @Override public BackfillOptions defaultBackfillOptions() {
        var defaults = ArtworksBackFill.Options.defaults();
        String databasePath;
        try {
            databasePath = defaults.withTarget(configuredDatabaseTarget()).dbPath();
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            // 无效连接不能阻断桌面配置入口，也不能显示一个并未选中的 SQLite 目标。
            databasePath = "";
        }
        try {
            var configured = applicationConfig.readAll(List.of(
                    ProxyConfig.KEY_ENABLED, ProxyConfig.KEY_HOST, ProxyConfig.KEY_PORT));
            return new BackfillOptions(databasePath,
                    configured.getOrDefault(ProxyConfig.KEY_HOST, defaults.proxyHost()),
                    Integer.parseInt(configured.getOrDefault(ProxyConfig.KEY_PORT, Integer.toString(defaults.proxyPort()))),
                    Boolean.parseBoolean(configured.getOrDefault(ProxyConfig.KEY_ENABLED, Boolean.toString(defaults.useProxy()))),
                    defaults.delayMs(), defaults.limit(), defaults.dryRun());
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }
    @Override public boolean supportsDatabaseFileSelection() {
        try { return configuredDatabaseTarget().localFile().isPresent(); }
        catch (IllegalArgumentException | IllegalStateException invalid) { return false; }
    }

    private DatabaseTarget configuredDatabaseTarget() {
        if (BackendLifecycleManager.isRunning()) {
            return BackendLifecycleManager.requiredBean(DatabaseTarget.class);
        }
        if (processDatabaseTarget == null || !processDatabaseTarget.available()) {
            throw new IllegalStateException("DATABASE_UNAVAILABLE");
        }
        return processDatabaseTarget;
    }

    private DatabaseTarget toolDatabaseTarget(String selected) {
        DatabaseTarget configured = configuredDatabaseTarget();
        if (configured.localFile().isPresent()) return configured.withLocalFile(Path.of(selected));
        if (!configured.displayName().equals(selected)) {
            throw new IllegalArgumentException(MessageBundles.get("core.db.invalid-config", "database target"));
        }
        return configured;
    }
    @Override public boolean supportsBackfillColumn(DatabaseColumn column) {
        return ArtworksBackFill.supportsDatabaseColumn(column.tableName(), column.columnName());
    }
    @Override public int countBackfillCandidates(BackfillOptions options) throws Exception {
        return ArtworksBackFill.countCandidates(map(options), requireBackfillDataSource());
    }
    @Override public BackfillSummary runBackfill(BackfillOptions options,
            java.util.function.BiConsumer<Integer, Integer> progress) throws Exception {
        var value = ArtworksBackFill.run(map(options), requireBackfillDataSource(), progress);
        return new BackfillSummary(value.totalCandidates(), value.processed(), value.filledAuthor(), value.filledR18(),
                value.filledAi(), value.filledDescription(), value.filledTags(), value.filledSeries(), value.deletedCount(),
                value.skipped(), value.previouslyUnreachable(), value.newlyUnreachable(), value.dryRun(), value.rateLimited(), value.filledUploadTime());
    }

    @Override public synchronized java.util.UUID startBackfill(BackfillOptions options, boolean automatic) throws Exception {
        if (migrationRunning) throw new IllegalStateException(message("gui.message.backend-busy"));
        var runner = BackendLifecycleManager.requiredBean(top.sywyar.pixivdownload.gui.backfill.DesktopBackfillRunner.class);
        var history = toolHistory;
        var observation = new java.util.concurrent.atomic.AtomicReference<BackfillTask>();
        var mapped = map(options);
        var receipt = runner.start(automatic ? mapped.forStartup() : mapped, value -> {
            observation.accumulateAndGet(value, (previous, next) -> previous == null || next.revision() > previous.revision() ? next : previous);
            if (!value.active()) history.recordBackfill(value);
        });
        observation.compareAndSet(null, receipt);
        backfillObservation = observation;
        return receipt.executionId();
    }

    @Override public Optional<BackfillTask> backfillTask() {
        if (BackendLifecycleManager.isRunning()) {
            var current = BackendLifecycleManager.requiredBean(top.sywyar.pixivdownload.gui.backfill.DesktopBackfillRunner.class).snapshot();
            if (current.isPresent()) return current;
        }
        return Optional.ofNullable(backfillObservation.get());
    }

    @Override public boolean cancelBackfill(java.util.UUID executionId) {
        var value = backfillTask().orElse(null);
        if (value == null || !value.active() || !value.executionId().equals(executionId)) return false;
        return BackendLifecycleManager.requiredBean(top.sywyar.pixivdownload.gui.backfill.DesktopBackfillRunner.class).cancel(executionId);
    }

    private DataSource requireBackfillDataSource() {
        try {
            return java.util.Objects.requireNonNull(backfillDataSource.get(), "backfillDataSource result");
        } catch (RuntimeException failure) {
            throw new IllegalStateException(message("gui.message.backend-busy"), failure);
        }
    }
    @Override public int countMigrationCandidates(MigrationOptions options) throws Exception {
        return JsonToSqliteMigration.countCandidates(new JsonToSqliteMigration.Options(options.dbPath(), options.rootFolder(),
                toolDatabaseTarget(options.dbPath())), BackendLifecycleManager.isRunning() ? requireBackfillDataSource() : null);
    }
    @Override public MigrationSummary runMigration(MigrationOptions options, Consumer<String> reporter) throws Exception {
        synchronized (this) {
            if (migrationRunning || backfillTask().filter(BackfillTask::active).isPresent())
                throw new IllegalStateException(message("gui.message.backend-busy"));
            migrationRunning = true;
        }
        try {
            java.util.concurrent.Callable<JsonToSqliteMigration.Summary> operation = () -> JsonToSqliteMigration.run(
                    new JsonToSqliteMigration.Options(options.dbPath(), options.rootFolder(), toolDatabaseTarget(options.dbPath())),
                    reporter, BackendLifecycleManager.isRunning() ? requireBackfillDataSource() : null);
            var value = BackendLifecycleManager.isRunning()
                    ? BackendLifecycleManager.requiredBean(top.sywyar.pixivdownload.gui.backfill.DesktopBackfillRunner.class).whileIdle(operation)
                    : operation.call();
            return new MigrationSummary(value.totalCandidates(), value.migrated(), value.skipped(), value.historyFileMissing(), value.message(), value.failed());
        } finally {
            synchronized (this) { migrationRunning = false; }
        }
    }
    @Override public ToolLogSession openToolLog(String stem) throws Exception {
        Class<?> loggerType = stem.contains("migration") ? JsonToSqliteMigration.class : ArtworksBackFill.class;
        return ToolHtmlLogSession.open(stem, loggerType);
    }

    @Override public Optional<Path> findToolLog(String fileName) throws IOException {
        return new DesktopToolLogs(RuntimeFiles.logDirectory().resolve("html")).find(fileName);
    }

    @Override public int backendPort(int startupPort) {
        try {
            return BackendLifecycleManager.requiredBean(ServerAddressProvider.class).port();
        } catch (IllegalStateException unavailable) {
            return startupPort;
        }
    }

    @Override public java.net.URI backendUri(String path) {
        try {
            return BackendLifecycleManager.requiredBean(ServerAddressProvider.class).uri(path);
        } catch (IllegalStateException unavailable) {
            try {
                var config = applicationConfig.readAll(List.of("server.ssl.enabled", "ssl.domain"));
                return ServerAddressProvider.resolve(
                        ServerAddressProvider.configuredBaseUri(config::get, startupPort), path);
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot read the backend address", failure);
            }
        }
    }

    @Override public GuiResponse exchangeGui(GuiRequest request) {
        return localApiClient.exchange(request);
    }
    @Override public OnboardingSnapshot onboardingState(String rootFolder) { return onboardingState.snapshot(rootFolder); }
    @Override public boolean saveOnboardingProgress(int step) { return onboardingState.saveProgress(step); }
    @Override public boolean markOnboardingSeen() { return onboardingState.markSeen(); }
    @Override public boolean markOnboardingProxyConfigured() { return onboardingState.markProxyConfigured(); }
    @Override public boolean markOnboardingFinished() { return onboardingState.markFinished(); }
    @Override public boolean clearOnboardingState() { return onboardingState.clear(); }

    private final DesktopUiTools desktopUiTools = new DesktopUiTools(() -> backendUri("").toASCIIString());

    @Override public FolderCheckResult checkArtworkFolders(Path databasePath) throws Exception {
        var target = toolDatabaseTarget(databasePath.toString());
        try (var connection = toolConnection(target)) {
            return desktopUiTools.checkArtworkFolders(connection, target, folderCheckRoot());
        }
    }
    @Override public void updateArtworkFolder(Path databasePath, long artworkId, boolean moved, String newPath) throws Exception {
        var target = toolDatabaseTarget(databasePath.toString());
        try (var ignored = top.sywyar.pixivdownload.core.work.service.WorkFileLock.acquire(
                top.sywyar.pixivdownload.core.work.model.WorkType.ARTWORK, artworkId); var connection = toolConnection(target)) {
            var directories = BackendLifecycleManager.isRunning()
                    ? BackendLifecycleManager.requiredBean(top.sywyar.pixivdownload.core.asset.DownloadDirectories.class) : null;
            desktopUiTools.updateArtworkFolder(connection, target, folderCheckRoot(), artworkId, moved, newPath, directories);
        } catch (top.sywyar.pixivdownload.core.work.directory.DirectoryTemplateException conflict) {
            throw new IOException(MessageBundles.get("directory.update.deletion-in-progress"), conflict);
        }
    }

    private java.sql.Connection toolConnection(DatabaseTarget target) throws Exception {
        if (!BackendLifecycleManager.isRunning()) return target.openConnection();
        DatabaseTarget active = configuredDatabaseTarget();
        if (!target.providerOwner().equals(active.providerOwner())) {
            throw new IllegalArgumentException(MessageBundles.get("core.db.invalid-config", "database target"));
        }
        var connection = requireBackfillDataSource().getConnection();
        try {
            target.requireConnectionTarget(connection);
            return connection;
        } catch (Exception | Error failure) {
            try { connection.close(); }
            catch (VirtualMachineError | ThreadDeath fatal) {
                if (fatal != failure) fatal.addSuppressed(failure);
                throw fatal;
            }
            catch (Exception | Error closeFailure) {
                if (closeFailure != failure) failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    private String folderCheckRoot() throws IOException {
        String configured = applicationConfig.read("download.root-folder");
        return configured == null || configured.isBlank()
                ? new top.sywyar.pixivdownload.core.appconfig.DownloadConfig().getRootFolder() : RuntimeFiles.normalizeRootFolder(configured);
    }
    @Override public ImageClassifierSettings loadImageClassifierSettings(String rootFolder) throws IOException {
        return desktopUiTools.loadImageClassifierSettings(rootFolder);
    }
    @Override public void saveImageClassifierSettings(String rootFolder, ImageClassifierSettings settings) throws IOException {
        desktopUiTools.saveImageClassifierSettings(rootFolder, settings);
    }
    @Override public boolean isImageClassifierDirectory(Path path) {
        return desktopUiTools.isImageClassifierDirectory(path);
    }
    @Override public List<Path> listImageClassifierFolders(Path parent) throws IOException {
        return desktopUiTools.listImageClassifierFolders(parent);
    }
    @Override public List<Path> listImageClassifierImages(Path folder) throws IOException {
        return desktopUiTools.listImageClassifierImages(folder);
    }
    @Override public void deleteImageClassifierFolderIfEmpty(Path folder) throws IOException {
        desktopUiTools.deleteImageClassifierFolderIfEmpty(folder);
    }
    @Override public ImageClassifierServer checkImageClassifierServer(String configuredUrl) {
        return desktopUiTools.checkImageClassifierServer(configuredUrl);
    }
    @Override public Optional<ImageClassifierArtwork> resolveImageClassifierArtwork(Path folder, ImageClassifierServer server) {
        return desktopUiTools.resolveImageClassifierArtwork(folder, server);
    }
    @Override public Path classifyImageFolder(Path sourceFolder, List<Path> images, long artworkId, Path targetFolder,
                                              ImageClassifierServer server,
                                              ImageClassifierDeleteFailureHandler deleteFailureHandler) throws IOException {
        throw new IOException(message("gui.image-classifier.move-retired"));
    }

    private static BackendSnapshot map(BackendLifecycleManager.Snapshot value) {
        return new BackendSnapshot(BackendState.valueOf(value.state().name()), value.error());
    }
    private ArtworksBackFill.Options map(BackfillOptions value) throws IOException {
        return new ArtworksBackFill.Options(value.dbPath(), value.proxyHost(), value.proxyPort(), value.useProxy(), value.delayMs(), value.limit(), value.dryRun())
                .withTarget(toolDatabaseTarget(value.dbPath())).withSources(folderCheckRoot(), value.alwaysNetwork());
    }
}
