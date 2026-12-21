package top.sywyar.pixivdownload.testsupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static top.sywyar.pixivdownload.testsupport.HostTypeIndex.importsType;
import static top.sywyar.pixivdownload.testsupport.HostTypeIndex.referencesFullyQualifiedType;
import static top.sywyar.pixivdownload.testsupport.HostTypeIndex.samePackageSimpleReference;

class HostTypeIndexTest {
    private static final String ENTRY = "top.sywyar.pixivdownload.PixivDownloadApplication";

    @Test
    @DisplayName("宿主索引与逐类型检查在直接引用、同包、导入、反射和注释上保持一致")
    void indexedLookupPreservesExhaustiveChecks() {
        var types = Set.of(ENTRY, "app.host.Host", "app.host.Other", "app.host.sub.Endpoint",
                "app.local.Same", "app.wild.Unused", "app.wild.Second", "app.staticapi.Keys",
                "app.reflect.Target", "other.pack.Extra", "app.comment.Ignored");
        var source = """
                package app.local;
                import app.host.Host;
                import app.wild.*;
                import static app.staticapi.Keys.VALUE;
                class Use {
                    Same local;
                    app.host /* split */ .sub.Endpoint endpoint;
                    String reflected = "app.reflect.Target$Nested";
                    // app.comment.Ignored
                    /* app.comment.Ignored */
                    String unrelated = "prefixapp.host.OtherSuffix";
                    String extra = "https://example.org/other.pack.Extra";
                }
                """;
        var refs = JvmSource.references(source);
        var code = refs.code();
        var imports = Set.of("app.host.Host", "app.wild.*", "app.staticapi.Keys.VALUE");
        var candidates = new HostTypeIndex(types).candidates(refs);
        Predicate<String> referenced = type -> referencesFullyQualifiedType(code, type)
                || importsType(imports, type) || samePackageSimpleReference(code, "app.local", type);
        assertThat(candidates.stream().filter(type -> HostTypeIndex.referencesType(refs, type)).toList())
                .containsExactlyInAnyOrderElementsOf(types.stream().filter(referenced).toList())
                .containsExactlyInAnyOrder("app.host.Host", "app.host.sub.Endpoint", "app.local.Same",
                        "app.wild.Unused", "app.wild.Second", "app.staticapi.Keys", "app.reflect.Target", "other.pack.Extra");
        // gallery-tools 还检查类名子串，不能只返回满足标识符边界的候选。
        assertThat(candidates.stream().filter(code::contains).toList())
                .containsExactlyInAnyOrderElementsOf(types.stream().filter(code::contains).toList())
                .contains("app.host.Other");
        assertThat(referencesFullyQualifiedType("组app.host.Host app.host.Host配置", "app.host.Host")).isFalse();
        assertThat(samePackageSimpleReference("组Same Same配置 Same$Nested", "app.local", "app.local.Same")).isTrue();
    }

    @Test
    @DisplayName("跨行注释、换行与点号空白不能掩盖同包、通配和静态导入")
    void findsHostTypesAcrossCommentsAndLineBreaks() {
        var index = new HostTypeIndex(Set.of(ENTRY, "demo.host.HostType", "api.wild.Other", "api.stat.Keys"));
        var refs = JvmSource.references("""
                package /*a
                b*/ demo.host; import
                api. /* a */ wild
                . * ; import static /*a
                b*/ api . stat.Keys . VALUE;
                class Probe {
                    HostType value;
                    String text = "import unrelated.*;";
                }
                """);
        assertThat(refs.packageName()).isEqualTo("demo.host");
        assertThat(refs.imports()).containsExactlyInAnyOrder("api.wild.*", "api.stat.Keys.VALUE");
        assertThat(index.candidates(refs)).containsExactlyInAnyOrder(
                "demo.host.HostType", "api.wild.Other", "api.stat.Keys");
        assertThat(samePackageSimpleReference(refs.code(), refs.packageName(), "demo.host.HostType")).isTrue();
        assertThat(importsType(refs.imports(), "api.wild.Other")).isTrue();
        assertThat(importsType(refs.imports(), "api.stat.Keys")).isTrue();
        // 即使调用方只保留正文，筛选仍必须检查单独提供的导入。
        assertThat(index.candidates(new JvmSource.References("", "", Set.of("demo.host.HostType", "api.stat.Keys.*"))))
                .containsExactlyInAnyOrder("demo.host.HostType", "api.stat.Keys");
    }

    @Test
    @DisplayName("按当前源码解析宿主类型，新增、改名或删除后不得复用旧索引，语法错误必须失败")
    void derivesTypesFromCurrentSourcesAndFailsClosed(@TempDir Path root) throws IOException {
        assertThatThrownBy(() -> HostTypeIndex.fromApplication(root)).isInstanceOf(IOException.class);
        Path sources = Files.createDirectories(root.resolve("pixivdownload-app/src/main/java"));
        assertThatThrownBy(() -> HostTypeIndex.fromApplication(root)).hasMessageContaining("No application sources");

        Path source = sources.resolve("Feature.java");
        Files.writeString(source, """
                package demo;
                class Feature { class Nested {} }
                record Secondary(int i) {}
                @interface Marker {}
                """, StandardCharsets.UTF_8);
        assertThatThrownBy(() -> HostTypeIndex.fromApplication(root)).hasMessageContaining("Missing host application");
        Files.writeString(sources.resolve("PixivDownloadApplication.java"),
                "package top.sywyar.pixivdownload; class PixivDownloadApplication {}", StandardCharsets.UTF_8);
        var demo = JvmSource.references("package demo;");
        var index = HostTypeIndex.fromApplication(root.resolve("."));
        assertThat(index.ownsClass("demo.Feature$Nested")).isTrue();
        assertThat(index.ownsClass("demo.Secondary")).isTrue();
        assertThat(index.ownsClass("demo.FeatureProvider")).isFalse();
        assertThat(index.candidates(demo))
                .containsExactlyInAnyOrder("demo.Feature", "demo.Secondary", "demo.Marker");

        Files.writeString(source, "package demo; class Feature { class Nested {} }", StandardCharsets.UTF_8);
        assertThat(HostTypeIndex.fromApplication(root).candidates(demo)).containsExactly("demo.Feature");
        source = Files.move(source, sources.resolve("Renamed.java"));
        Files.writeString(source, "package demo; class Renamed {}", StandardCharsets.UTF_8);
        assertThat(HostTypeIndex.fromApplication(root).candidates(demo)).containsExactly("demo.Renamed");
        Files.writeString(source, "package demo; class Renamed {", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> HostTypeIndex.fromApplication(root)).hasMessageContaining("Cannot parse application source");
        Files.delete(source);
        assertThat(HostTypeIndex.fromApplication(root).candidates(demo)).isEmpty();
    }
}
