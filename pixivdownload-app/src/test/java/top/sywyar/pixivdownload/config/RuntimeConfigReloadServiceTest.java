package top.sywyar.pixivdownload.config;

import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import top.sywyar.pixivdownload.config.credential.PluginCredentialPropertySourceService;
import top.sywyar.pixivdownload.config.credential.PluginCredentialStore;
import top.sywyar.pixivdownload.core.appconfig.ArchiveConfig;
import top.sywyar.pixivdownload.core.narration.NarrationTtsConfig;
import top.sywyar.pixivdownload.core.notification.NotificationConfig;
import top.sywyar.pixivdownload.maintenance.MaintenanceProperties;
import top.sywyar.pixivdownload.plugin.lifecycle.PluginLifecycleService;
import top.sywyar.pixivdownload.plugin.runtime.context.PluginApplicationContextFactory;
import top.sywyar.pixivdownload.plugin.runtime.context.PluginContextModule;
import top.sywyar.pixivdownload.plugin.runtime.context.PluginContextPropertySnapshot;
import top.sywyar.pixivdownload.plugin.runtime.stream.PluginStreamRegistry;
import top.sywyar.pixivdownload.plugin.runtime.task.PluginRuntimeTaskRegistry;
import top.sywyar.pixivdownload.setup.SetupProperties;
import top.sywyar.pixivdownload.setup.guest.config.GuestInviteConfig;
import top.sywyar.pixivdownload.update.UpdateConfig;
import top.sywyar.pixivdownload.gui.config.ConfigFileEditor;
import top.sywyar.pixivdownload.core.schedule.ScheduledTaskStore;
import top.sywyar.pixivdownload.core.schedule.ScheduledTask;
import top.sywyar.pixivdownload.core.schedule.state.ScheduleRunToken;
import top.sywyar.pixivdownload.schedule.ScheduleConfig;
import top.sywyar.pixivdownload.schedule.ScheduleExecutor;
import top.sywyar.pixivdownload.schedule.ScheduleHostLifecycle;
import top.sywyar.pixivdownload.schedule.ScheduleRunner;
import top.sywyar.pixivdownload.schedule.ScheduleRunState;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;

@DisplayName("运行期配置热重载")
class RuntimeConfigReloadServiceTest {

    private static final String FAKE_CREDENTIAL = "fixture-credential-7f4c2a91";

    @TempDir
    Path tempDir;

    private String previousConfigDir;
    private boolean configDirOverridden;
    private final DownloadConfig downloadConfig = new DownloadConfig();
    private final ScheduleConfig scheduleConfig = new ScheduleConfig();

    @Test
    void packetRetentionChangesTogetherAfterDesktopSettingsSave() throws IOException {
        Path configDir = useTempConfigDir();
        Files.createDirectories(configDir);
        var editor = new ConfigFileEditor(configDir.resolve(RuntimeFiles.CONFIG_YAML));
        var service = newService(provider(null), new StandardEnvironment());
        var saved = Map.of("download.packet-capacity", "3", "download.packet-auto-reclaim", "true");
        editor.writeAll(saved);
        assertThat(service.reloadHotConfig(List.copyOf(saved.keySet())).appliedKeys()).containsAll(saved.keySet());
        var retention = downloadConfig.getPacketRetention();
        assertThat(retention.capacity()).isEqualTo(3);
        assertThat(retention.autoReclaim()).isTrue();
        for (String invalid : List.of("0", "4097", "invalid")) {
            editor.writeAll(Map.of("download.packet-capacity", invalid));
            org.assertj.core.api.Assertions.assertThatThrownBy(service::reloadHotConfig).isInstanceOf(RuntimeException.class);
            assertThat(downloadConfig.getPacketRetention()).isEqualTo(retention);
        }
    }

