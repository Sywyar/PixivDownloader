package top.sywyar.pixivdownload.plugin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;

import static org.assertj.core.api.Assertions.assertThat;

/** 队列页面的资源装配与样式约束。 */
@DisplayName("队列 Vue 静态装配边界")
class BatchQueueVueRenderingContractTest {

    private static final String STATIC_ROOT = "static/";
    private static final String BATCH_HTML = "pixiv-batch-alt.html";
    private static final String QUEUE_VUE_JS = "pixiv-batch-alt/alt-queue-vue.js";

    private static String read(String resource) throws IOException {
        String path = STATIC_ROOT + resource;
        try (InputStream in = BatchQueueVueRenderingContractTest.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new NoSuchFileException(path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    @DisplayName("下载页在 alt-queue.js 之后加载 alt-queue-vue.js（注册队列 reactive 岛）")
    void downloadPageLoadsQueueVueAfterQueue() throws IOException {
        String html = read(BATCH_HTML);
        int queueAt = html.indexOf("src=\"/pixiv-batch-alt/alt-queue.js\"");
        int queueVueAt = html.indexOf("src=\"/pixiv-batch-alt/alt-queue-vue.js\"");
        assertThat(queueAt).as("下载页应加载 alt-queue.js").isGreaterThanOrEqualTo(0);
        assertThat(queueVueAt).as("下载页应加载 alt-queue-vue.js").isGreaterThanOrEqualTo(0);
        assertThat(queueVueAt).as("alt-queue-vue.js 必须在 alt-queue.js 之后加载（依赖其全局格式化函数）").isGreaterThan(queueAt);
        assertThat(html).as("下载页必须加载共享 Vue 挂载 helper").contains("src=\"/js/pixiv-vue.js\"");
    }

    @Test
    @DisplayName("alt-queue-vue.js 不自带或硬编码核心 Vue 运行时")
    void queueVueDoesNotBundleRuntime() throws IOException {
        String js = read(QUEUE_VUE_JS);
        assertThat(js).as("不得自带 / 硬编码核心 Vue 运行时路径（只经 helper 解析单一来源）").doesNotContain("/vendor/vue/");
        assertThat(js).as("不得自带 Vue 全局构建版").doesNotContain("vue.global");
    }
}
