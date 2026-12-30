package top.sywyar.pixivdownload.plugin;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.testsupport.HostTypeIndex;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static top.sywyar.pixivdownload.testsupport.JvmSource.references;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 直接核查工作台模块的生产输出，避免宿主按另一份 classpath 重复导入或跳过检查。 */
class DownloadWorkbenchDependencyGuardTest {

    private static final String[] HOST_PRIVATE_CLASS_RESOURCES = {
            "top/sywyar/pixivdownload/PixivDownloadApplication.class",
            "top/sywyar/pixivdownload/schedule/ScheduleService.class",
            "top/sywyar/pixivdownload/scripts/ScriptController.class",
            "top/sywyar/pixivdownload/core/download/web/DownloadQueueController.class",
            "org/apache/hc/client5/http/impl/classic/CloseableHttpClient.class",
            "org/apache/hc/core5/http/HttpRequest.class",
            "org/apache/http/client/HttpClient.class",
            "org/apache/http/nio/client/HttpAsyncClient.class"
    };
    private static final String APP_PACKAGE_PREFIX = "top.sywyar.pixivdownload.";
    private static final JavaClasses CLASSES = importPluginClasses();
    private static final Set<String> HOST_BOUNDARY_IMPLEMENTATIONS = Set.of(
            appType("common.UuidUtils"),
            appType("config.RuntimeFiles"),
            appType("core.appconfig.DownloadConfig"),
            appType("core.appconfig.ArchiveConfig"),
            appType("core.notification.NotificationService"),
            appType("core.pixiv.PixivProxyAccessGuard"),
            appType("core.pixiv.PixivThumbnailFetchService"),
            appType("ffmpeg.FfmpegInstallation"),
            appType("ffmpeg.FfmpegLocator"),
            appType("i18n.WebI18nBundleRegistry"),
            appType("archive.AdminArchiveService"),
            appType("setup.SetupService"),
            appType("setup.guest.GuestAccessGuard"));
    private static final DescribedPredicate<JavaClass> HOST_BOUNDARY_IMPLEMENTATION =
            new DescribedPredicate<>("host runtime/config/setup implementation") {
                @Override
                public boolean test(JavaClass javaClass) {
                    return HOST_BOUNDARY_IMPLEMENTATIONS.contains(javaClass.getFullName());
                }
            };
    private static final DescribedPredicate<JavaClass> HOST_DOWNLOAD_CONTROL_IMPLEMENTATION =
            new DescribedPredicate<>("host download control implementation") {
                @Override
                public boolean test(JavaClass javaClass) {
                    String className = javaClass.getFullName();
                    return className.startsWith(
                            appType("core.download.control."))
                            || className.startsWith(
                            appType("core.download.queue."))
                            || className.startsWith(
                            appType("plugin.registry.DownloadExtension"));
                }
            };
    private static final DescribedPredicate<JavaClass> HOST_SCHEDULE_CAPABILITY_IMPLEMENTATION =
            new DescribedPredicate<>("host schedule capability implementation") {
                @Override
                public boolean test(JavaClass javaClass) {
                    return javaClass.getFullName().startsWith(
                            appType("core.schedule.capability."));
                }
            };
    private static final DescribedPredicate<JavaClass> HOST_USERSCRIPT_IMPLEMENTATION =
            new DescribedPredicate<>("host userscript implementation or visitor rate limiter") {
                @Override
                public boolean test(JavaClass javaClass) {
                    String className = javaClass.getFullName();
                    return className.equals(appType("quota.RateLimitService"))
                            || className.startsWith(appType("scripts.ScriptRegistry"))
                            || className.startsWith(appType("scripts.ScriptResource"))
                            || className.startsWith(appType("scripts.UserscriptRegistry"));
                }
            };
    private static final Set<String> DIRECT_PIXIV_TRANSPORT_IMPLEMENTATIONS = Set.of(
            "org.springframework.http.client.ClientHttpResponse",
            "org.springframework.web.client.RestTemplate",
            appType("common.PixivRequestHeaders"));
    private static final DescribedPredicate<JavaClass> DIRECT_PIXIV_TRANSPORT_IMPLEMENTATION =
            new DescribedPredicate<>("direct Pixiv transport implementation") {
                @Override
                public boolean test(JavaClass javaClass) {
                    return DIRECT_PIXIV_TRANSPORT_IMPLEMENTATIONS.contains(javaClass.getFullName());
                }
            };
    private static final DescribedPredicate<JavaClass> HOST_LIFECYCLE_IMPLEMENTATION =
            new DescribedPredicate<>("host plugin stream or runtime-task implementation") {
                @Override
                public boolean test(JavaClass javaClass) {
                    String className = javaClass.getFullName();
                    return className.equals(
                            appType("plugin.lifecycle.PluginStream"))
                            || className.equals(
                            appType("plugin.lifecycle.PluginStreamRegistry"))
                            || className.startsWith(
                            "top.sywyar.pixivdownload.plugin.runtime.stream.")
                            || className.startsWith(
                            "top.sywyar.pixivdownload.plugin.runtime.task.");
                }
            };

