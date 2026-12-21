package top.sywyar.pixivdownload.plugin;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxClient;
import top.sywyar.pixivdownload.plugin.api.http.OutboundHttpClient;
import top.sywyar.pixivdownload.plugin.api.http.OutboundHttpRequest;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.constantpool.StringEntry;
import java.lang.classfile.constantpool.Utf8Entry;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Pixiv 出站边界 lint：插件访问 {@code www.pixiv.net} / {@code *.pximg.net} 必须经宿主
 * {@link PixivAjaxClient} 与 {@code PixivMediaClient}，不能用通用 {@code plugin.api.http} 客户端自行请求。
 *
 * <p>本检查逐个扫描官方插件类文件的常量池：同一个类既引用 {@code plugin.api.http}、又含 Pixiv 主机字面量时判为违规。
 * 编译期常量会内联到使用它的类，因此直接拼接 Pixiv 地址的请求代码会被发现；只在别处出现的 Pixiv 链接（例如通知占位示例）不算违规。
 * 它是启发式 lint，看不到运行期从上游 JSON 或非常量字段得到的地址，不能单独证明边界；实际请求头与出口行为由宿主端口的行为测试负责。
 */
@DisplayName("Pixiv 出站边界 lint：插件经宿主 Pixiv 端口访问 Pixiv")
class PixivOutboundBoundaryGuardTest {

    private static final String GENERIC_HTTP_PACKAGE = "top/sywyar/pixivdownload/plugin/api/http/";
    private static final String CLASSES_PROPERTY_SUFFIX = ".plugin.classes";

    @Test
    @DisplayName("官方插件不得用通用出站 HTTP 客户端访问 Pixiv 主机")
    void officialPluginsReachPixivOnlyThroughHostPorts() throws IOException {
        Map<String, Path> modules = new TreeMap<>();
        System.getProperties().stringPropertyNames().stream()
                .filter(name -> name.endsWith(CLASSES_PROPERTY_SUFFIX))
                .forEach(name -> modules.put(name.substring(0, name.length() - CLASSES_PROPERTY_SUFFIX.length()),
                        Path.of(System.getProperty(name)).toAbsolutePath().normalize()));
        // 完整回归与 CI 会先构建所有插件；直接运行局部测试时只检查已编译的模块。
        if (Boolean.getBoolean("pixivdownload.test.requirePluginClasses")) {
            requirePluginClasses(Path.of("..").toAbsolutePath().normalize(), modules);
        } else {
            modules.values().removeIf(classes -> !Files.isDirectory(classes));
            Assumptions.assumeFalse(modules.isEmpty(), "官方插件 target/classes 尚未构建，跳过 Pixiv 出站边界 lint");
        }

        List<String> violations = new ArrayList<>();
        for (var module : modules.entrySet()) {
            try (Stream<Path> files = Files.walk(module.getValue())) {
                var classes = files.filter(path -> path.toString().endsWith(".class")).iterator();
                while (classes.hasNext()) {
                    Path path = classes.next();
                    ClassModel model;
                    try {
                        model = ClassFile.of().parse(Files.readAllBytes(path));
                    } catch (IllegalArgumentException invalid) {
                        throw new IOException("Invalid plugin class file: " + path, invalid);
                    }
                    if (violates(model)) {
                        violations.add(module.getKey() + ":" + model.thisClass().asInternalName().replace('/', '.'));
                    }
                }
            }
        }
        assertThat(violations).as("这些插件用通用出站 HTTP 访问 Pixiv，应改用 PixivAjaxClient / PixivMediaClient").isEmpty();
    }

    private static void requirePluginClasses(Path root, Map<String, Path> modules) throws IOException {
        try (var directories = Files.list(root)) {
            var plugins = directories.filter(dir -> Files.isRegularFile(dir.resolve("src/main/resources/plugin.properties")))
                    .sorted().toList();
            assertThat(plugins).as("plugin descriptors under %s", root).isNotEmpty();
            for (Path plugin : plugins) {
                var descriptor = new Properties();
                try (var reader = Files.newBufferedReader(plugin.resolve("src/main/resources/plugin.properties"),
                        StandardCharsets.UTF_8)) {
                    descriptor.load(reader);
                }
                String id = descriptor.getProperty("plugin.id");
                String provider = descriptor.getProperty("plugin.class");
                assertThat(id).as("plugin.id in %s", plugin).isNotBlank();
                assertThat(provider).as("plugin.class in %s", plugin).isNotBlank();
                Path classes = modules.get(id);
                assertThat(classes).as("%s%s", id, CLASSES_PROPERTY_SUFFIX).isEqualTo(plugin.resolve("target/classes"));
                assertThat(classes.resolve(provider.replace('.', '/') + ".class"))
                        .as("compiled provider for %s", id).isRegularFile();
            }
        }
    }

