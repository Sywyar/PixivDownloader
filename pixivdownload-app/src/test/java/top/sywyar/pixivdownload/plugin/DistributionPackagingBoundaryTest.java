package top.sywyar.pixivdownload.plugin;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.type.classreading.SimpleMetadataReaderFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.annotation.Transactional;
import top.sywyar.pixivdownload.core.database.DatabaseAvailability;
import top.sywyar.pixivdownload.plugin.api.database.DatabaseConnectionSettings;
import top.sywyar.pixivdownload.plugin.api.database.DatabaseConnectionTarget;
import top.sywyar.pixivdownload.plugin.api.database.DatabasePrivateStorageSettings;
import top.sywyar.pixivdownload.plugin.api.database.DatabaseProvider;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiProvider;
import top.sywyar.pixivdownload.plugin.api.gui.GuiThemeContribution;
import top.sywyar.pixivdownload.plugin.api.plugin.PixivFeaturePlugin;
import top.sywyar.pixivdownload.plugin.api.plugin.PixivPluginProvider;

import javax.swing.JButton;
import javax.swing.JPanel;
import javax.swing.JRootPane;
import javax.swing.LookAndFeel;
import javax.swing.SwingUtilities;
import javax.swing.UIDefaults;
import javax.swing.UIManager;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 插件分发打包边界守卫：把「主程序 boot jar 只含核心 + 内置插件、外置插件单独分发」这一发布形态不变量
 * 固化为可重复的自动化检查，供分发 / 打包流程依赖。三条互补验证：
 * <ol>
 *   <li><b>boot jar 不含外置插件类与资源</b>——经「运行期类路径不可加载」实证：app 模块测试运行期的类路径即 boot jar
 *       的 {@code BOOT-INF/classes} + {@code BOOT-INF/lib}（去掉 test 作用域），故外置插件 {@code download-workbench} /
 *       {@code gallery} / {@code novel} / {@code gallery-tools} / {@code recovery-sentinel} 的类不可加载，即可证明它们不在 boot jar 内；同时正向断言
 *       宿主 PF4J 运行时可加载、核心静态资源在位（非空泛断言）；外置插件的静态资源 / i18n 经核心壳 classloader 解析不到。</li>
 *   <li><b>{@code gallery-tools} 以 thin 外置插件形态打包</b>——其构建产物根部含 {@code plugin.properties} + 外置主类，
 *       且不泄漏共享契约 / 宿主类；若 Maven 已产出真实插件 jar，再断言 jar 内无 {@code BOOT-INF/}、无打入的
 *       {@code org/pf4j/}、{@code org/springframework/} 框架类（依赖均 provided）。</li>
 *   <li><b>{@code recovery-sentinel} 同样以 thin 外置插件形态打包</b>。</li>
 *   <li><b>{@code gui-swing} 以 PF4J JAR-with-lib 打包</b>——根 {@code plugin.properties}、
 *       标准 JAR 类路径与 {@code lib/*.jar} 在位，FlatLaf / IntelliJ Themes / JNA 仅在 JAR 的 {@code lib/} 中，
 *       并通过模拟 runtime materialization 后的独立 classloader 真实加载。</li>
 *   <li><b>{@code gui-compose} 由 Gradle 生成 PF4J JAR-with-lib</b>——Compose / Kotlin / JNA / 全平台 Skiko
 *       运行库仅位于 {@code lib/}，Windows 自定义标题栏及许可证随插件交付，并通过独立 classloader
 *       真实初始化当前平台原生库。</li>
 * </ol>
 *
 * <p>插件构建产物目录经 surefire 系统属性 {@code gallery.plugin.classes} / {@code novel.plugin.classes} /
 * {@code gallery-tools.plugin.classes} / {@code recovery-sentinel.plugin.classes} / {@code gui-swing.plugin.classes} 传入（指向各插件模块
 * {@code target/classes}，reactor 中先于 app 构建）；未就绪时（如 IDE 未触发 reactor 构建）对应用例
 * {@link Assumptions assume} 跳过。真实插件 jar（{@code target/<artifactId>-*.jar}，gui-swing 可由
 * {@code gui-swing.plugin.jar} 指定）仅在 {@code package} 阶段后存在。先检查 classes，再核对实际 JAR。
 * 缺少产物时显式报告跳过，发行验收中缺少任何必需产物均失败。
 */
@DisplayName("插件分发打包边界：boot jar 不含外置插件类、外置插件独立产物形态")
@org.junit.jupiter.api.Tag("process")
class DistributionPackagingBoundaryTest {
    @TempDir Path tempDir;

    @AfterEach
    void cleanDirectory() throws IOException {
        top.sywyar.pixivdownload.testsupport.TestDirectoryCleanup.delete(tempDir);
    }

    private static final boolean REQUIRE_PACKAGED_ARTIFACTS =
            Boolean.getBoolean("distribution.packaging.require-artifacts");
    private static final boolean REQUIRE_PRODUCTION_CREDENTIAL_KEY =
            Boolean.getBoolean("distribution.packaging.require-production-credential-key");
    private static final String PLUGIN_CREDENTIAL_KEY_RESOURCE =
            "BOOT-INF/classes/plugin-credential-key.properties";
    private static final String PROGUARD_METADATA_RESOURCE =
            "META-INF/pixivdownload-proguard.properties";
    private static final String ISOLATED_WORKER_RESOURCE =
            "BOOT-INF/classes/top/sywyar/pixivdownload/plugin/runtime/isolated-plugin-worker.jar";
    private static final Set<String> PROGUARD_RELEASE_ARTIFACT_IDS = Set.of(
            "pixivdownload-plugin-database-sqlite",
            "pixivdownload-plugin-database-postgresql",
            "pixivdownload-plugin-download-workbench",
            "pixivdownload-plugin-pixiv-batch-downloader-import",
            "pixivdownload-plugin-pixiv-content",
            "pixivdownload-plugin-gui-compose",
            "pixivdownload-plugin-gui-swing",
            "pixivdownload-plugin-gallery-tools",
            "pixivdownload-plugin-posthog",
            "pixivdownload-plugin-gallery",
            "pixivdownload-plugin-novel",
            "pixivdownload-plugin-notification",
            "pixivdownload-plugin-push",
            "pixivdownload-plugin-mail",
            "pixivdownload-plugin-tts",
            "pixivdownload-plugin-ai");

    private static final String DOWNLOAD_WORKBENCH_CLASSES_PROPERTY = "download-workbench.plugin.classes";
    private static final String SQLITE_CLASSES_PROPERTY = "database-sqlite.plugin.classes";
    private static final String POSTGRESQL_CLASSES_PROPERTY = "database-postgresql.plugin.classes";
    private static final String POSTHOG_CLASSES_PROPERTY = "posthog.plugin.classes";
    private static final String GALLERY_CLASSES_PROPERTY = "gallery.plugin.classes";
    private static final String NOVEL_CLASSES_PROPERTY = "novel.plugin.classes";
    private static final String GALLERY_TOOLS_CLASSES_PROPERTY = "gallery-tools.plugin.classes";
    private static final String NOTIFICATION_CLASSES_PROPERTY = "notification.plugin.classes";
    private static final String PUSH_CLASSES_PROPERTY = "push.plugin.classes";
    private static final String MAIL_CLASSES_PROPERTY = "mail.plugin.classes";
    private static final String TTS_CLASSES_PROPERTY = "tts.plugin.classes";
    private static final String AI_CLASSES_PROPERTY = "ai.plugin.classes";
    private static final String SENTINEL_CLASSES_PROPERTY = "recovery-sentinel.plugin.classes";
    private static final String GUI_THEME_CLASSES_PROPERTY = "gui-swing.plugin.classes";
    private static final String GUI_THEME_JAR_PROPERTY = "gui-swing.plugin.jar";
    private static final String GUI_COMPOSE_CLASSES_PROPERTY = "gui-compose.plugin.classes";
    private static final String GUI_COMPOSE_JAR_PROPERTY = "gui-compose.plugin.jar";
    private static final String DOUYIN_SCHEDULE_MODULE_ENTRY =
            "static/pixiv-douyin-download/douyin-schedule-sources.js";
    private static final Set<String> NOVEL_OWNED_BACKEND_MESSAGE_KEYS = Set.of(
            "novel.render.uploaded-image",
            "novel.render.pixiv-image",
            "novel.merge.suffix",
            "novel.merge.invalid-series-id",
            "novel.merge.no-chapters",
            "novel.merge.success",
            "novel.epub.untitled",
            "novel.epub.unknown-author",
            "novel.epub.chapter",
            "novel.series.log.refresh.failed.exception",
            "pixiv.proxy.novel.id.invalid",
            "pixiv.proxy.novel.series.id.invalid",
            "novel.translate.success",
            "novel.translate.skipped",
            "novel.translate.same-language",
            "novel.translate.invalid-language",
            "novel.translate.empty",
            "novel.translate.not-found",
            "novel.translate.truncated",
            "novel.translate.missing-language",
            "novel.translate.no-scope",
            "novel.translate.unparseable",
            "narration.error.missing-novel",
            "narration.error.invalid-voice",
            "narration.error.invalid-line",
            "narration.error.no-script",
            "narration.error.content-too-large",
            "narration.error.ref-too-short",
            "narration.error.ref-no-base",
            "narration.seed-text",
            "narration.error.ref-invalid-file",
            "narration.error.ref-too-large",
            "narration.error.ref-character-not-found",
            "narration.error.ai-unavailable",
            "narration.error.engine-unavailable",
            "narration.tts.error.engine-not-found",
            "narration.tts.text-too-long",
            "narration.tts.preview.failed",
            "narration.tts.log.beta",
            "narration.tts.log.preview-failed",
            "narration.tts.log.line.skip-blank",
            "narration.tts.log.engine.selected",
            "narration.tts.log.mode.downgrade",
            "narration.tts.log.engine.not-found",
            "narration.tts.log.engine.unavailable");
    private static final Set<String> RETIRED_NOVEL_BACKEND_MESSAGE_KEYS = Set.of(
            "novel.series.log.refresh.failed.response",
            "pixiv.proxy.novel.kind.invalid");
    private static final Set<String> HOST_OWNED_NOVEL_MESSAGE_KEYS = Set.of(
            "download.asset.log.novel-directory-unreadable",
            "work.type.novel",
            "guest.invite.novel.forbidden",
            "novel.gallery.log.directory-invalid",
            "novel.gallery.log.directory-root-refused",
            "novel.gallery.log.directory-root-folder-refused",
            "novel.gallery.log.directory-not-exclusive",
            "novel.gallery.log.clean-directory-failed");
    private static final Set<String> SHARED_NOVEL_MESSAGE_KEYS = Set.of(
            "collection.result.added",
            "collection.result.exists",
            "collection.result.failed",
            "download.already-downloaded",
            "download.cancelled",
            "download.download-path.pending",
            "download.task.started",
            "download.status.not-found",
            "download.status.cancelled",
            "download.status.failed",
            "download.status.completed",
            "download.status.in-progress",
            "pixiv.proxy.me.cookie.missing",
            "pixiv.proxy.me.rest.invalid",
            "pixiv.proxy.search.order.invalid",
            "pixiv.proxy.search.mode.invalid",
            "pixiv.proxy.search.s-mode.invalid",
            "pixiv.proxy.search.failed",
            "pixiv.proxy.search-range.invalid",
            "narration.tts.error.empty-text",
            "narration.tts.error.unavailable");

    @Test
    @DisplayName("boot jar 运行期类路径含宿主 PF4J，但不含外置下载类型 / 画廊 / 通知等插件的类与资源")
    void bootJarExcludesExternalPluginClassesAndResources() {
        ClassLoader host = getClass().getClassLoader();

        // 正向（非空泛）：宿主提供 PF4J 运行时、核心静态资源在位。
        assertThat(canLoad(host, "org.pf4j.PluginManager"))
                .as("宿主应随 boot jar 提供 PF4J 运行时").isTrue();
        assertThat(host.getResource("static/favicon.ico"))
                .as("核心静态资源应在 boot jar 内").isNotNull();

        // 反向：外置插件的主类绝不在核心壳运行期类路径（= boot jar）内。
        assertThat(canLoad(host, "top.sywyar.pixivdownload.download.DownloadWorkbenchPf4jPlugin"))
                .as("外置 download-workbench 插件主类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.download.DownloadWorkbenchPlugin"))
                .as("外置 download-workbench 插件类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.douyin.DouyinPf4jPlugin"))
                .as("外置 douyin 插件主类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.douyin.DouyinPlugin"))
                .as("外置 douyin 插件类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.gallerytools.GalleryToolsPf4jPlugin"))
                .as("外置 gallery-tools 插件主类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.gallerytools.GalleryToolsPlugin"))
                .as("外置 gallery-tools 插件描述类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.stats.StatsService"))
                .as("外置统计业务类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.duplicate.DuplicateService"))
                .as("外置疑似重复业务类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.gallery.GalleryPf4jPlugin"))
                .as("外置 gallery 插件主类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.gallery.GalleryPlugin"))
                .as("外置 gallery 插件类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.novel.NovelPf4jPlugin"))
                .as("外置 novel 插件主类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.novel.NovelPlugin"))
                .as("外置 novel 插件类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.novel.download.NovelDownloadService"))
                .as("外置 novel 下载实现不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.novelgallery.NovelGalleryPlugin"))
                .as("旧 novel-gallery 插件类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.recoverysentinel.RecoverySentinelPf4jPlugin"))
                .as("外置 recovery-sentinel 插件类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.guicompose.GuiComposePf4jPlugin"))
                .as("外置 gui-compose 插件类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.pixivbatchdownloaderimport.PixivBatchDownloaderImportPlugin")).isFalse();
        assertThat(host.getResource("static/pixiv-batch-downloader-import/index.html")).isNull();
        assertThat(host.getResource("userscripts/pixiv-batch-downloader-import.user.js")).isNull();
        // gui-swing 是本模块的 test-scope 依赖；其独立产物边界由下方 JAR-with-lib 用例验证。
        assertThat(canLoad(host, "top.sywyar.pixivdownload.notificationbase.NotificationPf4jPlugin"))
                .as("外置 notification 插件类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.multimodesurvey.MultiModeDecisionSurveyPf4jPlugin"))
                .as("外置多人模式去留调查插件类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.push.PushPf4jPlugin"))
                .as("外置 push 插件类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.mail.MailPf4jPlugin"))
                .as("外置 mail 插件类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.tts.TtsPf4jPlugin"))
                .as("外置 tts 插件类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "top.sywyar.pixivdownload.ai.AiPf4jPlugin"))
                .as("外置 ai 插件类不应在 boot jar 内").isFalse();
        assertThat(canLoad(host, "jakarta.mail.Session"))
                .as("Jakarta Mail 不应在 app boot jar 运行期类路径内").isFalse();
        assertThat(canLoad(host, "org.springframework.mail.javamail.JavaMailSenderImpl"))
                .as("spring-context-support 邮件实现不应在 app boot jar 运行期类路径内").isFalse();

        // 外置插件的静态资源 / i18n 只随其自身 thin jar 携带，核心壳 classloader 解析不到。
        assertThat(host.getResource("static/pixiv-batch-alt.html"))
                .as("download-workbench 下载页不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-batch-alt/pixiv-batch-alt.css"))
                .as("download-workbench 下载页静态资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/userscripts/Pixiv 页面批量下载器(Page Scrape).user.js"))
                .as("download-workbench userscript 不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/batch.properties"))
                .as("download-workbench i18n 不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/userscript.properties"))
                .as("download-workbench userscript i18n 不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-douyin-download/douyin-queue-type.js"))
                .as("douyin 下载行为模块不应在 boot jar 内").isNull();
        assertThat(host.getResource(DOUYIN_SCHEDULE_MODULE_ENTRY))
                .as("douyin 计划来源模块不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-douyin-gallery.html"))
                .as("douyin 画廊页不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-douyin-gallery/pixiv-douyin-gallery.css"))
                .as("douyin 画廊静态资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-douyin.html"))
                .as("douyin 作品详情页不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-douyin/pixiv-douyin.css"))
                .as("douyin 作品详情静态资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/douyin.properties"))
                .as("douyin i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-stats/pixiv-stats.css"))
                .as("stats 静态资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/stats.properties"))
                .as("stats i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-duplicates.html"))
                .as("duplicate 页面不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-duplicates/pixiv-duplicates.css"))
                .as("duplicate 静态资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/duplicates.properties"))
                .as("duplicate i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-gallery.html"))
                .as("gallery 页面不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-gallery/pixiv-gallery.css"))
                .as("gallery 静态资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-artwork/pixiv-artwork.css"))
                .as("artwork 静态资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/gallery.properties"))
                .as("gallery i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/artwork.properties"))
                .as("artwork i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/showcase.properties"))
                .as("showcase i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/series.properties"))
                .as("series i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-novel-download/novel-queue-type.js"))
                .as("novel 下载行为模块不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-novel-gallery.html"))
                .as("novel gallery 页面不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-novel-gallery/pixiv-novel-gallery.css"))
                .as("novel gallery 静态资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-novel.html"))
                .as("novel detail 页面不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-novel/pixiv-novel-render.js"))
                .as("novel detail 渲染脚本不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/novel-gallery.properties"))
                .as("novel-gallery i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/novel.properties"))
                .as("novel i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/narration.properties"))
                .as("narration i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/novel/messages.properties"))
                .as("novel 后端 i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/novel/messages_en.properties"))
                .as("novel 英文后端 i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/gui-compose.properties"))
                .as("gui-compose i18n 资源不应在 boot jar 内").isNull();
        // gui-swing 资源随本模块的 test-scope 依赖进入测试类路径；独立 JAR 形态由专用用例验证。
        assertThat(host.getResource("i18n/web/notification.properties"))
                .as("notification i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/multi-mode-decision-survey.properties"))
                .as("多人模式去留调查 i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-tts/pixiv-tts.css"))
                .as("tts 静态资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("static/pixiv-ai/pixiv-translate.js"))
                .as("AI 插件的旧翻译资源不得泄漏到宿主").isNull();
        assertThat(host.getResource("static/pixiv-translation/pixiv-translate.js"))
                .as("ai 静态资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/tts.properties"))
                .as("tts i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/ai.properties"))
                .as("ai i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/web/translate.properties"))
                .as("translate i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/mail/messages.properties"))
                .as("mail i18n 资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("i18n/push/messages.properties"))
                .as("push i18n 资源不应在 boot jar 内").isNull();
        for (String bundle : List.of("i18n/messages.properties", "i18n/messages_en.properties")) {
            Set<String> hostKeys = loadUtf8Properties(host, bundle).stringPropertyNames();
            assertThat(hostKeys)
                    .as("宿主全局 i18n 不应复制非小说插件专属键：%s", bundle)
                    .noneMatch(key -> key.startsWith("push.")
                            || key.equals("config.template.section.push"));
            assertThat(hostKeys)
                    .as("宿主全局 i18n 不应复制 novel 插件专属键：%s", bundle)
                    .doesNotContainAnyElementsOf(NOVEL_OWNED_BACKEND_MESSAGE_KEYS)
                    .doesNotContainAnyElementsOf(RETIRED_NOVEL_BACKEND_MESSAGE_KEYS);
            assertThat(hostKeys)
                    .as("宿主全局 i18n 应保留宿主拥有和跨插件共享的小说相关键：%s", bundle)
                    .containsAll(HOST_OWNED_NOVEL_MESSAGE_KEYS)
                    .containsAll(SHARED_NOVEL_MESSAGE_KEYS);
        }
        assertThat(host.getResource("mail/templates/mail-config-success.html"))
                .as("mail 配置测试模板资源不应在 boot jar 内").isNull();
        assertThat(host.getResource("notification/templates/mail/run-summary.html"))
                .as("宿主计划通知模板应随 boot jar 提供").isNotNull();
        assertThat(host.getResource("i18n/notification-templates.properties"))
                .as("宿主计划通知词典应随 boot jar 提供").isNotNull();
        assertThat(host.getResource("i18n/workbench/notification-templates.properties"))
                .as("工作台旧计划通知词典不应在 boot jar 内").isNull();
    }

    @Test
    @DisplayName("boot jar 保留宿主契约与 Spring 运行时结构，不含外置插件实现和私有依赖")
    void bootJarEntriesExcludeExternalPluginPayloads() throws Exception {
        Path bootJar = locateBootJar();
        requireAvailable(bootJar != null,
                "boot jar 尚未生成（需 package 阶段），无法执行 jar 条目级边界验证");

        assertThat(assertSpringRuntimeStructure(bootJar))
                .as("实际 boot jar 必须包含需要 CGLIB 增强的配置类").isPositive();
        List<String> entries = jarEntryNames(bootJar);
        assertThat(entries).contains("BOOT-INF/classes/bootstrap/icon.png");
        assertThat(entries).as("宿主一方模块应合并进优化后的 BOOT-INF/classes")
                .contains(
                        "BOOT-INF/classes/top/sywyar/pixivdownload/sdk/SdkVersion.class",
                        "BOOT-INF/classes/top/sywyar/pixivdownload/plugin/api/plugin/PixivFeaturePlugin.class",
                        "BOOT-INF/classes/top/sywyar/pixivdownload/core/download/InteractiveDownloadExecutionLane.class",
                        "BOOT-INF/classes/top/sywyar/pixivdownload/schedule/ScheduleRunner.class",
                        "BOOT-INF/classes/notification/templates/mail/run-summary.html",
                        "BOOT-INF/classes/top/sywyar/pixivdownload/plugin/signature/PluginSupplyChainVerifier.class",
                        "BOOT-INF/classes/top/sywyar/pixivdownload/plugin/runtime/isolation/IsolatedPluginProtocol.class",
                        "BOOT-INF/classes/top/sywyar/pixivdownload/plugin/runtime/PluginRuntimeManager.class");
        assertContractClassesPresent(entries, "pixivdownload-sdk-info");
        assertContractClassesPresent(entries, "pixivdownload-plugin-api");
        assertContractClassesPresent(entries, "pixivdownload-core-api");
        assertThat(entries).as("宿主不得携带数据库插件实现或私有 JDBC 驱动")
                .noneMatch(name -> name.startsWith("BOOT-INF/classes/org/sqlite/")
                        || name.startsWith("BOOT-INF/classes/org/postgresql/")
                        || name.startsWith("BOOT-INF/classes/top/sywyar/pixivdownload/databasesqlite/")
                        || name.startsWith("BOOT-INF/classes/top/sywyar/pixivdownload/databasepostgresql/")
                        || name.matches("BOOT-INF/lib/(?:sqlite-jdbc|postgresql|pixivdownload-plugin-database-(?:sqlite|postgresql))-[^/]+\\.jar"));
        assertThat(entries).as("已合并处理的一方模块不得再以未处理依赖 JAR 进入 Boot classpath")
                .noneMatch(name -> name.matches(
                        "BOOT-INF/lib/pixivdownload-(?:sdk-info|plugin-api|core-api|plugin-signature|plugin-worker|plugin-runtime)-[^/]+\\.jar"));
        ProcessBuilder builder = new ProcessBuilder(
                System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win")
                        ? "powershell" : "pwsh",
                "-NoProfile", "-NonInteractive", "-Command",
                "$ErrorActionPreference='Stop'; & './scripts/assemble-plugin-distribution.ps1' "
                        + "-CoreShellOnly -Version 0.0.1-qg -PrebuiltJar $env:BOUNDARY_JAR "
                        + "-OutputDir $env:BOUNDARY_OUTPUT")
                .directory(locateRepoRoot().toFile())
                .redirectErrorStream(true);
        builder.environment().put("BOUNDARY_JAR", bootJar.toAbsolutePath().toString());
        builder.environment().put("BOUNDARY_OUTPUT", tempDir.resolve("distribution").toString());
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as("实际分发 PowerShell 边界检查: %s", output).isZero();
        assertThat(Files.mismatch(bootJar, tempDir.resolve("distribution/PixivDownload-0.0.1-qg.jar")))
                .as("分发入口必须复制本次受检的精确 JAR 字节").isEqualTo(-1L);
    }

    @Test
    @DisplayName("boot jar 内嵌的隔离 worker 可执行产物不携带宿主实现 classpath")
    void bootJarEmbedsMinimalExecutableIsolatedWorker() throws IOException {
        Path bootJar = locateBootJar();
        requireAvailable(bootJar != null,
                "boot jar 尚未生成（需 package 阶段），无法验证隔离 worker 产物边界");

        Path workerJar = tempDir.resolve("isolated-plugin-worker.jar");
        try (JarFile archive = new JarFile(bootJar.toFile())) {
            JarEntry entry = archive.getJarEntry(ISOLATED_WORKER_RESOURCE);
            assertThat(entry).as("boot jar 应内嵌隔离 worker 可执行产物").isNotNull();
            assertThat(entry.getSize()).isPositive().isLessThanOrEqualTo(16L * 1024L * 1024L);
            try (InputStream input = archive.getInputStream(entry)) {
                Files.copy(input, workerJar);
            }
        }

        try (JarFile worker = new JarFile(workerJar.toFile())) {
            List<String> entries = worker.stream().map(JarEntry::getName).toList();
            assertProguardProcessedArtifact(workerJar);
            assertThat(worker.getManifest().getMainAttributes().getValue("Start-Class"))
                    .isEqualTo("top.sywyar.pixivdownload.plugin.runtime.isolation.IsolatedPluginWorkerMain");
            assertThat(entries)
                    .contains("BOOT-INF/classes/top/sywyar/pixivdownload/plugin/runtime/isolation/IsolatedPluginWorkerMain.class")
                    .noneMatch(name -> name.contains("PluginRuntimeManager.class")
                            || name.startsWith("BOOT-INF/classes/top/sywyar/pixivdownload/config/")
                            || name.startsWith("BOOT-INF/lib/pixivdownload-plugin-runtime-")
                            || name.startsWith("BOOT-INF/lib/PixivDownload-"));
            assertThat(entries.stream()
                    .filter(name -> name.startsWith("BOOT-INF/lib/") && name.endsWith(".jar"))
                    .toList())
                    .anyMatch(name -> name.matches("BOOT-INF/lib/pixivdownload-plugin-api-[^/]+\\.jar"))
                    .anyMatch(name -> name.matches("BOOT-INF/lib/pixivdownload-sdk-info-[^/]+\\.jar"))
                    .anyMatch(name -> name.matches("BOOT-INF/lib/pf4j-[^/]+\\.jar"))
                    .anyMatch(name -> name.matches("BOOT-INF/lib/java-semver-[^/]+\\.jar"))
                    .anyMatch(name -> name.matches("BOOT-INF/lib/slf4j-api-[^/]+\\.jar"))
                    .noneMatch(name -> name.matches("BOOT-INF/lib/(?:spring-context|spring-beans|spring-web)-[^/]+\\.jar"));
        }
    }

    @Test
    @DisplayName("boot jar 包含合法的旧凭据迁移密钥，正式产物须兼容原生产密钥")
    void bootJarContainsExpectedPluginCredentialKeyProfile() {
        Path bootJar = locateBootJar();
        requireAvailable(bootJar != null,
                "boot jar 尚未生成（需 package 阶段），无法验证插件凭证密钥配置");

        Properties properties = loadUtf8Properties(bootJar, PLUGIN_CREDENTIAL_KEY_RESOURCE);
        String profile = properties.getProperty("profile");
        String currentKey = properties.getProperty("current-key-base64");
        String openSourceFallback = properties.getProperty("open-source-fallback-key-base64");

        assertThat(profile).isIn("open-source", "production");
        assertCanonicalBase64Key(currentKey, "旧版生产凭据迁移密钥");
        assertCanonicalBase64Key(openSourceFallback, "旧版开源凭据迁移密钥");
        if (REQUIRE_PRODUCTION_CREDENTIAL_KEY) {
            assertThat(profile).as("正式发布必须使用 production profile").isEqualTo("production");
        }
        if ("open-source".equals(profile)) {
            assertThat(currentKey)
                    .as("开源 profile 应使用提交的公开回退密钥")
                    .isEqualTo(openSourceFallback);
        } else {
            assertThat(currentKey)
                    .as("production profile 的当前密钥必须不同于公开回退密钥")
                    .isNotEqualTo(openSourceFallback);
        }
    }

    @Test
    @DisplayName("发行 JAR 经生成的 Spring 装配启动且 GUI 条件仍随当前环境变化")
    void bootJarStartsWithGeneratedHostComponents() throws Exception {
        Path bootJar = locateBootJar();
        requireAvailable(bootJar != null, "需要本次构建的宿主 boot JAR");
        Path entry = Path.of(acceptance.HostAotAcceptance.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        for (boolean headless : new boolean[]{true, false}) {
            Path run = Files.createDirectories(tempDir.resolve(Boolean.toString(headless)));
            Path log = run.resolve("startup.log");
            Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Dfile.encoding=UTF-8", "-Dloader.path=" + entry, "-Dloader.main=" + acceptance.HostAotAcceptance.class.getName(),
                    "-cp", bootJar.toAbsolutePath().toString(), "org.springframework.boot.loader.launch.PropertiesLauncher",
                    Boolean.toString(headless)).directory(run.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                assertThat(process.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)).as("发行包启动与关闭应完成").isTrue();
                String output = Files.readString(log, StandardCharsets.UTF_8);
                assertThat(process.exitValue()).withFailMessage(output).isZero();
                assertThat(output).contains("HOST_AOT_ACCEPTANCE_OK headless=" + headless);
            } finally {
                if (process.isAlive()) process.destroyForcibly().waitFor();
            }
        }
    }

    @Test
    @DisplayName("最终宿主产物可独立加载共享实现、迁移与社区合同、语言目录和许可证")
    void bootJarLoadsCommunityContracts() throws Exception {
        Path bootJar = locateBootJar();
        requireAvailable(bootJar != null, "需要本次构建的宿主 boot JAR");
        try (URLClassLoader loader = bootArtifactClassLoader(bootJar, tempDir)) {
            for (String databaseClass : List.of("org.sqlite.JDBC", "org.postgresql.Driver",
                    "top.sywyar.pixivdownload.databasesqlite.SqliteDatabasePlugin",
                    "top.sywyar.pixivdownload.databasepostgresql.PostgresDatabasePlugin")) {
                assertThat(loader.getResource(databaseClass.replace('.', '/') + ".class"))
                        .as("宿主独立 classpath 不得包含 %s", databaseClass).isNull();
                assertThatThrownBy(() -> loader.loadClass(databaseClass)).isInstanceOf(ClassNotFoundException.class);
            }
            String consoleClass = "top.sywyar.pixivdownload.common.Utf8ConsoleStreams";
            try (JarFile archive = new JarFile(bootJar.toFile())) {
                assertThat(archive.getJarEntry("BOOT-INF/classes/" + consoleClass.replace('.', '/') + ".class"))
                        .isNotNull().matches(entry -> !entry.isDirectory());
            }
            assertThat(loader.loadClass(consoleClass).getMethod("install")).isNotNull();
            assertThat(java.util.Collections.list(loader.getResources(consoleClass.replace('.', '/') + ".class")))
                    .hasSize(1);
            for (var entry : java.util.Map.of(
                    "http.PluginRestTemplateAdapter", "open",
                    "download.queue.QueueStatusRetention", "schedule").entrySet()) {
                Class<?> adapter = loader.loadClass("top.sywyar.pixivdownload.plugin.runtime." + entry.getKey());
                assertThat(adapter.getClassLoader()).isSameAs(loader);
                assertThat(adapter.getDeclaredMethods()).anySatisfy(method -> {
                    assertThat(method.getName()).isEqualTo(entry.getValue());
                    assertThat(java.lang.reflect.Modifier.isPublic(method.getModifiers())).isTrue();
                    assertThat(java.lang.reflect.Modifier.isStatic(method.getModifiers())).isTrue();
                });
            }
            Class<?> messages = loader.loadClass("top.sywyar.pixivdownload.i18n.MessageBundles");
            String key = "gui.dialog.warning.title";
            Object rendered = messages.getMethod("get", java.util.Locale.class, String.class, Object[].class)
                    .invoke(null, java.util.Locale.ENGLISH, key, new Object[0]);
            assertThat(rendered).isInstanceOf(String.class).isNotEqualTo(key);
            assertThat(java.util.Collections.list(loader.getResources("i18n/locales.json"))).hasSize(1);
            try (InputStream license = loader.getResourceAsStream("LICENSE")) {
                assertThat(license).isNotNull();
                assertThat(license.readAllBytes()).isEqualTo(Files.readAllBytes(Path.of("../LICENSE")));
            }
            String prefix = "top.sywyar.pixivdownload.sdk.community.";
            Class<?> json = loader.loadClass(prefix + "format.CommunityJson");
            Class<?> kind = loader.loadClass(prefix + "format.CommunityJson$Kind");
            Class<?> document = loader.loadClass(prefix + "format.CommunityJson$Document");
            for (String name : List.of("review", "publisher")) {
                byte[] bytes = Files.readAllBytes(Path.of("../contracts/community/v1/vectors/structure/" + name + ".json"));
                Object parsed = json.getMethod("parse", kind, byte[].class)
                        .invoke(null, kind.getField(name.toUpperCase(java.util.Locale.ROOT)).get(null), bytes);
                Class<?> model = loader.loadClass(prefix + (name.equals("review") ? "review.CommunityReview" : "identity.Publisher"));
                Object value = model.getMethod("read", document).invoke(null, parsed);
                assertThat(model.getMethod("owner").invoke(value)).isNotNull();
            }
            assertThat(java.util.Collections.list(loader.getResources("community/v1/catalogs.json"))).hasSize(1);
            Class<?> mapperType = loader.loadClass("tools.jackson.databind.ObjectMapper");
            Object mapper = mapperType.getConstructor().newInstance();
            Class<?> inventoryType = loader.loadClass("top.sywyar.pixivdownload.transfer.TransferInventory$Inventory");
            String inventoryJson = """
                    {"version":1,"plugins":[{"id":"fixture-plugin","version":"fixture"}],"repositories":[]}
                    """;
            Object inventory = mapperType.getMethod("readValue", String.class, Class.class)
                    .invoke(mapper, inventoryJson, inventoryType);
            String serialized = (String) mapperType.getMethod("writeValueAsString", Object.class).invoke(mapper, inventory);
            var verifier = JsonMapper.builderWithJackson2Defaults().build();
            assertThat(verifier.readTree(serialized)).isEqualTo(verifier.readTree(inventoryJson));
        }
    }

    @Test
    @DisplayName("宿主产物能按日志 XML 初始化自定义扩展且没有配置错误")
    void bootJarInitializesLoggingExtensions() throws Exception {
        Path bootJar = locateBootJar();
        requireAvailable(bootJar != null, "需要本次构建的宿主 boot JAR");
        try (URLClassLoader loader = bootArtifactClassLoader(bootJar, tempDir.resolve("logging"))) {
            Object context = loader.loadClass("org.slf4j.LoggerFactory")
                    .getMethod("getILoggerFactory").invoke(null);
            assertThat(context.getClass().getClassLoader()).isSameAs(loader);
            try {
                Object manager = context.getClass().getMethod("getStatusManager").invoke(context);
                var statuses = (List<?>) manager.getClass().getMethod("getCopyOfStatusList").invoke(manager);
                assertThat(statuses).as("实际日志配置应产生初始化记录").isNotEmpty();
                for (Object status : statuses) {
                    assertThat((int) status.getClass().getMethod("getLevel").invoke(status))
                            .as("产物日志配置：%s", status).isLessThan(2);
                }
            } finally {
                context.getClass().getMethod("stop").invoke(context);
            }
        }
    }

    @Test
    @DisplayName("处理后的宿主保存所有下载终态，新加载器仅从持久记录恢复并保持所属者隔离")
    void bootJarPersistsDownloadResults() throws Exception {
        Path bootJar = locateBootJar();
        requireAvailable(bootJar != null, "需要本次构建的宿主 boot JAR");
        String property = "pixivdownload.data-dir";
        String previous = System.getProperty(property);
        Path data = tempDir.resolve("data");
        System.setProperty(property, data.toString());
        var attempts = new java.util.LinkedHashMap<java.util.UUID, String>();
        try {
            URL[] artifactUrls;
            try (URLClassLoader loader = bootArtifactClassLoader(bootJar, tempDir.resolve("artifact"))) {
                artifactUrls = loader.getURLs();
                Class<?> registryType = loader.loadClass("top.sywyar.pixivdownload.core.download.DownloadTaskRegistry");
                Class<?> storeType = loader.loadClass("top.sywyar.pixivdownload.core.download.DownloadTaskResultStore");
                assertThat(registryType.getClassLoader()).isSameAs(loader);
                Object registry = registryType.getConstructor(storeType).newInstance(storeType.getConstructor().newInstance());
                Class<?> attemptType = loader.loadClass("top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadAttempt");
                Class<?> eventType = loader.loadClass("top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadEvent");
                Class<?> phaseType = loader.loadClass(eventType.getName() + "$Phase");
                for (String phase : List.of("COMPLETED", "FAILED", "CANCELLED")) {
                    var id = java.util.UUID.randomUUID();
                    attempts.put(id, phase);
                    Object attempt = attemptType.getConstructor(java.util.UUID.class, String.class, String.class)
                            .newInstance(id, "example", "opaque/作品");
                    registryType.getMethod("register", attemptType, String.class, String.class, String.class)
                            .invoke(registry, attempt, "result-owner", "example", "终态作品");
                    Object event = eventType.getConstructor(attemptType, phaseType)
                            .newInstance(attempt, phaseType.getField(phase).get(null));
                    assertThat(registryType.getMethod("update", eventType).invoke(registry, event)).isEqualTo(true);
                    Path result = data.resolve("download-task-results").resolve(id.toString().substring(0, 2))
                            .resolve(id + ".json");
                    assertThat(result).isRegularFile();
                    var json = JsonMapper.builderWithJackson2Defaults().build().readTree(Files.readAllBytes(result));
                    assertThat(json.path("version").asInt()).isEqualTo(1);
                    assertThat(json.path("phase").asString()).isEqualTo(phase);
                }
            }
            try (URLClassLoader loader = new URLClassLoader(artifactUrls, ClassLoader.getPlatformClassLoader())) {
                Class<?> registryType = loader.loadClass("top.sywyar.pixivdownload.core.download.DownloadTaskRegistry");
                Class<?> storeType = loader.loadClass("top.sywyar.pixivdownload.core.download.DownloadTaskResultStore");
                Object registry = registryType.getConstructor(storeType).newInstance(storeType.getConstructor().newInstance());
                Class<?> ownerType = loader.loadClass("top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentity");
                Object admin = ownerType.getMethod("adminScope").invoke(null);
                Object owner = ownerType.getMethod("owner", String.class).invoke(null, "result-owner");
                Object other = ownerType.getMethod("owner", String.class).invoke(null, "other-owner");
                var find = registryType.getMethod("find", java.util.UUID.class, ownerType);
                for (var attempt : attempts.entrySet()) {
                    for (Object identity : List.of(admin, owner)) {
                        var result = (java.util.Optional<?>) find.invoke(registry, attempt.getKey(), identity);
                        assertThat(result).isPresent();
                        Object snapshot = result.orElseThrow();
                        assertThat(snapshot.getClass().getMethod("phase").invoke(snapshot).toString())
                                .isEqualTo(attempt.getValue());
                        assertThat(snapshot.getClass().getMethod("title").invoke(snapshot)).isEqualTo("终态作品");
                    }
                    assertThat((java.util.Optional<?>) find.invoke(registry, attempt.getKey(), other)).isEmpty();
                }
            }
        } finally {
            if (previous == null) System.clearProperty(property);
            else System.setProperty(property, previous);
        }
    }

    @Test
    @DisplayName("最终宿主产物用安装密钥保存凭据，重新加载后可由外部密钥和 Windows DPAPI 解锁")
    void bootJarProtectsCredentialsWithInstallationKey() throws Exception {
        Path bootJar = locateBootJar();
        requireAvailable(bootJar != null, "需要本次构建的宿主 boot JAR");
        try (JarFile archive = new JarFile(bootJar.toFile())) {
            assertThat(archive.getManifest().getMainAttributes().getValue("Enable-Native-Access"))
                    .isEqualTo("ALL-UNNAMED");
            assertThat(archive.getEntry("BOOT-INF/classes/credential-protection-test-key.txt")).isNull();
        }
        String configProperty = "pixivdownload.config-dir";
        String secretProperty = "pixivdownload.credential-key-file";
        String protectionProperty = "pixivdownload.credential-protection";
        String previousConfig = System.getProperty(configProperty);
        String previousSecret = System.getProperty(secretProperty);
        String previousProtection = System.getProperty(protectionProperty);
        Path secret = tempDir.resolve("external-secret");
        byte[] bytes = new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        Files.writeString(secret, java.util.Base64.getEncoder().encodeToString(bytes), StandardCharsets.US_ASCII);
        java.util.Arrays.fill(bytes, (byte) 0);
        try (URLClassLoader extracted = bootArtifactClassLoader(bootJar, tempDir.resolve("artifact"))) {
            var modes = new ArrayList<>(List.of("external"));
            modes.add(System.getProperty("os.name", "").startsWith("Windows") ? "dpapi" : "local");
            // 不向开发者或 runner 的系统密钥存储写入条目。
            System.setProperty(protectionProperty, "file");
            for (String mode : modes) {
                Path config = tempDir.resolve(mode);
                System.setProperty(configProperty, config.toString());
                System.setProperty(secretProperty, mode.equals("external") ? secret.toString() : "");
                for (int restart = 0; restart < 2; restart++) {
                    try (URLClassLoader loader = new URLClassLoader(extracted.getURLs(), ClassLoader.getPlatformClassLoader())) {
                        Class<?> type = loader.loadClass("top.sywyar.pixivdownload.config.credential.PluginCredentialStore");
                        assertThat(type.getClassLoader()).isSameAs(loader);
                        Object store = type.getConstructor().newInstance();
                        Map<String, String> values = Map.of("fixture.token", "artifact-synthetic-secret");
                        if (restart == 0) type.getMethod("update", String.class, Map.class).invoke(store, "fixture", values);
                        assertThat(type.getMethod("readAll", String.class).invoke(store, "fixture")).isEqualTo(values);
                    }
                }
                assertThat(config.resolve("credentials.key")).isRegularFile();
                assertThat(Files.readString(config.resolve("credentials/fixture.properties")))
                        .contains("format=pixivdownload-plugin-credentials-v2").doesNotContain("artifact-synthetic-secret");
            }
        } finally {
            if (previousConfig == null) System.clearProperty(configProperty); else System.setProperty(configProperty, previousConfig);
            if (previousSecret == null) System.clearProperty(secretProperty); else System.setProperty(secretProperty, previousSecret);
            if (previousProtection == null) System.clearProperty(protectionProperty); else System.setProperty(protectionProperty, previousProtection);
        }
    }

    private static URLClassLoader bootArtifactClassLoader(Path bootJar, Path directory) throws IOException {
        List<URL> urls = new ArrayList<>();
        Files.createDirectories(directory);
        // 每个用例独立还原宿主类路径，集中写入一份 JAR，避免逐类创建和删除数千个文件。
        String prefix = "BOOT-INF/classes/";
        Path classes = directory.resolve("classes.jar");
        urls.add(classes.toUri().toURL());
        Set<Path> paths = new java.util.HashSet<>();
        try (JarFile archive = new JarFile(bootJar.toFile());
             JarOutputStream host = new JarOutputStream(new BufferedOutputStream(Files.newOutputStream(classes)))) {
            host.setLevel(java.util.zip.Deflater.NO_COMPRESSION);
            for (JarEntry entry : archive.stream().filter(item -> !item.isDirectory()
                    && (item.getName().startsWith(prefix) || item.getName().startsWith("BOOT-INF/lib/"))).toList()) {
                Path output = directory.resolve(entry.getName()).normalize();
                assertThat(output.startsWith(directory)).isTrue();
                assertThat(directory.relativize(output).toString().replace('\\', '/')).isEqualTo(entry.getName());
                assertThat(paths.add(output)).as("Duplicate boot entry %s", entry.getName()).isTrue();
                try (InputStream input = archive.getInputStream(entry)) {
                    if (entry.getName().startsWith(prefix)) {
                        host.putNextEntry(new JarEntry(entry.getName().substring(prefix.length())));
                        input.transferTo(host);
                        host.closeEntry();
                    } else {
                        Files.createDirectories(output.getParent());
                        Files.copy(input, output);
                        urls.add(output.toUri().toURL());
                    }
                }
            }
        }
        return new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
    }

    @Test
    @DisplayName("download-workbench 以 thin 外置插件形态打包：根部 plugin.properties + 外置主类，无契约 / 宿主 / 框架类泄漏")
    void downloadWorkbenchPackagesAsThinExternalPlugin() {
        assertThinExternalPlugin(DOWNLOAD_WORKBENCH_CLASSES_PROPERTY, "pixivdownload-plugin-download-workbench",
                "top/sywyar/pixivdownload/download/DownloadWorkbenchPf4jPlugin.class");
    }

    @Test
    @DisplayName("Pixiv 内容 API 以 thin JAR 提供元数据与图片接口")
    void pixivContentPackagesAsThinExternalPlugin() {
        assertThinExternalPlugin("pixiv-content.plugin.classes", "pixivdownload-plugin-pixiv-content",
                "top/sywyar/pixivdownload/pixivcontent/PixivContentPf4jPlugin.class",
                "i18n/web/pixiv-content.properties", "i18n/http/pixiv-content-browse.properties");
    }

    @Test
    @DisplayName("pixiv-batch-downloader-import 随独立官方产物携带自动采集脚本")
    void pixivBatchDownloaderImportPackagesAsThinExternalPlugin() {
        assertThinExternalPlugin("pixiv-batch-downloader-import.plugin.classes",
                "pixivdownload-plugin-pixiv-batch-downloader-import",
                "top/sywyar/pixivdownload/pixivbatchdownloaderimport/PixivBatchDownloaderImportPlugin.class",
                "userscripts/pixiv-batch-downloader-import.user.js");
    }

    @Test
    @DisplayName("posthog 以 thin 外置插件形态打包并自持适配器与 vendored SDK")
    void postHogPackagesAsThinExternalPlugin() {
        assertThinExternalPlugin(POSTHOG_CLASSES_PROPERTY, "pixivdownload-plugin-posthog",
                "top/sywyar/pixivdownload/posthog/PostHogPf4jPlugin.class",
                "static/pixiv-posthog/pixiv-posthog.js",
                "static/vendor/posthog-js/1.409.5/array.full.js");
    }

    @Test
    @DisplayName("gallery-tools 以单一 thin 外置插件形态打包")
    void galleryToolsPackagesAsThinExternalPlugin() {
        assertThinExternalPlugin(GALLERY_TOOLS_CLASSES_PROPERTY, "pixivdownload-plugin-gallery-tools",
                "top/sywyar/pixivdownload/gallerytools/GalleryToolsPf4jPlugin.class");
    }

    @Test
    @DisplayName("gallery 以 thin 外置插件形态打包：根部 plugin.properties + 外置主类，无契约 / 宿主 / 框架类泄漏")
    void galleryPackagesAsThinExternalPlugin() {
        assertThinExternalPlugin(GALLERY_CLASSES_PROPERTY, "pixivdownload-plugin-gallery",
                "top/sywyar/pixivdownload/gallery/GalleryPf4jPlugin.class");
    }

    @Test
    @DisplayName("novel 以 thin 外置插件形态打包：根部 plugin.properties + 外置主类，无契约 / 宿主 / 框架类泄漏")
    void novelPackagesAsThinExternalPlugin() {
        assertThinExternalPlugin(NOVEL_CLASSES_PROPERTY, "pixivdownload-plugin-novel",
                "top/sywyar/pixivdownload/novel/NovelPf4jPlugin.class",
                "i18n/novel/messages.properties",
                "i18n/novel/messages_en.properties");
    }

    @Test
    @DisplayName("notification 以 thin 外置插件形态打包：根部 plugin.properties + 外置主类，无契约 / 宿主 / 框架类泄漏")
    void notificationPackagesAsThinExternalPlugin() {
        assertThinExternalPlugin(NOTIFICATION_CLASSES_PROPERTY, "pixivdownload-plugin-notification",
                "top/sywyar/pixivdownload/notificationbase/NotificationPf4jPlugin.class");
    }

    @Test
    @DisplayName("处理后的公告服务经 Spring 子类代理读取真实 Bean 的缓存验证状态")
    void notificationArtifactReadsValidatorsThroughSpringProxy() throws Exception {
        Path classes = locateConfiguredDir(NOTIFICATION_CLASSES_PROPERTY);
        requireAvailable(classes != null && Files.isDirectory(classes), "notification 插件尚未编译");
        Path jar = locateModuleJar(classes, "pixivdownload-plugin-notification");
        requireAvailable(jar != null, "需要本次构建的 notification 插件 JAR");
        try (URLClassLoader loader = new URLClassLoader(new URL[]{jar.toUri().toURL()},
                getClass().getClassLoader())) {
            String prefix = "top.sywyar.pixivdownload.notificationbase.";
            Class<?> serviceType = loader.loadClass(prefix + "NotificationInboxService");
            assertThat(serviceType.getClassLoader()).isSameAs(loader);
            Class<?> mapperType = loader.loadClass(prefix + "NotificationInboxMapper");
            Object validators = loader.loadClass(prefix + "RemoteAnnouncementValidators")
                    .getConstructor(String.class, long.class, String.class, String.class)
                    .newInstance("a".repeat(64), 200L, "\"cached\"", null);
            Object mapper = java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[]{mapperType},
                    (instance, method, arguments) -> switch (method.getName()) {
                        case "findRemoteAnnouncementValidators" -> validators;
                        case "setActivePersistentSurveys" -> 0;
                        default -> throw new AssertionError("Unexpected mapper call: " + method.getName());
                    });
            DatabaseAvailability database = () -> true;
            Object target = serviceType.getConstructor(mapperType, DatabaseAvailability.class)
                    .newInstance(mapper, database);
            ProxyFactory factory = new ProxyFactory(target);
            factory.setProxyTargetClass(true);
            factory.addAdvice((MethodInterceptor) invocation -> invocation.proceed());
            Object proxy = factory.getProxy(loader);
            var readValidators = serviceType.getDeclaredMethod("remoteAnnouncementValidators", long.class);
            readValidators.setAccessible(true);

            assertThat(readValidators.invoke(proxy, 100L)).isSameAs(validators);
            assertThat(readValidators.invoke(proxy, 200L)).isNull();
        }
    }

    @Test
    @DisplayName("push 以 thin 外置插件形态打包：根部 plugin.properties + 外置主类，无契约 / 宿主 / 框架类泄漏")
    void pushPackagesAsThinExternalPlugin() {
        assertThinExternalPlugin(PUSH_CLASSES_PROPERTY, "pixivdownload-plugin-push",
                "top/sywyar/pixivdownload/push/PushPf4jPlugin.class");
    }

    @Test
    @DisplayName("mail 以 JAR-with-lib 形态打包：根 descriptor + 插件类 + mail 私有依赖")
    void mailPackagesAsJarWithPrivateLibraries() {
        assertJarWithPrivateLibraries(MAIL_CLASSES_PROPERTY, "pixivdownload-plugin-mail",
                "top/sywyar/pixivdownload/mail/MailPf4jPlugin.class",
                List.of("spring-context-support-[0-9].*\\.jar",
                        "jakarta\\.mail-[0-9].*\\.jar",
                        "jakarta\\.activation-api-[0-9].*\\.jar",
                        "angus-activation-[0-9].*\\.jar"));
    }

    @Test
    @DisplayName("tts 以 thin 外置插件形态打包：根部 plugin.properties + 外置主类，无契约 / 宿主 / 框架类泄漏")
    void ttsPackagesAsThinExternalPlugin() {
        assertThinExternalPlugin(TTS_CLASSES_PROPERTY, "pixivdownload-plugin-tts",
                "top/sywyar/pixivdownload/tts/TtsPf4jPlugin.class");
    }

    @Test
    @DisplayName("ai 以 thin 外置插件形态打包：根部 plugin.properties + 外置主类，无契约 / 宿主 / 框架类泄漏")
    void aiPackagesAsThinExternalPlugin() {
        assertThinExternalPlugin(AI_CLASSES_PROPERTY, "pixivdownload-plugin-ai",
                "top/sywyar/pixivdownload/ai/AiPf4jPlugin.class");
    }

    @Test
    @DisplayName("recovery-sentinel 以 thin 外置插件形态打包：根部 plugin.properties + 外置主类，无契约 / 宿主 / 框架类泄漏")
    void recoverySentinelPackagesAsThinExternalPlugin() {
        assertThinExternalPlugin(SENTINEL_CLASSES_PROPERTY, "pixivdownload-plugin-recovery-sentinel",
                "top/sywyar/pixivdownload/recoverysentinel/RecoverySentinelPf4jPlugin.class");
    }

    @Test
    @DisplayName("SQLite 处理后外置产物通过共享数据库契约使用私有驱动并隔离主库与两个私库")
    void sqliteArtifactOpensIsolatedDatabasesWithPrivateDriver() throws Exception {
        String artifactId = "pixivdownload-plugin-database-sqlite";
        assertJarWithPrivateLibraries(SQLITE_CLASSES_PROPERTY, artifactId,
                "top/sywyar/pixivdownload/databasesqlite/SqlitePf4jPlugin.class", List.of("sqlite-jdbc-[^/]+\\.jar"));
        Path jar = locateModuleJar(locateConfiguredDir(SQLITE_CLASSES_PROPERTY), artifactId);
        requireAvailable(jar != null, "需要本次构建的 SQLite 数据库插件 JAR");
        try (URLClassLoader loader = databaseArtifactClassLoader(jar, tempDir.resolve("artifact"))) {
            org.pf4j.Plugin entry = loadDatabasePlugin(jar, loader, "database-sqlite", "org.sqlite.JDBC");
            try {
                DatabaseProvider provider = (DatabaseProvider) ((PixivPluginProvider) entry).featurePlugin();
                assertThat(provider.databaseId()).isEqualTo("sqlite");
                DatabaseConnectionTarget main = provider.resolve(new DatabaseConnectionSettings(
                        "", "", "", tempDir.resolve("main.db")));
                DatabaseConnectionTarget first = main.privateStorage(new DatabasePrivateStorageSettings(
                        "fixture-one", tempDir.resolve("fixture-one"), "packaging-fixture", "fixture-password"));
                DatabaseConnectionTarget second = main.privateStorage(new DatabasePrivateStorageSettings(
                        "fixture-two", tempDir.resolve("fixture-two"), "packaging-fixture", "fixture-password"));
                List<DatabaseConnectionTarget> targets = List.of(main, first, second);
                assertThat(targets.stream().map(target -> target.localFile().orElseThrow()).toList())
                        .doesNotHaveDuplicates();
                for (DatabaseConnectionTarget target : targets) {
                    assertThat(target.getClass().getClassLoader()).isSameAs(loader);
                    assertThat(target.localFile().orElseThrow()).doesNotExist();
                    assertThatThrownBy(target::checkConnection).isInstanceOf(SQLException.class);
                    assertThat(target.localFile().orElseThrow()).as("草稿检查不得创建数据库文件").doesNotExist();
                }
                List<Connection> opened = new ArrayList<>();
                try (Connection mainConnection = main.openConnection(DatabaseConnectionTarget.OpenMode.READ_WRITE);
                     Connection firstConnection = first.openConnection(DatabaseConnectionTarget.OpenMode.READ_WRITE);
                     Connection secondConnection = second.openConnection(DatabaseConnectionTarget.OpenMode.READ_WRITE)) {
                    opened.addAll(List.of(mainConnection, firstConnection, secondConnection));
                    for (int index = 0; index < targets.size(); index++) {
                        assertThat(opened.get(index).getClass().getClassLoader()).isSameAs(loader);
                        targets.get(index).requireConnectionTarget(opened.get(index));
                    }
                    firstConnection.setAutoCommit(false);
                    first.prepareTransaction(firstConnection, false);
                    try (var statement = firstConnection.createStatement()) {
                        statement.executeUpdate("CREATE TABLE packaging_item (value TEXT NOT NULL)");
                        statement.executeUpdate("INSERT INTO packaging_item VALUES ('owner-one')");
                    }
                    firstConnection.commit();
                    assertThatThrownBy(() -> first.requireConnectionTarget(secondConnection))
                            .isInstanceOfSatisfying(SQLException.class,
                                    failure -> assertThat(failure.getSQLState()).isEqualTo("08001"));
                    for (Connection isolated : List.of(mainConnection, secondConnection)) {
                        try (var statement = isolated.createStatement();
                             var result = statement.executeQuery(
                                     "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='packaging_item'")) {
                            assertThat(result.next()).isTrue();
                            assertThat(result.getInt(1)).as("私库表不得出现在主库或另一 owner 私库").isZero();
                        }
                    }
                }
                for (Connection connection : opened) assertThat(connection.isClosed()).isTrue();
                first.checkConnection();
                try (Connection reopened = first.openConnection(DatabaseConnectionTarget.OpenMode.READ_ONLY);
                     var statement = reopened.createStatement();
                     var result = statement.executeQuery("SELECT value FROM packaging_item")) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getString(1)).isEqualTo("owner-one");
                    assertThat(result.next()).isFalse();
                }
                for (DatabaseConnectionTarget target : targets) {
                    Path file = target.localFile().orElseThrow();
                    assertThat(Files.move(file, file.resolveSibling("closed-" + file.getFileName()))).isRegularFile();
                }
            } finally {
                entry.stop();
            }
        }
    }

    @Test
    @DisplayName("PostgreSQL 处理后外置产物通过共享数据库契约与私有驱动解析目标且不建立连接")
    void postgresArtifactResolvesTargetWithPrivateDriver() throws Exception {
        String artifactId = "pixivdownload-plugin-database-postgresql";
        assertJarWithPrivateLibraries(POSTGRESQL_CLASSES_PROPERTY, artifactId,
                "top/sywyar/pixivdownload/databasepostgresql/PostgresPf4jPlugin.class", List.of("postgresql-[^/]+\\.jar"));
        Path jar = locateModuleJar(locateConfiguredDir(POSTGRESQL_CLASSES_PROPERTY), artifactId);
        requireAvailable(jar != null, "需要本次构建的 PostgreSQL 数据库插件 JAR");
        try (URLClassLoader loader = databaseArtifactClassLoader(jar, tempDir.resolve("artifact"))) {
            org.pf4j.Plugin entry = loadDatabasePlugin(jar, loader, "database-postgresql", "org.postgresql.Driver");
            try {
                DatabaseProvider provider = (DatabaseProvider) ((PixivPluginProvider) entry).featurePlugin();
                assertThat(provider.databaseId()).isEqualTo("postgresql");
                Path unusedFile = tempDir.resolve("unused.db");
                DatabaseConnectionTarget target = provider.resolve(new DatabaseConnectionSettings(
                        "jdbc:postgresql://127.0.0.1:1/packaging_fixture?currentSchema=owner_fixture",
                        "fixture-user", "fixture-password", unusedFile));
                assertThat(target.getClass().getClassLoader()).isSameAs(loader);
                assertThat(target.localFile()).isEmpty();
                assertThat(target.description()).contains("packaging_fixture", "owner_fixture")
                        .doesNotContain("fixture-user", "fixture-password");
                assertThat(unusedFile).doesNotExist();
                assertThatThrownBy(() -> provider.resolve(new DatabaseConnectionSettings(
                        "jdbc:sqlite:" + unusedFile, "fixture-user", "fixture-password", unusedFile)))
                        .isInstanceOfSatisfying(SQLException.class,
                                failure -> assertThat(failure.getSQLState()).isEqualTo("08001"));
            } finally {
                entry.stop();
            }
        }
    }

    @Test
    @DisplayName("gui-swing 以 JAR-with-lib 形态打包：根 descriptor + 插件类 + lib/*.jar")
    void guiThemePackagesAsJarWithPrivateLibraries() {
        Path classesDir = locateConfiguredDir(GUI_THEME_CLASSES_PROPERTY);
        requireAvailable(classesDir != null && Files.isDirectory(classesDir),
                "插件构建产物未就绪（需 reactor 先构建 pixivdownload-plugin-gui-swing），无法验证 JAR-with-lib 形态");

        assertThat(classesDir.resolve("plugin.properties"))
                .as("主题插件构建产物根部应含 plugin.properties").exists();
        assertThat(classesDir.resolve("top/sywyar/pixivdownload/guitheme/GuiSwingPf4jPlugin.class"))
                .as("Swing GUI 插件构建产物应含外置主类").exists();
        assertThat(classesDir.resolve("top/sywyar/pixivdownload/plugin/api"))
                .as("主题插件不得打入共享契约 plugin-api").doesNotExist();
        assertThat(classesDir.resolve("top/sywyar/pixivdownload/gui/MainFrame.class"))
                .as("Swing GUI 插件应包含完整主窗口实现").exists();
        assertThat(classesDir.resolve("top/sywyar/pixivdownload/gui/theme/GuiThemeManager.class"))
                .as("Swing GUI 插件应包含合并后的主题管理实现").exists();

        Path jar = locateConfiguredPluginJar(
                GUI_THEME_JAR_PROPERTY, classesDir, "pixivdownload-plugin-gui-swing");
        requireAvailable(jar != null, "需要本次构建的 Swing 插件 JAR");
        List<String> entries = jarEntryNames(jar);
        assertProguardProcessedArtifact(jar);
        assertThat(entries).contains("plugin.properties");
        assertThat(entries).contains("top/sywyar/pixivdownload/guitheme/GuiSwingPf4jPlugin.class");
        assertThat(entries).contains("top/sywyar/pixivdownload/gui/MainFrame.class");
        assertThat(entries).as("主题插件 JAR 内不得嵌套根插件 jar").noneMatch(name -> name.matches("[^/]+\\.jar"));
        assertThat(entries).as("FlatLaf 必须只在 theme JAR 的 lib/ 中")
                .anyMatch(name -> name.matches("lib/flatlaf-[0-9][^/]*\\.jar"));
        assertThat(entries).as("IntelliJ Themes 必须只在 theme JAR 的 lib/ 中")
                .anyMatch(name -> name.matches("lib/flatlaf-intellij-themes-[0-9][^/]*\\.jar"));
        assertThat(entries).as("JNA 必须只在 theme JAR 的 lib/ 中")
                .anyMatch(name -> name.matches("lib/jna-[0-9][^/]*\\.jar"));
        assertThat(entries).as("JNA Platform 必须只在 theme JAR 的 lib/ 中")
                .anyMatch(name -> name.matches("lib/jna-platform-[0-9][^/]*\\.jar"));
        assertThat(entries).noneMatch(name -> name.startsWith("BOOT-INF/"));
        assertThat(entries).noneMatch(name -> name.startsWith("top/sywyar/pixivdownload/plugin/api/"));

        assertGuiThemeJarLoadsWithPluginClassLoader(jar, tempDir);
    }

    @Test
    @DisplayName("gui-compose 由 Gradle 生成通用 JAR-with-lib，并可从私有类加载器初始化 Skiko")
    void guiComposePackagesAsGradleJarWithPrivateLibraries() throws Exception {
        Path classesDir = locateConfiguredDir(GUI_COMPOSE_CLASSES_PROPERTY);
        requireAvailable(classesDir != null && Files.isDirectory(classesDir),
                "插件构建产物未就绪（需 reactor 先 process-classes pixivdownload-plugin-gui-compose）");

        assertThat(classesDir.resolve("plugin.properties")).isRegularFile();
        assertThat(classesDir.resolve("top/sywyar/pixivdownload/guicompose/GuiComposePf4jPlugin.class"))
                .isRegularFile();
        assertThat(classesDir.resolve("top/sywyar/pixivdownload/plugin/api")).doesNotExist();
        assertThat(Files.isDirectory(classesDir.resolve("lib"))).isTrue();

        Path jar = locateConfiguredPluginJar(
                GUI_COMPOSE_JAR_PROPERTY, classesDir, "pixivdownload-plugin-gui-compose");
        requireAvailable(jar != null, "需要本次构建的 Compose 插件 JAR");
        List<String> entries = jarEntryNames(jar);
        assertProguardProcessedArtifact(jar);
        assertThat(entries).contains(
                "plugin.properties",
                "top/sywyar/pixivdownload/guicompose/GuiComposePf4jPlugin.class",
                "cn/longzhengyi/windowsdecoration/BorderlessTitleBarScaffoldKt.class",
                "META-INF/licenses/ComposeWindowsDecoration-LICENSE.txt",
                "META-INF/ComposeWindowsDecoration-NOTICE.txt");
        assertThat(entries).anyMatch(name -> name.matches("lib/ui-desktop-[0-9][^/]*\\.jar"));
        assertThat(entries).anyMatch(name -> name.matches(
                "lib/material-icons-extended-desktop-[0-9][^/]*\\.jar"));
        assertThat(entries).anyMatch(name -> name.matches("lib/kotlin-stdlib-[0-9][^/]*\\.jar"));
        assertThat(entries).anyMatch(name -> name.matches("lib/jna-[0-9][^/]*\\.jar"));
        assertThat(entries).anyMatch(name -> name.matches("lib/jna-platform-[0-9][^/]*\\.jar"));
        for (String target : List.of(
                "windows-x64", "windows-arm64", "linux-x64", "linux-arm64", "macos-x64", "macos-arm64")) {
            assertThat(entries).as("Compose 插件应包含 Skiko " + target + " 运行库")
                    .anyMatch(name -> name.matches("lib/skiko-awt-runtime-" + target + "-[0-9][^/]*\\.jar"));
        }
        assertThat(entries).noneMatch(name -> name.startsWith("BOOT-INF/")
                || name.startsWith("top/sywyar/pixivdownload/plugin/api/")
                || name.startsWith("org/pf4j/"));

        assertGuiComposeJarLoadsAndInitializesSkiko(jar, tempDir);

        for (String target : List.of("windows-x64", "linux-x64", "linux-arm64", "macos-x64", "macos-arm64")) {
            Path packagedJar = jar.resolveSibling(target).resolve(
                    jar.getFileName().toString().replaceFirst("\\.jar$", "-" + target + ".jar"));
            assertThat(packagedJar).as(target + " 安装包的 Compose 插件 JAR").isRegularFile();
            assertProguardProcessedArtifact(packagedJar);
            assertThat(jarEntryNames(packagedJar)).containsExactlyInAnyOrderElementsOf(entries.stream()
                    .filter(name -> !name.startsWith("lib/skiko-awt-runtime-")
                            || name.startsWith("lib/skiko-awt-runtime-" + target + "-"))
                    .toList());
        }
        Path installerJar = jar.resolveSibling("windows-x64").resolve(
                jar.getFileName().toString().replaceFirst("\\.jar$", "-windows-x64.jar"));
        if (System.getProperty("os.name").startsWith("Windows") &&
                List.of("amd64", "x86_64").contains(System.getProperty("os.arch"))) {
            // The separate JVM gives Skiko and JNA their own native library namespace.
            Path logs = tempDir.resolve("installer-skiko.log");
            Process probe = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), InstallerComposeProbe.class.getName(),
                    installerJar.toString(), tempDir.resolve("installer").toString())
                    .redirectErrorStream(true).redirectOutput(logs.toFile()).start();
            try {
                assertThat(probe.waitFor(90, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(probe.exitValue()).withFailMessage("%s", Files.readString(logs)).isZero();
            } finally {
                if (probe.isAlive()) probe.destroyForcibly().waitFor();
            }
        }
    }

    public static class InstallerComposeProbe {
        public static void main(String[] args) {
            assertGuiComposeJarLoadsAndInitializesSkiko(Path.of(args[0]), Path.of(args[1]));
        }
    }

    // --- 验证 thin 外置插件形态：先据构建 classes 目录，jar 存在时再据真实 jar 追加更强断言 ---

    private void assertThinExternalPlugin(
            String classesProperty,
            String artifactId,
            String mainClassEntry,
            String... requiredResourceEntries) {
        Path classesDir = locateConfiguredDir(classesProperty);
        requireAvailable(classesDir != null && Files.isDirectory(classesDir),
                "插件构建产物未就绪（需 reactor 先构建 " + artifactId + "），无法验证 thin 形态");

        // 构建 classes 根部：描述符 + 外置主类在位；不泄漏共享契约（plugin-api）与宿主组合根类。
        assertThat(classesDir.resolve("plugin.properties"))
                .as("插件构建产物根部应含 plugin.properties").exists();
        assertThat(classesDir.resolve(mainClassEntry))
                .as("插件构建产物应含外置主类").exists();
        for (String resourceEntry : requiredResourceEntries) {
            assertThat(classesDir.resolve(resourceEntry))
                    .as("插件构建产物应含资源 " + resourceEntry).exists();
        }
        assertThat(classesDir.resolve("top/sywyar/pixivdownload/plugin/api"))
                .as("外置插件不得打入共享契约 plugin-api（同名异 loader 会令桥接 instanceof 失败）").doesNotExist();
        assertThat(classesDir.resolve("top/sywyar/pixivdownload/plugin/BuiltInPlugins.class"))
                .as("外置插件不得打入宿主组合根类").doesNotExist();

        // 真实插件 jar 仅在 package 阶段后存在：存在即追加 thin 不变量（根 plugin.properties、无 BOOT-INF、无打入框架类）。
        Path jar = locateModuleJar(classesDir, artifactId);
        requireAvailable(jar != null, "需要本次构建的 " + artifactId + " 插件 JAR");
        List<String> entries = jarEntryNames(jar);
        assertThat(entries).as("thin 插件 jar 根部应含 plugin.properties").contains("plugin.properties");
        assertThat(entries).as("thin 插件 jar 应含外置主类").contains(mainClassEntry);
        for (String resourceEntry : requiredResourceEntries) {
            assertThat(entries).as("thin 插件 jar 应含资源 " + resourceEntry).contains(resourceEntry);
        }
        assertThat(entries).as("thin 插件 jar 不得是 Spring Boot 可执行 jar（无 BOOT-INF/）")
                .noneMatch(name -> name.startsWith("BOOT-INF/"));
        assertThat(entries).as("thin 插件 jar 不得打入 PF4J（provided，宿主提供）")
                .noneMatch(name -> name.startsWith("org/pf4j/"));
        assertThat(entries).as("thin 插件 jar 不得打入 Spring（provided，宿主提供）")
                .noneMatch(name -> name.startsWith("org/springframework/"));
        assertThat(entries).as("thin 插件 jar 不得打入共享契约 plugin-api")
                .noneMatch(name -> name.startsWith("top/sywyar/pixivdownload/plugin/api/"));
        assertThat(entries).as("thin 插件 jar 不得携带私有 lib/*.jar")
                .noneMatch(name -> name.matches("lib/[^/]+\\.jar"));
        if (PROGUARD_RELEASE_ARTIFACT_IDS.contains(artifactId)) {
            assertProguardProcessedArtifact(jar);
        }
    }

    private void assertJarWithPrivateLibraries(String classesProperty, String artifactId, String mainClassEntry,
                                               List<String> requiredLibPatterns) {
        Path classesDir = locateConfiguredDir(classesProperty);
        requireAvailable(classesDir != null && Files.isDirectory(classesDir),
                "插件构建产物未就绪（需 reactor 先构建 " + artifactId + "），无法验证 JAR-with-lib 形态");

        assertThat(classesDir.resolve("plugin.properties"))
                .as("插件构建产物根部应含 plugin.properties").exists();
        assertThat(classesDir.resolve(mainClassEntry))
                .as("插件构建产物应含外置主类").exists();
        assertThat(classesDir.resolve("top/sywyar/pixivdownload/plugin/api"))
                .as("外置插件不得打入共享契约 plugin-api").doesNotExist();
        assertThat(classesDir.resolve("lib"))
                .as("JAR-with-lib 插件构建产物应携带 lib/ 私有依赖").isDirectory();

        Path jar = locateModuleJar(classesDir, artifactId);
        requireAvailable(jar != null, "需要本次构建的 " + artifactId + " 插件 JAR");
        List<String> entries = jarEntryNames(jar);
        assertThat(entries).contains("plugin.properties");
        assertThat(entries).contains(mainClassEntry);
        top.sywyar.pixivdownload.plugin.runtime.install.verify.PluginPackageVerifier.verify(
                jar, top.sywyar.pixivdownload.plugin.runtime.install.model.PluginPackageLimits.defaults());
        assertThat(entries).noneMatch(name -> name.startsWith("BOOT-INF/"));
        assertThat(entries).noneMatch(name -> name.startsWith("top/sywyar/pixivdownload/plugin/api/"));
        assertThat(entries).noneMatch(name -> name.startsWith("org/pf4j/"));
        assertThat(entries).noneMatch(name -> name.startsWith("org/springframework/"));
        for (String required : requiredLibPatterns) {
            assertThat(entries).as("插件 JAR 应在 lib/ 中携带私有依赖 " + required)
                    .anyMatch(name -> name.matches("lib/" + required));
        }
        assertProguardProcessedArtifact(jar);
    }

    // --- helpers ---

    private static void requireAvailable(boolean available, String message) {
        if (REQUIRE_PACKAGED_ARTIFACTS) {
            assertThat(available).as(message).isTrue();
        } else {
            Assumptions.assumeTrue(available, "requires:distribution " + message);
        }
    }

    private static boolean canLoad(ClassLoader loader, String className) {
        try {
            Class.forName(className, false, loader);
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    private static Properties loadUtf8Properties(ClassLoader loader, String resource) {
        try (InputStream input = loader.getResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("缺少 i18n 资源: " + resource);
            }
            Properties properties = new Properties();
            properties.load(new InputStreamReader(input, StandardCharsets.UTF_8));
            return properties;
        } catch (IOException e) {
            throw new IllegalStateException("读取 i18n 资源失败: " + resource, e);
        }
    }

    private static Properties loadUtf8Properties(Path jar, String resource) {
        try (JarFile jarFile = new JarFile(jar.toFile())) {
            JarEntry entry = jarFile.getJarEntry(resource);
            assertThat(entry).as("JAR 应包含 %s", resource).isNotNull();
            try (InputStream input = jarFile.getInputStream(entry)) {
                Properties properties = new Properties();
                properties.load(new InputStreamReader(input, StandardCharsets.UTF_8));
                return properties;
            }
        } catch (IOException e) {
            throw new IllegalStateException("读取 JAR 资源失败: " + resource, e);
        }
    }

    private static void assertProguardProcessedArtifact(Path jar) {
        Properties metadata = loadUtf8Properties(jar, PROGUARD_METADATA_RESOURCE);
        assertThat(metadata.getProperty("formatVersion")).isEqualTo("1");
        assertThat(metadata.getProperty("proguard.version")).isNotBlank();
        assertThat(metadata.getProperty("shrink")).isEqualTo("true");
        assertThat(metadata.getProperty("optimize")).isEqualTo("true");
        assertThat(metadata.getProperty("obfuscate")).isEqualTo("false");
        assertSpringRuntimeStructure(jar);
    }

    private static int assertSpringRuntimeStructure(Path jar) {
        int fullConfigurations = 0;
        var readers = new SimpleMetadataReaderFactory();
        try (JarFile jarFile = new JarFile(jar.toFile())) {
            var entries = jarFile.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.endsWith(".class") || !(name.startsWith("top/sywyar/")
                        || name.startsWith("BOOT-INF/classes/top/sywyar/"))) {
                    continue;
                }
                try (InputStream input = jarFile.getInputStream(entry)) {
                    byte[] bytecode = input.readAllBytes();
                    var type = readers.getMetadataReader(new ByteArrayResource(bytecode))
                            .getAnnotationMetadata();
                    if (type.isInterface()) {
                        continue;
                    }
                    if (List.of(type.getInterfaceNames()).contains(Condition.class.getName())) {
                        // 单独定义产物类，避免父 classloader 的开发 classes 掩盖构造器收缩。
                        Class<?> condition = new ClassLoader(DistributionPackagingBoundaryTest.class.getClassLoader()) {
                            Class<?> artifactClass() {
                                return defineClass(type.getClassName(), bytecode, 0, bytecode.length);
                            }
                        }.artifactClass();
                        assertThatCode(() -> BeanUtils.instantiateClass(condition))
                                .as("%s!/%s 必须允许 Spring 反射实例化条件类", jar, name)
                                .doesNotThrowAnyException();
                    }
                    var configuration = type.getAnnotations().get(Configuration.class);
                    boolean fullConfiguration = configuration.isPresent()
                            && configuration.getBoolean("proxyBeanMethods");
                    if (fullConfiguration) {
                        fullConfigurations++;
                    }
                    boolean classAdvice = type.isAnnotated(Async.class.getName())
                            || type.isAnnotated(Transactional.class.getName());
                    boolean needsProxy = fullConfiguration || classAdvice;
                    for (var method : type.getDeclaredMethods()) {
                        boolean intercepted = (fullConfiguration && method.isAnnotated(Bean.class.getName()))
                                || method.isAnnotated(Async.class.getName())
                                || method.isAnnotated(Transactional.class.getName());
                        if (intercepted && !method.isStatic()) {
                            needsProxy = true;
                            assertThat(method.isOverridable())
                                    .as("%s!/%s#%s 必须允许 Spring 代理覆写", jar, name, method.getMethodName())
                                    .isTrue();
                        }
                    }
                    if (needsProxy) {
                        assertThat(type.isFinal()).as("%s!/%s 必须允许 Spring 创建子类代理", jar, name).isFalse();
                    }
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("无法验证发行 JAR 的 Spring 运行时结构: " + jar, e);
        }
        return fullConfigurations;
    }

    private static void assertContractClassesPresent(List<String> entries, String module) {
        Path classes = locateRepoRoot().resolve(module).resolve("target").resolve("classes");
        assertThat(classes).as("公共契约模块应已构建: %s", module).isDirectory();
        try (Stream<Path> stream = Files.walk(classes)) {
            List<String> expected = stream
                    .filter(Files::isRegularFile)
                    .map(classes::relativize)
                    .map(Path::toString)
                    .filter(name -> name.endsWith(".class"))
                    .map(name -> "BOOT-INF/classes/" + name.replace('\\', '/'))
                    .toList();
            assertThat(expected).as("公共契约模块应至少包含一个 class: %s", module).isNotEmpty();
            assertThat(entries).as("boot jar 应原样保留公共契约模块全部 class: %s", module)
                    .containsAll(expected);
        } catch (IOException e) {
            throw new IllegalStateException("读取公共契约模块失败: " + module, e);
        }
    }

    private static void assertCanonicalBase64Key(String value, String description) {
        assertThat(value).as(description).isNotBlank().doesNotContain("@");
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(value);
        } catch (IllegalArgumentException e) {
            throw new AssertionError(description + " 必须使用标准 Base64", e);
        }
        assertThat(decoded).as(description + " 解码长度").hasSize(32);
        assertThat(Base64.getEncoder().encodeToString(decoded))
                .as(description + " 必须使用 canonical Base64")
                .isEqualTo(value);
    }

    private static Path locateConfiguredDir(String property) {
        String configured = System.getProperty(property);
        return (configured == null || configured.isBlank()) ? null : Path.of(configured);
    }

    private static Path locateBootJar() {
        Path repoRoot = locateRepoRoot();
        Path targetDir = repoRoot.resolve("pixivdownload-app").resolve("target");
        if (!Files.isDirectory(targetDir)) {
            return null;
        }
        try (Stream<Path> stream = Files.list(targetDir)) {
            return stream.filter(candidate -> Files.isRegularFile(candidate)
                            && candidate.getFileName().toString().matches("PixivDownload-.*-boot\\.jar"))
                    .sorted(Comparator.comparing(DistributionPackagingBoundaryTest::lastModified).reversed())
                    .filter(candidate -> isFreshBootJar(candidate, repoRoot))
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            throw new IllegalStateException("无法枚举宿主产物: " + targetDir, e);
        }
    }

    private static boolean isFreshBootJar(Path candidate, Path repoRoot) {
        try {
            FileTime jarTime = Files.getLastModifiedTime(candidate);
            String bootName = candidate.getFileName().toString();
            Path mainJar = candidate.resolveSibling(
                    bootName.substring(0, bootName.length() - "-boot.jar".length()) + ".jar");
            if (Files.isRegularFile(mainJar)) {
                FileTime mainJarTime = Files.getLastModifiedTime(mainJar);
                if (mainJarTime.compareTo(jarTime) > 0) {
                    jarTime = mainJarTime;
                }
            }
            return !hasNewerFile(repoRoot.resolve("pixivdownload-app").resolve("src").resolve("main").resolve("java"),
                    jarTime)
                    && !hasNewerFile(repoRoot.resolve("pixivdownload-app").resolve("src").resolve("main")
                    .resolve("resources"), jarTime);
        } catch (IOException e) {
            throw new IllegalStateException("无法核对宿主产物: " + candidate, e);
        }
    }

    private static boolean hasNewerFile(Path root, FileTime jarTime) throws IOException {
        if (!Files.isDirectory(root)) {
            return false;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            return stream.filter(Files::isRegularFile)
                    .anyMatch(path -> lastModified(path).compareTo(jarTime) > 0);
        }
    }

    private static FileTime lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path);
        } catch (IOException e) {
            throw new IllegalStateException("无法读取修改时间: " + path, e);
        }
    }

    private static Path locateRepoRoot() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null) {
            if (Files.isDirectory(current.resolve("pixivdownload-app"))
                    && Files.isDirectory(current.resolve("scripts"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("无法定位仓库根目录");
    }

    private static Path locateConfiguredPluginJar(String property, Path classesDir, String artifactId) {
        String configured = System.getProperty(property);
        if (configured != null && !configured.isBlank()) {
            Path configuredPath = Path.of(configured);
            if (Files.isRegularFile(configuredPath) && isFreshArtifact(configuredPath, classesDir)) {
                return configuredPath;
            }
        }
        return locateModuleJar(classesDir, artifactId);
    }

    /** 在插件模块 {@code target/} 下定位真实插件 jar（{@code <artifactId>-*.jar}，排除 sources / javadoc）；缺失返回 null。 */
    private static Path locateModuleJar(Path classesDir, String artifactId) {
        Path targetDir = classesDir.getParent();
        if (targetDir == null || !Files.isDirectory(targetDir)) {
            return null;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(targetDir, artifactId + "-*.jar")) {
            for (Path candidate : stream) {
                String name = candidate.getFileName().toString();
                if (name.endsWith("-sources.jar") || name.endsWith("-javadoc.jar")) {
                    continue;
                }
                if (isFreshArtifact(candidate, classesDir)) {
                    return candidate;
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("无法枚举插件产物: " + targetDir, e);
        }
        return null;
    }

    private static boolean isFreshArtifact(Path artifact, Path classesDir) {
        try {
            return Files.getLastModifiedTime(artifact).compareTo(Files.getLastModifiedTime(classesDir)) >= 0;
        } catch (IOException e) {
            throw new IllegalStateException("无法核对插件产物: " + artifact + " / " + classesDir, e);
        }
    }

    private static List<String> jarEntryNames(Path jar) {
        List<String> names = new ArrayList<>();
        try (JarFile jarFile = new JarFile(jar.toFile())) {
            var entries = jarFile.entries();
            while (entries.hasMoreElements()) {
                names.add(entries.nextElement().getName());
            }
        } catch (IOException e) {
            throw new IllegalStateException("无法读取插件 jar: " + jar, e);
        }
        return names;
    }

    private static void assertGuiThemeJarLoadsWithPluginClassLoader(Path jar, Path tempDir) {
        Path materialized = tempDir.resolve("gui-swing-materialized");
        materializeJarWithPrivateLibs(jar, materialized);

        List<URL> urls = new ArrayList<>();
        try {
            urls.add(materialized.resolve("classes").toUri().toURL());
            try (DirectoryStream<Path> libs = Files.newDirectoryStream(materialized.resolve("lib"), "*.jar")) {
                for (Path lib : libs) {
                    urls.add(lib.toUri().toURL());
                }
            }
            try (URLClassLoader loader = new GuiSwingJarClassLoader(urls.toArray(URL[]::new),
                    DistributionPackagingBoundaryTest.class.getClassLoader())) {
                Class<?> plugin = Class.forName(
                        "top.sywyar.pixivdownload.guitheme.GuiSwingPf4jPlugin", false, loader);
                Class<?> flatLaf = Class.forName("com.formdev.flatlaf.FlatLaf", false, loader);
                Class<?> jna = Class.forName("com.sun.jna.Native", false, loader);

                assertThat(plugin.getClassLoader()).as("主题插件主类应由插件 classloader 加载").isSameAs(loader);
                assertThat(flatLaf.getClassLoader()).as("FlatLaf 应由主题插件 classloader 的 lib/ 加载").isSameAs(loader);
                assertThat(jna.getClassLoader()).as("JNA 应由主题插件 classloader 的 lib/ 加载").isSameAs(loader);

                assertGuiThemeLookAndFeelCanCreateSwingDelegates(loader);
            }
        } catch (IOException | ReflectiveOperationException e) {
            throw new IllegalStateException("无法通过主题插件 JAR-with-lib classloader 加载类: " + jar, e);
        }
    }

    private static void assertGuiComposeJarLoadsAndInitializesSkiko(Path jar, Path tempDir) {
        Path materialized = tempDir.resolve("gui-compose-materialized");
        materializeJarWithPrivateLibs(jar, materialized);

        List<URL> urls = new ArrayList<>();
        try {
            urls.add(materialized.resolve("classes").toUri().toURL());
            try (DirectoryStream<Path> libs = Files.newDirectoryStream(materialized.resolve("lib"), "*.jar")) {
                for (Path lib : libs) {
                    urls.add(lib.toUri().toURL());
                    if (lib.getFileName().toString().startsWith("material-icons-extended-desktop-")) {
                        assertIconClassesHaveMethods(lib);
                    }
                }
            }
            try (URLClassLoader loader = new GuiComposeJarClassLoader(urls.toArray(URL[]::new))) {
                try {
                    Class<?> plugin = Class.forName(
                            "top.sywyar.pixivdownload.guicompose.GuiComposePf4jPlugin", false, loader);
                    PixivFeaturePlugin feature = ((PixivPluginProvider) plugin.getDeclaredConstructor().newInstance())
                            .featurePlugin();
                    assertThat(feature).isInstanceOf(DesktopUiProvider.class);
                    DesktopUiProvider provider = (DesktopUiProvider) feature;
                    assertThat(provider.id()).isEqualTo("gui-compose");
                    assertThat(provider.defaultProvider()).isTrue();
                    // 首窗布局会加载此类，JVM 必须接受优化后的局部变量表。
                    assertThat(Class.forName("androidx.compose.ui.spatial.RectManager", false, loader)
                            .getClassLoader()).isSameAs(loader);
                    // 实际初始化 JNI 回调，单纯加载 Native 类无法发现被删除的 dispose 等入口。
                    assertThat(Class.forName("com.sun.jna.Native", true, loader)
                            .getClassLoader()).isSameAs(loader);
                    // 必须使用插件私有 Jackson，宿主完整版不能掩盖 ProGuard 删除枚举反射成员的问题。
                    Class<?> mapper = Class.forName("tools.jackson.databind.ObjectMapper", true, loader);
                    assertThat(mapper.getClassLoader()).isSameAs(loader);
                    Class<?> jsonMapper = Class.forName("tools.jackson.databind.json.JsonMapper", true, loader);
                    Object builder = jsonMapper.getMethod("builderWithJackson2Defaults").invoke(null);
                    Object privateMapper = builder.getClass().getMethod("build").invoke(builder);
                    var readValue = mapper.getMethod("readValue", InputStream.class, Class.class);
                    Class<?> catalogType = Class.forName(
                            "top.sywyar.pixivdownload.guicompose.model.DesktopApplicationResources$MaintainerCatalog",
                            true, loader);
                    assertThat(catalogType.getClassLoader()).isSameAs(loader);
                    var maintainers = catalogType.getDeclaredMethod("maintainers");
                    maintainers.setAccessible(true);
                    try (var catalogStream = loader.getResourceAsStream("pixivdownload/maintainers.json")) {
                        assertThat(catalogStream).as("构建必须提供目录或明确不可用状态").isNotNull();
                        byte[] catalogBytes = catalogStream.readAllBytes();
                        var catalog = JsonMapper.builderWithJackson2Defaults().build().readTree(catalogBytes);
                        assertThat(catalog.path("maintainers").isArray()).isTrue();
                        if (catalog.path("unavailable").asBoolean()) {
                            assertThat(catalog.path("unavailable").isBoolean()).isTrue();
                            assertThat(catalog.path("maintainers").size()).isZero();
                        } else {
                            assertThat(catalog.path("maintainers").size()).isPositive();
                        }
                        Object decoded = readValue.invoke(privateMapper,
                                new java.io.ByteArrayInputStream(catalogBytes), catalogType);
                        assertThat((List<?>) maintainers.invoke(decoded)).hasSize(catalog.path("maintainers").size());
                    }
                    String fixture = """
                            {"maintainers":[{"id":1,"login":"fixture","role":"author-core",
                            "avatarUrl":"https://avatars.githubusercontent.com/u/1","profileUrl":"https://github.com/fixture",
                            "avatarMediaType":"image/png","avatarBase64":"AAEC"}]}
                            """;
                    Object decoded = readValue.invoke(privateMapper, new java.io.ByteArrayInputStream(
                            fixture.getBytes(StandardCharsets.UTF_8)), catalogType);
                    assertThat((List<?>) maintainers.invoke(decoded)).hasSize(1);
                    assertThatThrownBy(() -> readValue.invoke(privateMapper, new java.io.ByteArrayInputStream(
                            fixture.replace("AAEC", "bad!").getBytes(StandardCharsets.UTF_8)), catalogType))
                            .hasRootCauseInstanceOf(IllegalArgumentException.class);
                    Object unavailable = readValue.invoke(privateMapper, new java.io.ByteArrayInputStream(
                            "{\"maintainers\":[],\"unavailable\":true}".getBytes(StandardCharsets.UTF_8)), catalogType);
                    assertThat((List<?>) maintainers.invoke(unavailable)).isEmpty();
                    Class<?> imageType = Class.forName("org.jetbrains.skia.Image", true, loader);
                    Object companion = imageType.getField("Companion").get(null);
                    byte[] pixel = Base64.getDecoder().decode(
                            "R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==");
                    Object image = companion.getClass().getMethod("makeFromEncoded", byte[].class)
                            .invoke(companion, (Object) pixel);
                    try {
                        assertThat(plugin.getClassLoader()).isSameAs(loader);
                        assertThat(imageType.getClassLoader()).isSameAs(loader);
                        assertThat(imageType.getMethod("getWidth").invoke(image)).isEqualTo(1);
                        assertThat(imageType.getMethod("getHeight").invoke(image)).isEqualTo(1);
                    } finally {
                        ((AutoCloseable) image).close();
                    }
                } finally {
                    shutdownPrivateCoroutineRuntime(loader);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("无法从 gui-compose 真实插件 artifact 初始化 Skiko: " + jar, e);
        }
    }

    private static void assertIconClassesHaveMethods(Path library) throws IOException {
        var metadata = new SimpleMetadataReaderFactory();
        try (JarFile jar = new JarFile(library.toFile())) {
            var icons = jar.stream().filter(entry -> entry.getName().startsWith("androidx/compose/material/icons/")
                    && entry.getName().endsWith("Kt.class")).toList();
            assertThat(icons).as("实际使用的图标仍须保留").isNotEmpty();
            for (var icon : icons) {
                try (var input = jar.getInputStream(icon)) {
                    assertThat(metadata.getMetadataReader(new ByteArrayResource(input.readAllBytes()))
                            .getAnnotationMetadata().getDeclaredMethods())
                            .as("无方法的图标类应被收缩删除：%s", icon.getName()).isNotEmpty();
                }
            }
        }
    }

    private static void shutdownPrivateCoroutineRuntime(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> executorType = Class.forName("kotlinx.coroutines.DefaultExecutor", true, loader);
        Object executor = executorType.getField("INSTANCE").get(null);
        executorType.getMethod("shutdownForTests", long.class).invoke(executor, 5_000L);
    }

    private static URLClassLoader databaseArtifactClassLoader(Path jar, Path directory) throws IOException {
        materializeJarWithPrivateLibs(jar, directory);
        List<URL> urls = new ArrayList<>();
        urls.add(directory.resolve("classes").toUri().toURL());
        try (DirectoryStream<Path> libraries = Files.newDirectoryStream(directory.resolve("lib"), "*.jar")) {
            for (Path library : libraries) urls.add(library.toUri().toURL());
        }
        return new DatabaseJarClassLoader(urls.toArray(URL[]::new));
    }

    private static org.pf4j.Plugin loadDatabasePlugin(Path jar, URLClassLoader loader,
                                                     String expectedId, String driverName) throws Exception {
        Properties descriptor = loadUtf8Properties(jar, "plugin.properties");
        assertThat(descriptor.getProperty("plugin.id")).isEqualTo(expectedId);
        assertThat(descriptor.getProperty("pixiv.lifecycle-policy")).isEqualTo("process-restart");
        assertThat(loader.loadClass(DatabaseProvider.class.getName())).isSameAs(DatabaseProvider.class);
        Class<?> entryClass = loader.loadClass(descriptor.getProperty("plugin.class"));
        assertThat(entryClass.getClassLoader()).isSameAs(loader);
        Class<?> driverClass = loader.loadClass(driverName);
        assertThat(driverClass.getClassLoader()).isSameAs(loader);
        Path driverJar = Path.of(driverClass.getProtectionDomain().getCodeSource().getLocation().toURI());
        assertThat(driverJar.getParent().getFileName().toString()).isEqualTo("lib");
        assertThat(driverJar).isRegularFile();
        org.pf4j.Plugin entry = (org.pf4j.Plugin) entryClass.getDeclaredConstructor().newInstance();
        PixivFeaturePlugin feature = ((PixivPluginProvider) entry).featurePlugin();
        assertThat(feature.id()).isEqualTo(expectedId);
        assertThat(feature.getClass().getClassLoader()).isSameAs(loader);
        assertThat(feature).isInstanceOf(DatabaseProvider.class);
        return entry;
    }

    private static final class DatabaseJarClassLoader extends URLClassLoader {
        private DatabaseJarClassLoader(URL[] urls) {
            super(urls, DistributionPackagingBoundaryTest.class.getClassLoader());
        }

        @Override public URL getResource(String name) {
            // SQLite 原生库也必须来自插件私有 JAR，不能由父 classpath 补齐。
            if (name.startsWith("org/sqlite/") || name.startsWith("org/postgresql/")) {
                return findResource(name);
            }
            return super.getResource(name);
        }

        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                // 不回退到测试 classpath 中的未处理 provider 和 JDBC 驱动。
                if (name.startsWith("org.sqlite.") || name.startsWith("org.postgresql.")
                        || name.startsWith("top.sywyar.pixivdownload.databasesqlite.")
                        || name.startsWith("top.sywyar.pixivdownload.databasepostgresql.")) {
                    Class<?> type = findLoadedClass(name);
                    if (type == null) type = findClass(name);
                    if (resolve) resolveClass(type);
                    return type;
                }
                return super.loadClass(name, resolve);
            }
        }
    }

    private static final class GuiComposeJarClassLoader extends URLClassLoader {
        private GuiComposeJarClassLoader(URL[] urls) {
            super(urls, DistributionPackagingBoundaryTest.class.getClassLoader());
        }

        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                if (name.startsWith("tools.jackson.")
                        || name.startsWith("com.fasterxml.jackson.")
                        || name.startsWith("com.sun.jna.")
                        || name.startsWith("top.sywyar.pixivdownload.guicompose.")) {
                    Class<?> type = findLoadedClass(name);
                    if (type == null) type = findClass(name);
                    if (resolve) resolveClass(type);
                    return type;
                }
                return super.loadClass(name, resolve);
            }
        }
    }

    private static void assertGuiThemeLookAndFeelCanCreateSwingDelegates(URLClassLoader loader)
            throws ReflectiveOperationException {
        LookAndFeel previousLookAndFeel = UIManager.getLookAndFeel();
        Object previousDefaultsClassLoader = UIManager.getDefaults().get("ClassLoader");
        Object previousLookAndFeelDefaultsClassLoader = UIManager.getLookAndFeelDefaults().get("ClassLoader");
        try {
            Class<?> featureClass = Class.forName("top.sywyar.pixivdownload.guitheme.GuiSwingPlugin", true, loader);
            PixivFeaturePlugin feature = (PixivFeaturePlugin) featureClass.getDeclaredConstructor().newInstance();
            GuiThemeContribution light = feature.guiThemes().stream()
                    .filter(theme -> "light".equals(theme.themeId()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("主题插件缺少 light contribution"));

            runOnEdtAndWait(() -> {
                try {
                    light.applyOnEventDispatchThread();
                } catch (Exception e) {
                    throw new IllegalStateException("无法应用 gui-swing light 主题", e);
                }
            });

            assertThat(UIManager.getLookAndFeelDefaults().get("ClassLoader"))
                    .as("FlatLaf UI delegate 必须通过主题插件 classloader 解析")
                    .isSameAs(loader);
            runOnEdtAndWait(() -> {
                assertThat(new JPanel().getUI()).as("JPanel UI delegate 应可创建").isNotNull();
                assertThat(new JButton("probe").getUI()).as("JButton UI delegate 应可创建").isNotNull();
                assertThat(new JRootPane().getUI()).as("JRootPane UI delegate 应可创建").isNotNull();
            });
        } finally {
            if (previousLookAndFeel != null) {
                runOnEdtAndWait(() -> {
                    try {
                        UIManager.setLookAndFeel(previousLookAndFeel);
                    } catch (Exception e) {
                        throw new IllegalStateException("无法恢复测试前 LookAndFeel", e);
                    }
                });
            }
            restoreDefaultValue(UIManager.getDefaults(), "ClassLoader", previousDefaultsClassLoader);
            restoreDefaultValue(UIManager.getLookAndFeelDefaults(), "ClassLoader", previousLookAndFeelDefaultsClassLoader);
        }
    }

    private static void restoreDefaultValue(UIDefaults defaults, Object key, Object previousValue) {
        if (previousValue == null) {
            defaults.remove(key);
            return;
        }
        defaults.put(key, previousValue);
    }

    private static final class GuiSwingJarClassLoader extends URLClassLoader {
        private GuiSwingJarClassLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!isPluginOwned(name)) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    try {
                        loaded = findClass(name);
                    } catch (ClassNotFoundException ignored) {
                        return super.loadClass(name, resolve);
                    }
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }

        private static boolean isPluginOwned(String name) {
            return name.startsWith("top.sywyar.pixivdownload.guitheme.")
                    || name.startsWith("top.sywyar.pixivdownload.gui.")
                    || name.startsWith("com.formdev.flatlaf.")
                    || name.startsWith("com.sun.jna.");
        }
    }

    private static void runOnEdtAndWait(Runnable task) {
        if (SwingUtilities.isEventDispatchThread()) {
            task.run();
            return;
        }
        try {
            SwingUtilities.invokeAndWait(task);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 EDT 执行被中断", e);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("EDT 执行失败", cause);
        }
    }

    private static void materializeJarWithPrivateLibs(Path jar, Path targetDir) {
        Path classesDir = targetDir.resolve("classes");
        Path libDir = targetDir.resolve("lib");
        try (JarFile jarFile = new JarFile(jar.toFile())) {
            var entries = jarFile.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if ("plugin.properties".equals(name)) {
                    continue;
                }
                Path output = name.matches("lib/[^/]+\\.jar")
                        ? libDir.resolve(Path.of(name).getFileName().toString()).normalize()
                        : classesDir.resolve(name).normalize();
                if (!output.startsWith(targetDir.normalize())) {
                    throw new IllegalStateException("插件 JAR 含非法路径: " + name);
                }
                Files.createDirectories(output.getParent());
                try (InputStream in = jarFile.getInputStream(entry)) {
                    Files.copy(in, output, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("无法物化主题插件 JAR: " + jar, e);
        }
    }
}
