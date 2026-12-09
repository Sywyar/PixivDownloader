package top.sywyar.pixivdownload.novel.controller;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.i18n.LocaleContextHolder;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxClient;
import top.sywyar.pixivdownload.core.web.AcquisitionCredentialResolver;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.novel.db.NovelDatabase;
import top.sywyar.pixivdownload.novel.browser.NovelBrowserFetchTicketStore;
import top.sywyar.pixivdownload.novel.download.NovelDownloadService;
import top.sywyar.pixivdownload.novel.download.NovelDownloadStatus;
import top.sywyar.pixivdownload.novel.export.NovelMergeService;
import top.sywyar.pixivdownload.novel.request.NovelDownloadCommand;
import top.sywyar.pixivdownload.novel.request.NovelDownloadRequest;
import top.sywyar.pixivdownload.novel.translation.NovelAutoTranslateService;
import top.sywyar.pixivdownload.novel.translation.NovelTranslationService;
import top.sywyar.pixivdownload.novel.testsupport.NovelTestMessages;
import top.sywyar.pixivdownload.novel.schedule.PixivNovelMetadata;
import top.sywyar.pixivdownload.novelgallery.NovelGalleryService;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentity;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentityResolver;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("小说下载控制器宿主身份作用域")
class NovelDownloadControllerIdentityTest {

    @Mock private NovelDownloadService novelDownloadService;
    @Mock private NovelAutoTranslateService novelAutoTranslateService;
    @Mock private NovelDatabase novelDatabase;
    @Mock private NovelGalleryService novelGalleryService;
    @Mock private NovelMergeService novelMergeService;
    @Mock private NovelTranslationService novelTranslationService;
    @Mock private RequestOwnerIdentityResolver requestOwnerIdentityResolver;
    @Mock private PixivAjaxClient pixivAjaxClient;
    @Mock private MessageResolver messages;
    @Mock private NovelBrowserFetchTicketStore browserFetchTicketStore;
    @Mock private HttpServletRequest httpRequest;
    private final ObjectMapper objectMapper = JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void translationStatusUsesBothWorkAndJobAndRetainsTheReadPermission() {
        var id = java.util.UUID.randomUUID();
        var done = new NovelAutoTranslateService.StatusView("DONE", 3, 0, "en", true, false, null);
        when(requestOwnerIdentityResolver.resolve(httpRequest)).thenReturn(RequestOwnerIdentity.adminScope());
        when(novelAutoTranslateService.getStatus(7L, id)).thenReturn(done);
        assertThat(controller().getTranslateStatus(7L, id, httpRequest).getBody()).isEqualTo(done);
        assertThat(controller().getTranslateStatus(8L, id, httpRequest).getStatusCode().value()).isEqualTo(204);
        when(requestOwnerIdentityResolver.resolve(httpRequest)).thenReturn(RequestOwnerIdentity.owner("reader"));
        assertThat(controller().getTranslateStatus(7L, id, httpRequest).getStatusCode().value()).isEqualTo(403);
        verify(novelAutoTranslateService).getStatus(7L, id);
    }

    @Test
    void keyedStatusIsLimitedToTheSelectedAdministratorRun() {
        var status = new NovelDownloadStatus(7L, "exact run", "txt", null);
        when(requestOwnerIdentityResolver.resolve(httpRequest)).thenReturn(RequestOwnerIdentity.adminScope());
        when(httpRequest.getParameter("scheduleRunIdentity")).thenReturn("9223372036854775800");
        when(novelDownloadService.getScheduleStatus(7L, "9223372036854775800")).thenReturn(status);
        assertThat(controller().getStatus(7L, httpRequest).getBody().title()).isEqualTo("exact run");
        when(requestOwnerIdentityResolver.resolve(httpRequest)).thenReturn(RequestOwnerIdentity.owner("another"));
        assertThat(controller().getStatus(7L, httpRequest).getBody().success()).isFalse();
    }

