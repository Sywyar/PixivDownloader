package top.sywyar.pixivdownload.novel;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.testsupport.HostTypeIndex;
import top.sywyar.pixivdownload.novel.db.NovelDatabase;
import top.sywyar.pixivdownload.novel.db.NovelMapper;
import top.sywyar.pixivdownload.novel.download.NovelQueueOperations;
import top.sywyar.pixivdownload.novel.schedule.PixivScheduledNovelWorkExecutor;
import top.sywyar.pixivdownload.novelgallery.NovelBatchService;
import top.sywyar.pixivdownload.novelgallery.NovelGalleryService;
import top.sywyar.pixivdownload.novelgallery.NovelOwnedWorkSearch;
import top.sywyar.pixivdownload.novelgallery.controller.NovelGalleryController;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean;
import top.sywyar.pixivdownload.plugin.api.download.queue.QueueOperations;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkExecutor;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static top.sywyar.pixivdownload.testsupport.JvmSource.references;

@DisplayName("novel 模块边界守卫")
class NovelPluginModuleDependencyGuardTest {

    private static final String[] HOST_PRIVATE_CLASS_RESOURCES = {
            "top/sywyar/pixivdownload/PixivDownloadApplication.class",
            "org/apache/hc/client5/http/impl/classic/CloseableHttpClient.class",
            "org/apache/hc/core5/http/HttpRequest.class",
            "org/apache/http/client/HttpClient.class",
            "org/apache/http/nio/client/HttpAsyncClient.class"
    };
    private static final List<String> FORBIDDEN_RESOURCE_BASENAMES = List.of(
            "classpath:i18n/" + "messages",
            "classpath:i18n/" + "ValidationMessages",
            "classpath:i18n/mail/" + "messages",
            "classpath:i18n/push/" + "messages",
            "classpath:i18n/tts/" + "messages",
            "classpath:i18n/web/" + "tts");

    private static final JavaClasses CLASSES = new ClassFileImporter()
            .withImportOption(new ImportOption.DoNotIncludeTests())
            .importPackages("top.sywyar.pixivdownload.novel", "top.sywyar.pixivdownload.novelgallery");

    @Test
    @DisplayName("novel-gallery 托管 Bean 不得直连数据库底层或核心 mapper")
    void novelGalleryManagedBeansDoNotAccessRawDatabaseDirectly() {
        noClasses()
                .that().resideInAPackage("top.sywyar.pixivdownload.novelgallery..")
                .should().dependOnClassesThat()
                .resideInAnyPackage(
                        "java.sql..",
                        "javax.sql..",
                        "org.springframework.jdbc..",
                        "org.apache.ibatis..",
                        "top.sywyar.pixivdownload.core.schedule.db..",
                        "top.sywyar.pixivdownload.core.stats.db..")
                .because("novel-gallery 只能经小说核心服务与 plugin.api 契约读取展示数据，"
                        + "不得自建 JDBC/MyBatis 访问核心表")
                .check(CLASSES);
        noClasses()
                .that().resideInAPackage("top.sywyar.pixivdownload.novelgallery..")
                .should().dependOnClassesThat(JavaClass.Predicates.belongToAnyOf(
                        top.sywyar.pixivdownload.novel.db.NovelMapper.class))
                .because("novel-gallery 不得直接依赖小说核心 mapper")
                .check(CLASSES);
    }

