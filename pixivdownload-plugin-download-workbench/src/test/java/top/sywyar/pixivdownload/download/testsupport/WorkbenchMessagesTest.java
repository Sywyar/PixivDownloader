package top.sywyar.pixivdownload.download.testsupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import top.sywyar.pixivdownload.download.web.LocalizedException;
import top.sywyar.pixivdownload.download.web.WorkbenchErrorResponses;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("下载工作台后端消息资源")
class WorkbenchMessagesTest {

    @Test
    @DisplayName("中英文资源键集合完全一致")
    void localizedBundlesExposeTheSameKeys() throws IOException {
        Properties chinese = load("i18n/workbench/messages.properties");
        Properties english = load("i18n/workbench/messages_en.properties");

        assertThat(chinese).isNotEmpty();
        assertThat(english.stringPropertyNames()).containsExactlyInAnyOrderElementsOf(chinese.stringPropertyNames());
    }

    @Test
    @DisplayName("插件私有异常按请求语言投影且不依赖宿主消息实现")
    void localizedFailureUsesPluginOwnedEnglishMessage() throws IOException {
        LocalizedException failure = LocalizedException.badRequest(
                "error.request.param.invalid",
                "请求参数无效");

        var response = WorkbenchErrorResponses.localized(
                failure,
                WorkbenchTestMessages.messages(),
                Locale.US);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).isNotNull();
        String expected = load("i18n/workbench/messages_en.properties")
                .getProperty("error.request.param.invalid");
        assertThat(expected).isNotBlank().isNotEqualTo(failure.defaultMessage());
        assertThat(response.getBody().code()).isEqualTo("error.request.param.invalid");
        assertThat(response.getBody().error()).isEqualTo(expected);
    }

    @Test
    void legacyQueueErrorsUseThePublishedHttpMessages() throws IOException {
        var policy = org.mockito.Mockito.mock(top.sywyar.pixivdownload.i18n.LocaleBundlePolicy.class);
        var messages = new top.sywyar.pixivdownload.download.DownloadWorkbenchPluginConfiguration()
                .downloadWorkbenchMessages(null, policy);
        for (String suffix : java.util.List.of("", "en", "ja", "ko", "zh-Hant")) {
            var locale = suffix.isEmpty() ? Locale.SIMPLIFIED_CHINESE : Locale.forLanguageTag(suffix);
            org.mockito.Mockito.when(policy.normalize(locale)).thenReturn(locale);
            org.mockito.Mockito.when(policy.resourceSuffixChain(locale)).thenReturn(java.util.List.of(suffix));
            var bundle = load("i18n/http/download-workbench-workbench" + (suffix.isEmpty() ? "" : "_" + suffix) + ".properties");
            assertThat(messages.get(locale, "batch.legacy-unreadable"))
                    .isEqualTo(bundle.getProperty("BatchStateController.legacyQueue.GET.response.500"));
            assertThat(messages.get(locale, "batch.legacy-changed"))
                    .isEqualTo(bundle.getProperty("BatchStateController.removeLegacyQueue.POST.response.409"));
        }
    }

    private static Properties load(String name) throws IOException {
        Properties properties = new Properties();
        try (var stream = WorkbenchMessagesTest.class.getClassLoader().getResourceAsStream(name)) {
            assertThat(stream).as(name).isNotNull();
            properties.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
        return properties;
    }
}