    @Test
    @DisplayName("下载工作台生产代码不得硬编码可选下载类型")
    void workbenchProductionSourcesDoNotHardcodeOptionalDownloadTypes() throws IOException {
        Path root = repositoryRoot().resolve("pixivdownload-plugin-download-workbench/src/main");
        try (Stream<Path> sources = Files.walk(root)) {
            for (Path source : sources.filter(Files::isRegularFile).sorted().toList()) {
                assertNoOptionalDownloadTypes(source);
            }
        }
    }

    @Test
    @DisplayName("下载类型扫描接受二进制资源，但仍拒绝其中夹带的可选类型标识")
    void optionalTypeScanChecksTextInsideBinaryResources(@TempDir Path directory) throws IOException {
        Path resource = directory.resolve("resource.bin");
        byte[] binary = {0, (byte) 0xff, (byte) 0x81};
        Files.write(resource, binary);
        assertNoOptionalDownloadTypes(resource);
        for (String forbidden : List.of("DoUyIn", "抖音")) {
            Files.writeString(resource, forbidden, StandardCharsets.UTF_8, StandardOpenOption.APPEND);
            assertThatThrownBy(() -> assertNoOptionalDownloadTypes(resource))
                    .isInstanceOf(AssertionError.class);
            Files.write(resource, binary);
        }
    }

    private static void assertNoOptionalDownloadTypes(Path source) throws IOException {
        // 标识 lint 也遍历二进制资源，无效 UTF-8 字节不应阻止检查其中的合法文本片段。
        assertThat(new String(Files.readAllBytes(source), StandardCharsets.UTF_8))
                .as(source.toString())
                .doesNotContainIgnoringCase("douyin")
                .doesNotContain("抖音");
    }

    @Test
    @DisplayName("下载工作台不得依赖宿主私有 HTTP 类型")
    void workbenchDoesNotDependOnPrivateHttpTypes() {
        noClasses()
                .that().resideInAnyPackage(
                        "top.sywyar.pixivdownload.download..",
                        "top.sywyar.pixivdownload.schedule..",
                        "top.sywyar.pixivdownload.scripts..",
                        "top.sywyar.pixivdownload.plugin")
                .should().dependOnClassesThat()
                .resideInAnyPackage("org.apache.hc..", "org.apache.http..")
                .orShould().dependOnClassesThat()
                .haveFullyQualifiedName(
                        "org.springframework.http.client."
                                + "HttpComponentsClientHttpRequestFactory")
                .because("插件只能经稳定 HTTP 契约消费宿主传输能力")
                .check(CLASSES);
    }

