package top.sywyar.pixivdownload.plugin;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import top.sywyar.pixivdownload.plugin.api.plugin.PixivFeaturePlugin;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginKind;
import top.sywyar.pixivdownload.web.LocalRequestTrust;

import java.util.Set;
import java.util.stream.Collectors;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/** 共享契约与宿主的字节码依赖边界。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PluginApiDependencyGuardTest {

    private final JavaClasses productionClasses = new ClassFileImporter()
            .withImportOption(new ImportOption.DoNotIncludeTests())
            .withImportOption(location -> !location.asURI().toString()
                    .contains("pixivdownload-plugin-gui-swing"))
            .importPackages("top.sywyar.pixivdownload");
    private static final Set<String> BUILT_IN_CORE_PLUGIN_IDS = BuiltInPlugins.createAll().stream()
            .filter(plugin -> plugin.kind() == PluginKind.CORE)
            .map(PixivFeaturePlugin::id)
            .collect(Collectors.toUnmodifiableSet());

    @Test
    @DisplayName("plugin.api 必须自包含：只依赖 JDK、jakarta.servlet 与 plugin.api 自身")
    void pluginApiIsSelfContained() {
        classes()
                .that().resideInAPackage("top.sywyar.pixivdownload.plugin.api..")
                .should().onlyDependOnClassesThat()
                .resideInAnyPackage("top.sywyar.pixivdownload.plugin.api..", "java..", "javax.sql..",
                        "jakarta.servlet..")
                .because("plugin.api 是跨插件边界共享的契约包，不得依赖任何业务包或框架；"
                        + "javax.sql 是 JDK 标准 API、jakarta.servlet 是 Servlet 规范 API，"
                        + "两者都仅允许精确服务接口使用（见下一条规则）")
                .check(productionClasses);
    }

    @Test
    @DisplayName("plugin.api 仅请求 owner 接口可依赖 Servlet API，其余契约保持纯 JDK")
    void pluginApiDataTypesStayPureJdk() {
        classes()
                .that().resideInAPackage("top.sywyar.pixivdownload.plugin.api..")
                .and().doNotHaveFullyQualifiedName(
                        top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentityResolver.class.getName())
                .should().onlyDependOnClassesThat()
                .resideInAnyPackage("top.sywyar.pixivdownload.plugin.api..", "java..")
                .because("jakarta.servlet 仅限 RequestOwnerIdentityResolver，"
                        + "纯数据的 contribution / record / 事件类型必须保持零依赖")
                .check(productionClasses);
    }

    @Test
    @DisplayName("plugin.api 不得重新拥有核心作品查询、元数据、资产、删除或可见性契约")
    void pluginApiDoesNotOwnCoreWorkContracts() {
        assertThat(productionClasses.contain("top.sywyar.pixivdownload.core.work.model.WorkMetadata"))
                .as("核心作品契约必须实际出现在 ArchUnit 导入结果中，避免所有权守卫空跑")
                .isTrue();

        assertThat(productionClasses.stream()
                .filter(javaClass -> javaClass.getPackageName()
                        .startsWith("top.sywyar.pixivdownload.plugin.api.work"))
                .map(JavaClass::getName)
                .sorted()
                .toList())
                .as("完整作品语义由 core-api 长期拥有，plugin-api classpath 不得残留旧契约")
                .isEmpty();
    }

    @Test
    @DisplayName("plugin.api 队列和采集上下文只能依赖纯 JDK 与自身契约")
    void pluginApiQueueRuntimeIsPureJdk() {
        classes()
                .that().resideInAnyPackage("top.sywyar.pixivdownload.plugin.api.download.queue..",
                        "top.sywyar.pixivdownload.plugin.api.download.context..")
                .should().onlyDependOnClassesThat()
                .resideInAnyPackage("top.sywyar.pixivdownload.plugin.api.download.queue..",
                        "top.sywyar.pixivdownload.plugin.api.download.context..", "java..")
                .because("队列 tracker / generation drain / 拒绝异常跨宿主与外置插件共享，"
                        + "不得耦合 Spring、HTTP 或 app 的本地化异常层")
                .check(productionClasses);

        assertThat(productionClasses.contain(
                top.sywyar.pixivdownload.plugin.api.download.queue.QueueTaskTracker.class.getName())).isTrue();
        assertThat(productionClasses.contain(
                top.sywyar.pixivdownload.plugin.api.download.queue.QueueGenerationDrain.class.getName())).isTrue();
        assertThat(productionClasses.contain(
                top.sywyar.pixivdownload.plugin.api.download.queue.QueueNotAcceptingException.class.getName())).isTrue();
        assertThat(productionClasses.contain(
                top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials.class.getName())).isTrue();
        assertThat(productionClasses.contain(
                top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException.class.getName())).isTrue();
    }

    @Test
    @DisplayName("plugin.api.gui 契约只能依赖 JDK 与 plugin-api 自身")
    void pluginApiGuiThemeContractIsPureJdk() {
        classes()
                .that().resideInAPackage("top.sywyar.pixivdownload.plugin.api.gui..")
                .should().onlyDependOnClassesThat()
                .resideInAnyPackage("top.sywyar.pixivdownload.plugin.api..", "java..")
                .because("GUI contribution 是跨边界契约：只能依赖 JDK 与 plugin-api 自身，"
                        + "不得引入 PF4J / Spring / FlatLaf / JNA 或 app 业务类型")
                .check(productionClasses);
    }

    @Test
    @DisplayName("plugin.api.schedule 契约只能依赖 JDK 与 schedule 契约自身")
    void pluginApiScheduleContractIsPureJdk() {
        classes()
                .that().resideInAPackage("top.sywyar.pixivdownload.plugin.api.schedule..")
                .should().onlyDependOnClassesThat()
                .resideInAnyPackage("top.sywyar.pixivdownload.plugin.api.schedule..", "java..")
                .because("计划来源、作品、凭证、Guard 与网络路由必须跨插件 classloader 稳定，"
                        + "不得依赖 Servlet、Spring、Jackson、PF4J 或 app 业务类型")
                .check(productionClasses);
    }

    @Test
    @DisplayName("core 包不得依赖 download 包：Hash 与本地资产定位只经核心资产包")
    void corePackageDoesNotDependOnDownloadPackage() {
        noClasses()
                .that().resideInAPackage("top.sywyar.pixivdownload.core..")
                .should().dependOnClassesThat()
                .resideInAPackage("top.sywyar.pixivdownload.download..")
                .because("ArtworkFileLocator / StagedFileDeletion / sidecar 捕获已迁入核心资产与 metadata；"
                        + "core 层不得依赖外置下载工作台的实现包")
                .check(productionClasses);
    }

    @Test
    @DisplayName("核心不得反向依赖 stats 插件包（组合根 BuiltInPlugins 除外）")
    void coreDoesNotDependOnStatsPlugin() {
        noClasses()
                .that().resideOutsideOfPackage("top.sywyar.pixivdownload.stats..")
                .and().doNotHaveFullyQualifiedName(BuiltInPlugins.class.getName())
                .should().dependOnClassesThat()
                .resideInAPackage("top.sywyar.pixivdownload.stats..")
                .because("stats 是功能插件，核心只能经 PluginRegistry 间接使用其 contribution；"
                        + "BuiltInPlugins 是既定的组合根例外")
                .check(productionClasses);
    }

    @Test
    @DisplayName("核心不得反向依赖 duplicate 外置插件包")
    void coreDoesNotDependOnDuplicatePlugin() {
        noClasses()
                .that().resideOutsideOfPackage("top.sywyar.pixivdownload.duplicate..")
                .should().dependOnClassesThat()
                .resideInAPackage("top.sywyar.pixivdownload.duplicate..")
                .because("重复检测由外置插件贡献，下载后的 Hash 索引由核心 ArtworkHashService 承担")
                .check(productionClasses);
    }

    @Test
    @DisplayName("核心 Hash 写入服务 ArtworkHashService 是核心 Bean：不得标 @PluginManagedBean")
    void artworkHashServiceIsCoreNotPluginManaged() {
        classes()
                .that().haveFullyQualifiedName("top.sywyar.pixivdownload.core.hash.ArtworkHashService")
                .should().notBeAnnotatedWith(
                        top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean.class)
                .because("下载后即时算 Hash 是核心资产索引链路，须由根包扫描装配的核心服务承载、"
                        + "不属任何功能插件、不随 plugins.<id>.enabled 缺席；标 @PluginManagedBean 会把它退回"
                        + "插件托管、重新引入『禁用 duplicate 却仍有插件托管 Bean 常驻』的归属歧义")
                .check(productionClasses);
    }

    @Test
    @DisplayName("核心不得反向依赖 gallery 插件包（组合根 BuiltInPlugins 除外）")
    void coreDoesNotDependOnGalleryPlugin() {
        noClasses()
                .that().resideOutsideOfPackage("top.sywyar.pixivdownload.gallery..")
                .and().doNotHaveFullyQualifiedName(BuiltInPlugins.class.getName())
                .should().dependOnClassesThat()
                .resideInAPackage("top.sywyar.pixivdownload.gallery..")
                .because("gallery 是功能插件，核心只能经 PluginRegistry 间接使用其 contribution；"
                        + "插画 SQL 仓库（GalleryRepository）已收编进核心"
                        + "数据层 core.metadata，BuiltInPlugins 是既定的组合根例外")
                .check(productionClasses);
    }

    @Test
    @DisplayName("核心不得反向依赖 novel.db 包（novel 包内、tts.narration 与组合根 CorePlugin 除外）")
    void coreDoesNotDependOnNovelDbPackage() {
        noClasses()
                .that().resideOutsideOfPackage("top.sywyar.pixivdownload.novel..")
                .and().resideOutsideOfPackage("top.sywyar.pixivdownload.tts.narration..")
                .and().doNotHaveFullyQualifiedName("top.sywyar.pixivdownload.plugin.CorePlugin")
                .should().dependOnClassesThat()
                .resideInAPackage("top.sywyar.pixivdownload.novel.db..")
                .because("小说查询数据归核心 metadata；本规则保留 novel、tts.narration 与 CorePlugin 的既有豁免")
                .check(productionClasses);
    }

    @Test
    @DisplayName("插件托管业务 Bean 不得直连数据库底层：JDBC / MyBatis 与核心 DB 实现层只能经核心语义 Store/API")
    void pluginManagedBeansMustNotAccessRawDatabaseDirectly() {
        // 这里只约束已导入的 @PluginManagedBean；无此注解的核心存储实现不在本规则检查面。
        noClasses()
                .that().areAnnotatedWith(top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean.class)
                .should().dependOnClassesThat(
                        JavaClass.Predicates.resideInAnyPackage(
                                        "java.sql..", "javax.sql..",
                                        "org.springframework.jdbc..",
                                        "org.apache.ibatis..",
                                        "top.sywyar.pixivdownload.core.schedule.db..",
                                        "top.sywyar.pixivdownload.core.stats.db..")
                                .or(JavaClass.Predicates.belongToAnyOf(
                                        top.sywyar.pixivdownload.core.db.PixivMapper.class,
                                        top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixMapper.class)))
                .because("插件托管业务 Bean 对核心表的访问必须经核心语义 Store/API（ScheduledTaskStore / "
                        + "StatsQueryStore 等），不得自建 JdbcTemplate / 注入池化 DataSource / 直依赖 MyBatis mapper "
                        + "或核心 DB 实现层做自由 SQL；核心实现层（@Repository，非 @PluginManagedBean）不受此约束")
                .check(productionClasses);
    }

    @Test
    @DisplayName("内置 CORE 的业务 Bean 不得标 @ConditionalOnPluginEnabled（method 级与 class 级都覆盖）")
    void builtInCorePluginBeansMustNotBeConditionalOnPluginEnabled() {
        // 条件注解只读开关；内置 CORE 的不可禁用性须同时约束工厂方法和整个配置类。
        ArchCondition<JavaMethod> methodNotGateBuiltInCore =
                new ArchCondition<>("@Bean 方法不得用 @ConditionalOnPluginEnabled 门控内置 CORE") {
                    @Override
                    public void check(JavaMethod method, ConditionEvents events) {
                        String pluginId = method.getAnnotationOfType(ConditionalOnPluginEnabled.class).value();
                        if (BUILT_IN_CORE_PLUGIN_IDS.contains(pluginId)) {
                            events.add(SimpleConditionEvent.violated(method,
                                    method.getFullName() + " 用 @ConditionalOnPluginEnabled(\"" + pluginId
                                            + "\") 门控了内置 CORE——核心 Bean 必须恒无条件装配"));
                        }
                    }
                };
        ArchCondition<JavaClass> typeNotGateBuiltInCore =
                new ArchCondition<>("@Configuration 类不得用 @ConditionalOnPluginEnabled 门控内置 CORE") {
                    @Override
                    public void check(JavaClass clazz, ConditionEvents events) {
                        String pluginId = clazz.getAnnotationOfType(ConditionalOnPluginEnabled.class).value();
                        if (BUILT_IN_CORE_PLUGIN_IDS.contains(pluginId)) {
                            events.add(SimpleConditionEvent.violated(clazz,
                                    clazz.getFullName() + " 用 @ConditionalOnPluginEnabled(\"" + pluginId
                                            + "\") 门控了内置 CORE——核心托管 Bean 必须恒无条件装配"));
                        }
                    }
                };
        String because = "OnPluginEnabledCondition 只读原始开关且不回指组合根；内置 CORE 的 Bean 一律不标本注解"
                + "（method 级或 class 级都不行）、恒无条件装配";
        methods()
                .that().areAnnotatedWith(ConditionalOnPluginEnabled.class)
                .should(methodNotGateBuiltInCore)
                .because(because)
                .check(productionClasses);
        // @Target 含 TYPE，但当前生产无类级用法 → allowEmptyShould 放行空集（前向守卫）。
        classes()
                .that().areAnnotatedWith(ConditionalOnPluginEnabled.class)
                .should(typeNotGateBuiltInCore)
                .allowEmptyShould(true)
                .because(because)
                .check(productionClasses);
    }

    @Test
    @DisplayName("宿主生产 classpath 不得实现 QueueOperations：具体操作只归各官方外置插件")
    void hostProductionMustNotImplementQueueOperations() {
        // app/core-api/plugin-runtime 只承载队列契约、注册与调用设施，不拥有任何具体队列实现。下载工作台、novel、
        // duplicate 等模块各自由模块内守卫约束其实现必须 @PluginManagedBean；这里用非空的宿主生产类全集作为检查面，
        // 避免旧规则仅筛实现类后因 app 本就没有实现而 allowEmpty，形成无法证明任何边界的空守卫。
        noClasses()
                .that().resideOutsideOfPackage("top.sywyar.pixivdownload.plugin.api..")
                .should().implement(
                        top.sywyar.pixivdownload.plugin.api.download.queue.QueueOperations.class)
                .because("QueueOperations 的具体实现属于贡献它的外置插件；宿主只保留 QueueOperationRegistry，"
                        + "不得重新拥有具体下载或扫描队列适配器")
                .check(productionClasses);
    }

    @Test
    @DisplayName("common 不得依赖业务包：仅允许基础设施包与共享 LocalRequestTrust")
    void commonDependsOnlyOnInfrastructure() {
        noClasses()
                .that().resideInAPackage("top.sywyar.pixivdownload.common..")
                .should().dependOnClassesThat(
                        JavaClass.Predicates.resideInAPackage("top.sywyar.pixivdownload..")
                                .and(DescribedPredicate.not(JavaClass.Predicates.resideInAnyPackage(
                                        "top.sywyar.pixivdownload.common..",
                                        "top.sywyar.pixivdownload.config..",
                                        "top.sywyar.pixivdownload.i18n..")
                                        .or(JavaClass.Predicates.belongToAnyOf(LocalRequestTrust.class)))))
                .because("common 是叶子工具包，只允许依赖 config / i18n 基础设施包；"
                        + "NetworkUtils 可精确委托 core-api 中纯 JDK 的 LocalRequestTrust，"
                        + "不得借此宽放 web 包或其它业务类型")
                .check(productionClasses);
    }

    @Test
    @DisplayName("quota 包不得依赖 download 包：配额打包排除 sidecar 经中性 WorkSidecarFiles 判定")
    void quotaDoesNotDependOnDownloadPackage() {
        noClasses()
                .that().resideInAPackage("top.sywyar.pixivdownload.quota..")
                .should().dependOnClassesThat()
                .resideInAPackage("top.sywyar.pixivdownload.download..")
                .because("quota 是配额管理包，配额打包排除 *.meta.json 经核心中性类 "
                        + "core.metadata.sidecar.WorkSidecarFiles 判定，不得反向依赖 download 包（消除 "
                        + "download ↔ quota 循环回潮）")
                .check(productionClasses);
    }
}
