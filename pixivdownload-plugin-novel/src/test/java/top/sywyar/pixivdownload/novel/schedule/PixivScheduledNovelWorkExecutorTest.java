package top.sywyar.pixivdownload.novel.schedule;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import top.sywyar.pixivdownload.config.OutboundProxyOverride;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxClient;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxException;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxFailure;
import top.sywyar.pixivdownload.novel.NovelPluginConfiguration;
import top.sywyar.pixivdownload.novel.download.NovelDownloadService;
import top.sywyar.pixivdownload.novel.download.NovelDownloadExecutionLane;
import top.sywyar.pixivdownload.novel.download.NovelDownloader;
import top.sywyar.pixivdownload.novel.export.NovelMergeService;
import top.sywyar.pixivdownload.novel.request.NovelDownloadRequest;
import top.sywyar.pixivdownload.novel.translation.NovelAutoTranslateService;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialHandle;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledCancellation;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledFailure;
import top.sywyar.pixivdownload.plugin.api.schedule.network.ScheduledNetworkRoute;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskDefinition;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskPresentation;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWork;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkContext;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkNotificationPresentation;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkPresentation;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkResult;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkRunContext;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkRunStatistics;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.service.WorkMetadataCapture;
import top.sywyar.pixivdownload.core.work.service.WorkQueryService;

import java.io.IOException;
import java.net.URI;
import top.sywyar.pixivdownload.novel.download.NovelDownloadStatus;
import top.sywyar.pixivdownload.core.work.WorkActionResult;

import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("Pixiv 小说计划作品执行器")
class PixivScheduledNovelWorkExecutorTest {

    private final ObjectMapper objectMapper = JsonMapper.builderWithJackson2Defaults().build();

    @Mock private top.sywyar.pixivdownload.core.work.service.WorkAssetService workAssets;
    @Mock
    private PixivAjaxClient pixivAjaxProxyClient;
    @Mock
    private WorkQueryService workQueryService;
    @Mock
    private WorkMetadataCapture workMetaCaptureService;
    @Mock
    private NovelDownloader novelDownloader;
    @Mock
    private NovelMergeService novelMergeService;
    @Mock
    private NovelAutoTranslateService novelAutoTranslateService;

    private ThreadPoolTaskExecutor laneTaskExecutor;
    private NovelDownloadExecutionLane downloadExecutionLane;

    @BeforeEach
    void startDownloadExecutionLane() {
        laneTaskExecutor = new ThreadPoolTaskExecutor();
        laneTaskExecutor.setCorePoolSize(1);
        laneTaskExecutor.setMaxPoolSize(1);
        laneTaskExecutor.setThreadNamePrefix("scheduled-novel-test-");
        laneTaskExecutor.initialize();
        downloadExecutionLane = new NovelDownloadExecutionLane(laneTaskExecutor, 1);
    }

    @AfterEach
    void clearRouteOverride() {
        OutboundProxyOverride.clear();
        laneTaskExecutor.shutdown();
    }

    @Test
    @DisplayName("生产工厂声明小说作品类型并沿用真实下载并发上限")
    void productionFactoryUsesDownloadLaneCapacity() {
        PixivScheduledNovelWorkExecutor executor = new NovelPluginConfiguration()
                .pixivScheduledNovelWorkExecutor(
                        objectMapper,
                        pixivAjaxProxyClient,
                        workQueryService,
                        workMetaCaptureService,
                        novelDownloader,
                        novelMergeService,
                        novelAutoTranslateService,
                        new NovelDownloadExecutionLane(new SyncTaskExecutor(), 3), workAssets);

        assertThat(executor.workType()).isEqualTo("novel");
        assertThat(executor.maxConcurrency()).isEqualTo(3);
    }

    @Test
    @DisplayName("严格拒绝非 ID-only、非 canonical 或身份不一致的作品载荷")
    void rejectsUnsupportedWorkPayloads() {
        List<ScheduledWork> invalid = List.of(
                work("123", "{\"workId\":123}"),
                work("123", "{\"workId\":\"123\",\"title\":\"x\"}"),
                work("123", "{\"workId\":\"0123\"}"),
                work("0123", "{\"workId\":\"0123\"}"),
                work("123", "{\"workId\":\"124\"}"),
                new ScheduledWork(
                        new ScheduledWorkKey("novel", "123"),
                        "other.schema",
                        1,
                        "{\"workId\":\"123\"}",
                        ScheduledWorkPresentation.empty(),
                        List.of()));
        ScheduledWorkContext unusedContext = org.mockito.Mockito.mock(ScheduledWorkContext.class);

        for (ScheduledWork candidate : invalid) {
            ScheduledExecutionException failure = catchThrowableOfType(
                    () -> executor().execute(candidate, unusedContext),
                    ScheduledExecutionException.class);
            assertThat(failure).isNotNull();
            assertThat(failure.category()).isEqualTo(ScheduledFailure.Category.PAYLOAD_UNSUPPORTED);
        }
        verifyNoInteractions(pixivAjaxProxyClient, novelDownloader);
    }

