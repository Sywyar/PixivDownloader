package top.sywyar.pixivdownload.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.CompositePropertySource;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.stereotype.Service;
import top.sywyar.pixivdownload.maintenance.MaintenanceProperties;
import top.sywyar.pixivdownload.core.notification.NotificationConfig;
import top.sywyar.pixivdownload.notification.NotificationConfigKeys;
import top.sywyar.pixivdownload.notification.NotificationScenario;
import top.sywyar.pixivdownload.core.appconfig.MultiModeConfig;
import top.sywyar.pixivdownload.setup.SetupProperties;
import top.sywyar.pixivdownload.setup.guest.config.GuestInviteConfig;
import top.sywyar.pixivdownload.core.narration.NarrationTtsConfig;
import top.sywyar.pixivdownload.i18n.MessageBundles;
import top.sywyar.pixivdownload.config.credential.PluginCredentialPropertySourceService;
import top.sywyar.pixivdownload.gui.config.ConfigFileEditor;
import top.sywyar.pixivdownload.plugin.api.plugin.AtomicConfigurationProperties;
import top.sywyar.pixivdownload.plugin.lifecycle.PluginLifecycleService;
import top.sywyar.pixivdownload.plugin.runtime.context.PluginApplicationContextFactory;
import top.sywyar.pixivdownload.plugin.runtime.context.PluginContextPropertySnapshot;
import top.sywyar.pixivdownload.update.UpdateConfig;
import top.sywyar.pixivdownload.schedule.ScheduleConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class RuntimeConfigReloadService {

    private static final Pattern SAFE_CONFIG_KEY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");
    private static final String RUNTIME_CONFIG_PROPERTY_SOURCE = "pixivdownloadRuntimeConfig";

    private final MultiModeConfig multiModeConfig;
    private final GuestInviteConfig guestInviteConfig;
    private final SetupProperties setupProperties;
    private final SslConfig sslConfig;
    private final MaintenanceProperties maintenanceProperties;
    private final ProxyConfig proxyConfig;
    private final UpdateConfig updateConfig;
    private final NarrationTtsConfig narrationTtsConfig;
    private final NotificationConfig notificationConfig;
    private final ScheduleConfig scheduleConfig;
    private final ObjectProvider<PluginLifecycleService> pluginLifecycleService;
    private final ConfigurableEnvironment environment;
    private final PluginCredentialPropertySourceService pluginCredentialPropertySourceService;

    public synchronized ReloadResult reloadHotConfig() throws IOException {
        return reloadHotConfig(List.of());
    }

    public synchronized ReloadResult reloadHotConfig(List<String> changedKeys) throws IOException {
        Set<String> requested = new LinkedHashSet<>(normalizeChangedKeys(changedKeys));
        Set<String> applied = new LinkedHashSet<>();
        Set<String> failed = new LinkedHashSet<>();
        PluginLifecycleService lifecycle = pluginLifecycleService.getIfAvailable();
        var plugins = findPluginBindings(lifecycle);
        Map<String, PluginContextPropertySnapshot> credentials = new LinkedHashMap<>();
        Path configPath = RuntimeFiles.resolveConfigYamlPath();
        new ConfigFileEditor(configPath).asConfigFile().withWriteLock(() -> {
            reloadHostConfig(loadBinder(configPath), applied);
            requested.addAll(applied);
            for (var entry : plugins.entrySet()) {
                var keys = entry.getValue().matchingKeys(requested);
                if (keys.isEmpty()) continue;
                try {
                    credentials.put(entry.getKey(), pluginCredentialPropertySourceService.snapshotFor(entry.getKey()));
                } catch (RuntimeException failure) {
                    failed.addAll(keys);
                    logPluginReloadFailure(entry.getKey(), keys, failure);
                }
            }
        });
        Set<String> rebound = new LinkedHashSet<>();
        for (var entry : credentials.entrySet()) {
            var plugin = plugins.get(entry.getKey());
            rebindPluginConfig(lifecycle, entry.getKey(), plugin, entry.getValue(), requested, rebound, failed);
        }
        requested.stream().filter(rebound::contains).forEach(applied::add);
        applied.removeAll(failed);

        if (!applied.isEmpty()) {
            log.info(message("gui.config.log.hot-reloaded", applied));
        }
        return new ReloadResult(List.copyOf(applied), requested.stream().filter(failed::contains).toList());
    }

    private void reloadHostConfig(Binder binder, Set<String> applied) {
        MultiModeConfig nextMultiMode = bind(binder, "multi-mode", MultiModeConfig::new, MultiModeConfig.class);
        GuestInviteConfig nextGuestInvite = bind(binder, "guest-invite", GuestInviteConfig::new, GuestInviteConfig.class);
        SetupProperties nextSetup = bind(binder, "setup", SetupProperties::new, SetupProperties.class);
        SslConfig nextSsl = bind(binder, "ssl", SslConfig::new, SslConfig.class);
        MaintenanceProperties nextMaintenance = bind(binder, "maintenance", MaintenanceProperties::new, MaintenanceProperties.class);
        ProxyConfig nextProxy = bind(binder, "proxy", ProxyConfig::new, ProxyConfig.class);
        UpdateConfig nextUpdate = bind(binder, "update", UpdateConfig::new, UpdateConfig.class);
        NarrationTtsConfig nextNarrationTts = bind(binder, "narration-tts", NarrationTtsConfig::new, NarrationTtsConfig.class);
        NotificationConfig nextNotification = bind(binder, "notification", NotificationConfig::new, NotificationConfig.class);
        ScheduleConfig nextSchedule = bind(binder, "schedule", ScheduleConfig::new, ScheduleConfig.class);

        applyMultiModeConfig(nextMultiMode, applied);
        applyGuestInviteConfig(nextGuestInvite, applied);
        applySetupConfig(nextSetup, applied);
        applySslConfig(nextSsl, applied);
        applyMaintenanceConfig(nextMaintenance, applied);
        applyProxyConfig(nextProxy, applied);
        applyUpdateConfig(nextUpdate, applied);
        applyNarrationTtsConfig(nextNarrationTts, applied);
        applyNotificationConfig(nextNotification, applied);
        applyScheduleConfig(nextSchedule, applied);
    }

    private Binder loadBinder(Path configPath) throws IOException {
        if (!Files.isRegularFile(configPath)) {
            throw new IOException("config.yaml not found: " + configPath.toAbsolutePath());
        }

        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> loaded = loader.load("runtime-config", new FileSystemResource(configPath));
        refreshEnvironment(loaded);
        return new Binder(ConfigurationPropertySources.from(environment.getPropertySources()));
    }

    private void refreshEnvironment(List<PropertySource<?>> loadedYamlSources) {
        MutablePropertySources sources = environment.getPropertySources();
        sources.remove(RUNTIME_CONFIG_PROPERTY_SOURCE);
        sources.remove(PluginConfigPropertySourceLoader.PROPERTY_SOURCE_NAME);

        CompositePropertySource runtimeConfig = new CompositePropertySource(RUNTIME_CONFIG_PROPERTY_SOURCE);
        loadedYamlSources.forEach(runtimeConfig::addPropertySource);
        if (sources.contains(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)) {
            sources.addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, runtimeConfig);
        } else if (sources.contains(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME)) {
            sources.addAfter(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME, runtimeConfig);
        } else {
            sources.addFirst(runtimeConfig);
        }

        PluginConfigPropertySourceLoader.load()
                .ifPresent(pluginConfig -> sources.addBefore(RUNTIME_CONFIG_PROPERTY_SOURCE, pluginConfig));
    }

    private <T> T bind(Binder binder, String prefix, Supplier<T> fallback, Class<T> type) {
        return binder.bind(prefix, Bindable.of(type)).orElseGet(fallback);
    }

    private void applyScheduleConfig(ScheduleConfig next, Set<String> applied) {
        applyIfChanged(applied, "schedule.enabled", scheduleConfig.isEnabled(), next.isEnabled(),
                () -> scheduleConfig.setEnabled(next.isEnabled()));
        applyIfChanged(applied, "schedule.max-tasks", scheduleConfig.getMaxTasks(), next.getMaxTasks(),
                () -> scheduleConfig.setMaxTasks(next.getMaxTasks()));
        applyIfChanged(applied, "schedule.auth-failure-circuit-breaker",
                scheduleConfig.getAuthFailureCircuitBreaker(), next.getAuthFailureCircuitBreaker(),
                () -> scheduleConfig.setAuthFailureCircuitBreaker(next.getAuthFailureCircuitBreaker()));
        applyIfChanged(applied, "schedule.pending-max-attempts",
                scheduleConfig.getPendingMaxAttempts(), next.getPendingMaxAttempts(),
                () -> scheduleConfig.setPendingMaxAttempts(next.getPendingMaxAttempts()));
    }

    private void applyMultiModeConfig(MultiModeConfig next, Set<String> applied) {
        MultiModeConfig.Quota currentQuota = ensureQuota(multiModeConfig);
        MultiModeConfig.Quota nextQuota = ensureQuota(next);

        applyIfChanged(applied,
                "multi-mode.quota.enabled",
                currentQuota.isEnabled(),
                nextQuota.isEnabled(),
                () -> currentQuota.setEnabled(nextQuota.isEnabled()));
        applyIfChanged(applied,
                "multi-mode.quota.max-artworks",
                currentQuota.getMaxArtworks(),
                nextQuota.getMaxArtworks(),
                () -> currentQuota.setMaxArtworks(nextQuota.getMaxArtworks()));
        applyIfChanged(applied,
                "multi-mode.quota.reset-period-hours",
                currentQuota.getResetPeriodHours(),
                nextQuota.getResetPeriodHours(),
                () -> currentQuota.setResetPeriodHours(nextQuota.getResetPeriodHours()));
        applyIfChanged(applied,
                "multi-mode.quota.archive-expire-minutes",
                currentQuota.getArchiveExpireMinutes(),
                nextQuota.getArchiveExpireMinutes(),
                () -> currentQuota.setArchiveExpireMinutes(nextQuota.getArchiveExpireMinutes()));
        applyIfChanged(applied,
                "multi-mode.quota.limit-image",
                currentQuota.getLimitImage(),
                nextQuota.getLimitImage(),
                () -> currentQuota.setLimitImage(nextQuota.getLimitImage()));
        applyIfChanged(applied,
                "multi-mode.quota.max-proxy-requests",
                currentQuota.getMaxProxyRequests(),
                nextQuota.getMaxProxyRequests(),
                () -> currentQuota.setMaxProxyRequests(nextQuota.getMaxProxyRequests()));

        applyIfChanged(applied,
                "multi-mode.post-download-mode",
                multiModeConfig.getPostDownloadMode(),
                next.getPostDownloadMode(),
                () -> multiModeConfig.setPostDownloadMode(next.getPostDownloadMode()));
        applyIfChanged(applied,
                "multi-mode.delete-after-hours",
                multiModeConfig.getDeleteAfterHours(),
                next.getDeleteAfterHours(),
                () -> multiModeConfig.setDeleteAfterHours(next.getDeleteAfterHours()));
        applyIfChanged(applied,
                "multi-mode.request-limit-minute",
                multiModeConfig.getRequestLimitMinute(),
                next.getRequestLimitMinute(),
                () -> multiModeConfig.setRequestLimitMinute(next.getRequestLimitMinute()));
        applyIfChanged(applied,
                "multi-mode.static-resource-request-limit-minute",
                multiModeConfig.getStaticResourceRequestLimitMinute(),
                next.getStaticResourceRequestLimitMinute(),
                () -> multiModeConfig.setStaticResourceRequestLimitMinute(next.getStaticResourceRequestLimitMinute()));
        applyIfChanged(applied,
                "multi-mode.limit-page",
                multiModeConfig.getLimitPage(),
                next.getLimitPage(),
                () -> multiModeConfig.setLimitPage(next.getLimitPage()));
    }

    private void applyGuestInviteConfig(GuestInviteConfig next, Set<String> applied) {
        applyIfChanged(applied,
                "guest-invite.request-limit-minute",
                guestInviteConfig.getRequestLimitMinute(),
                next.getRequestLimitMinute(),
                () -> guestInviteConfig.setRequestLimitMinute(next.getRequestLimitMinute()));
        applyIfChanged(applied,
                "guest-invite.static-resource-request-limit-minute",
                guestInviteConfig.getStaticResourceRequestLimitMinute(),
                next.getStaticResourceRequestLimitMinute(),
                () -> guestInviteConfig.setStaticResourceRequestLimitMinute(next.getStaticResourceRequestLimitMinute()));
        applyIfChanged(applied,
                "guest-invite.tts-request-limit-minute",
                guestInviteConfig.getTtsRequestLimitMinute(),
                next.getTtsRequestLimitMinute(),
                () -> guestInviteConfig.setTtsRequestLimitMinute(next.getTtsRequestLimitMinute()));
    }

    private void applySetupConfig(SetupProperties next, Set<String> applied) {
        applyIfChanged(applied,
                "setup.login-rate-limit-minute",
                setupProperties.getLoginRateLimitMinute(),
                next.getLoginRateLimitMinute(),
                () -> setupProperties.setLoginRateLimitMinute(next.getLoginRateLimitMinute()));
    }

    private void applySslConfig(SslConfig next, Set<String> applied) {
        applyIfChanged(applied,
                "ssl.domain",
                sslConfig.getDomain(),
                next.getDomain(),
                () -> sslConfig.setDomain(next.getDomain()));
    }

    private void applyMaintenanceConfig(MaintenanceProperties next, Set<String> applied) {
        applyIfChanged(applied,
                "maintenance.enabled",
                maintenanceProperties.isEnabled(),
                next.isEnabled(),
                () -> maintenanceProperties.setEnabled(next.isEnabled()));
        applyMaintenanceSchedule(DayOfWeek.MONDAY, "monday", next, applied);
        applyMaintenanceSchedule(DayOfWeek.TUESDAY, "tuesday", next, applied);
        applyMaintenanceSchedule(DayOfWeek.WEDNESDAY, "wednesday", next, applied);
        applyMaintenanceSchedule(DayOfWeek.THURSDAY, "thursday", next, applied);
        applyMaintenanceSchedule(DayOfWeek.FRIDAY, "friday", next, applied);
        applyMaintenanceSchedule(DayOfWeek.SATURDAY, "saturday", next, applied);
        applyMaintenanceSchedule(DayOfWeek.SUNDAY, "sunday", next, applied);
    }

    private void applyMaintenanceSchedule(DayOfWeek day, String key, MaintenanceProperties next, Set<String> applied) {
        MaintenanceProperties.DaySchedule currentSchedule = maintenanceProperties.mutableScheduleFor(day);
        MaintenanceProperties.DaySchedule nextSchedule = next.scheduleFor(day);
        applyIfChanged(applied,
                "maintenance." + key + ".enabled",
                currentSchedule.isEnabled(),
                nextSchedule.isEnabled(),
                () -> currentSchedule.setEnabled(nextSchedule.isEnabled()));
        applyIfChanged(applied,
                "maintenance." + key + ".time",
                currentSchedule.getTime(),
                nextSchedule.getTime(),
                () -> currentSchedule.setTime(nextSchedule.getTime()));
    }

    private void applyProxyConfig(ProxyConfig next, Set<String> applied) {
        applyIfChanged(applied,
                "proxy.enabled",
                proxyConfig.isEnabled(),
                next.isEnabled(),
                () -> proxyConfig.setEnabled(next.isEnabled()));
        applyIfChanged(applied,
                "proxy.host",
                proxyConfig.getHost(),
                next.getHost(),
                () -> proxyConfig.setHost(next.getHost()));
        applyIfChanged(applied,
                "proxy.port",
                proxyConfig.getPort(),
                next.getPort(),
                () -> proxyConfig.setPort(next.getPort()));
    }
    private void applyNarrationTtsConfig(NarrationTtsConfig next, Set<String> applied) {
        applyIfChanged(applied,
                "narration-tts.engine",
                narrationTtsConfig.getEngine(),
                next.getEngine(),
                () -> narrationTtsConfig.setEngine(next.getEngine()));
    }

    private void applyUpdateConfig(UpdateConfig next, Set<String> applied) {
        applyIfChanged(applied,
                "update.enabled",
                updateConfig.isEnabled(),
                next.isEnabled(),
                () -> updateConfig.setEnabled(next.isEnabled()));
        applyIfChanged(applied,
                "update.manifest-url",
                updateConfig.getManifestUrl(),
                next.getManifestUrl(),
                () -> updateConfig.setManifestUrl(next.getManifestUrl()));
        applyIfChanged(applied,
                "update.nightly-manifest-url",
                updateConfig.getNightlyManifestUrl(),
                next.getNightlyManifestUrl(),
                () -> updateConfig.setNightlyManifestUrl(next.getNightlyManifestUrl()));
        applyIfChanged(applied,
                "update.auto-check",
                updateConfig.isAutoCheck(),
                next.isAutoCheck(),
                () -> updateConfig.setAutoCheck(next.isAutoCheck()));
        applyIfChanged(applied,
                "update.check-nightly",
                updateConfig.getCheckNightly(),
                next.getCheckNightly(),
                () -> updateConfig.setCheckNightly(next.getCheckNightly()));
    }

    private static MultiModeConfig.Quota ensureQuota(MultiModeConfig config) {
        MultiModeConfig.Quota quota = config.getQuota();
        if (quota == null) {
            quota = new MultiModeConfig.Quota();
            config.setQuota(quota);
        }
        return quota;
    }

    private void applyNotificationConfig(NotificationConfig next, Set<String> applied) {
        for (NotificationScenario scenario : NotificationScenario.values()) {
            String id = scenario.id();
            boolean current = notificationConfig.isScenarioEnabled(id);
            boolean nextEnabled = next.isScenarioEnabled(id);
            applyIfChanged(applied,
                    NotificationConfigKeys.scenarioEnabledKey(id),
                    current,
                    nextEnabled,
                    () -> notificationConfig.setScenarioEnabled(id, nextEnabled));
        }
    }

    private static void applyIfChanged(Set<String> applied,
                                       String key,
                                       Object current,
                                       Object next,
                                       Runnable apply) {
        if (Objects.equals(current, next)) {
            return;
        }
        apply.run();
        applied.add(key);
    }

    private static Map<String, PluginBindings> findPluginBindings(PluginLifecycleService lifecycle) {
        Map<String, PluginBindings> result = new LinkedHashMap<>();
        if (lifecycle == null) return result;
        for (String owner : lifecycle.servingPluginIds()) {
            lifecycle.withServingContext(owner, context -> {
                Map<String, String> prefixes = new LinkedHashMap<>();
                for (String name : context.getBeanNamesForAnnotation(ConfigurationProperties.class)) {
                    var annotation = context.findAnnotationOnBean(name, ConfigurationProperties.class);
                    if (annotation == null) continue;
                    String prefix = annotation.prefix().isBlank() ? annotation.value() : annotation.prefix();
                    if (!prefix.isBlank()) prefixes.put(name, prefix.trim());
                }
                if (!prefixes.isEmpty()) result.put(owner, new PluginBindings(context, prefixes));
            });
        }
        return result;
    }

    private void rebindPluginConfig(PluginLifecycleService lifecycle, String owner, PluginBindings plugin,
                                    PluginContextPropertySnapshot credentials, Set<String> requested,
                                    Set<String> rebound, Set<String> failed) {
        var keys = plugin.matchingKeys(requested);
        try {
            boolean serving = lifecycle.withServingContext(owner, context -> {
                if (context != plugin.context()) {
                    throw new IllegalStateException("Plugin context changed before configuration could be reloaded");
                }
                refreshParentRuntimeConfigSource(context.getEnvironment());
                refreshPluginConfigSource(context.getEnvironment());
                PluginApplicationContextFactory.replaceScopedPropertySources(context.getEnvironment(), owner, credentials);
                Binder binder = new Binder(ConfigurationPropertySources.from(context.getEnvironment().getPropertySources()));
                plugin.prefixes().forEach((name, prefix) -> {
                    var matching = requested.stream().filter(key -> keyMatchesPrefix(key, prefix)).toList();
                    if (matching.isEmpty()) return;
                    try {
                        Object bean = context.getBean(name);
                        if (bean instanceof AtomicConfigurationProperties<?> atomic) {
                            publishConfiguration(binder, prefix, atomic);
                        } else {
                            binder.bind(prefix, Bindable.ofInstance(bean));
                        }
                        rebound.addAll(matching);
                    } catch (RuntimeException failure) {
                        failed.addAll(matching);
                        logPluginReloadFailure(owner, matching, failure);
                    }
                });
            });
            if (!serving) {
                failed.addAll(keys);
                log.warn("Plugin configuration reload skipped because the context stopped serving: owner={}, keys={}", owner, keys);
            }
        } catch (RuntimeException failure) {
            failed.addAll(keys);
            logPluginReloadFailure(owner, keys, failure);
        }
    }

    private static void logPluginReloadFailure(String owner, List<String> keys, RuntimeException failure) {
        log.warn("Plugin configuration reload failed: owner={}, keys={}, failureType={}",
                owner, keys, failure.getClass().getSimpleName());
    }

    private record PluginBindings(ConfigurableApplicationContext context, Map<String, String> prefixes) {
        List<String> matchingKeys(Set<String> requested) {
            return requested.stream()
                    .filter(key -> prefixes.values().stream().anyMatch(prefix -> keyMatchesPrefix(key, prefix)))
                    .toList();
        }
    }

    private void refreshParentRuntimeConfigSource(ConfigurableEnvironment childEnvironment) {
        MutablePropertySources childSources = childEnvironment.getPropertySources();
        PropertySource<?> current = environment.getPropertySources().get(RUNTIME_CONFIG_PROPERTY_SOURCE);
        if (current == null) {
            childSources.remove(RUNTIME_CONFIG_PROPERTY_SOURCE);
        } else if (childSources.contains(RUNTIME_CONFIG_PROPERTY_SOURCE)) {
            childSources.replace(RUNTIME_CONFIG_PROPERTY_SOURCE, current);
        } else if (childSources.contains(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)) {
            childSources.addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, current);
        } else if (childSources.contains(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME)) {
            childSources.addAfter(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME, current);
        } else {
            childSources.addFirst(current);
        }
    }

    private void refreshPluginConfigSource(ConfigurableEnvironment childEnvironment) {
        MutablePropertySources sources = childEnvironment.getPropertySources();
        sources.remove(PluginConfigPropertySourceLoader.PROPERTY_SOURCE_NAME);
        PropertySource<?> source = environment.getPropertySources()
                .get(PluginConfigPropertySourceLoader.PROPERTY_SOURCE_NAME);
        if (source != null) {
            if (sources.contains(RUNTIME_CONFIG_PROPERTY_SOURCE)) {
                sources.addBefore(RUNTIME_CONFIG_PROPERTY_SOURCE, source);
            } else {
                sources.addLast(source);
            }
        }
    }

    private static <T> void publishConfiguration(Binder binder, String prefix, AtomicConfigurationProperties<T> target) {
        target.publish(binder.bindOrCreate(prefix, target.snapshotType()));
    }

    private static boolean keyMatchesPrefix(String key, String prefix) {
        return key.equals(prefix) || key.startsWith(prefix + ".");
    }

    private static List<String> normalizeChangedKeys(List<String> changedKeys) {
        if (changedKeys == null || changedKeys.isEmpty()) {
            return List.of();
        }
        Set<String> safeKeys = new LinkedHashSet<>();
        for (String key : changedKeys) {
            if (key == null) {
                continue;
            }
            String normalized = key.trim();
            if (!normalized.isEmpty() && SAFE_CONFIG_KEY.matcher(normalized).matches()) {
                safeKeys.add(normalized);
            }
        }
        return List.copyOf(safeKeys);
    }

    private static String message(String code, Object... args) {
        return MessageBundles.getForLog(code, args);
    }

    public record ReloadResult(List<String> appliedKeys, List<String> failedKeys) {}
}