    @Test
    @DisplayName("查询期间下载失败不混用前后终态与提示")
    void statusUsesOneStateDuringConcurrentFailure() {
        NovelDownloadStatus status = new NovelDownloadStatus(7L, "title", "txt", "owner");
        when(requestOwnerIdentityResolver.resolve(httpRequest)).thenReturn(RequestOwnerIdentity.adminScope());
        when(novelDownloadService.getStatus(7L)).thenReturn(status);
        when(messages.get(eq("novel.download.status.in-progress"), any(Object[].class))).thenAnswer(call -> {
            status.fail("transfer failed");
            return call.getArgument(0);
        });
        var first = controller().getStatus(7L, httpRequest).getBody();
        assertThat(first.message()).isEqualTo("novel.download.status.in-progress");
        assertThat(first.completed()).isFalse();
        assertThat(first.failed()).isFalse();
        assertThat(first.stage()).isEqualTo("pending");

        when(messages.get("download.status.failed", "transfer failed")).thenReturn("failed");
        var second = controller().getStatus(7L, httpRequest).getBody();
        assertThat(second.message()).isEqualTo("failed");
        assertThat(second.completed()).isTrue();
        assertThat(second.failed()).isTrue();
    }

    @Test
    @DisplayName("小说进度与完成提示无需插画页数且没有未解析占位符")
    void statusMessagesUseNovelResources() {
        var previousLocale = LocaleContextHolder.getLocale();
        try {
            LocaleContextHolder.setLocale(Locale.US);
            messages = NovelTestMessages.messageResolver();
            var status = new NovelDownloadStatus(7L, "title", "txt", "owner");
            when(requestOwnerIdentityResolver.resolve(httpRequest)).thenReturn(RequestOwnerIdentity.adminScope());
            when(novelDownloadService.getStatus(7L)).thenReturn(status);
            String pending = controller().getStatus(7L, httpRequest).getBody().message();
            assertThat(pending).isNotBlank().doesNotContain("{", "}", "novel.download.", "download.status.");
            status.complete();
            String completed = controller().getStatus(7L, httpRequest).getBody().message();
            assertThat(completed).isNotBlank().doesNotContain("{", "}", "novel.download.", "download.status.");
            assertThat(completed).isNotEqualTo(pending);
        } finally {
            LocaleContextHolder.setLocale(previousLocale);
        }
    }

    @Test
    @DisplayName("小说单项判重核对文件完整性并独立保留软删除状态")
    void downloadedStateChecksFiles() {
        var record = org.mockito.Mockito.mock(top.sywyar.pixivdownload.novel.db.NovelRecord.class);
        when(novelDatabase.getNovel(123L)).thenReturn(record);
        assertThat(controller().novelDownloadedState(123L).getBody().downloaded()).isFalse();
        when(novelDownloadService.hasCompleteFiles(123L)).thenReturn(true);
        assertThat(controller().novelDownloadedState(123L).getBody().downloaded()).isTrue();
        when(record.deleted()).thenReturn(true);
        assertThat(controller().novelDownloadedState(123L).getBody().deleted()).isTrue();
    }