    @Test
    @DisplayName("本地去重按 redownloadDeleted 在全部记录与活动记录之间切换且不读取凭证")
    void localDeduplicationHonorsRedownloadDeleted() throws Exception {
        char[] firstSecret = "first-cookie".toCharArray();
        ContextFixture normal = context(definition(false, false), ScheduledNetworkRoute.direct(), firstSecret);
        when(workQueryService.hasWork(WorkType.NOVEL, 123L)).thenReturn(true);

        ScheduledWorkResult normalResult = executor().execute(work("123"), normal.context());

        assertThat(normalResult.outcome()).isEqualTo(ScheduledWorkResult.Outcome.ALREADY_COMPLETED);
        assertThat(normalResult.liveStatusAvailable()).isFalse();
        verify(workQueryService).hasWork(WorkType.NOVEL, 123L);
        verify(normal.credential(), never()).copySecret();

        reset(workQueryService);
        char[] redownloadSecret = "second-cookie".toCharArray();
        ContextFixture redownload = context(definition(true, false), ScheduledNetworkRoute.direct(), redownloadSecret);
        when(workQueryService.hasActiveWork(WorkType.NOVEL, 123L)).thenReturn(true);
        when(workAssets.hasCompleteFiles(WorkType.NOVEL, 123L)).thenReturn(true);

        ScheduledWorkResult redownloadResult = executor().execute(work("123"), redownload.context());

        assertThat(redownloadResult.outcome()).isEqualTo(ScheduledWorkResult.Outcome.ALREADY_COMPLETED);
        assertThat(redownloadResult.liveStatusAvailable()).isFalse();

        verify(workQueryService, never()).hasWork(WorkType.NOVEL, 123L);
        verify(redownload.credential(), never()).copySecret();
        verifyNoInteractions(pixivAjaxProxyClient, novelDownloader);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.NullSource
    @ValueSource(strings = {"user", "series", "quick", "single-import"})
    @DisplayName("珍藏集小说执行保留显式来源和来源用户名，旧计划仍使用默认模板")
    void collectionMixedDefinitionExecutesNovelWork(String mode) throws Exception {
        when(pixivAjaxProxyClient.get(any(URI.class), isNull()))
                .thenReturn(minimalNovelResponse());
        when(novelDownloader.downloadBlocking(any(), isNull())).thenReturn(true);
        ScheduledTaskDefinition collectionTask = task(
                "single-import".equals(mode) ? "explicit-list" : "collection",
                """
                        {"kind":"mixed","source":{"collectionId":"42","username":"source reader","acquisitionMode":%s},"filters":{},
                         "download":{"redownloadDeleted":false}}
                        """.formatted(mode == null ? "null" : "\"" + mode + "\""));

        ScheduledWorkResult result = executor().execute(
                work("123"),
                context(collectionTask, ScheduledNetworkRoute.direct(), null).context());

        assertThat(result.outcome()).isEqualTo(ScheduledWorkResult.Outcome.COMPLETED);
        var captured = ArgumentCaptor.forClass(NovelDownloadRequest.class);
        verify(novelDownloader).downloadBlocking(captured.capture(), isNull());
        assertThat(captured.getValue().getOther().directoryMode()).isEqualTo(mode);
        assertThat(captured.getValue().getOther().getUsername()).isEqualTo("source reader");
    }

    @Test
    @DisplayName("小说计划下载缺库时透传不可用且不提交后置工作")
    void downloadUnavailableDoesNotBecomeRetryableNetworkFailure() throws Exception {
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenReturn(minimalNovelResponse());
        when(novelDownloader.downloadBlocking(any(), isNull()))
                .thenThrow(new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> executor().execute(work("123"),
                context(definition(false, false), ScheduledNetworkRoute.direct(), null).context()))
                .isInstanceOf(top.sywyar.pixivdownload.core.database.DatabaseUnavailableException.class);
        verifyNoInteractions(workMetaCaptureService, novelAutoTranslateService);
    }

    @Test
    @DisplayName("小说计划元数据写入缺库时不返回完成结果")
    void metadataUnavailableDoesNotCompleteScheduledWork() throws Exception {
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenReturn(minimalNovelResponse());
        when(novelDownloader.downloadBlocking(any(), isNull())).thenReturn(true);
        org.mockito.Mockito.doThrow(new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException())
                .when(workMetaCaptureService).capture(eq(WorkType.NOVEL), eq(123L), any(), eq("schedule"));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> executor().execute(work("123"),
                context(definition(false, false), ScheduledNetworkRoute.direct(), null).context()))
                .isInstanceOf(top.sywyar.pixivdownload.core.database.DatabaseUnavailableException.class);
        verifyNoInteractions(novelAutoTranslateService);
    }

    @Test
    @DisplayName("代理路由覆盖详情系列和阻塞下载并完整映射请求后捕获 sidecar")
    void mapsCompleteRequestInsideProxyRouteAndCapturesSidecar() throws Exception {
        char[] secret = "PHPSESSID=test".toCharArray();
        ContextFixture fixture = context(
                completeDefinition(),
                ScheduledNetworkRoute.proxy("proxy.local", 7890, null),
                secret);
        var translationJob = java.util.UUID.randomUUID();
        when(novelAutoTranslateService.submitTracked(123L, 42L, "english", 35, true, "html"))
                .thenReturn(translationJob);
        AtomicInteger fetches = new AtomicInteger();
        when(pixivAjaxProxyClient.get(any(URI.class), eq("PHPSESSID=test")))
                .thenAnswer(invocation -> {
                    assertThat(OutboundProxyOverride.isActive()).isTrue();
                    assertThat(OutboundProxyOverride.current()).isNotNull();
                    assertThat(OutboundProxyOverride.current().getHostName()).isEqualTo("proxy.local");
                    assertThat(OutboundProxyOverride.current().getPort()).isEqualTo(7890);
                    URI uri = invocation.getArgument(0);
                    if (fetches.getAndIncrement() == 0) {
                        assertThat(uri.toString()).isEqualTo("https://www.pixiv.net/ajax/novel/123?lang=zh");
                        return completeNovelResponse();
                    }
                    assertThat(uri.toString()).isEqualTo("https://www.pixiv.net/ajax/novel/series/42?lang=zh");
                    return completeSeriesResponse();
                });
        when(novelDownloader.downloadBlocking(any(), isNull())).thenAnswer(invocation -> {
            assertThat(OutboundProxyOverride.isActive()).isTrue();
            assertThat(OutboundProxyOverride.current().getHostName()).isEqualTo("proxy.local");
            return true;
        });

        var downloadStatus = new NovelDownloadStatus(123L, "title", "epub", null);
        downloadStatus.setBookmarkResult(WorkActionResult.failed("private account detail"));
        downloadStatus.setCollectionResult(WorkActionResult.exists("private collection title"));
        when(novelDownloader.getScheduleStatus(123L, "7")).thenReturn(downloadStatus);

        ScheduledWorkResult result = executor().execute(work("123"), fixture.context());

        assertThat(result.outcome()).isEqualTo(ScheduledWorkResult.Outcome.COMPLETED);
        assertThat(result.resultCode()).isEqualTo("work.completed");
        assertThat(result.attributes()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "title", "标题",
                "xRestrict", "1",
                "ai", "true",
                "bookmarkStatus", "failed", "collectionStatus", "exists", "downloadedCount", "1",
                "translationJobId", translationJob.toString(), "mergeSeriesId", "42"));
        assertThat(result.liveStatusAvailable()).isTrue();
        assertThat(fetches).hasValue(2);
        assertThat(OutboundProxyOverride.isActive()).isFalse();
        assertThat(OutboundProxyOverride.current()).isNull();
        assertThat(secret).containsOnly('\0');

