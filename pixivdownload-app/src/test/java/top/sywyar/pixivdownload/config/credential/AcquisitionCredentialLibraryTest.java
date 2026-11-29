package top.sywyar.pixivdownload.config.credential;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

@DisplayName("独立采集凭据库")
class AcquisitionCredentialLibraryTest {
    @TempDir Path directory;
    private String previous;
    private AcquisitionCredentialLibrary library;
    private PluginCredentialStore store;
    @BeforeEach void setup() {
        previous = System.getProperty(RuntimeFiles.CONFIG_DIR_PROPERTY);
        System.setProperty(RuntimeFiles.CONFIG_DIR_PROPERTY, directory.toString());
        store = new PluginCredentialStore(PluginCredentialKeyMaterial.forTesting(new byte[32], new byte[32]));
        library = new AcquisitionCredentialLibrary(store);
    }
    @AfterEach void restore() {
        if (previous == null) System.clearProperty(RuntimeFiles.CONFIG_DIR_PROPERTY);
        else System.setProperty(RuntimeFiles.CONFIG_DIR_PROPERTY, previous);
    }
    @Test @DisplayName("加密持久化并隐藏秘密，读取不产生空库")
    void encrypted() throws Exception {
        var empty = library.read();
        assertThat(Files.exists(RuntimeFiles.peekPluginCredentialPath("core"))).isFalse();
        var saved = library.save(new AcquisitionCredentialLibrary.Update(empty.revision(), List.of(
                new AcquisitionCredentialLibrary.Entry("a", "首选", true, "PHPSESSID=1_fixture"))));
        assertThat(Files.readString(RuntimeFiles.peekPluginCredentialPath("core"))).doesNotContain("PHPSESSID", "首选");
        assertThat(JsonMapper.builderWithJackson2Defaults().build().writeValueAsString(saved)).doesNotContain("PHPSESSID", "secret");
        assertThat(new AcquisitionCredentialLibrary(store).resolve(List.of("a")).primary()).isEqualTo("PHPSESSID=1_fixture");
    }
    @Test @DisplayName("库编辑不改变已取得的副本，过期写入和无效选择明确拒绝")
    void independentCopies() throws Exception {
        var first = library.save(new AcquisitionCredentialLibrary.Update(library.read().revision(), List.of(
                new AcquisitionCredentialLibrary.Entry("a", "A", true, "PHPSESSID=1_old"),
                new AcquisitionCredentialLibrary.Entry("b", "B", true, "PHPSESSID=2_old"))));
        var captured = library.resolve(List.of("b", "a"));
        var second = library.save(new AcquisitionCredentialLibrary.Update(first.revision(), List.of(
                new AcquisitionCredentialLibrary.Entry("a", "renamed", false, null))));
        assertThat(captured.primary()).isEqualTo("PHPSESSID=2_old");
        assertThatThrownBy(() -> library.resolve(List.of("a"))).isInstanceOf(top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException.class);
        assertThatThrownBy(() -> library.resolve(List.of("b"))).isInstanceOf(top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException.class);
        assertThatThrownBy(() -> library.save(new AcquisitionCredentialLibrary.Update(first.revision(), List.of())))
                .isInstanceOf(AcquisitionCredentialLibrary.Conflict.class);
        assertThat(library.read()).isEqualTo(second);
    }
    @Test @DisplayName("默认凭据：唯一启用条目自动采用，多个条目须明确设置，停用后不换成其它账号")
    void defaultCredential() throws Exception {
        assertThat(library.resolveDefault()).isEmpty();
        var a = new AcquisitionCredentialLibrary.Entry("a", "A", true, "PHPSESSID=1_a");
        var b = new AcquisitionCredentialLibrary.Entry("b", "B", true, "PHPSESSID=2_b");
        var disabledA = new AcquisitionCredentialLibrary.Entry("a", "A", false, null);
        library.save(new AcquisitionCredentialLibrary.Update(library.read().revision(), List.of(a)));
        assertThat(library.resolveDefault().orElseThrow().primary()).isEqualTo("PHPSESSID=1_a");
        library.save(new AcquisitionCredentialLibrary.Update(library.read().revision(), List.of(a, b)));
        assertThat(library.resolveDefault()).isEmpty();

        var before = library.read().revision();
        var saved = library.save(new AcquisitionCredentialLibrary.Update(before, List.of(a, b), "b"));
        assertThat(saved.defaultId()).isEqualTo("b");
        assertThat(saved.revision()).isNotEqualTo(before);
        assertThat(new AcquisitionCredentialLibrary(store).resolveDefault().orElseThrow().primary()).isEqualTo("PHPSESSID=2_b");
        // 不认识该字段的调用方保存清单时保留设置。
        assertThat(library.save(new AcquisitionCredentialLibrary.Update(saved.revision(), List.of(b, a))).defaultId()).isEqualTo("b");
        for (String invalid : List.of("missing", "a"))
            assertThatThrownBy(() -> library.save(new AcquisitionCredentialLibrary.Update(library.read().revision(), List.of(disabledA, b), invalid)))
                    .isInstanceOf(IllegalArgumentException.class);

        library.save(new AcquisitionCredentialLibrary.Update(library.read().revision(),
                List.of(a, new AcquisitionCredentialLibrary.Entry("b", "B", false, null))));
        assertThatThrownBy(library::resolveDefault)
                .isInstanceOf(top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException.class);
        assertThat(library.save(new AcquisitionCredentialLibrary.Update(library.read().revision(), List.of(a))).defaultId()).isNull();
        library.save(new AcquisitionCredentialLibrary.Update(library.read().revision(), List.of(a, b), "a"));
        assertThat(library.save(new AcquisitionCredentialLibrary.Update(library.read().revision(), List.of(a, b), "")).defaultId()).isNull();
    }
    @Test @DisplayName("默认设置不改变已保存的库文档结构")
    void keepsStoredDocumentShape() throws Exception {
        library.save(new AcquisitionCredentialLibrary.Update(library.read().revision(),
                List.of(new AcquisitionCredentialLibrary.Entry("a", "A", true, "PHPSESSID=1_a")), "a"));
        var document = JsonMapper.shared().readTree(store.readAll("core").get(AcquisitionCredentialLibrary.KEY));
        assertThat(document.propertyNames()).containsExactlyInAnyOrder("schemaVersion", "entries");
    }
}