    @Test
    @DisplayName("完整出站检查拒绝漏登、错指或缺少编译入口的插件")
    void rejectsMissingOrMisdirectedPlugins(@TempDir Path root) throws IOException {
        Path plugin = root.resolve("fixture");
        Path classes = Files.createDirectories(plugin.resolve("target/classes"));
        Path resources = Files.createDirectories(plugin.resolve("src/main/resources"));
        Files.writeString(resources.resolve("plugin.properties"), "plugin.id=probe\nplugin.class=example.Provider\n",
                StandardCharsets.UTF_8);
        assertThatThrownBy(() -> requirePluginClasses(root, Map.of("other", classes)))
                .isInstanceOf(AssertionError.class).hasMessageContaining("probe.plugin.classes");
        assertThatThrownBy(() -> requirePluginClasses(root, Map.of("probe", root)))
                .isInstanceOf(AssertionError.class).hasMessageContaining("probe.plugin.classes");
        assertThatThrownBy(() -> requirePluginClasses(root, Map.of("probe", classes)))
                .isInstanceOf(AssertionError.class).hasMessageContaining("probe");
    }

    @Test
    @DisplayName("lint 只拒绝同一个类里通用客户端与 Pixiv 主机同时出现")
    void lintDistinguishesGenericPixivAccessFromHostPortsAndOtherHosts() {
        assertThat(violates(model(GenericClientToPixiv.class))).isTrue();
        assertThat(violates(model(GenericClientWithInlinedPixivConstant.class))).isTrue();
        assertThat(violates(model(HostPortToPixiv.class))).isFalse();
        assertThat(violates(model(GenericClientElsewhere.class))).isFalse();
        assertThat(violates(model(PixivLinkWithoutRequest.class))).isFalse();
    }

    private static boolean violates(ClassModel model) {
        boolean genericHttp = false;
        boolean pixivHost = false;
        for (PoolEntry entry : model.constantPool()) {
            switch (entry) {
                case ClassEntry type when type.asInternalName().startsWith(GENERIC_HTTP_PACKAGE) -> genericHttp = true;
                case Utf8Entry text when text.stringValue().contains("L" + GENERIC_HTTP_PACKAGE) -> genericHttp = true;
                case StringEntry text when isPixivHost(text.stringValue()) -> pixivHost = true;
                default -> { }
            }
        }
        return genericHttp && pixivHost;
    }

    private static boolean isPixivHost(String value) {
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.contains("pixiv.net") || lower.contains("pximg.net");
    }

    private static ClassModel model(Class<?> type) {
        String resource = "/" + type.getName().replace('.', '/') + ".class";
        try (InputStream input = type.getResourceAsStream(resource)) {
            assertThat(input).as(resource).isNotNull();
            return ClassFile.of().parse(input.readAllBytes());
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    // --- lint 夹具：只解析字节码，不会被实例化或调用 ---

    private static final class GenericClientToPixiv {
        Object request(OutboundHttpClient client) {
            return client.exchangeStream(new OutboundHttpRequest(
                    URI.create("https://www.pixiv.net/ranking.php"), "GET", Map.of(), null));
        }
    }

    private static final class GenericClientElsewhere {
        Object request(OutboundHttpClient client) {
            return client.exchangeStream(new OutboundHttpRequest(URI.create("https://example.com/"), "GET", Map.of(), null));
        }
    }

    private static final class PixivHosts {
        static final String WEB = "https://www.pixiv.net";
    }

    /** 引用其它类的编译期常量时，拼接结果内联进本类常量池。 */
    private static final class GenericClientWithInlinedPixivConstant {
        Object request(OutboundHttpClient client, long id) {
            return client.exchangeStream(new OutboundHttpRequest(
                    URI.create(PixivHosts.WEB + "/artworks/" + id), "GET", Map.of(), null));
        }
    }

    private static final class PixivLinkWithoutRequest {
        Map<String, String> placeholders() {
            return Map.of("work_url", "https://www.pixiv.net/artworks/12345678");
        }
    }

    private static final class HostPortToPixiv {
        String read(PixivAjaxClient ajax) {
            return ajax.get(URI.create("https://www.pixiv.net/ajax/illust/1"), null);
        }
    }
}
