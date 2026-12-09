package top.sywyar.pixivdownload.i18n;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.context.support.StaticMessageSource;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

class AppMessagesTest {

    @Test
    void storageReasonsResolveFromTheSharedHostBundleInEveryVisibleLocale() throws Exception {
        var catalog = LocaleCatalog.defaultCatalog();
        var messages = new AppMessages(new I18nConfig(null, catalog).messageSource(), catalog);
        for (var locale : catalog.visibleLocales()) {
            String suffix = locale.resourceSuffix().isEmpty() ? "" : "_" + locale.resourceSuffix();
            var common = new java.util.Properties();
            try (var resource = getClass().getResourceAsStream("/i18n/web/common" + suffix + ".properties");
                 var reader = new java.io.InputStreamReader(java.util.Objects.requireNonNull(resource),
                         java.nio.charset.StandardCharsets.UTF_8)) {
                common.load(reader);
            }
            for (var reason : top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException.Reason.values()) {
                String key = reason.messageKey();
                assertThat(common.getProperty(key)).as("%s %s", locale.tag(), key).isNotBlank();
                assertThat(messages.get(locale.toLocale(), key)).isEqualTo(common.getProperty(key));
                assertThat(top.sywyar.pixivdownload.core.asset.storage.WorkStorageCleanupReason.messageKey(reason.name()))
                        .isEqualTo(key);
            }
        }
    }

    @AfterEach
    void resetLocaleContext() {
        LocaleContextHolder.resetLocaleContext();
    }

    @Test
    @DisplayName("日志文案不跟随请求语言")
    void logMessagesAlwaysUseEnglish() {
        StaticMessageSource source = new StaticMessageSource();
        source.addMessage("sample", Locale.US, "English");
        source.addMessage("sample", Locale.SIMPLIFIED_CHINESE, "中文");
        LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);

        assertThat(new AppMessages(source).getForLog("sample")).isEqualTo("English");
    }

    @Test
    @DisplayName("文件名模板提示保留字面占位符并格式化作品标识")
    void filenameTemplateMessagePreservesLiteralPlaceholder() {
        LocaleCatalog catalog = LocaleCatalog.defaultCatalog();
        AppMessages messages = new AppMessages(new CatalogMessageSource(catalog, "i18n.messages"));

        for (LocaleDescriptor locale : catalog.visibleLocales()) {
            assertThat(messages.get(locale.toLocale(), "download.file.log.author-name-missing", "work-42"))
                    .as(locale.tag())
                    .contains("{author_name}", "work-42")
                    .doesNotContain("{0}");
        }
    }
}
