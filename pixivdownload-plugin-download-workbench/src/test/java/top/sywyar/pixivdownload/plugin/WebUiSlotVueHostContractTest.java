package top.sywyar.pixivdownload.plugin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Web UiSlot Vue 页面与布局边界")
class WebUiSlotVueHostContractTest {

    private static final String STATIC_ROOT = "static/";
    private static final String BATCH_HTML = "pixiv-batch-alt.html";
    private static final String BATCH_CSS = "pixiv-batch-alt/pixiv-batch-alt-extensions.css";

    private static String read(String resource) throws IOException {
        String path = STATIC_ROOT + resource;
        try (InputStream in = WebUiSlotVueHostContractTest.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new NoSuchFileException(path);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** 截取 {@code source} 中 [startMarker, endMarker) 区间（不含 endMarker），把顺序断言限定在单个函数体内。 */
    private static String sliceBetween(String source, String startMarker, String endMarker) {
        int start = source.indexOf(startMarker);
        assertThat(start).as("源码缺少起始标记: " + startMarker).isGreaterThanOrEqualTo(0);
        int end = source.indexOf(endMarker, start + startMarker.length());
        assertThat(end).as("源码缺少结束标记: " + endMarker).isGreaterThan(start);
        return source.substring(start, end);
    }

    @Test
    @DisplayName("pixiv-batch-alt.html 加载 /js/pixiv-vue.js 且保留下载类型 UI 槽位锚点")
    void downloadPageAnchorsMatchExposedUiSlots() throws IOException {
        String html = read(BATCH_HTML);
        assertThat(html).as("下载页必须加载共享 Vue helper").contains("src=\"/js/pixiv-vue.js\"");

        assertThat(html).contains("<template data-qt-slot=\"topbar-actions\">");
        StringBuilder modules = new StringBuilder();
        var scripts = Pattern.compile("src=\"/(pixiv-batch-alt/[^\"]+\\.js)\"").matcher(html);
        while (scripts.find()) modules.append(read(scripts.group(1))).append('\n');
        assertThat(modules.toString()).contains(
                "'data-qt-slot', 'cookie-tools'", "'data-qt-slot', 'import-hint'", "'data-qt-slot', 'settings-card'",
                "extensionSlot('quick-actions-bookmarks')", "extensionSlot('quick-actions-mine')",
                "extensionSlot('search-filter')", "extensionSlot('kind-option-' + mode)",
                "workKindSelector('user'", "workKindSelector('search'", "workKindSelector('quick'");
    }

    @Test
    @DisplayName("扩展槽位样式：非空宿主 display:contents（参与父布局）、空宿主 display:none（不占 gap/空盒）")
    void vueSlotHostLayoutIsTransparentWhenFilledHiddenWhenEmpty() throws IOException {
        String css = read(BATCH_CSS);
        assertThat(css)
                .as("非空 Vue 宿主应 display:contents：其 Vue 子节点作为父容器真实子节点参与 grid/flex 布局")
                .contains("[data-vue-slot] {")
                .contains("display: contents");
        String emptyRule = sliceBetween(css, "[data-vue-slot]:empty", "}");
        assertThat(emptyRule)
                .as("空的 Vue 宿主必须 display:none（避免在 flex/grid 容器多占 gap / 插入可见空盒）")
                .contains("display: none");
    }
}