    @Test
    @DisplayName("保存后原宿主调度配置即时生效，停用阻止调度且周期仍需重启")
    void reloadsHostScheduleConfigAndStopsDispatchWithoutReplacingBean() throws IOException {
        Path configDir = useTempConfigDir();
        Files.createDirectories(configDir);
        ConfigFileEditor editor = new ConfigFileEditor(configDir.resolve(RuntimeFiles.CONFIG_YAML));
        ScheduledTaskStore store = mock(ScheduledTaskStore.class);
        ScheduleExecutor executor = mock(ScheduleExecutor.class);
        ScheduledTask due = mock(ScheduledTask.class);
        when(due.id()).thenReturn(31L);
        ScheduleRunToken token = new ScheduleRunToken("fixture-claim", 1L,
                top.sywyar.pixivdownload.core.schedule.state.ScheduleRunState.QUEUED);
        when(store.findDue(anyLong())).thenReturn(List.of(), List.of(due));
        when(store.tryQueueDue(eq(31L), anyLong(), anyString(), anyLong())).thenReturn(Optional.of(token));
        ScheduleRunState runState = new ScheduleRunState();
        ScheduleHostLifecycle lifecycle = new ScheduleHostLifecycle(runState);
        lifecycle.start();
        ScheduleRunner runner = new ScheduleRunner(store, executor, scheduleConfig, runState, lifecycle, () -> true);
        long originalInterval = scheduleConfig.getTickIntervalMs();
        try (AnnotationConfigApplicationContext parent = new AnnotationConfigApplicationContext()) {
            parent.registerBean(ScheduleConfig.class, () -> scheduleConfig);
            parent.refresh();
            RuntimeConfigReloadService service = newService(provider(null), parent.getEnvironment());
            runner.tick();
            verify(store).findDue(anyLong());
            clearInvocations(store, executor);

            Map<String, String> saved = Map.of(
                    "schedule.enabled", "false", "schedule.max-tasks", "7",
                    "schedule.auth-failure-circuit-breaker", "3", "schedule.pending-max-attempts", "2",
                    "schedule.tick-interval-ms", "4321");
            editor.writeAll(saved);
            RuntimeConfigReloadService.ReloadResult result = service.reloadHotConfig(List.copyOf(saved.keySet()));

            assertThat(editor.readAll(saved.keySet())).containsAllEntriesOf(saved);
            assertThat(parent.getBean(ScheduleConfig.class)).isSameAs(scheduleConfig);
            assertThat(scheduleConfig.isEnabled()).isFalse();
            assertThat(scheduleConfig.getMaxTasks()).isEqualTo(7);
            assertThat(scheduleConfig.getAuthFailureCircuitBreaker()).isEqualTo(3);
            assertThat(scheduleConfig.getPendingMaxAttempts()).isEqualTo(2);
            assertThat(scheduleConfig.getTickIntervalMs()).isEqualTo(originalInterval);
            assertThat(result.appliedKeys()).containsExactlyInAnyOrder(
                    "schedule.enabled", "schedule.max-tasks", "schedule.auth-failure-circuit-breaker",
                    "schedule.pending-max-attempts");
            assertThat(parent.getEnvironment().getProperty("schedule.enabled")).isEqualTo("false");
            runner.tick();
            verifyNoInteractions(store, executor);

            editor.writeAll(Map.of("schedule.enabled", "true"));
            assertThat(service.reloadHotConfig(List.of("schedule.enabled")).appliedKeys())
                    .containsExactly("schedule.enabled");
            runner.tick();
            verify(store).findDue(anyLong());
            verify(store).tryQueueDue(eq(31L), anyLong(), anyString(), anyLong());
        } finally {
            lifecycle.stop();
        }
    }

    @AfterEach
    void restoreConfigDirProperty() {
        if (!configDirOverridden) {
            return;
        }
        if (previousConfigDir == null) {
            System.clearProperty(RuntimeFiles.CONFIG_DIR_PROPERTY);
        } else {
            System.setProperty(RuntimeFiles.CONFIG_DIR_PROPERTY, previousConfigDir);
        }
    }

