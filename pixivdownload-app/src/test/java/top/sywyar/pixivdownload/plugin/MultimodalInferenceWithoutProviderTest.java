package top.sywyar.pixivdownload.plugin;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import top.sywyar.pixivdownload.plugin.lifecycle.ExternalPluginContextManager;
import top.sywyar.pixivdownload.plugin.runtime.PluginRuntimeManager;
import top.sywyar.pixivdownload.plugin.runtime.PluginRuntimeStatus;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "pixivdownload.config-dir=target/test-runtime/multimodal-without-ai/config",
        "pixivdownload.state-dir=target/test-runtime/multimodal-without-ai/state",
        "pixivdownload.data-dir=target/test-runtime/multimodal-without-ai/data",
        "pixivdownload.plugins-dir=target/test-runtime/multimodal-without-ai/plugins",
        "download.root-folder=target/test-runtime/multimodal-without-ai/downloads/{artwork_id}",
        "setup.browser.auto-open=false"
})
@ContextConfiguration(initializers = PluginTestProvenance.VerifiedLocalSqliteBootstrapInitializer.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIf("staged")
@DisplayName("没有 AI 插件时多模态使用方仍可运行")
class MultimodalInferenceWithoutProviderTest {

    private static final MultimodalInferenceFixture FIXTURE = MultimodalInferenceFixture.stage("multimodal-without-ai", false);

    @SuppressWarnings("unused")
    static boolean staged() {
        return FIXTURE != null;
    }

    @Autowired
    private PluginRuntimeManager pluginRuntimeManager;
    @Autowired
    private PluginRuntimeStatus pluginRuntimeStatus;
    @Autowired
    private ExternalPluginContextManager contexts;

    @AfterAll
    void release() {
        if (pluginRuntimeManager != null) {
            pluginRuntimeManager.shutdown();
        }
        FIXTURE.close();
    }

    @Test
    @DisplayName("只安装契约包时使用方正常启动，服务查询为空")
    void consumerRunsWithoutProvider() throws Exception {
        assertThat(pluginRuntimeStatus.hasFailures()).isFalse();
        assertThat(pluginRuntimeStatus.startedPluginIds())
                .contains("multimodal-inference-contract", "image-reader").doesNotContain("ai");
        assertThat(call(reader(), "available")).isEqualTo(false);
    }


    private Object reader() {
        return contexts.contextFor("image-reader").orElseThrow().getBean("imageReader");
    }

    private static Object call(Object reader, String method, Object... arguments) throws Exception {
        Class<?>[] types = Arrays.stream(arguments).map(Object::getClass).toArray(Class<?>[]::new);
        return reader.getClass().getMethod(method, types).invoke(reader, arguments);
    }
}