    @Test
    @DisplayName("下载工作台测试类路径不得包含 app 与宿主私有 HTTP 实现")
    void workbenchClasspathExcludesHostApplicationAndPrivateHttpStack() {
        ClassLoader classLoader = getClass().getClassLoader();
        for (String resource : HOST_PRIVATE_CLASS_RESOURCES) {
            assertThat(classLoader.getResource(resource)).as(resource).isNull();
        }
    }

    @Test
    @DisplayName("下载工作台生产与测试源码不得引用 app owned 类型")
    void workbenchSourcesDoNotReferenceAppOwnedTypes() throws IOException {
        Path root = repositoryRoot();
        var appTypes = HostTypeIndex.fromApplication(root);
        List<String> violations = new ArrayList<>();

        collectAppTypeReferences(root, "src/main/java", appTypes, violations);
        collectAppTypeReferences(root, "src/test/java", appTypes, violations);

        assertThat(violations)
                .as("download-workbench must compile and test only against stable shared contracts")
                .isEmpty();
    }

    @Test
    @DisplayName("download 包不得依赖 novel 包")
    void downloadPackageDoesNotDependOnNovelPackage() {
        noClasses()
                .that().resideInAPackage("top.sywyar.pixivdownload.download..")
                .should().dependOnClassesThat()
                .resideInAPackage("top.sywyar.pixivdownload.novel..")
                .because("download-workbench 外置后不得重新引入 download -> novel 编译依赖")
                .check(CLASSES);
    }

    @Test
    @DisplayName("通用凭证宿主不得硬编码来源会话字段或策略私有命名")
    void genericCredentialHostDoesNotHardcodeSourceCredentialSemantics() throws IOException {
        Path root = repositoryRoot().resolve("pixivdownload-plugin-download-workbench");
        List<Path> genericCredentialSources = List.of(
                repositoryRoot().resolve("pixivdownload-plugin-api/src/main/java/"
                        + "top/sywyar/pixivdownload/plugin/api/schedule/security/ScheduleCredentialRedactor.java"),
                root.resolve("src/main/resources/static/pixiv-batch-alt/alt-schedule-actions.js"));
        String[] forbidden = {
                "PHPSESSID",
                "authorize-cookie",
                "revoke-cookie",
                "clear-cookie",
                "no-cookie",
                "schedule-overuse"
        };

        for (Path source : genericCredentialSources) {
            assertThat(Files.isRegularFile(source))
                    .as(root.relativize(source).toString())
                    .isTrue();
            assertThat(read(source))
                    .as(root.relativize(source).toString())
                    .doesNotContainIgnoringCase(forbidden);
        }
        Path stylesheet = root.resolve(
                "src/main/resources/static/pixiv-batch-alt/pixiv-batch-alt-schedule.css");
        assertThat(read(stylesheet))
                .as(root.relativize(stylesheet).toString())
                .doesNotContain("schedule-overuse");
    }

    @Test
    @DisplayName("插件托管业务 Bean 不得直连数据库底层")
    void pluginManagedBeansMustNotAccessRawDatabaseDirectly() {
        noClasses()
                .that().areAnnotatedWith(top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean.class)
                .should().dependOnClassesThat()
                .resideInAnyPackage(
                        "top.sywyar.pixivdownload.core.schedule.db..",
                        "top.sywyar.pixivdownload.core.stats.db..",
                        "javax.sql..", "java.sql..",
                        "org.springframework.jdbc..",
                        "org.apache.ibatis..")
                .because("插件托管 Bean 对核心数据的访问必须经核心语义 Store/API，不得绕过到 JDBC / MyBatis / 核心 DB 实现层")
                .check(CLASSES);
    }

    @Test
    @DisplayName("下载工作台不得依赖宿主队列命令与扩展 registry 实现")
    void workbenchUsesStableDownloadControlPlane() {
        noClasses()
                .should().dependOnClassesThat(HOST_DOWNLOAD_CONTROL_IMPLEMENTATION)
                .because("descriptor 快照、currentness 与队列命令对象身份由宿主 DownloadControlPlane adapter 维护")
                .check(CLASSES);
    }