    @Test
    @DisplayName("热重载会重绑插件配置 Bean，并按应用顺序返回去重的宿主与插件字段")
    void reloadsPluginConfigurationPropertiesAndReportsKeys() throws IOException {
        Path configDir = useTempConfigDir();
        Files.createDirectories(configDir.resolve(RuntimeFiles.PLUGIN_CONFIG_DIR));
        Files.writeString(configDir.resolve(RuntimeFiles.CONFIG_YAML),
                "download.user-flat-folder: false\nguest-invite.tts-request-limit-minute: 7\n", StandardCharsets.UTF_8);
        Files.writeString(configDir.resolve(RuntimeFiles.PLUGIN_CONFIG_DIR).resolve("fixture.properties"),
                "fixture.endpoint=new-value\n", StandardCharsets.UTF_8);

        FixturePluginConfig pluginConfig = new FixturePluginConfig();
        pluginConfig.setEndpoint("old-value");
        FixtureGuestInviteConfig guestConfig = new FixtureGuestInviteConfig();
        AnnotationConfigApplicationContext child = new AnnotationConfigApplicationContext();
        child.registerBean(FixturePluginConfig.class, () -> pluginConfig);
        child.registerBean(FixtureGuestInviteConfig.class, () -> guestConfig);
        child.refresh();
        try {
            PluginLifecycleService lifecycleService = mock(PluginLifecycleService.class);
            serveContext(lifecycleService, "fixture", child);

            RuntimeConfigReloadService service = newService(provider(lifecycleService), new StandardEnvironment());

            RuntimeConfigReloadService.ReloadResult result =
                    service.reloadHotConfig(List.of(" fixture.endpoint ",
                            "guest-invite.tts-request-limit-minute", "fixture.endpoint"));

            assertThat(pluginConfig.getEndpoint()).isEqualTo("new-value");
            assertThat(guestConfig.getTtsRequestLimitMinute()).isEqualTo(7);
            assertThat(result.appliedKeys())
                    .containsExactly("guest-invite.tts-request-limit-minute", "fixture.endpoint");
        } finally {
            child.close();
        }
    }

    @Test
    @DisplayName("同轮热重载共用普通插件配置快照，后续重载读取更新并撤回删除的来源")
    void sharesPluginPropertiesAcrossOneReload() throws IOException {
        Path configDir = useTempConfigDir();
        Path pluginDirectory = Files.createDirectories(configDir.resolve(RuntimeFiles.PLUGIN_CONFIG_DIR));
        Files.writeString(configDir.resolve(RuntimeFiles.CONFIG_YAML),
                "download.user-flat-folder: false\n", StandardCharsets.UTF_8);
        Path properties = pluginDirectory.resolve("fixture.properties");
        Files.writeString(properties, "fixture.endpoint=first\n", StandardCharsets.UTF_8);
        var lifecycleService = mock(PluginLifecycleService.class);
        var environment = new StandardEnvironment();
        var service = newService(provider(lifecycleService), environment);
        try (var first = new AnnotationConfigApplicationContext();
             var second = new AnnotationConfigApplicationContext()) {
            first.register(FixturePluginConfiguration.class);
            second.register(FixturePluginConfiguration.class);
            first.refresh();
            second.refresh();
            serveContext(lifecycleService, "first", first);
            serveContext(lifecycleService, "second", second);
            when(lifecycleService.servingPluginIds()).thenReturn(
                    new java.util.LinkedHashSet<>(List.of("first", "second")));
            var visits = new java.util.concurrent.atomic.AtomicInteger();
            doAnswer(invocation -> {
                Consumer<ConfigurableApplicationContext> operation = invocation.getArgument(1);
                operation.accept(first);
                if (visits.incrementAndGet() % 2 == 0) {
                    Files.writeString(properties, "fixture.endpoint=second\n", StandardCharsets.UTF_8);
                }
                return true;
            }).when(lifecycleService).withServingContext(eq("first"), any());

            service.reloadHotConfig(List.of("fixture.endpoint"));

            assertThat(first.getBean(FixturePluginConfig.class).getEndpoint()).isEqualTo("first");
            assertThat(second.getBean(FixturePluginConfig.class).getEndpoint()).isEqualTo("first");
            assertThat(environment.getProperty("fixture.endpoint")).isEqualTo("first");
            service.reloadHotConfig(List.of("fixture.endpoint"));
            assertThat(first.getBean(FixturePluginConfig.class).getEndpoint()).isEqualTo("second");
            assertThat(second.getBean(FixturePluginConfig.class).getEndpoint()).isEqualTo("second");

            serveContext(lifecycleService, "first", first);
            serveContext(lifecycleService, "second", second);
            when(lifecycleService.servingPluginIds()).thenReturn(
                    new java.util.LinkedHashSet<>(List.of("first", "second")));
            Files.delete(properties);
            service.reloadHotConfig(List.of("fixture.endpoint"));
            assertThat(environment.getProperty("fixture.endpoint")).isNull();
            assertThat(first.getEnvironment().getProperty("fixture.endpoint")).isNull();
            assertThat(second.getEnvironment().getProperty("fixture.endpoint")).isNull();
        }
    }