        ArgumentCaptor<NovelDownloadRequest> requestCaptor = ArgumentCaptor.forClass(NovelDownloadRequest.class);
        verify(novelDownloader).downloadBlocking(requestCaptor.capture(), isNull());
        NovelDownloadRequest request = requestCaptor.getValue();
        assertThat(request.getNovelId()).isEqualTo(123L);
        assertThat(request.getTitle()).isEqualTo("标题");
        assertThat(request.getCookie()).isEqualTo("PHPSESSID=test");
        assertThat(request.getContent()).isEqualTo("正文[newpage]第二页");
        NovelDownloadRequest.Other other = request.getOther();
        assertThat(other.getAuthorId()).isEqualTo(9L);
        assertThat(other.getAuthorName()).isEqualTo("作者");
        assertThat(other.getXRestrict()).isEqualTo(1);
        assertThat(other.isAi()).isTrue();
        assertThat(other.isOriginal()).isTrue();
        assertThat(other.getLanguage()).isEqualTo("ja");
        assertThat(other.getWordCount()).isEqualTo(1234);
        assertThat(other.getTextLength()).isEqualTo(5678);
        assertThat(other.getReadingTimeSeconds()).isEqualTo(90);
        assertThat(other.getPageCount()).isEqualTo(2);
        assertThat(other.getDescription()).isEqualTo("<a href=\"/users/9\">简介</a>");
        assertThat(other.getTags()).singleElement().satisfies(tag -> {
            assertThat(tag.name()).isEqualTo("Orig");
            assertThat(tag.translatedName()).isEqualTo("Translated");
        });
        assertThat(other.getSeriesId()).isEqualTo(42L);
        assertThat(other.getSeriesOrder()).isEqualTo(7L);
        assertThat(other.getSeriesTitle()).isEqualTo("系列标题");
        assertThat(other.getUploadTimestamp()).isEqualTo(1_700_000_000_000L);
        assertThat(other.getCoverUrl()).isEqualTo("https://i.pximg.net/c/600x600/novel-cover-master/x.jpg");
        assertThat(other.getEmbeddedImages())
                .containsExactly(Map.entry("img", "https://i.pximg.net/img-original/img.jpg"));
        assertThat(other.getFileNameTemplate()).isEqualTo("{title}");
        assertThat(other.isBookmark()).isTrue();
        assertThat(other.getCollectionId()).isEqualTo(88L);
        assertThat(other.getFormat()).isEqualTo("epub");
        assertThat(other.isAutoTranslate()).isFalse();
        assertThat(other.getAutoTranslateLanguage()).isNull();
        assertThat(other.getAutoTranslateSegmentSize()).isNull();
        assertThat(other.isAutoTranslateMerge()).isFalse();
        assertThat(other.getAutoTranslateMergeFormat()).isNull();
        assertThat(other.getSeriesDescription()).isEqualTo("系列简介");
        assertThat(other.getSeriesCoverUrl()).isEqualTo("https://i.pximg.net/series-cover.jpg");
        assertThat(other.getSeriesTags()).singleElement().satisfies(tag -> {
            assertThat(tag.name()).isEqualTo("SeriesTag");
            assertThat(tag.translatedName()).isEqualTo("Series translated");
        });

