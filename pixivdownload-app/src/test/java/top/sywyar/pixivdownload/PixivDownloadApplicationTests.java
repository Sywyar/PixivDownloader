package top.sywyar.pixivdownload;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import top.sywyar.pixivdownload.core.hash.ArtworkHashService;
import top.sywyar.pixivdownload.plugin.api.maintenance.MaintenanceTask;
import top.sywyar.pixivdownload.plugin.api.web.AccessPolicy;
import top.sywyar.pixivdownload.plugin.api.web.HttpMethod;
import top.sywyar.pixivdownload.plugin.management.PluginStatusService;
import top.sywyar.pixivdownload.plugin.registry.route.RouteAccessRegistry;
import top.sywyar.pixivdownload.plugin.runtime.status.PluginDiagnostic;
import top.sywyar.pixivdownload.plugin.runtime.status.PluginStatus;
import top.sywyar.pixivdownload.plugin.runtime.status.PluginStatusReport;

import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** 使用同一次无外置插件启动，所有断言只读宿主、内置插件状态与路由。 */
@DirtiesContext
@ResourceLock(Resources.SYSTEM_PROPERTIES)
@SpringBootTest(properties = {
        "setup.browser.auto-open=false"
})
class PixivDownloadApplicationTests {
    @RegisterExtension
    static final SpringTestRuntime RUNTIME = new SpringTestRuntime();

    @Autowired
    private ApplicationContext applicationContext;
    @Autowired
    private PluginStatusService pluginStatusService;
    @Autowired
    private RequestMappingHandlerMapping requestMappingHandlerMapping;
    @Autowired
    private RouteAccessRegistry routeAccessRegistry;

    /**
     * 自定义的宿主专用 {@code TaskExecutor} bean 会触发 Spring Boot 的
     * {@code applicationTaskExecutor}（{@code @ConditionalOnMissingBean(Executor.class)}）不再自动创建，
     * 而 Spring MVC 异步（SseEmitter 进度推送）依赖名为 {@code applicationTaskExecutor} 的执行器。
     * 这里锁定：默认执行器与宿主专用执行器同时存在，外置插件执行器不进入父上下文，
     * 防止再次顶掉默认池或让插件业务生命周期泄漏到宿主。
     */
    @Test
    void asyncExecutorsAreRegistered() {
        assertThat(applicationContext.containsBean("applicationTaskExecutor")).isTrue();
        assertThat(applicationContext.containsBean("downloadTaskExecutor")).isTrue();
        assertThat(applicationContext.containsBean("archiveTaskExecutor")).isTrue();
        assertThat(applicationContext.containsBean("novelDownloadTaskExecutor")).isFalse();
        assertThat(applicationContext.containsBean("novelTranslateTaskExecutor")).isFalse();
    }

    /**
     * novel 下载 controller 已随 novel 外置插件离开 core shell。core-only 上下文不应注册
     * 小说下载 handler；安装 novel 插件后由插件子上下文贡献。
     */
    @Test
    @DisplayName("core-only 不注册 novel 下载 controller")
    void novelControllerAbsentWhenExternalPluginMissing() {
        assertThat(mappedPatterns()).doesNotContain("/api/novel/download");
    }

    @Test
    @DisplayName("默认 core-only：核心 Hash 写入服务在场，duplicate 外置 Bean 不在场")
    void coreHashSeamPresentWhenDuplicatePluginMissing() {
        assertThat(applicationContext.getBeanNamesForType(ArtworkHashService.class)).hasSize(1);
        assertThat(applicationContext.getBeanDefinitionNames())
                .noneMatch(name -> name.toLowerCase(java.util.Locale.ROOT).contains("duplicate"));
    }

    @Test
    @DisplayName("core-only 默认维护任务不包含 duplicate 回填")
    void duplicateMaintenanceTaskAbsentWhenPluginMissing() {
        assertThat(applicationContext.getBeansOfType(MaintenanceTask.class).values())
                .extracting(MaintenanceTask::name)
                .doesNotContain("duplicate-hash-backfill")
                .contains("database-optimize", "guest-invite-cleanup");
    }

    @Test
    @DisplayName("core-only 内置插件 STARTED，可选下载工作台不产生缺失诊断")
    void builtInPluginsAreAllStartedAndCompatible() {
        PluginStatusReport report = pluginStatusService.report();

        assertThat(report.withStatus(PluginStatus.STARTED)).extracting(PluginDiagnostic::id)
                .containsExactlyInAnyOrder(
                        "core", "plugin-market");
        assertThat(report.withStatus(PluginStatus.MISSING_REQUIRED)).isEmpty();
        assertThat(report.withStatus(PluginStatus.INCOMPATIBLE)).isEmpty();
        assertThat(report.withStatus(PluginStatus.FAILED)).isEmpty();
        assertThat(report.hasUnmetRequirement()).isFalse();
        assertThat(report.diagnostics().stream().filter(diagnostic -> diagnostic.descriptor() != null).toList())
                .allSatisfy(diagnostic -> assertThat(diagnostic.descriptor().isSdkCompatible()).isTrue());
    }

    private Set<String> mappedPatterns() {
        return requestMappingHandlerMapping.getHandlerMethods().keySet().stream()
                .filter(info -> info.getPathPatternsCondition() != null)
                .flatMap(info -> info.getPathPatternsCondition().getPatternValues().stream())
                .collect(Collectors.toSet());
    }

    @Test
    @DisplayName("旧 /api/plugins/catalog/** 已无任何 controller 映射（迁移、不保留兼容桥）")
    void legacyCatalogMappingsRemoved() {
        assertThat(mappedPatterns())
                .as("旧受信 catalog 端点已迁移为 /api/plugin-market/**，不应再有任何 /api/plugins/catalog 映射")
                .noneMatch(pattern -> pattern.startsWith("/api/plugins/catalog"));
    }

    @Test
    @DisplayName("新 /api/plugin-market/** 端点有 handler 映射（仓库 / catalog / 详情 / 安装）")
    void marketMappingsPresent() {
        Set<String> patterns = mappedPatterns();
        assertThat(patterns).contains(
                "/api/plugin-market/repositories",
                "/api/plugin-market/catalog",
                "/api/plugin-market/content/{repositoryId}/{pluginId}/{version}/{kind}",
                "/api/plugin-market/content/{repositoryId}/{pluginId}/image",
                "/api/plugin-market/plugins/{repositoryId}/{pluginId}",
                "/api/plugin-market/{repositoryId}/{pluginId}/{version}/install");
    }

    @Test
    @DisplayName("新 /api/plugin-market/** 由 plugin-market 以 ADMIN 声明，GET / POST 均被覆盖")
    void marketRoutesDeclaredAdmin() {
        assertThat(routeAccessRegistry.isDeclared("/api/plugin-market/repositories", HttpMethod.GET)).isTrue();
        assertThat(routeAccessRegistry.isDeclared("/api/plugin-market/content/repository/plugin/3.2.4/readme", HttpMethod.GET)).isTrue();
        assertThat(routeAccessRegistry.isDeclared("/api/plugin-market/official/demo/1.0.0/install", HttpMethod.POST)).isTrue();
        assertThat(routeAccessRegistry.routes())
                .filteredOn(registered -> registered.route().pathPattern().equals("/api/plugin-market/**"))
                .singleElement().satisfies(registered -> {
                        assertThat(registered.pluginId()).isEqualTo("plugin-market");
                        assertThat(registered.route().accessPolicy()).isEqualTo(AccessPolicy.ADMIN);
                });
    }
}