    @Test
    @DisplayName("只读受影响的凭据，一个 owner 失败时继续重载其它 owner 并报告双方结果")
    void isolatesCredentialReadFailuresByAffectedOwner() throws IOException {
        Path configDir = useTempConfigDir();
        Path pluginDirectory = Files.createDirectories(configDir.resolve(RuntimeFiles.PLUGIN_CONFIG_DIR));
        Files.writeString(configDir.resolve(RuntimeFiles.CONFIG_YAML), "download.user-flat-folder: false\n");
        Path properties = pluginDirectory.resolve("fixture.properties");
        Files.writeString(properties, "fixture.endpoint=first\n");
        var lifecycle = mock(PluginLifecycleService.class);
        var credentials = credentialPropertySourceProvider();
        doThrow(new IllegalStateException("synthetic unreadable credential envelope")).when(credentials).snapshotFor("other");
        var service = newService(provider(lifecycle), new StandardEnvironment(), new ProxyConfig(), new SslConfig(), credentials);
        try (var healthy = new AnnotationConfigApplicationContext(); var broken = new AnnotationConfigApplicationContext()) {
            healthy.register(FixturePluginConfiguration.class);
            broken.registerBean(OtherPluginConfig.class);
            healthy.refresh();
            broken.refresh();
            serveContext(lifecycle, "fixture", healthy);
            serveContext(lifecycle, "other", broken);
            when(lifecycle.servingPluginIds()).thenReturn(new LinkedHashSet<>(List.of("other", "fixture")));

            var first = service.reloadHotConfig(List.of("fixture.endpoint"));
            assertThat(first.appliedKeys()).contains("fixture.endpoint");
            assertThat(first.failedKeys()).isEmpty();
            verify(credentials, never()).snapshotFor("other");
            assertThat(healthy.getBean(FixturePluginConfig.class).getEndpoint()).isEqualTo("first");

            Files.writeString(properties, "fixture.endpoint=second\nother.endpoint=configured\n");
            var mixed = service.reloadHotConfig(List.of("other.endpoint", "fixture.endpoint"));
            assertThat(mixed.appliedKeys()).contains("fixture.endpoint").doesNotContain("other.endpoint");
            assertThat(mixed.failedKeys()).containsExactly("other.endpoint");
            assertThat(healthy.getBean(FixturePluginConfig.class).getEndpoint()).isEqualTo("second");
            assertThat(broken.getBean(OtherPluginConfig.class).getEndpoint()).isEqualTo("original");

            doReturn(new PluginContextPropertySnapshot(Map.of(), Set.of())).when(credentials).snapshotFor("other");
            assertThat(service.reloadHotConfig(List.of("other.endpoint")).appliedKeys()).containsExactly("other.endpoint");
            assertThat(broken.getBean(OtherPluginConfig.class).getEndpoint()).isEqualTo("configured");
        }
    }

    @ConfigurationProperties("other")
    static class OtherPluginConfig {
        private String endpoint = "original";