    @Test
    @DisplayName("下载工作台脚本入口只消费稳定目录且不自行重复限流")
    void workbenchUsesStableUserscriptCatalog() {
        noClasses()
                .should().dependOnClassesThat(HOST_USERSCRIPT_IMPLEMENTATION)
                .because("脚本扫描、资源物化与游客 UUID 限流归宿主；工作台只消费 UserscriptCatalog")
                .check(CLASSES);
    }

    @Test
    @DisplayName("下载工作台 SSE 只通过 owner-scoped 稳定端口登记推流与后台任务")
    void workbenchUsesStableStreamAndRuntimeTaskRegistrars() {
        noClasses()
                .should().dependOnClassesThat(HOST_LIFECYCLE_IMPLEMENTATION)
                .because("插件只取得由宿主盖章 owner 的稳定 registrar，不得依赖 app/runtime 生命周期实现")
                .check(CLASSES);

        classes()
                .that().haveFullyQualifiedName(
                        "top.sywyar.pixivdownload.download.controller.SSEController")
                .should().dependOnClassesThat()
                .haveFullyQualifiedName(
                        "top.sywyar.pixivdownload.plugin.api.stream.PluginStreamRegistrar")
                .because("SSE 生命周期注册必须经 plugin-api 的 owner-scoped 稳定端口")
                .check(CLASSES);

        classes()
                .that().haveFullyQualifiedName(
                        "top.sywyar.pixivdownload.download.controller.SSEController")
                .should().dependOnClassesThat()
                .haveFullyQualifiedName(
                        "top.sywyar.pixivdownload.plugin.api.task.PluginRuntimeTaskRegistrar")
                .because("heartbeat 与进度任务必须由宿主 owner-scoped 包装器承载并参与 quiesce drain")
                .check(CLASSES);
    }

    @Test
    @DisplayName("下载工作台的 Pixiv 传输必须通过稳定宿主端口")
    void pixivTransfersUseStableHostPorts() {
        noClasses()
                .should().dependOnClassesThat(DIRECT_PIXIV_TRANSPORT_IMPLEMENTATION)
                .because("插件只拥有请求编排与 HTTP 投影，请求头、目标校验和具体客户端转换归宿主稳定端口")
                .check(CLASSES);
    }

    @Test
    @DisplayName("下载工作台不得依赖宿主路径、配置、i18n、通知、FFmpeg、代理访问、setup 与访客守卫实现")
    void workbenchDoesNotDependOnHostBoundaryImplementations() {
        noClasses()
                .should().dependOnClassesThat(HOST_BOUNDARY_IMPLEMENTATION)
                .because("外置插件只能依赖稳定路径、设置、身份、i18n、通知、FFmpeg、代理访问端口与 WorkVisibilityService")
                .check(CLASSES);
    }

    @Test
    @DisplayName("计划来源与作品执行器必须 @PluginManagedBean")
    void scheduledSourceAndWorkExecutorsMustBePluginManaged() {
        classes()
                .that().areAssignableTo(
                        top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledSourceExecutor.class)
                .and().areNotInterfaces()
                .should().beAnnotatedWith(
                        top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean.class)
                .andShould().notBeAnnotatedWith(org.springframework.stereotype.Service.class)
                .because("来源执行器随贡献插件 publication 与 child context 生命周期归属，不得被根包扫描注册")
                .check(CLASSES);

        classes()
                .that().areAssignableTo(
                        top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkExecutor.class)
                .and().areNotInterfaces()
                .should().beAnnotatedWith(
                        top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean.class)
                .andShould().notBeAnnotatedWith(org.springframework.stereotype.Service.class)
                .because("作品执行器随贡献插件 publication 与 child context 生命周期归属，不得被根包扫描注册")
                .check(CLASSES);
    }