    @Test
    @DisplayName("路径确认重试保留浏览器取得的正文并签发新一次性票据")
    void pathConfirmationRenewsBrowserTicketWithoutRefetch() throws Exception {
        when(requestOwnerIdentityResolver.resolve(httpRequest)).thenReturn(RequestOwnerIdentity.adminScope());
        when(requestOwnerIdentityResolver.isAdminAuthenticated(httpRequest)).thenReturn(true);
        when(httpRequest.getRemoteAddr()).thenReturn("127.0.0.1");
        when(httpRequest.getHeader("Host")).thenReturn("localhost:6999");
        PixivNovelMetadata metadata = PixivNovelMetadata.parse(123L, objectMapper.readTree(
                "{\"title\":\"private novel\",\"content\":\"retained content\",\"userId\":\"42\",\"userName\":\"author\"}"));
        String token = "a".repeat(43);
        when(browserFetchTicketStore.consumeFetchTicket(token, 123L, RequestOwnerIdentity.adminScope(), null, true))
                .thenReturn(java.util.Optional.of(new NovelBrowserFetchTicketStore.ImportedNovel(
                        metadata, "{}", NovelBrowserFetchTicketStore.FetchOrigin.LOCAL_BROWSER_IMPORT)));
        when(browserFetchTicketStore.issueBrowserFetchTicket(123L, metadata, "{}")).thenReturn("fresh-ticket");
        var problem = new top.sywyar.pixivdownload.core.work.service.DownloadPathPlan.Problem("/long", "/short", "/id");
        org.mockito.Mockito.doThrow(new top.sywyar.pixivdownload.core.work.service.DownloadPathPlan.NeedsAction(problem))
                .when(novelDownloadService).submit(isNull(), any(), isNull());
        NovelDownloadCommand command = requestWithAdminOptions();
        command.setFetchToken(token);
        var response = controller().downloadNovel(command, httpRequest);
        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(response.getBody()).isEqualTo(new NovelDownloadController.PathActionResponse(
                "DOWNLOAD_PATH_ACTION_REQUIRED", null, problem, "fresh-ticket"));
        verifyNoInteractions(pixivAjaxClient);
    }

    @Test
    @DisplayName("小说下载回执返回实际执行身份供原队列关联")
    void downloadReceiptUsesSubmittedAttempt() {
        when(requestOwnerIdentityResolver.resolve(httpRequest)).thenReturn(RequestOwnerIdentity.adminScope());
        when(requestOwnerIdentityResolver.isAdminAuthenticated(httpRequest)).thenReturn(true);
        var attempt = new top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadAttempt(
                java.util.UUID.randomUUID(), "novel", "123");
        when(novelDownloadService.submit(isNull(), any(), isNull())).thenReturn(attempt);
        var response = controller().downloadNovel(requestWithAdminOptions(), httpRequest);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(((top.sywyar.pixivdownload.novel.response.NovelDownloadResponse) response.getBody()).getTaskId())
                .isEqualTo(attempt.attemptId());
    }

    @BeforeEach
    void allowAuthoritativePixivFetch() {
        lenient().when(pixivAjaxClient.get(any(), nullable(String.class))).thenReturn("""
                {"error":false,"body":{"title":"server title","content":"server content",
                 "userId":"42","userName":"server author"}}
                """);
        lenient().when(httpRequest.getHeader(AcquisitionCredentialResolver.HEADER_NAME))
                .thenReturn(null);
    }

    @Test
    @DisplayName("上游返回非法 JSON 时返回网关错误且不提交下载")
    void malformedUpstreamResponseDoesNotSubmitDownload() {
        when(requestOwnerIdentityResolver.resolve(httpRequest)).thenReturn(RequestOwnerIdentity.adminScope());
        when(requestOwnerIdentityResolver.isAdminAuthenticated(httpRequest)).thenReturn(true);
        when(pixivAjaxClient.get(any(), nullable(String.class))).thenReturn("<html>unavailable</html>");
        when(messages.get("pixiv.proxy.novel.response.invalid")).thenReturn("Invalid upstream response.");
        var response = controller().downloadNovel(requestWithAdminOptions(), httpRequest);
        assertThat(response.getStatusCode().value()).isEqualTo(502);
        assertThat(((top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse) response.getBody()).code())
                .isEqualTo("pixiv.proxy.novel.response.invalid");
        verifyNoInteractions(novelDownloadService);
    }

    @Test
    @DisplayName("非管理员请求移除管理员专属选项")
    void nonAdminDropsPrivilegedOptions() {
        when(requestOwnerIdentityResolver.resolve(httpRequest))
                .thenReturn(RequestOwnerIdentity.owner(" visitor-1 "));
        NovelDownloadCommand request = requestWithAdminOptions();

        var response = controller().downloadNovel(request, httpRequest);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(request.getOther().getCollectionId()).isNull();
        assertThat(request.getOther().isAutoTranslate()).isFalse();
        verifyDownload(null, null, false);
    }