        public String getEndpoint() {
            return endpoint;
        }

        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }
    }

    @Test
    @DisplayName("首次热重载会把新宿主配置源置于子 context 的启动配置之前")
    void firstReloadOverridesInheritedStartupConfigInActivePluginContext() throws IOException {
        Path configDir = useTempConfigDir();
        Files.createDirectories(configDir);
        Path configPath = configDir.resolve(RuntimeFiles.CONFIG_YAML);
        Files.writeString(configPath,
                "guest-invite.tts-request-limit-minute: 7\n", StandardCharsets.UTF_8);

        PluginLifecycleService lifecycleService = mock(PluginLifecycleService.class);
        StandardEnvironment parentEnvironment = new StandardEnvironment();
        parentEnvironment.getPropertySources().addLast(new MapPropertySource(
                "fixtureStartupConfig", Map.of("guest-invite.tts-request-limit-minute", "30")));
        RuntimeConfigReloadService service = newService(provider(lifecycleService), parentEnvironment);

        try (AnnotationConfigApplicationContext parent = new AnnotationConfigApplicationContext()) {
            parent.setEnvironment(parentEnvironment);
            parent.refresh();
            PluginApplicationContextFactory factory =
                    new PluginApplicationContextFactory(
                            new PluginStreamRegistry(), new PluginRuntimeTaskRegistry());
            PluginContextModule module = new PluginContextModule(
                    "fixture", getClass().getClassLoader(), List.of(FixtureGuestInviteConfiguration.class));
            var child = factory.create(parent, module);
            try {
                FixtureGuestInviteConfig pluginConfig = child.getBean(FixtureGuestInviteConfig.class);
                assertThat(pluginConfig.getTtsRequestLimitMinute()).isEqualTo(30);
                serveContext(lifecycleService, "fixture", child);

                RuntimeConfigReloadService.ReloadResult result = service.reloadHotConfig();

                assertThat(pluginConfig.getTtsRequestLimitMinute()).isEqualTo(7);
                assertThat(child.getEnvironment().getProperty(
                        "guest-invite.tts-request-limit-minute")).isEqualTo("7");
                assertThat(result.appliedKeys())
                        .contains("guest-invite.tts-request-limit-minute");
            } finally {
                child.close();
            }
        }
    }

    @Test
    @DisplayName("无参热重载会刷新活动子 context 的宿主配置源并重绑插件镜像")
    void reloadsAppliedHostKeysIntoActivePluginContext() throws IOException {
        Path configDir = useTempConfigDir();
        Files.createDirectories(configDir);
        Path configPath = configDir.resolve(RuntimeFiles.CONFIG_YAML);
        Files.writeString(configPath,
                "guest-invite.tts-request-limit-minute: 30\n", StandardCharsets.UTF_8);

        PluginLifecycleService lifecycleService = mock(PluginLifecycleService.class);
        when(lifecycleService.servingPluginIds()).thenReturn(Set.of());
        StandardEnvironment parentEnvironment = new StandardEnvironment();
        RuntimeConfigReloadService service = newService(provider(lifecycleService), parentEnvironment);
        service.reloadHotConfig();

        try (AnnotationConfigApplicationContext parent = new AnnotationConfigApplicationContext()) {
            parent.setEnvironment(parentEnvironment);
            parent.refresh();
            PluginApplicationContextFactory factory =
                    new PluginApplicationContextFactory(
                            new PluginStreamRegistry(), new PluginRuntimeTaskRegistry());
            PluginContextModule module = new PluginContextModule(
                    "fixture", getClass().getClassLoader(), List.of(FixtureGuestInviteConfiguration.class));
            var child = factory.create(parent, module);
            try {
                FixtureGuestInviteConfig pluginConfig = child.getBean(FixtureGuestInviteConfig.class);
                assertThat(pluginConfig.getTtsRequestLimitMinute()).isEqualTo(30);
                serveContext(lifecycleService, "fixture", child);
                Files.writeString(configPath,
                        "guest-invite.tts-request-limit-minute: 7\n", StandardCharsets.UTF_8);

                RuntimeConfigReloadService.ReloadResult result = service.reloadHotConfig();

                assertThat(child.getBean(FixtureGuestInviteConfig.class)).isSameAs(pluginConfig);
                assertThat(pluginConfig.getTtsRequestLimitMinute()).isEqualTo(7);
                assertThat(child.getEnvironment().getProperty(
                        "guest-invite.tts-request-limit-minute")).isEqualTo("7");
                assertThat(result.appliedKeys())
                        .contains("guest-invite.tts-request-limit-minute");
            } finally {
                child.close();
            }
        }
    }

    @Test
    @DisplayName("热重载从活动 Environment 绑定并保持命令行、系统属性与环境变量优先级")
    void reloadBindsFromActiveEnvironmentWithStandardPrecedence() throws IOException {
        Path configDir = useTempConfigDir();
        Files.createDirectories(configDir);
        Files.writeString(configDir.resolve(RuntimeFiles.CONFIG_YAML), """
                proxy.host: yaml-host
                proxy.port: 7000
                ssl.domain: yaml.example
                """, StandardCharsets.UTF_8);
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("commandLineArgs", Map.of(
                "proxy.host", "command-host")));
        environment.getPropertySources().replace(
                StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME,
                new MapPropertySource(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME, Map.of(
                        "proxy.port", "7100")));
        environment.getPropertySources().replace(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        Map.of("SSL_DOMAIN", "environment.example")));
        ProxyConfig proxyConfig = new ProxyConfig();
        SslConfig sslConfig = new SslConfig();
        RuntimeConfigReloadService service = newService(
                RuntimeConfigReloadServiceTest.<PluginLifecycleService>provider(null),
                environment, proxyConfig, sslConfig);

        service.reloadHotConfig();

        assertThat(proxyConfig.getHost()).isEqualTo("command-host");
        assertThat(proxyConfig.getPort()).isEqualTo(7100);
        assertThat(sslConfig.getDomain()).isEqualTo("environment.example");
        assertThat(environment.getProperty("proxy.host")).isEqualTo("command-host");
        assertThat(environment.getProperty("proxy.port")).isEqualTo("7100");
        assertThat(environment.getProperty("ssl.domain")).isEqualTo("environment.example");
    }

    @Test
    @DisplayName("热重载后的插件新子 context 读取活动 Environment 的同一有效值")
    void restartedPluginContextReadsReloadedEnvironmentValue() throws IOException {
        Path configDir = useTempConfigDir();
        Files.createDirectories(configDir.resolve(RuntimeFiles.PLUGIN_CONFIG_DIR));
        Files.writeString(configDir.resolve(RuntimeFiles.CONFIG_YAML),
                "download.user-flat-folder: false\n", StandardCharsets.UTF_8);
        Path pluginConfigPath = configDir.resolve(RuntimeFiles.PLUGIN_CONFIG_DIR).resolve("fixture.properties");
        Files.writeString(pluginConfigPath, "fixture.endpoint=before-reload\n", StandardCharsets.UTF_8);
        StandardEnvironment environment = new StandardEnvironment();
        RuntimeConfigReloadService service = newService(
                RuntimeConfigReloadServiceTest.<PluginLifecycleService>provider(null), environment);
        service.reloadHotConfig();

        try (AnnotationConfigApplicationContext parent = new AnnotationConfigApplicationContext()) {
            parent.setEnvironment(environment);
            parent.refresh();
            PluginApplicationContextFactory factory =
                    new PluginApplicationContextFactory(
                            new PluginStreamRegistry(), new PluginRuntimeTaskRegistry());
            PluginContextModule module = new PluginContextModule(
                    "fixture", getClass().getClassLoader(), List.of(FixturePluginConfiguration.class));
            var firstChild = factory.create(parent, module);
            assertThat(firstChild.getBean(FixturePluginConfig.class).getEndpoint()).isEqualTo("before-reload");
            firstChild.close();

            Files.writeString(pluginConfigPath, "fixture.endpoint=after-reload\n", StandardCharsets.UTF_8);
            service.reloadHotConfig(List.of("fixture.endpoint"));

            var restartedChild = factory.create(parent, module);
            try {
                assertThat(restartedChild.getBean(FixturePluginConfig.class).getEndpoint())
                        .isEqualTo("after-reload");
                assertThat(restartedChild.getEnvironment().getProperty("fixture.endpoint"))
                        .isEqualTo("after-reload");
            } finally {
                restartedChild.close();
            }
        }
    }

    @Test
    @DisplayName("Boot 父环境下凭证在首次绑定、热重载和子上下文重建后保持 owner 隔离")
    void reloadsCredentialIntoOwnerChildContextOnly() throws IOException {
        Path configDir = useTempConfigDir();
        Files.createDirectories(configDir);
        Files.writeString(configDir.resolve(RuntimeFiles.CONFIG_YAML),
                "download.user-flat-folder: false\n", StandardCharsets.UTF_8);
        PluginCredentialStore store = new PluginCredentialStore();
        store.update("fixture", Map.of("fixture.api-key", "initial-credential"));
        try (AnnotationConfigApplicationContext parent = new AnnotationConfigApplicationContext()) {
            ConfigurationPropertySources.attach(parent.getEnvironment());
            parent.refresh();
            PluginApplicationContextFactory factory = new PluginApplicationContextFactory(
                    credentialPropertySourceProvider()::snapshotFor,
                    new PluginStreamRegistry(), new PluginRuntimeTaskRegistry());
            PluginContextModule module = new PluginContextModule(
                    "fixture", getClass().getClassLoader(), List.of(FixturePluginConfiguration.class));
            try (ConfigurableApplicationContext child = factory.create(parent, module)) {
                FixturePluginConfig pluginConfig = child.getBean(FixturePluginConfig.class);
                assertThat(pluginConfig.getApiKey()).isEqualTo("initial-credential");
                PluginLifecycleService lifecycleService = mock(PluginLifecycleService.class);
                serveContext(lifecycleService, "fixture", child);
                RuntimeConfigReloadService service = newService(provider(lifecycleService), parent.getEnvironment());

                store.update("fixture", Map.of("fixture.api-key", FAKE_CREDENTIAL));
                service.reloadHotConfig(List.of("fixture.api-key"));

                assertThat(pluginConfig.getApiKey()).isEqualTo(FAKE_CREDENTIAL);
                assertThat(Binder.get(child.getEnvironment()).bind("fixture.api-key", String.class).orElse(null))
                        .isEqualTo(FAKE_CREDENTIAL);
                assertThat(parent.getEnvironment().getProperty("fixture.api-key")).isNull();
            }
            try (ConfigurableApplicationContext restarted = factory.create(parent, module)) {
                assertThat(restarted.getBean(FixturePluginConfig.class).getApiKey()).isEqualTo(FAKE_CREDENTIAL);
            }
        }
    }

    private RuntimeConfigReloadService newService(ObjectProvider<PluginLifecycleService> lifecycleService,
                                                  ConfigurableEnvironment environment) {
        return newService(lifecycleService, environment, new ProxyConfig(), new SslConfig());
    }

    private RuntimeConfigReloadService newService(ObjectProvider<PluginLifecycleService> lifecycleService,
                                                  ConfigurableEnvironment environment,
                                                  ProxyConfig proxyConfig,
                                                  SslConfig sslConfig) {
        return newService(lifecycleService, environment, proxyConfig, sslConfig, credentialPropertySourceProvider());
    }

    private RuntimeConfigReloadService newService(ObjectProvider<PluginLifecycleService> lifecycleService,
                                                  ConfigurableEnvironment environment, ProxyConfig proxyConfig,
                                                  SslConfig sslConfig, PluginCredentialPropertySourceService credentials) {
        return new RuntimeConfigReloadService(
                new ArchiveConfig(),
                new GuestInviteConfig(),
                new SetupProperties(),
                sslConfig,
                new MaintenanceProperties(),
                proxyConfig,
                new UpdateConfig(),
                new NarrationTtsConfig(),
                new NotificationConfig(),
                downloadConfig, scheduleConfig,
                lifecycleService,
                environment,
                credentials);
    }

    private static PluginCredentialPropertySourceService credentialPropertySourceProvider() {
        PluginCredentialPropertySourceService service =
                mock(PluginCredentialPropertySourceService.class);
        when(service.snapshotFor(any())).thenAnswer(invocation -> {
            String owner = invocation.getArgument(0);
            try {
                Map<String, Object> ownerProperties = new java.util.LinkedHashMap<>();
                ownerProperties.putAll(new PluginCredentialStore().readAll(owner));
                Set<String> sensitiveKeys = new java.util.LinkedHashSet<>(ownerProperties.keySet());
                sensitiveKeys.add("fixture.api-key");
                return new PluginContextPropertySnapshot(ownerProperties, sensitiveKeys);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        return service;
    }

    private static void serveContext(
            PluginLifecycleService lifecycleService,
            String pluginId,
            ConfigurableApplicationContext context) {
        when(lifecycleService.servingPluginIds()).thenReturn(Set.of(pluginId));
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Consumer<ConfigurableApplicationContext> operation = invocation.getArgument(1);
            operation.accept(context);
            return true;
        }).when(lifecycleService).withServingContext(eq(pluginId), any());
    }

    private Path useTempConfigDir() {
        previousConfigDir = System.getProperty(RuntimeFiles.CONFIG_DIR_PROPERTY);
        configDirOverridden = true;
        Path configDir = tempDir.resolve("config");
        System.setProperty(RuntimeFiles.CONFIG_DIR_PROPERTY, configDir.toString());
        return configDir;
    }

    private static <T> ObjectProvider<T> provider(T bean) {
        return new ObjectProvider<>() {
            @Override
            public T getObject(Object... args) {
                return bean;
            }

            @Override
            public T getIfAvailable() {
                return bean;
            }

            @Override
            public T getObject() {
                return bean;
            }
        };
    }

    @ConfigurationProperties(prefix = "fixture")
    public static class FixturePluginConfig {
        private volatile String endpoint = "";
        private volatile String apiKey = "";

        public String getEndpoint() {
            return endpoint;
        }

        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(FixturePluginConfig.class)
    static class FixturePluginConfiguration {
    }

    @ConfigurationProperties(prefix = "guest-invite")
    public static class FixtureGuestInviteConfig {
        private volatile int ttsRequestLimitMinute = 30;

        public int getTtsRequestLimitMinute() {
            return ttsRequestLimitMinute;
        }

        public void setTtsRequestLimitMinute(int ttsRequestLimitMinute) {
            this.ttsRequestLimitMinute = ttsRequestLimitMinute;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(FixtureGuestInviteConfig.class)
    static class FixtureGuestInviteConfiguration {
    }
}