    @Test
    @DisplayName("队列宿主操作适配器必须 @PluginManagedBean")
    void queueOperationsMustBePluginManaged() {
        classes()
                .that().areAssignableTo(
                        top.sywyar.pixivdownload.plugin.api.download.queue.QueueOperations.class)
                .and().areNotInterfaces()
                .should().beAnnotatedWith(
                        top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean.class)
                .andShould().notBeAnnotatedWith(org.springframework.stereotype.Service.class)
                .because("队列操作适配器随贡献插件生命周期归属，不得被根包扫描注册")
                .check(CLASSES);
    }

    @Test
    @DisplayName("工作台的启停由插件上下文统一管理，内部 Bean 不读取原始插件开关")
    void workbenchBeansMustNotBeConditionalOnPluginEnabled() {
        assertThat(CLASSES.stream()
                .filter(javaClass -> javaClass.isAnnotatedWith(ConditionalOnPluginEnabled.class))
                .map(JavaClass::getName)
                .toList())
                .as("工作台配置类随插件上下文启停，不得读取待重启的期望开关")
                .isEmpty();
        assertThat(CLASSES.stream()
                .flatMap(javaClass -> javaClass.getMethods().stream())
                .filter(method -> method.isAnnotatedWith(ConditionalOnPluginEnabled.class))
                .map(method -> method.getFullName())
                .toList())
                .as("工作台 Bean 随插件上下文启停，不得读取待重启的期望开关")
                .isEmpty();
    }

    @Test
    @DisplayName("外置模块类导入非空且覆盖关键工作台类型")
    void pluginClassImportIsNonEmpty() {
        assertThat(CLASSES).anyMatch(type -> type.getPackageName().startsWith(APP_PACKAGE_PREFIX + "download.schedule.")
                || type.getPackageName().equals(APP_PACKAGE_PREFIX + "download.schedule"));
        assertThat(CLASSES).extracting(JavaClass::getName)
                .contains("top.sywyar.pixivdownload.download.DownloadWorkbenchPlugin",
                        "top.sywyar.pixivdownload.download.controller.DownloadTaskController");
    }

    private static JavaClasses importPluginClasses() {
        Path classesDir = Path.of("target", "classes");
        if (!Files.isDirectory(classesDir)) {
            classesDir = Path.of("pixivdownload-plugin-download-workbench", "target", "classes");
        }
        assertThat(Files.isDirectory(classesDir))
                .as("download-workbench target/classes should exist before ArchUnit guards run")
                .isTrue();
        return new ClassFileImporter()
                .withImportOption(new ImportOption.DoNotIncludeTests())
                .importPath(classesDir);
    }

    private static void collectAppTypeReferences(Path root,
                                                 String sourcePath,
                                                 HostTypeIndex appTypes,
                                                 List<String> violations) throws IOException {
        Path sourceRoot = root.resolve("pixivdownload-plugin-download-workbench")
                .resolve(sourcePath);
        try (Stream<Path> sources = Files.walk(sourceRoot)) {
            var files = sources.filter(path -> path.toString().endsWith(".java")).sorted().toList();
            assertThat(files).as("Java sources under %s", sourceRoot).isNotEmpty();
            for (Path source : files) {
                var refs = references(read(source));
                for (String appType : appTypes.candidates(refs)) {
                    if (HostTypeIndex.referencesType(refs, appType)) {
                        violations.add(root.relativize(source) + " -> " + appType);
                    }
                }
            }
        }
    }

    private static String appType(String relativeName) {
        return APP_PACKAGE_PREFIX + relativeName;
    }

    private static Path repositoryRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isRegularFile(current.resolve(
                    "pixivdownload-official-plugins/pom.xml"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Cannot locate repository root");
    }

    private static String read(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("Failed to read " + path, failure);
        }
    }
}