    @Test
    @DisplayName("novel 不得依赖宿主私有 HTTP 类型")
    void novelDoesNotDependOnPrivateHttpTypes() {
        noClasses()
                .that().resideInAnyPackage(
                        "top.sywyar.pixivdownload.novel..",
                        "top.sywyar.pixivdownload.novelgallery..")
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
    @DisplayName("novel 测试类路径不得包含 app 与宿主私有 HTTP 实现")
    void novelClasspathExcludesHostApplicationAndPrivateHttpStack() {
        ClassLoader classLoader = getClass().getClassLoader();
        for (String resource : HOST_PRIVATE_CLASS_RESOURCES) {
            assertThat(classLoader.getResource(resource)).as(resource).isNull();
        }
    }

    @Test
    @DisplayName("novel 生产与测试源码不得引用 app owned 类型或跨 owner bundle")
    void novelSourcesDoNotReferenceAppOwnedTypes() throws IOException {
        Path root = repositoryRoot();
        var appTypes = HostTypeIndex.fromApplication(root);
        List<String> violations = new ArrayList<>();

        collectAppTypeReferences(root, "src/main/java", appTypes, violations);
        collectAppTypeReferences(root, "src/test/java", appTypes, violations);
        assertThat(violations)
                .as("novel must compile and test only against stable shared contracts")
                .isEmpty();
    }

    @Test
    @DisplayName("novel-gallery 通用查询走中性接口且仅正文适配层可读插件数据库")
    void novelGalleryServicesKeepPrivateContentAccessInOwnedAdapter() {
        Set<String> forbiddenTypes = Set.of(
                NovelDatabase.class.getName(),
                hostType("top.sywyar.pixivdownload.core.metadata.novel", "NovelGalleryRepository"),
                hostType("top.sywyar.pixivdownload.core.metadata.novel", "NovelMetadataRepository"),
                hostType("top.sywyar.pixivdownload.author", "AuthorService"));
        noClasses()
                .that(JavaClass.Predicates.belongToAnyOf(
                        NovelGalleryService.class,
                        NovelBatchService.class))
                .should().dependOnClassesThat(com.tngtech.archunit.base.DescribedPredicate.describe(
                        "宿主元数据实现或插件正文数据库",
                        javaClass -> forbiddenTypes.contains(javaClass.getName())))
                .because("novel-gallery 的通用元数据查询走 WorkQueryService/WorkMetadataRepository，"
                        + "删除走 WorkDeletionService，普通文件枚举走 WorkAssetService")
                .check(CLASSES);
    }

    @Test
    @DisplayName("小说删除只能走宿主统一作品删除入口")
    void novelPersistenceDoesNotExposeDeletionBypass() {
        assertThat(Arrays.stream(NovelDatabase.class.getDeclaredMethods())
                .map(Method::getName))
                .doesNotContain("deleteNovel", "markNovelDeleted");

        assertThat(Arrays.stream(NovelMapper.class.getDeclaredMethods()).map(Method::getName))
                .doesNotContain("deleteNovel", "markNovelDeleted");
        noClasses().should().dependOnClassesThat().resideInAnyPackage(
                "org.apache.ibatis..", "org.mybatis..", "org.springframework.jdbc..",
                "top.sywyar.pixivdownload.databasesqlite..", "top.sywyar.pixivdownload.databasepostgresql..")
                .check(CLASSES);
    }

    @Test
    @DisplayName("novel 生产代码只能依赖宿主稳定端口，不得依赖配置、模式、路径、身份与可见性实现")
    void novelModuleDoesNotDependOnHostImplementations() {
        Set<String> forbiddenTypes = Set.of(
                hostType("top.sywyar.pixivdownload.core.appconfig", "DownloadConfig"),
                hostType("top.sywyar.pixivdownload.core.appconfig", "ArchiveConfig"),
                hostType("top.sywyar.pixivdownload.config", "DebugConfig"),
                hostType("top.sywyar.pixivdownload.config", "RuntimeFiles"),
                hostType("top.sywyar.pixivdownload.common", "ErrorResponse"),
                hostType("top.sywyar.pixivdownload.common", "PixivCoverDownloader"),
                hostType("top.sywyar.pixivdownload.common", "PixivRequestHeaders"),
                hostType("top.sywyar.pixivdownload.common", "SafePathSegment"),
                hostType("top.sywyar.pixivdownload.core.ai", "AiService"),
                hostType("top.sywyar.pixivdownload.core.db", "PixivDatabase"),
                hostType("top.sywyar.pixivdownload.core.db.pathprefix", "PathPrefixCodec"),
                hostType("top.sywyar.pixivdownload.core.db.schema", "DatabaseInitializer"),
                hostType("top.sywyar.pixivdownload.core.metadata.novel", "NovelMetadataRepository"),
                hostType("top.sywyar.pixivdownload.core.metadata.novel", "NovelMetadataRow"),
                hostType("top.sywyar.pixivdownload.core.metadata.novel", "NovelSeriesTitleRow"),
                hostType("top.sywyar.pixivdownload.core.metadata.sidecar", "WorkMetaCaptureService"),
                hostType("top.sywyar.pixivdownload.core.narration", "NarrationEngineRegistry"),
                hostType("top.sywyar.pixivdownload.core.narration", "NarrationTtsConfig"),
                hostType("top.sywyar.pixivdownload.core.pixiv", "PixivAjaxProxyClient"),
                hostType("top.sywyar.pixivdownload.core.pixiv", "PixivBookmarkService"),
                hostType("top.sywyar.pixivdownload.core.pixiv", "PixivImageDownloadService"),
                hostType("top.sywyar.pixivdownload.core.pixiv", "PixivProxyAccessGuard"),
                hostType("top.sywyar.pixivdownload.i18n", "LocalizedException"),
                hostType("top.sywyar.pixivdownload.i18n", "MessageBundles"),
                hostType("top.sywyar.pixivdownload.author", "AuthorService"),
                hostType("top.sywyar.pixivdownload.collection", "CollectionService"),
                hostType("top.sywyar.pixivdownload.archive", "AdminArchiveService"),
                hostType("top.sywyar.pixivdownload.series", "MangaSeriesService"),
                hostType("top.sywyar.pixivdownload.setup", "SetupService"),
                hostType("top.sywyar.pixivdownload.setup.guest", "GuestAccessGuard"),
                hostType("top.sywyar.pixivdownload.setup.guest", "GuestInviteSession"),
                hostType("top.sywyar.pixivdownload.common", "UuidUtils"));
        noClasses()
                .that().resideInAnyPackage(
                        "top.sywyar.pixivdownload.novel..",
                        "top.sywyar.pixivdownload.novelgallery..")
                .should().dependOnClassesThat(com.tngtech.archunit.base.DescribedPredicate.describe(
                        "宿主实现类型",
                        javaClass -> forbiddenTypes.contains(javaClass.getName())))
                .because("外置 novel 插件应依赖 core-api/plugin-api 稳定端口，"
                        + "宿主配置绑定、运行期路径、setup、访客会话与 UUID 解析实现必须留在 app")
                .check(CLASSES);
        noClasses()
                .that().resideInAnyPackage(
                        "top.sywyar.pixivdownload.novel..",
                        "top.sywyar.pixivdownload.novelgallery..")
                .should().dependOnClassesThat()
                .resideInAPackage("org.springframework.web.client..")
                .because("Pixiv HTTP 客户端实现与失败分类已由 core-api 稳定端口隔离，"
                        + "novel 不得依赖宿主 RestTemplate 异常")
                .check(CLASSES);
    }

    @Test
    @DisplayName("novel 计划作品执行只走 plugin-api 契约并随插件生命周期托管")
    void novelScheduleUsesOnlyPluginApiWorkExecutors() {
        noClasses()
                .that().resideInAnyPackage(
                        "top.sywyar.pixivdownload.novel..",
                        "top.sywyar.pixivdownload.novelgallery..")
                .should().dependOnClassesThat()
                .resideInAPackage("top.sywyar.pixivdownload.core.schedule..")
                .because("小说计划作品与自动翻译生命周期只走 plugin-api 稳定契约，"
                        + "不得依赖 app schedule registry、lease 或 legacy runner")
                .check(CLASSES);

        assertThat(CLASSES.contain(PixivScheduledNovelWorkExecutor.class.getName())).isTrue();
        classes()
                .that().areAssignableTo(ScheduledWorkExecutor.class)
                .and().areNotInterfaces()
                .should().beAnnotatedWith(PluginManagedBean.class)
                .andShould().notBeAnnotatedWith(org.springframework.stereotype.Service.class)
                .because("小说计划作品执行器必须由 child context 显式装配并随插件生命周期撤回")
                .check(CLASSES);
    }

    @Test
    @DisplayName("novel 队列操作实现非空且由插件生命周期托管")
    void novelQueueOperationsArePluginManaged() {
        assertThat(CLASSES.contain(NovelQueueOperations.class.getName())).isTrue();
        classes()
                .that().areAssignableTo(QueueOperations.class)
                .and().areNotInterfaces()
                .should().beAnnotatedWith(PluginManagedBean.class)
                .because("下载类型是否在场与对应队列操作必须随同一插件生命周期发布和撤回")
                .check(CLASSES);
    }

    private static String hostType(String packageName, String simpleName) {
        return packageName + "." + simpleName;
    }

    private static void collectAppTypeReferences(Path root,
                                                 String sourcePath,
                                                 HostTypeIndex appTypes,
                                                 List<String> violations) throws IOException {
        Path sourceRoot = root.resolve("pixivdownload-plugin-novel").resolve(sourcePath);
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
                for (String basename : FORBIDDEN_RESOURCE_BASENAMES) {
                    if (refs.code().contains(basename)) {
                        violations.add(root.relativize(source) + " -> " + basename);
                    }
                }
            }
        }
    }

    private static Path repositoryRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("pixivdownload-official-plugins/pom.xml"))) {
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

    @Test
    @DisplayName("小说下载只消费共享契约，不依赖下载工作台实现")
    void novelPackageDoesNotDependOnDownloadPackage() {
        noClasses()
                .that().resideInAPackage("top.sywyar.pixivdownload.novel..")
                .should().dependOnClassesThat()
                .resideInAPackage("top.sywyar.pixivdownload.download..")
                .check(CLASSES);
    }

    @Test
    @DisplayName("novel-gallery 不依赖 AI/TTS/download-workbench/gallery/duplicate/stats 插件实现")
    void novelGalleryDoesNotDependOnOtherFeatureImplementations() {
        noClasses()
                .that().resideInAPackage("top.sywyar.pixivdownload.novelgallery..")
                .should().dependOnClassesThat()
                .resideInAnyPackage(
                        "top.sywyar.pixivdownload.ai..",
                        "top.sywyar.pixivdownload.tts..",
                        "top.sywyar.pixivdownload.download..",
                        "top.sywyar.pixivdownload.gallery..",
                        "top.sywyar.pixivdownload.duplicate..",
                        "top.sywyar.pixivdownload.stats..")
                .because("novel-gallery 只消费小说核心服务、核心作品事实与插件契约，"
                        + "AI/TTS 等能力通过 UI slot / 能力缺席语义协作")
                .check(CLASSES);
    }

    @Test
    @DisplayName("novel 模块应包含插件本体、PF4J 主类、配置类和业务 Bean（防空跑）")
    void novelModuleContainsPluginClasses() {
        assertThat(CLASSES.contain(NovelPf4jPlugin.class.getName())).isTrue();
        assertThat(CLASSES.contain(NovelPlugin.class.getName())).isTrue();
        assertThat(CLASSES.contain(NovelPluginConfiguration.class.getName())).isTrue();
        assertThat(CLASSES.contain(NovelGalleryController.class.getName())).isTrue();
        assertThat(CLASSES.contain(NovelGalleryService.class.getName())).isTrue();
        assertThat(CLASSES.contain(NovelOwnedWorkSearch.class.getName())).isTrue();
        assertThat(CLASSES.contain(NovelBatchService.class.getName())).isTrue();
    }
}