        ArgumentCaptor<String> sidecarBody = ArgumentCaptor.forClass(String.class);
        verify(workMetaCaptureService).capture(
                eq(WorkType.NOVEL), eq(123L), sidecarBody.capture(), eq("schedule"));
        verify(novelAutoTranslateService).submitTracked(
                123L, 42L, "english", 35, true, "html");
        assertThat(objectMapper.readTree(sidecarBody.getValue()))
                .isEqualTo(objectMapper.readTree(completeNovelResponse()).path("body"));
    }

    @Test
    @DisplayName("小说执行器贡献自有命名空间和作品直链且非法身份降级为空")
    void contributesNotificationPresentation() {
        var presentation = executor().notificationPresentation(work("42"));

        assertThat(presentation.displayNamespace()).isEqualTo("novel");
        assertThat(presentation.displayNameKey()).isEqualTo("batch.user.kind-novel");
        assertThat(presentation.referenceUrl())
                .isEqualTo("https://www.pixiv.net/novel/show.php?id=42");
        assertThat(executor().notificationPresentation(work("invalid")))
                .isEqualTo(ScheduledWorkNotificationPresentation.empty());
    }

    @Test
    @DisplayName("本轮自动翻译提交失败时不开放上一轮实时状态")
    void failedAutoTranslateSubmissionDoesNotOptIntoStaleStatus() throws Exception {
        when(pixivAjaxProxyClient.get(any(URI.class), isNull()))
                .thenAnswer(invocation -> invocation.<URI>getArgument(0).toString().contains("/series/")
                        ? completeSeriesResponse()
                        : completeNovelResponse());
        when(novelDownloader.downloadBlocking(any(), isNull())).thenReturn(true);
        org.mockito.Mockito.doThrow(new IllegalStateException("private submission failure"))
                .when(novelAutoTranslateService).submitTracked(123L, 42L, "english", 35, true, "html");
        when(novelAutoTranslateService.getStatus(123L)).thenReturn(
                new NovelAutoTranslateService.StatusView(
                        "DONE", 99L, 0, "en", true, false, "old run"));

        ScheduledWorkResult result = executor().execute(
                work("123"),
                context(completeDefinition(), ScheduledNetworkRoute.direct(), null).context());

        assertThat(result.outcome()).isEqualTo(ScheduledWorkResult.Outcome.COMPLETED);
        assertThat(result.liveStatusAvailable()).isFalse();
        assertThat(executor().status(new ScheduledWorkKey("novel", "123")))
                .containsEntry("phase", "DONE");
    }

    @Test
    @DisplayName("显式直连覆盖全局路由语义并允许匿名凭证且结束后清理")
    void directRouteAllowsAnonymousCredentialAndCleansUp() throws Exception {
        ContextFixture fixture = context(definition(false, false), ScheduledNetworkRoute.direct(), null);
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenAnswer(invocation -> {
            assertThat(OutboundProxyOverride.isActive()).isTrue();
            assertThat(OutboundProxyOverride.current()).isNull();
            return minimalNovelResponse();
        });
        when(novelDownloader.downloadBlocking(any(), isNull())).thenAnswer(invocation -> {
            assertThat(OutboundProxyOverride.isActive()).isTrue();
            assertThat(OutboundProxyOverride.current()).isNull();
            NovelDownloadRequest request = invocation.getArgument(0);
            assertThat(request.getCookie()).isNull();
            assertThat(request.getOther().isAutoTranslate()).isFalse();
            assertThat(request.getOther().getAutoTranslateLanguage()).isNull();
            assertThat(request.getOther().getAutoTranslateSegmentSize()).isNull();
            assertThat(request.getOther().isAutoTranslateMerge()).isFalse();
            assertThat(request.getOther().getAutoTranslateMergeFormat()).isNull();
            return true;
        });

        ScheduledWorkResult result = executor().execute(work("123"), fixture.context());

        assertThat(result.outcome()).isEqualTo(ScheduledWorkResult.Outcome.COMPLETED);
        assertThat(result.liveStatusAvailable()).isFalse();
        assertThat(OutboundProxyOverride.isActive()).isFalse();
        verify(fixture.credential(), never()).copySecret();
    }

    @Test
    @DisplayName("复用下载通道线程时代理与直连作用域互不串用")
    void reusedLaneWorkerDoesNotLeakProxyOrDirectRoute() throws Exception {
        AtomicInteger fetches = new AtomicInteger();
        AtomicReference<Thread> workerThread = new AtomicReference<>();
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenAnswer(invocation -> {
            Thread currentThread = Thread.currentThread();
            if (!workerThread.compareAndSet(null, currentThread)) {
                assertThat(currentThread).isSameAs(workerThread.get());
            }
            assertThat(OutboundProxyOverride.isActive()).isTrue();
            if (fetches.getAndIncrement() == 0) {
                assertThat(OutboundProxyOverride.current().getHostName()).isEqualTo("proxy.local");
                assertThat(OutboundProxyOverride.current().getPort()).isEqualTo(7890);
            } else {
                assertThat(OutboundProxyOverride.current()).isNull();
            }
            return minimalNovelResponse();
        });
        when(novelDownloader.downloadBlocking(any(), isNull())).thenReturn(true);
        PixivScheduledNovelWorkExecutor executor = executor();

        executor.execute(
                work("123"),
                context(
                        definition(false, false),
                        ScheduledNetworkRoute.proxy("proxy.local", 7890, null),
                        null).context());
        assertThat(workerRouteOverrideActive()).isFalse();

        executor.execute(
                work("124"),
                context(definition(false, false), ScheduledNetworkRoute.direct(), null).context());
        assertThat(workerRouteOverrideActive()).isFalse();
        assertThat(fetches).hasValue(2);
        assertThat(OutboundProxyOverride.isActive()).isFalse();
    }

    @Test
    @DisplayName("筛选在系列抓取和下载前执行且命中时返回跳过")
    void filtersBeforeSeriesAndDownload() throws Exception {
        ContextFixture fixture = context(
                """
                        {"kind":"novel","source":{},"filters":{"content":"safe"},"download":{}}
                        """,
                ScheduledNetworkRoute.direct(),
                null);
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenReturn(completeNovelResponse());

        ScheduledWorkResult result = executor().execute(work("123"), fixture.context());

        assertThat(result.outcome()).isEqualTo(ScheduledWorkResult.Outcome.SKIPPED);
        assertThat(result.resultCode()).isEqualTo("pixiv.novel.filtered");
        assertThat(result.attributes()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "title", "标题",
                "xRestrict", "1",
                "ai", "true"));
        assertThat(result.liveStatusAvailable()).isFalse();
        verify(pixivAjaxProxyClient, times(1)).get(any(URI.class), isNull());
        verifyNoInteractions(novelDownloader, workMetaCaptureService);
    }

    @Test
    @DisplayName("同一任务的系列富信息含空结果只抓一次且轮末清理缓存")
    void cachesSeriesMetadataWithinRunAndClearsAtFinish() throws Exception {
        AtomicInteger seriesFetches = new AtomicInteger();
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenAnswer(invocation -> {
            URI uri = invocation.getArgument(0);
            if (uri.getPath().contains("/series/")) {
                seriesFetches.incrementAndGet();
                return "{\"error\":true,\"message\":\"temporary restriction\"}";
            }
            return completeNovelResponse();
        });
        when(novelDownloader.downloadBlocking(any(), isNull())).thenReturn(true);
        ScheduledTaskDefinition sharedTask = task(definition(false, false));
        ContextFixture first = context(sharedTask, ScheduledNetworkRoute.direct(), null);
        ContextFixture second = context(sharedTask, ScheduledNetworkRoute.direct(), null);
        PixivScheduledNovelWorkExecutor executor = executor();

        executor.execute(work("123"), first.context());
        executor.execute(work("124"), second.context());

        assertThat(seriesFetches).hasValue(1);

        ScheduledWorkRunContext finish = runContext(2L, sharedTask);
        executor.finishRun(finish);
        ContextFixture nextRun = context(definition(false, false), ScheduledNetworkRoute.direct(), null);
        executor.execute(work("125"), nextRun.context());

        assertThat(seriesFetches).hasValue(2);
    }

    @Test
    @DisplayName("异常结束未调用轮末时新任务定义身份会丢弃上一轮系列缓存")
    void freshDefinitionIdentityReplacesAbandonedRunCache() throws Exception {
        AtomicInteger seriesFetches = new AtomicInteger();
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenAnswer(invocation -> {
            URI uri = invocation.getArgument(0);
            if (uri.getPath().contains("/series/")) {
                seriesFetches.incrementAndGet();
                return completeSeriesResponse();
            }
            return completeNovelResponse();
        });
        when(novelDownloader.downloadBlocking(any(), isNull())).thenReturn(true);
        PixivScheduledNovelWorkExecutor executor = executor();

        executor.execute(
                work("123"),
                context(task(definition(false, false)), ScheduledNetworkRoute.direct(), null).context());
        executor.execute(
                work("124"),
                context(task(definition(false, false)), ScheduledNetworkRoute.direct(), null).context());

        assertThat(seriesFetches).hasValue(2);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("结束一轮后重新抓取系列信息且保留其它任务的缓存")
    void runCleanupKeepsOtherTaskSeriesCache(boolean abort) throws Exception {
        AtomicInteger seriesFetches = new AtomicInteger();
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenAnswer(invocation -> {
            URI uri = invocation.getArgument(0);
            if (uri.getPath().contains("/series/")) {
                return completeSeriesResponse().replace(
                        "系列简介", "metadata-" + seriesFetches.incrementAndGet());
            }
            return completeNovelResponse();
        });
        when(novelDownloader.downloadBlocking(any(), isNull())).thenReturn(true);
        ScheduledTaskDefinition task = task(definition(false, false));
        ScheduledTaskDefinition otherTask = new ScheduledTaskDefinition(
                8L, task.sourceType(), task.definitionSchema(), task.definitionVersion(),
                task.definitionJson(), task.presentation());
        PixivScheduledNovelWorkExecutor executor = executor();

        executor.execute(
                work("123"), context(task, ScheduledNetworkRoute.direct(), null).context());
        executor.execute(
                work("124"), context(otherTask, ScheduledNetworkRoute.direct(), null).context());
        executor.execute(
                work("125"), context(task, ScheduledNetworkRoute.direct(), null).context());

        if (abort) {
            executor.abortRun(task);
        } else {
            executor.finishRun(runContext(2L, task));
        }
        executor.execute(
                work("126"), context(otherTask, ScheduledNetworkRoute.direct(), null).context());
        executor.execute(
                work("127"), context(task, ScheduledNetworkRoute.direct(), null).context());

        assertThat(seriesFetches).hasValue(3);
        ArgumentCaptor<NovelDownloadRequest> requests = ArgumentCaptor.forClass(NovelDownloadRequest.class);
        verify(novelDownloader, times(5)).downloadBlocking(requests.capture(), isNull());
        assertThat(requests.getAllValues())
                .extracting(request -> request.getOther().getSeriesDescription())
                .containsExactly("metadata-1", "metadata-2", "metadata-1", "metadata-2", "metadata-3");
    }

    @ParameterizedTest
    @MethodSource("executionFailures")
    @DisplayName("执行失败原样抛出并释放本轮缓存、凭据副本和代理作用域")
    void failedWorkReleasesRunResources(Throwable failure) throws Exception {
        AtomicBoolean receivedAuthenticatedResponse = new AtomicBoolean();
        when(pixivAjaxProxyClient.get(any(URI.class), any())).thenAnswer(invocation -> {
            if (invocation.getArgument(1) != null) {
                receivedAuthenticatedResponse.set(true);
            }
            return invocation.<URI>getArgument(0).getPath().contains("/series/")
                    ? completeSeriesResponse() : completeNovelResponse();
        });
        when(novelDownloader.downloadBlocking(any(), isNull())).thenReturn(true);
        ScheduledTaskDefinition task = task(definition(false, false));
        ContextFixture normal = context(task, ScheduledNetworkRoute.direct(), null);
        PixivScheduledNovelWorkExecutor executor = executor();
        executor.execute(work("123"), normal.context());
        char[] secret = "temporary-cookie".toCharArray();
        ContextFixture failing = context(task, ScheduledNetworkRoute.proxy("proxy.local", 7890, null), secret);
        ScheduledCancellation cancellation = mock(ScheduledCancellation.class);
        doAnswer(invocation -> {
            if (receivedAuthenticatedResponse.get()) {
                throw failure;
            }
            return null;
        }).when(cancellation).throwIfCancellationRequested();
        when(failing.context().cancellation()).thenReturn(cancellation);

        assertThatThrownBy(() -> executor.execute(work("124"), failing.context())).isSameAs(failure);

        assertThat(secret).containsOnly('\0');
        assertThat(workerRouteOverrideActive()).isFalse();
        executor.execute(work("125"), normal.context());
        verify(pixivAjaxProxyClient, times(2))
                .get(URI.create("https://www.pixiv.net/ajax/novel/series/42?lang=zh"), null);
        verify(novelDownloader, times(2)).downloadBlocking(any(), isNull());
    }

    private static List<Throwable> executionFailures() {
        return List.of(ScheduledExecutionException.cancelled(),
                new IllegalStateException("execution failed"), new AssertionError("execution failed"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "[]", "{\"kind\":\"illust\"}"})
    @DisplayName("执行与轮末合订以同一失败码拒绝无效定义且不产生副作用")
    void invalidDefinitionIsRejectedBeforeWorkAndMerge(String definition) {
        ScheduledTaskDefinition task = task(definition);
        PixivScheduledNovelWorkExecutor executor = executor();
        ScheduledExecutionException executionFailure = catchThrowableOfType(
                () -> executor.execute(work("123"), context(task, ScheduledNetworkRoute.direct(), null).context()),
                ScheduledExecutionException.class);
        ScheduledExecutionException finishFailure = catchThrowableOfType(
                () -> executor.finishRun(runContext(1L, task)), ScheduledExecutionException.class);

        for (ScheduledExecutionException failure : List.of(executionFailure, finishFailure)) {
            assertThat(failure.category()).isEqualTo(ScheduledFailure.Category.INVALID_DEFINITION);
            assertThat(failure.code()).isEqualTo("pixiv.schedule.definition-invalid");
        }
        verifyNoInteractions(pixivAjaxProxyClient, novelDownloader, novelMergeService, workMetaCaptureService);
    }

    @Test
    @DisplayName("HTTP 不存在与其余客户端服务端错误保持既有失败分类")
    void classifiesNotFoundCredentialAndRetryableFailures() {
        ContextFixture fixture = context(definition(false, false), ScheduledNetworkRoute.direct(), null);

        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenThrow(
                new PixivAjaxException(PixivAjaxFailure.HTTP_STATUS, 404));
        assertFailureCategory(fixture.context(), ScheduledFailure.Category.NOT_FOUND);

        reset(pixivAjaxProxyClient);
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenThrow(
                new PixivAjaxException(PixivAjaxFailure.HTTP_STATUS, 403));
        assertFailureCategory(fixture.context(), ScheduledFailure.Category.NOT_FOUND);

        reset(pixivAjaxProxyClient);
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenThrow(
                new PixivAjaxException(PixivAjaxFailure.HTTP_STATUS, 401));
        assertFailureCategory(fixture.context(), ScheduledFailure.Category.RETRYABLE_NETWORK);

        reset(pixivAjaxProxyClient);
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenThrow(
                new PixivAjaxException(PixivAjaxFailure.HTTP_STATUS, 429));
        assertFailureCategory(fixture.context(), ScheduledFailure.Category.RETRYABLE_NETWORK);

        reset(pixivAjaxProxyClient);
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenThrow(
                new PixivAjaxException(PixivAjaxFailure.HTTP_STATUS, 400));
        assertFailureCategory(fixture.context(), ScheduledFailure.Category.RETRYABLE_NETWORK);

        reset(pixivAjaxProxyClient);
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenThrow(
                new PixivAjaxException(PixivAjaxFailure.HTTP_STATUS, 500));
        assertFailureCategory(fixture.context(), ScheduledFailure.Category.RETRYABLE_NETWORK);

        reset(pixivAjaxProxyClient);
        when(pixivAjaxProxyClient.get(any(URI.class), isNull()))
                .thenThrow(new PixivAjaxException(PixivAjaxFailure.TRANSPORT, 0));
        assertFailureCategory(fixture.context(), ScheduledFailure.Category.RETRYABLE_NETWORK);
        assertThat(OutboundProxyOverride.isActive()).isFalse();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "MISSING_CREDENTIALS,ACCESS_UNAVAILABLE",
            "ACCESS_DENIED,ACCESS_UNAVAILABLE",
            "NETWORK,RETRYABLE_NETWORK"
    })
    void forwardsStorageFailureFromTheScheduledAttempt(
            top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException.Reason reason,
            ScheduledFailure.Category category) {
        var fixture = context(definition(false, false), ScheduledNetworkRoute.direct(), null);
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenReturn(minimalNovelResponse());
        when(novelDownloader.downloadBlocking(any(), isNull())).thenReturn(false);
        var status = mock(top.sywyar.pixivdownload.novel.download.NovelDownloadStatus.class);
        String code = reason.messageKey();
        when(status.getStorageFailure()).thenReturn(new ScheduledFailure(category, code, 0));
        when(novelDownloader.getScheduleStatus(eq(123L), anyString())).thenReturn(status);

        var failure = catchThrowableOfType(() -> executor().execute(work("123"), fixture.context()),
                ScheduledExecutionException.class);
        assertThat(failure.toFailure()).isEqualTo(new ScheduledFailure(category, code, 0));
        verifyNoInteractions(workMetaCaptureService);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "PROVIDER_UNAVAILABLE,false,ACCESS_UNAVAILABLE",
            "NETWORK,true,RETRYABLE_NETWORK"
    })
    void activeNovelStoragePreflightPreservesSafeFailure(
            top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException.Reason reason,
            boolean transientFailure, ScheduledFailure.Category category) {
        var fixture = context(definition(false, false), ScheduledNetworkRoute.direct(), null);
        when(workQueryService.hasActiveWork(WorkType.NOVEL, 123L)).thenReturn(true);
        var storage = new top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException(
                "s3", reason, new java.io.IOException("private bucket and credentials"), transientFailure);
        when(workAssets.hasCompleteFiles(WorkType.NOVEL, 123L)).thenThrow(new java.io.UncheckedIOException(storage));

        var failure = catchThrowableOfType(() -> executor().execute(work("123"), fixture.context()),
                ScheduledExecutionException.class);
        assertThat(failure.toFailure()).isEqualTo(new ScheduledFailure(category, reason.messageKey(), 0));
        assertThat(failure).hasNoCause();
        verifyNoInteractions(pixivAjaxProxyClient, novelDownloader, workMetaCaptureService);
    }

    @Test
    @DisplayName("阻塞下载返回 false 时进入可重试失败且不捕获 sidecar")
    void falseDownloadResultIsRetryableWithoutSidecar() {
        ContextFixture fixture = context(definition(false, false), ScheduledNetworkRoute.direct(), null);
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenReturn(minimalNovelResponse());
        when(novelDownloader.downloadBlocking(any(), isNull())).thenReturn(false);

        assertFailureCategory(fixture.context(), ScheduledFailure.Category.RETRYABLE_NETWORK);

        verifyNoInteractions(workMetaCaptureService);
        assertThat(OutboundProxyOverride.isActive()).isFalse();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,COMPLETED", "true,COMPLETED", "false,ALREADY_COMPLETED", "true,ALREADY_COMPLETED"})
    void manualFinalizerRebuildsSeriesFromDownloadedOrReusedChapters(boolean throwsException, ScheduledWorkResult.Outcome outcome)
            throws Exception {
        var task = task("explicit-list", """
                {"kind":"mixed","source":{"acquisitionMode":"single-import","works":[
                  {"kind":"novel","id":"123","mergeAfterSeriesId":"42"}]},
                 "download":{"novelMerge":true,"novelMergeFormat":"html"}}
                """);
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenReturn(completeNovelResponse(), completeSeriesResponse());
        when(novelDownloader.downloadBlocking(any(), isNull())).thenReturn(true);
        var first = executor();
        var chapter = work("123");
        var downloaded = first.execute(chapter, context(task, ScheduledNetworkRoute.direct(), null).context());
        assertThat(downloaded.attributes()).containsEntry("mergeSeriesId", "42");
        first.abortRun(task);

        var restored = mock(ScheduledWorkRunContext.class);
        when(restored.workType()).thenReturn("novel");
        when(restored.task()).thenReturn(task);
        when(restored.cancellation()).thenReturn(() -> false);
        when(restored.completedPacketWorks()).thenReturn(Map.of(chapter.key(),
                new ScheduledWorkResult(outcome, downloaded.resultCode(), downloaded.attributes())));
        var merge = when(novelMergeService.merge(42L, NovelDownloadService.NovelFormat.HTML));
        if (throwsException) merge = merge.thenThrow(new IOException("write failed"));
        else merge = merge.thenReturn(new NovelMergeService.MergeResult(false, "No chapters", null, 0));
        merge.thenReturn(new NovelMergeService.MergeResult(true, null, "series.html", 1));
        var afterRestart = executor();
        assertThatThrownBy(() -> top.sywyar.pixivdownload.core.download.ManualPacketExecution.call(() -> {
            afterRestart.finishRun(restored);
            return null;
        })).isInstanceOfSatisfying(ScheduledExecutionException.class,
                error -> assertThat(error.code()).isEqualTo("schedule.work.finalizer-failed"));
        verify(restored).reportPacketWorkResult(chapter.key(), "pixiv.novel.series-merge-failed");

        top.sywyar.pixivdownload.core.download.ManualPacketExecution.call(() -> {
            afterRestart.finishRun(restored);
            return null;
        });
        verify(restored).reportPacketWorkResult(chapter.key(), "pixiv.novel.series-merged");
        when(restored.completedPacketWorks()).thenReturn(Map.of(chapter.key(), new ScheduledWorkResult(
                outcome, "pixiv.novel.series-merged", downloaded.attributes())));
        top.sywyar.pixivdownload.core.download.ManualPacketExecution.call(() -> {
            afterRestart.finishRun(restored);
            return null;
        });
        verify(novelMergeService, times(2)).merge(42L, NovelDownloadService.NovelFormat.HTML);
        verify(novelDownloader).downloadBlocking(any(), isNull());
    }

    @Test
    @DisplayName("轮末仅在有新完成作品且开启系列合订时 best-effort 合订一次")
    void finishRunMergesOnceBestEffort() throws Exception {
        ScheduledWorkRunContext completed = runContext(1L);
        when(novelMergeService.merge(42L, NovelDownloadService.NovelFormat.HTML))
                .thenThrow(new IOException("write failed"));

        assertThatCode(() -> executor().finishRun(completed)).doesNotThrowAnyException();

        verify(novelMergeService).merge(42L, NovelDownloadService.NovelFormat.HTML);

        ScheduledWorkRunContext noNewWork = runContext(0L);
        executor().finishRun(noNewWork);
        verify(novelMergeService, times(1)).merge(eq(42L), eq(NovelDownloadService.NovelFormat.HTML));
    }

    @Test
    @DisplayName("轮末不会因非系列来源夹带 seriesId 而误触发合订")
    void finishRunDoesNotMergeForNonSeriesSource() throws Exception {
        ScheduledTaskDefinition searchTask = task("search", definition(false, true));

        executor().finishRun(runContext(1L, searchTask));

        verifyNoInteractions(novelMergeService);
    }

    @Test
    @DisplayName("状态只投影翻译阶段耗时和系列等待数")
    void exposesOnlySafeTranslationStatus() {
        when(novelAutoTranslateService.getStatus(123L)).thenReturn(
                new NovelAutoTranslateService.StatusView(
                        "WAITING_SERIES", 12L, 3, "en", false, false, "sensitive detail"));

        Map<String, String> status = executor().status(new ScheduledWorkKey("novel", "123"));

        assertThat(status).containsExactlyInAnyOrderEntriesOf(Map.of(
                "phase", "WAITING_SERIES",
                "elapsedSeconds", "12",
                "seriesPending", "3"));
        assertThat(status).hasSize(3);

        when(novelAutoTranslateService.getStatus(124L)).thenReturn(null);
        assertThat(executor().status(new ScheduledWorkKey("novel", "124"))).isEmpty();
        assertThat(executor().status(new ScheduledWorkKey("novel", "0124"))).isEmpty();
    }

    private void assertFailureCategory(
            ScheduledWorkContext context,
            ScheduledFailure.Category expectedCategory) {
        ScheduledExecutionException failure = catchThrowableOfType(
                () -> executor().execute(work("123"), context),
                ScheduledExecutionException.class);
        assertThat(failure).isNotNull();
        assertThat(failure.category()).isEqualTo(expectedCategory);
    }

    private PixivScheduledNovelWorkExecutor executor() {
        return new PixivScheduledNovelWorkExecutor(
                objectMapper,
                pixivAjaxProxyClient,
                workQueryService,
                workMetaCaptureService,
                novelDownloader,
                novelMergeService,
                novelAutoTranslateService,
                downloadExecutionLane, workAssets);
    }


    @ParameterizedTest
    @ValueSource(strings = {"42", "99"})
    void explicitNovelUsesItemIdentityAndMergesOnlyItsActualSeries(String requestedSeries) throws Exception {
        var task = task("explicit-list", """
                {"kind":"mixed","source":{"acquisitionMode":"single-import","works":[
                  {"kind":"novel","id":"123","acquisitionMode":"user","username":"reader","mergeAfterSeriesId":"%s"}]},
                 "download":{"novelFormat":"epub","novelAutoTranslate":true,"novelTranslateLanguage":"english",
                    "novelTranslateSegmentSize":35,"novelMerge":true,"novelMergeFormat":"html"}}
                """.formatted(requestedSeries));
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenReturn(completeNovelResponse(), completeSeriesResponse());
        when(novelDownloader.downloadBlocking(any(), isNull())).thenReturn(true);
        var executor = executor();
        executor.execute(work("123"), context(task, ScheduledNetworkRoute.direct(), null).context());
        executor.finishRun(runContext(1, task));
        var captured = ArgumentCaptor.forClass(NovelDownloadRequest.class);
        verify(novelDownloader).downloadBlocking(captured.capture(), isNull());
        var options = captured.getValue().getOther();
        assertThat(options.getFormat()).isEqualTo("epub");
        assertThat(options.directoryMode()).isEqualTo("user");
        assertThat(options.getUsername()).isEqualTo("reader");
        verify(novelAutoTranslateService).submitTracked(123L, 42L, "english", 35, true, "html");
        if (requestedSeries.equals("42")) verify(novelMergeService).merge(42L, NovelDownloadService.NovelFormat.HTML);
        else verifyNoInteractions(novelMergeService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"user-new", "explicit-list"})
    void mergesDiscoveredSeriesOnceAcrossCompletedNovels(String sourceType) throws Exception {
        String source = sourceType.equals("user-new") ? """
                "kind":"novel","source":{"userId":"8","username":"reader"}""" : """
                "kind":"mixed","source":{"acquisitionMode":"single-import",
                  "works":[{"kind":"novel","id":"123"},{"kind":"novel","id":"124"}]}""";
        var task = task(sourceType, """
                {%s,"download":{"novelMerge":true,"skipHistory":false,
                 "novelMergeDiscoveredSeries":true,"novelMergeFormat":"epub"}}
                """.formatted(source));
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenReturn(
                completeNovelResponse(), completeSeriesResponse(), completeNovelResponse());
        when(novelDownloader.downloadBlocking(any(), isNull())).thenReturn(true);
        var executor = executor();
        for (String id : List.of("123", "124")) {
            executor.execute(work(id), context(task, ScheduledNetworkRoute.direct(), null).context());
        }
        executor.finishRun(runContext(2, task));
        verify(novelMergeService).merge(42L, NovelDownloadService.NovelFormat.EPUB);
        verifyNoInteractions(workQueryService, workAssets);
    }

    @org.junit.jupiter.params.provider.CsvSource({"true,false,txt", "false,true,epub"})
    @ParameterizedTest
    void translationMergeUsesItsOwnSettings(boolean original, boolean translated, String format) throws Exception {
        var task = task("series", """
                {"kind":"novel","source":{"seriesId":"42"},"download":{
                  "novelMerge":%s,"novelMergeFormat":"html","novelAutoTranslate":true,
                  "novelTranslateLanguage":"english","novelTranslateSegmentSize":35,
                  "novelTranslateMerge":%s,"novelTranslateMergeFormat":"%s"}}
                """.formatted(original, translated, format));
        when(pixivAjaxProxyClient.get(any(URI.class), isNull())).thenReturn(completeNovelResponse(), completeSeriesResponse());
        when(novelDownloader.downloadBlocking(any(), isNull())).thenReturn(true);
        var executor = executor();
        executor.execute(work("123"), context(task, ScheduledNetworkRoute.direct(), null).context());
        executor.finishRun(runContext(1, task));
        verify(novelAutoTranslateService).submitTracked(123L, 42L, "english", 35, translated, format);
        if (original) verify(novelMergeService).merge(42L, NovelDownloadService.NovelFormat.HTML);
        else verifyNoInteractions(novelMergeService);
    }

    private boolean workerRouteOverrideActive() throws Exception {
        FutureTask<Boolean> probe = new FutureTask<>(OutboundProxyOverride::isActive);
        laneTaskExecutor.execute(probe);
        return probe.get(2, TimeUnit.SECONDS);
    }

    private ContextFixture context(String definitionJson, ScheduledNetworkRoute route, char[] secret) {
        return context(task(definitionJson), route, secret);
    }

    private ContextFixture context(
            ScheduledTaskDefinition task,
            ScheduledNetworkRoute route,
            char[] secret) {
        ScheduledCredentialHandle credential = org.mockito.Mockito.mock(ScheduledCredentialHandle.class);
        if (secret != null) {
            lenient().when(credential.isPresent()).thenReturn(true);
            lenient().when(credential.copySecret()).thenReturn(secret);
        }
        ScheduledWorkContext context = org.mockito.Mockito.mock(ScheduledWorkContext.class);
        when(context.task()).thenReturn(task);
        lenient().when(context.route()).thenReturn(route);
        lenient().when(context.credential()).thenReturn(credential);
        lenient().when(context.cancellation()).thenReturn((ScheduledCancellation) () -> false);
        return new ContextFixture(context, credential);
    }

    private ScheduledWorkRunContext runContext(long completedWorkCount) {
        return runContext(completedWorkCount, completeDefinition());
    }

    private ScheduledWorkRunContext runContext(long completedWorkCount, String definitionJson) {
        return runContext(completedWorkCount, task(definitionJson));
    }

    private ScheduledWorkRunContext runContext(
            long completedWorkCount,
            ScheduledTaskDefinition task) {
        ScheduledWorkRunContext context = org.mockito.Mockito.mock(ScheduledWorkRunContext.class);
        when(context.workType()).thenReturn("novel");
        when(context.statistics()).thenReturn(new ScheduledWorkRunStatistics(
                completedWorkCount, completedWorkCount, 0L, 0L, 0L));
        lenient().when(context.task()).thenReturn(task);
        lenient().when(context.cancellation()).thenReturn(() -> false);
        return context;
    }

    private ScheduledTaskDefinition task(String definitionJson) {
        return task("series", definitionJson);
    }

    private ScheduledTaskDefinition task(String sourceType, String definitionJson) {
        return new ScheduledTaskDefinition(
                7L,
                sourceType,
                PixivScheduledNovelDefinition.SCHEMA,
                PixivScheduledNovelDefinition.VERSION,
                definitionJson,
                ScheduledTaskPresentation.empty());
    }

    private static ScheduledWork work(String id) {
        return work(id, "{\"workId\":\"" + id + "\"}");
    }

    private static ScheduledWork work(String id, String payload) {
        return new ScheduledWork(
                new ScheduledWorkKey("novel", id),
                PixivScheduledNovelWorkExecutor.WORK_PAYLOAD_SCHEMA,
                PixivScheduledNovelWorkExecutor.WORK_PAYLOAD_VERSION,
                payload,
                ScheduledWorkPresentation.empty(),
                List.of());
    }

    private static String definition(boolean redownloadDeleted, boolean merge) {
        return """
                {"kind":"novel","source":{"seriesId":"42"},"filters":{},
                 "download":{"redownloadDeleted":%s,"novelMerge":%s,"novelMergeFormat":"html"}}
                """.formatted(redownloadDeleted, merge);
    }

    private static String completeDefinition() {
        return """
                {
                  "kind":"novel",
                  "source":{"seriesId":"42"},
                  "filters":{
                    "content":"r18",
                    "aiFilter":"only",
                    "tagsExact":[" orig "],
                    "tagsFuzzy":["slat"],
                    "wordsMin":"1000",
                    "wordsMax":2000,
                    "bookmarksMin":10,
                    "bookmarksMax":"100"
                  },
                  "download":{
                    "fileNameTemplate":"{title}",
                    "bookmark":true,
                    "collectionId":"88",
                    "redownloadDeleted":false,
                    "novelFormat":"epub",
                    "novelMerge":true,
                    "novelMergeFormat":"html",
                    "novelAutoTranslate":true,
                    "novelTranslateLanguage":"english",
                    "novelTranslateSegmentSize":"35"
                  }
                }
                """;
    }

    private static String minimalNovelResponse() {
        return """
                {"error":false,"body":{"title":"t","content":"c","userId":"9"}}
                """;
    }

    private static String completeNovelResponse() {
        return """
                {
                  "error":false,
                  "body":{
                    "title":"标题",
                    "xRestrict":1,
                    "aiType":2,
                    "bookmarkCount":99,
                    "userId":"9",
                    "userName":"作者",
                    "description":"<a href=\\\"/users/9\\\">简介</a>",
                    "tags":{"tags":[{"tag":"Orig","translation":{"en":"Translated"}}]},
                    "seriesNavData":{"seriesId":"42","order":7,"title":"系列标题"},
                    "content":"正文[newpage]第二页",
                    "wordCount":1234,
                    "characterCount":5678,
                    "readingTime":"90 sec",
                    "isOriginal":true,
                    "language":"ja",
                    "imageUrls":{"original":"https://i.pximg.net/c/600x600/novel-cover-master/x.jpg"},
                    "uploadTimestamp":1700000000,
                    "textEmbeddedImages":{
                      "img":{"urls":{"original":"https://i.pximg.net/img-original/img.jpg"}},
                      "bad":{"urls":{"original":"https://example.com/not-allowed.jpg"}}
                    }
                  }
                }
                """;
    }

    private static String completeSeriesResponse() {
        return """
                {
                  "error":false,
                  "body":{
                    "caption":"系列简介",
                    "cover":{"urls":{"original":"https://i.pximg.net/series-cover.jpg"}},
                    "tags":{"tags":[
                      {"tag":"SeriesTag","translation":{"en":"Series translated"}}
                    ]}
                  }
                }
                """;
    }

    private record ContextFixture(
            ScheduledWorkContext context,
            ScheduledCredentialHandle credential) {
    }
}