    @Test
    @DisplayName("管理员保留收藏与自动翻译选项")
    void adminKeepsRequestedOptions() {
        when(requestOwnerIdentityResolver.resolve(httpRequest)).thenReturn(RequestOwnerIdentity.adminScope());
        when(requestOwnerIdentityResolver.isAdminAuthenticated(httpRequest)).thenReturn(true);
        NovelDownloadCommand request = requestWithAdminOptions();

        controller().downloadNovel(request, httpRequest);

        assertThat(request.getOther().getCollectionId()).isEqualTo(7L);
        assertThat(request.getOther().isAutoTranslate()).isTrue();
        verifyDownload(null, 7L, true);
    }

    @Test
    @DisplayName("只有真实管理员会话可用管理员选项")
    void soloAdminScopeKeepsLegacyRequestWhileCheckingAuthentication() {
        when(requestOwnerIdentityResolver.resolve(httpRequest)).thenReturn(RequestOwnerIdentity.adminScope());
        when(requestOwnerIdentityResolver.isAdminAuthenticated(httpRequest)).thenReturn(false);
        NovelDownloadCommand request = requestWithAdminOptions();

        controller().downloadNovel(request, httpRequest);

        assertThat(request.getOther().getCollectionId()).isNull();
        assertThat(request.getOther().isAutoTranslate()).isFalse();
        verify(requestOwnerIdentityResolver).isAdminAuthenticated(httpRequest);
        verifyDownload(null, null, false);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"Selected user", "../escape"})
    @DisplayName("客户端伪造元数据被忽略，来源用户名快照与作品作者分开保留")
    void forgedNovelDataIsIgnored(String username) throws Exception {
        NovelDownloadCommand command = objectMapper.readValue("""
                {"novelId":123,"title":"forged title","content":"forged content",
                 "other":{"authorName":"forged author","username":"%s","acquisitionMode":"user","format":"txt"}}
                """.formatted(username), NovelDownloadCommand.class);

        var response = controller().downloadNovel(command, httpRequest);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(novelDownloadService).submit(isNull(), argThat(request ->
                "server title".equals(request.getTitle())
                        && "server content".equals(request.getContent())
                        && "server author".equals(request.getOther().getAuthorName())
                        && username.equals(request.getOther().getUsername())
                        && "user".equals(request.getOther().getAcquisitionMode())
                        && request.getOther().getRawMetaJson().contains("server title")), isNull());
    }

    @Test
    @DisplayName("solo 模式以绑定作品的一次性票据消费浏览器取得的小说数据")
    void soloConsumesBrowserFetchTicketWithoutRefetchingPixiv() throws Exception {
        when(requestOwnerIdentityResolver.resolve(httpRequest)).thenReturn(RequestOwnerIdentity.adminScope());
        when(httpRequest.getRemoteAddr()).thenReturn("127.0.0.1");
        when(httpRequest.getHeader("Host")).thenReturn("localhost:6999");
        String token = "a".repeat(43);
        PixivNovelMetadata metadata = PixivNovelMetadata.parse(123L, objectMapper.readTree("""
                {"id":"123","title":"restricted title","content":"restricted content",
                 "userId":"42","userName":"author"}
                """));
        when(browserFetchTicketStore.consumeFetchTicket(
                token, 123L, RequestOwnerIdentity.adminScope(), null, true))
                .thenReturn(java.util.Optional.of(new NovelBrowserFetchTicketStore.ImportedNovel(
                        metadata, "{\"id\":\"123\"}",
                        NovelBrowserFetchTicketStore.FetchOrigin.LOCAL_BROWSER_IMPORT)));
        NovelDownloadCommand command = requestWithAdminOptions();
        command.setFetchToken(token);

        var response = controller().downloadNovel(command, httpRequest);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(novelDownloadService).submit(isNull(), argThat(request ->
                "restricted title".equals(request.getTitle())
                        && "restricted content".equals(request.getContent())
                        && request.getCookie() == null), isNull());
        verifyNoInteractions(pixivAjaxClient);
    }

    @Test
    @DisplayName("Web 下载复用绑定当前 owner 与凭据的预览票据")
    void webDownloadConsumesBoundPreviewTicketWithoutRefetchingNovel() throws Exception {
        RequestOwnerIdentity owner = RequestOwnerIdentity.owner("visitor-1");
        when(requestOwnerIdentityResolver.resolve(httpRequest)).thenReturn(owner);
        when(httpRequest.getHeader(AcquisitionCredentialResolver.HEADER_NAME))
                .thenReturn("preview-cookie");
        String token = "p".repeat(43);
        PixivNovelMetadata metadata = PixivNovelMetadata.parse(123L, objectMapper.readTree("""
                {"id":"123","title":"preview title","content":"preview content",
                 "userId":"42","userName":"author"}
                """));
        when(browserFetchTicketStore.consumeFetchTicket(
                token, 123L, owner, "preview-cookie", false))
                .thenReturn(java.util.Optional.of(new NovelBrowserFetchTicketStore.ImportedNovel(
                        metadata, "{\"id\":\"123\"}",
                        NovelBrowserFetchTicketStore.FetchOrigin.WEB_PREVIEW)));
        NovelDownloadCommand command = requestWithAdminOptions();
        command.setFetchToken(token);

        var response = controller().downloadNovel(command, httpRequest);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(novelDownloadService).submit(isNull(), argThat(request ->
                "preview title".equals(request.getTitle())
                        && "preview content".equals(request.getContent())
                        && "preview-cookie".equals(request.getCookie())), isNull());
        verifyNoInteractions(pixivAjaxClient);
    }


    @Test
    @DisplayName("远程请求不能消费本机浏览器导入票据")
    void remoteRequestRejectsBrowserFetchTicket() {
        when(httpRequest.getRemoteAddr()).thenReturn("192.0.2.10");
        when(httpRequest.getHeader("Host")).thenReturn("downloads.example");
        NovelDownloadCommand command = requestWithAdminOptions();
        command.setFetchToken("a".repeat(43));

        var response = controller().downloadNovel(command, httpRequest);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        verifyNoInteractions(pixivAjaxClient, novelDownloadService);
    }

    private NovelDownloadController controller() {
        return new NovelDownloadController(
                novelDownloadService,
                novelAutoTranslateService,
                novelDatabase,
                novelGalleryService,
                novelMergeService,
                novelTranslationService,
                requestOwnerIdentityResolver,
                objectMapper,
                pixivAjaxClient,
                messages, (ns, locale, key) -> java.util.Optional.of(key),
                browserFetchTicketStore);
    }

    private static NovelDownloadCommand requestWithAdminOptions() {
        NovelDownloadCommand request = new NovelDownloadCommand();
        request.setNovelId(123L);
        NovelDownloadCommand.Other other = new NovelDownloadCommand.Other();
        other.setCollectionId(7L);
        other.setAutoTranslate(true);
        request.setOther(other);
        return request;
    }

    private void verifyDownload(String ownerUuid, Long collectionId, boolean autoTranslate) {
        verify(novelDownloadService).submit(isNull(), argThat(request -> matchesDownload(
                request, collectionId, autoTranslate)), eq(ownerUuid));
    }

    private static boolean matchesDownload(
            NovelDownloadRequest request, Long collectionId, boolean autoTranslate) {
        return "server title".equals(request.getTitle())
                && "server content".equals(request.getContent())
                && java.util.Objects.equals(collectionId, request.getOther().getCollectionId())
                && request.getOther().isAutoTranslate() == autoTranslate;
    }
}
