package top.sywyar.pixivdownload.gallery;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.testsupport.HostTypeIndex;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static top.sywyar.pixivdownload.testsupport.JvmSource.references;

@DisplayName("gallery 模块边界守卫")
class GalleryPluginModuleDependencyGuardTest {

    private static final String[] HOST_PRIVATE_CLASS_RESOURCES = {
            "top/sywyar/pixivdownload/PixivDownloadApplication.class",
            "org/apache/hc/client5/http/impl/classic/CloseableHttpClient.class",
            "org/apache/hc/core5/http/HttpRequest.class",
            "org/apache/http/client/HttpClient.class",
            "org/apache/http/nio/client/HttpAsyncClient.class"
    };

    private static final JavaClasses CLASSES = new ClassFileImporter()
            .withImportOption(new ImportOption.DoNotIncludeTests())
            .importPackages("top.sywyar.pixivdownload.gallery");

    private static final Set<String> FORBIDDEN_FILE_READ_METHODS = Set.of(
            "readString", "readAllBytes", "readAllLines", "lines",
            "newBufferedReader", "newInputStream");

    private static final DescribedPredicate<JavaMethodCall> READS_LOCAL_FILES_DIRECTLY =
            new DescribedPredicate<>("调用 java.nio.file.Files 的本地文件读取 / 打开方法") {
                @Override
                public boolean test(JavaMethodCall call) {
                    return call.getTargetOwner().getFullName().equals("java.nio.file.Files")
                            && FORBIDDEN_FILE_READ_METHODS.contains(call.getName());
                }
            };

    @Test
    @DisplayName("gallery 托管 Bean 不得直连数据库底层")
    void galleryManagedBeansDoNotAccessRawDatabaseDirectly() {
        noClasses()
                .that().resideInAPackage("top.sywyar.pixivdownload.gallery..")
                .should().dependOnClassesThat()
                .resideInAnyPackage(
                        "java.sql..",
                        "javax.sql..",
                        "org.springframework.jdbc..",
                        "org.apache.ibatis..",
                        "top.sywyar.pixivdownload.core.schedule.db..",
                        "top.sywyar.pixivdownload.core.stats.db..")
                .because("gallery 读取核心作品事实只能经 core owned repository/service 与 plugin.api 契约，"
                        + "不得自建 JDBC/MyBatis 访问核心表")
                .check(CLASSES);
    }

    @Test
    @DisplayName("gallery 不得依赖宿主私有 HTTP 类型")
    void galleryDoesNotDependOnPrivateHttpTypes() {
        noClasses()
                .that().resideInAPackage("top.sywyar.pixivdownload.gallery..")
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
    @DisplayName("gallery 测试类路径不得包含 app 与宿主私有 HTTP 实现")
    void galleryClasspathExcludesHostApplicationAndPrivateHttpStack() {
        ClassLoader classLoader = getClass().getClassLoader();
        for (String resource : HOST_PRIVATE_CLASS_RESOURCES) {
            assertThat(classLoader.getResource(resource)).as(resource).isNull();
        }
    }

    @Test
    @DisplayName("gallery 字节码与生产、测试源码不得引用宿主实现类型")
    void gallerySourcesDoNotReferenceAppOwnedTypes() throws IOException {
        Path root = repositoryRoot();
        var appTypes = HostTypeIndex.fromApplication(root);
        List<String> violations = new ArrayList<>();

        CLASSES.stream()
                .flatMap(type -> type.getDirectDependenciesFromSelf().stream())
                .filter(dependency -> appTypes.ownsClass(dependency.getTargetClass().getName()))
                .forEach(dependency -> violations.add(dependency.getDescription()));
        collectAppTypeReferences(root, "src/main/java", appTypes, violations);
        collectAppTypeReferences(root, "src/test/java", appTypes, violations);

        assertThat(violations)
                .as("gallery must compile and test only against stable shared contracts")
                .isEmpty();
    }

    @Test
    @DisplayName("gallery 读取作品只能经 WorkAssetService，不直接打开本地文件")
    void galleryMustUseWorkAssetServiceForSidecarAndFiles() {
        noClasses()
                .that().resideInAPackage("top.sywyar.pixivdownload.gallery..")
                .should().callMethodWhere(READS_LOCAL_FILES_DIRECTLY)
                .because("gallery 的作品文件枚举 / 读取只能经 WorkAssetService，不得自行读本地文件")
                .check(CLASSES);
    }

    @Test
    @DisplayName("gallery 模块不依赖 duplicate / download-workbench / stats / novel 插件实现")
    void galleryModuleDoesNotDependOnOtherFeatureImplementations() {
        noClasses()
                .that().resideInAPackage("top.sywyar.pixivdownload.gallery..")
                .should().dependOnClassesThat()
                .resideInAnyPackage(
                        "top.sywyar.pixivdownload.duplicate..",
                        "top.sywyar.pixivdownload.download..",
                        "top.sywyar.pixivdownload.stats..",
                        "top.sywyar.pixivdownload.novel..")
                .because("gallery 只消费核心作品事实与插件契约，不应依赖其它功能插件实现")
                .check(CLASSES);
    }

    @Test
    @DisplayName("gallery 模块应包含插件本体、PF4J 主类、配置类和业务 Bean（防空跑）")
    void galleryModuleContainsPluginClasses() {
        assertThat(CLASSES.contain(GalleryPf4jPlugin.class.getName())).isTrue();
        assertThat(CLASSES.contain(GalleryPlugin.class.getName())).isTrue();
        assertThat(CLASSES.contain(GalleryPluginConfiguration.class.getName())).isTrue();
        assertThat(CLASSES.contain(GalleryController.class.getName())).isTrue();
        assertThat(CLASSES.contain(GalleryService.class.getName())).isTrue();
        assertThat(CLASSES.contain(GalleryBatchService.class.getName())).isTrue();
    }

    private static void collectAppTypeReferences(Path root,
                                                 String sourcePath,
                                                 HostTypeIndex appTypes,
                                                 List<String> violations) throws IOException {
        Path sourceRoot = root.resolve("pixivdownload-plugin-gallery").resolve(sourcePath);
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
}
