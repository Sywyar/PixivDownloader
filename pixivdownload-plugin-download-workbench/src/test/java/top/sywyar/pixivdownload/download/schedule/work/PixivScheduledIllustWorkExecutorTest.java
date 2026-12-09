package top.sywyar.pixivdownload.download.schedule.work;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import top.sywyar.pixivdownload.config.DownloadSettings;
import top.sywyar.pixivdownload.config.OutboundProxyOverride;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxException;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxFailure;
import top.sywyar.pixivdownload.core.work.model.WorkTag;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.service.WorkMetadataCapture;
import top.sywyar.pixivdownload.download.ArtworkDownloader;
import top.sywyar.pixivdownload.download.PixivFetchService;
import top.sywyar.pixivdownload.download.request.DownloadRequest;
import top.sywyar.pixivdownload.download.schedule.source.executor.PixivScheduledLocalWorkLookup;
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
import top.sywyar.pixivdownload.download.schedule.persistence.PixivSchedulePersistenceCodec;

import top.sywyar.pixivdownload.download.DownloadStatus;
import top.sywyar.pixivdownload.core.work.WorkActionResult;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("Pixiv 插画计划作品执行器")
class PixivScheduledIllustWorkExecutorTest {

    private final ObjectMapper objectMapper = JsonMapper.builderWithJackson2Defaults().build();

    @Mock
    private PixivFetchService fetchService;
    @Mock
    private ArtworkDownloader artworkDownloader;
    @Mock
    private PixivScheduledLocalWorkLookup localWorkLookup;
    @Mock
    private top.sywyar.pixivdownload.core.artwork.download.ArtworkMetadataBackfill backfill;
    @Mock
    private WorkMetadataCapture workMetadataCapture;

    @AfterEach
    void clearRouteOverride() {
        OutboundProxyOverride.clear();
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
                        new ScheduledWorkKey("illust", "123"),
                        "other.schema",
                        1,
                        "{\"workId\":\"123\"}",
                        ScheduledWorkPresentation.empty(),
                        List.of()));
        ContextFixture fixture = context(task(), ScheduledNetworkRoute.direct());
        PixivScheduledIllustWorkExecutor executor = executor();

        for (ScheduledWork candidate : invalid) {
            ScheduledExecutionException failure = catchThrowableOfType(
                    () -> executor.execute(candidate, fixture.context()),
                    ScheduledExecutionException.class);
            assertThat(failure).isNotNull();
            assertThat(failure.category()).isEqualTo(ScheduledFailure.Category.PAYLOAD_UNSUPPORTED);
            assertThat(failure.code()).isEqualTo("pixiv.illust.payload-invalid");
        }

        assertThat(fixture.credential().lastCopy()).isNull();
        verifyNoInteractions(fetchService, localWorkLookup, artworkDownloader,
                workMetadataCapture);
    }

    @Test
    @DisplayName("插画执行器贡献自有命名空间和作品直链且非法身份降级为空")
    void contributesNotificationPresentation() {
        var presentation = executor().notificationPresentation(work("123"));

        assertThat(presentation.displayNamespace()).isEqualTo("batch");
        assertThat(presentation.displayNameKey()).isEqualTo("batch.user.kind-illust");
        assertThat(presentation.referenceUrl())
                .isEqualTo("https://www.pixiv.net/artworks/123");
        assertThat(executor().notificationPresentation(work("invalid")))
                .isEqualTo(ScheduledWorkNotificationPresentation.empty());
    }

    @ParameterizedTest(name = "redownloadDeleted={0}, verifyFiles={1}")
    @CsvSource({
            "false, false",
            "false, true",
            "true, false",
            "true, true"
    })
    @DisplayName("四种删除重下与文件校验组合均委托统一本地作品判重端口")
    void delegatesAllAlreadyCompletedCombinationsToLocalLookup(
            boolean redownloadDeleted,
            boolean verifyFiles) throws Exception {
        ScheduledTaskDefinition task = task("""
                {"kind":"illust","source":{"seriesId":"42"},"filters":{},
                 "download":{"redownloadDeleted":%s,"verifyFiles":%s}}
                """.formatted(redownloadDeleted, verifyFiles));
        when(localWorkLookup.isAlreadyCompleted(eq(new ScheduledWorkKey("illust", "123")), any()))
                .thenReturn(true);

        ScheduledWorkResult result = executor().execute(
                work("123"), context(task, ScheduledNetworkRoute.direct()).context());

        assertThat(result.outcome()).isEqualTo(ScheduledWorkResult.Outcome.ALREADY_COMPLETED);
        verifyNoInteractions(fetchService, workMetadataCapture);
        verify(localWorkLookup).isAlreadyCompleted(
                eq(new ScheduledWorkKey("illust", "123")),
                org.mockito.ArgumentMatchers.argThat(download ->
                        download.redownloadDeleted() == redownloadDeleted
                                && download.verifyFiles() == verifyFiles));
        verifyNoInteractions(artworkDownloader);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replayPreservesStorageFailureFromHistoryCheck(boolean transientNetwork) throws Exception {
        var task = task("""
                {"kind":"illust","source":{"seriesId":"42"},"download":{"skipHistory":true,"verifyFiles":true}}
                """);
        var reason = transientNetwork ? WorkStorageUnavailableException.Reason.NETWORK
                : WorkStorageUnavailableException.Reason.PROVIDER_UNAVAILABLE;
        var fixture = context(task, ScheduledNetworkRoute.direct());
        when(localWorkLookup.isAlreadyCompleted(eq(work("42").key()), any())).thenThrow(new java.io.UncheckedIOException(
                new WorkStorageUnavailableException("s3", reason, new java.io.IOException("private provider details"), transientNetwork)))
                .thenReturn(true);
        var executor = executor();
        assertThatThrownBy(() -> executor.execute(work("42"), fixture.context()))
                .isInstanceOfSatisfying(ScheduledExecutionException.class, failure -> {
                    assertThat(failure.category()).isEqualTo(transientNetwork
                            ? ScheduledFailure.Category.RETRYABLE_NETWORK : ScheduledFailure.Category.ACCESS_UNAVAILABLE);
                    assertThat(failure.code()).isEqualTo(transientNetwork ? "work.storage.reason.network" : "work.storage.reason.provider-unavailable");
                    if (transientNetwork) assertThat(failure.retryAfterMillis()).isPositive();
                    else assertThat(failure.retryAfterMillis()).isZero();
                    assertThat(failure.getCause()).isNull();
                    assertThat(failure).hasMessageNotContaining("private provider details");
                });
        assertThat(executor.execute(work("42"), context(task, ScheduledNetworkRoute.direct()).context()).outcome())
                .isEqualTo(ScheduledWorkResult.Outcome.ALREADY_COMPLETED);
        verifyNoInteractions(fetchService, artworkDownloader);
    }

    @ParameterizedTest(name = "HTTP {0} 归类为作品不存在")
    @ValueSource(ints = {403, 404})
    @DisplayName("HTTP 403 与 404 都归类为作品不存在")
    void classifiesForbiddenAndNotFoundAsMissing(int status) throws Exception {
        ContextFixture fixture = context(task(), ScheduledNetworkRoute.direct());
        when(fetchService.fetchArtworkMetaCapture(eq("123"), eq("PHPSESSID=8_secret")))
                .thenThrow(httpFailure(status));

        ScheduledExecutionException failure = catchThrowableOfType(
                () -> executor().execute(work("123"), fixture.context()),
                ScheduledExecutionException.class);

        assertThat(failure).isNotNull();
        assertThat(failure.category()).isEqualTo(ScheduledFailure.Category.NOT_FOUND);
        assertThat(failure.code()).isEqualTo("pixiv.illust.gone");
        assertThat(fixture.credential().lastCopy()).containsOnly('\0');
        assertThat(OutboundProxyOverride.isActive()).isFalse();
        verifyNoInteractions(workMetadataCapture, artworkDownloader);
    }

    @ParameterizedTest(name = "HTTP {0} 归类为 {1}")
    @CsvSource({
            "401, RETRYABLE_NETWORK",
            "500, RETRYABLE_NETWORK"
    })
    @DisplayName("HTTP 401 与服务端错误都保持可重试且不触发凭证熔断")
    void classifiesUnauthorizedAndServerErrors(
            int status,
            ScheduledFailure.Category expectedCategory) throws Exception {
        ContextFixture fixture = context(task(), ScheduledNetworkRoute.direct());
        when(fetchService.fetchArtworkMetaCapture(eq("123"), eq("PHPSESSID=8_secret")))
                .thenThrow(httpFailure(status));

        ScheduledExecutionException failure = catchThrowableOfType(
                () -> executor().execute(work("123"), fixture.context()),
                ScheduledExecutionException.class);

        assertThat(failure).isNotNull();
        assertThat(failure.category()).isEqualTo(expectedCategory);
        assertThat(failure.code()).isEqualTo("pixiv.illust.http-" + status);
        assertThat(failure.retryAfterMillis()).isZero();
        assertThat(OutboundProxyOverride.isActive()).isFalse();
    }

    @Test
    void upstreamCooldownSurvivesTemporaryMetadataFailure() throws Exception {
        var fixture = context(task(), ScheduledNetworkRoute.direct());
        long upstreamDelay = 27_000L;
        when(fetchService.fetchArtworkMetaCapture(eq("123"), eq("PHPSESSID=8_secret")))
                .thenThrow(new PixivAjaxException(PixivAjaxFailure.HTTP_STATUS, 503, upstreamDelay));
        assertThatThrownBy(() -> executor().execute(work("123"), fixture.context()))
                .isInstanceOfSatisfying(ScheduledExecutionException.class, failure -> {
                    assertThat(failure.category()).isEqualTo(ScheduledFailure.Category.RETRYABLE_NETWORK);
                    assertThat(failure.retryAfterMillis()).isEqualTo(upstreamDelay);
                });
        verifyNoInteractions(artworkDownloader);
    }

    @Test
    @DisplayName("Pixiv 拒绝响应与未知运行时异常分别归类为凭证失效和可重试网络失败")
    void classifiesPixivRejectionAndUnexpectedFailures() throws Exception {
        ContextFixture rejected = context(task(), ScheduledNetworkRoute.direct());
        when(fetchService.fetchArtworkMetaCapture(eq("123"), eq("PHPSESSID=8_secret")))
                .thenThrow(new PixivFetchService.PixivFetchException("denied"));

        ScheduledExecutionException credentialFailure = catchThrowableOfType(
                () -> executor().execute(work("123"), rejected.context()),
                ScheduledExecutionException.class);

        assertThat(credentialFailure).isNotNull();
        assertThat(credentialFailure.category()).isEqualTo(ScheduledFailure.Category.CREDENTIAL_INVALID);
        assertThat(credentialFailure.code()).isEqualTo("pixiv.illust.access-unavailable");

        reset(fetchService);
        ContextFixture unexpected = context(task(), ScheduledNetworkRoute.direct());
        when(fetchService.fetchArtworkMetaCapture(eq("124"), eq("PHPSESSID=8_secret")))
                .thenThrow(new IllegalStateException("network"));

        ScheduledExecutionException retryableFailure = catchThrowableOfType(
                () -> executor().execute(work("124"), unexpected.context()),
                ScheduledExecutionException.class);

        assertThat(retryableFailure).isNotNull();
        assertThat(retryableFailure.category()).isEqualTo(ScheduledFailure.Category.RETRYABLE_NETWORK);
        assertThat(retryableFailure.code()).isEqualTo("pixiv.illust.fetch-failed");
        assertThat(OutboundProxyOverride.isActive()).isFalse();
    }

    @Test
    @DisplayName("失败轮次立即清理系列缓存使下一轮重新抓取")
    void failedRunClearsSeriesCacheBeforeNextRun() throws Exception {
        stubSeriesArtwork();
        when(artworkDownloader.downloadImagesBlocking(
                anyLong(), anyString(), anyList(), anyString(),
                any(DownloadRequest.Other.class), eq("PHPSESSID=8_secret"), isNull()))
                .thenReturn(false, true);
        ScheduledTaskDefinition task = task();
        PixivScheduledIllustWorkExecutor executor = executor();

        ScheduledExecutionException firstFailure = catchThrowableOfType(
                () -> executor.execute(
                        work("123"), context(task, ScheduledNetworkRoute.direct()).context()),
                ScheduledExecutionException.class);
        ScheduledWorkResult nextRun = executor.execute(
                work("124"), context(task, ScheduledNetworkRoute.direct()).context());

        assertThat(firstFailure).isNotNull();
        assertThat(firstFailure.category()).isEqualTo(ScheduledFailure.Category.RETRYABLE_NETWORK);
        assertThat(firstFailure.code()).isEqualTo("pixiv.illust.download-failed");
        assertThat(nextRun.outcome()).isEqualTo(ScheduledWorkResult.Outcome.COMPLETED);
        verify(fetchService, times(2))
                .fetchIllustSeriesMeta(42L, "PHPSESSID=8_secret");
    }

    @Test
    @DisplayName("成功轮内复用系列缓存且 finishRun 后下一轮重新抓取")
    void finishRunClearsSuccessfulRunSeriesCache() throws Exception {
        stubSeriesArtwork();
        when(artworkDownloader.downloadImagesBlocking(
                anyLong(), anyString(), anyList(), anyString(),
                any(DownloadRequest.Other.class), eq("PHPSESSID=8_secret"), isNull()))
                .thenReturn(true);
        ScheduledTaskDefinition task = task();
        PixivScheduledIllustWorkExecutor executor = executor();

        executor.execute(work("123"), context(task, ScheduledNetworkRoute.direct()).context());
        executor.execute(work("124"), context(task, ScheduledNetworkRoute.direct()).context());
        verify(fetchService).fetchIllustSeriesMeta(42L, "PHPSESSID=8_secret");

        executor.finishRun(runContext(task));
        executor.execute(work("125"), context(task, ScheduledNetworkRoute.direct()).context());

        verify(fetchService, times(2))
                .fetchIllustSeriesMeta(42L, "PHPSESSID=8_secret");
    }

    @Test
    void concurrentSeriesLookupsShareOneRequestAndRetryMissingDetailsOnTheNextRun() throws Exception {
        stubSeriesArtwork();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(fetchService.fetchIllustSeriesMeta(42L, "PHPSESSID=8_secret"))
                .thenAnswer(invocation -> {
                    entered.countDown();
                    if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("Series lookup timed out");
                    throw new IllegalStateException("Series unavailable");
                }).thenReturn(new PixivFetchService.IllustSeriesMeta("restored", ""));
        when(artworkDownloader.downloadImagesBlocking(anyLong(), anyString(), anyList(), anyString(),
                any(DownloadRequest.Other.class), anyString(), isNull())).thenReturn(true);
        var task = task();
        var executor = executor();
        var first = context(task, ScheduledNetworkRoute.direct()).context();
        var second = context(task, ScheduledNetworkRoute.direct()).context();
        try (var threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var firstResult = threads.submit(() -> executor.execute(work("123"), first));
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var secondResult = threads.submit(() -> executor.execute(work("124"), second));
            release.countDown();
            assertThat(firstResult.get().outcome()).isEqualTo(ScheduledWorkResult.Outcome.COMPLETED);
            assertThat(secondResult.get().outcome()).isEqualTo(ScheduledWorkResult.Outcome.COMPLETED);
        }
        verify(fetchService).fetchIllustSeriesMeta(42L, "PHPSESSID=8_secret");
        executor.finishRun(runContext(task));
        executor.execute(work("125"), context(task, ScheduledNetworkRoute.direct()).context());
        var requests = ArgumentCaptor.forClass(DownloadRequest.Other.class);
        verify(artworkDownloader, times(3)).downloadImagesBlocking(anyLong(), anyString(), anyList(), anyString(),
                requests.capture(), anyString(), isNull());
        assertThat(requests.getAllValues()).extracting(DownloadRequest.Other::getSeriesDescription)
                .containsExactly(null, null, "restored");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("结束一轮后重新抓取系列信息且保留其它任务的缓存")
    void runCleanupKeepsOtherTaskSeriesCache(boolean abort) throws Exception {
        stubSeriesArtwork();
        AtomicInteger seriesFetches = new AtomicInteger();
        when(fetchService.fetchIllustSeriesMeta(42L, "PHPSESSID=8_secret"))
                .thenAnswer(invocation -> new PixivFetchService.IllustSeriesMeta(
                        "metadata-" + seriesFetches.incrementAndGet(), "https://cover"));
        when(artworkDownloader.downloadImagesBlocking(
                anyLong(), anyString(), anyList(), anyString(),
                any(DownloadRequest.Other.class), eq("PHPSESSID=8_secret"), isNull()))
                .thenReturn(true);
        ScheduledTaskDefinition task = task();
        ScheduledTaskDefinition otherTask = new ScheduledTaskDefinition(
                8L, task.sourceType(), task.definitionSchema(), task.definitionVersion(),
                task.definitionJson(), task.presentation());
        PixivScheduledIllustWorkExecutor executor = executor();

        executor.execute(work("123"), context(task, ScheduledNetworkRoute.direct()).context());
        executor.execute(work("124"), context(otherTask, ScheduledNetworkRoute.direct()).context());
        executor.execute(work("125"), context(task, ScheduledNetworkRoute.direct()).context());

        if (abort) {
            executor.abortRun(task);
        } else {
            executor.finishRun(runContext(task));
        }
        executor.execute(work("126"), context(otherTask, ScheduledNetworkRoute.direct()).context());
        executor.execute(work("127"), context(task, ScheduledNetworkRoute.direct()).context());

        assertThat(seriesFetches).hasValue(3);
        ArgumentCaptor<DownloadRequest.Other> requests = ArgumentCaptor.forClass(DownloadRequest.Other.class);
        verify(artworkDownloader, times(5)).downloadImagesBlocking(
                anyLong(), anyString(), anyList(), anyString(), requests.capture(),
                eq("PHPSESSID=8_secret"), isNull());
        assertThat(requests.getAllValues()).extracting(DownloadRequest.Other::getSeriesDescription)
                .containsExactly("metadata-1", "metadata-2", "metadata-1", "metadata-2", "metadata-3");
    }

    @Test
    @DisplayName("代理与凭证作用域覆盖抓取和下载并在执行结束后清理")
    void appliesProxyAndCookieScopeAndAlwaysCleansUp() throws Exception {
        ContextFixture fixture = context(
                task(), ScheduledNetworkRoute.proxy("proxy.local", 7890, null));
        JsonNode body = objectMapper.createObjectNode();
        when(fetchService.fetchArtworkMetaCapture(eq("123"), eq("PHPSESSID=8_secret")))
                .thenAnswer(invocation -> {
                    assertProxyScope();
                    return new PixivFetchService.ArtworkMetaCapture(meta(null), body);
                });
        when(fetchService.resolveArtworkPages(eq("123"), eq("PHPSESSID=8_secret")))
                .thenAnswer(invocation -> {
                    assertProxyScope();
                    return new PixivFetchService.ArtworkPages(
                            List.of("https://i.pximg.net/original.jpg"), body);
                });
        when(artworkDownloader.downloadImagesBlocking(
                anyLong(), anyString(), anyList(), anyString(),
                any(DownloadRequest.Other.class), eq("PHPSESSID=8_secret"), isNull()))
                .thenAnswer(invocation -> {
                    assertProxyScope();
                    return true;
                });

        var downloadStatus = new DownloadStatus(123L, "title", 6);
        downloadStatus.setDownloadedCount(3);
        downloadStatus.setBookmarkResult(WorkActionResult.failed("private account detail"));
        downloadStatus.setCollectionResult(WorkActionResult.exists("private collection title"));
        when(artworkDownloader.getScheduleStatus(123L, "7")).thenReturn(downloadStatus);

        ScheduledWorkResult result = executor().execute(work("123"), fixture.context());

        assertThat(result.outcome()).isEqualTo(ScheduledWorkResult.Outcome.COMPLETED);
        assertThat(result.attributes()).containsEntry("title", "标题")
                .containsEntry("xRestrict", "0").containsEntry("ai", "false")
                .containsEntry("illustType", "0").containsEntry("downloadedCount", "3")
                .containsEntry("totalImages", "6").containsEntry("bookmarkStatus", "failed")
                .containsEntry("collectionStatus", "exists").doesNotContainValue("private account detail");
        assertThat(fixture.credential().lastCopy()).containsOnly('\0');
        assertThat(OutboundProxyOverride.isActive()).isFalse();
        assertThat(OutboundProxyOverride.current()).isNull();
        verify(workMetadataCapture).capture(
                WorkType.ARTWORK, 123L, body.toString(), body.toString(), "schedule");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullSource
    @org.junit.jupiter.params.provider.ValueSource(strings = {"user", "series", "quick"})
    @DisplayName("计划插画保留完整元数据及显式来源快照，旧快照不从系列元数据猜测模式")
    void mapsCompleteArtworkAndDownloadFieldsToBlockingRequest(String mode) throws Exception {
        JsonNode artworkBody = objectMapper.createObjectNode().put("kind", "artwork");
        JsonNode pagesBody = objectMapper.createArrayNode().addObject().put("page", 0);
        List<WorkTag> tags = List.of(new WorkTag(null, "标签", "tag"));
        List<String> imageUrls = List.of(
                "https://i.pximg.net/original-0.jpg",
                "https://i.pximg.net/original-1.jpg");
        PixivFetchService.ArtworkMeta meta = new PixivFetchService.ArtworkMeta(
                1,
                "映射标题",
                2,
                true,
                9L,
                "映射作者",
                42L,
                7L,
                321,
                2,
                tags,
                "映射简介",
                "映射系列");
        when(fetchService.fetchArtworkMetaCapture("123", "PHPSESSID=8_secret"))
                .thenReturn(new PixivFetchService.ArtworkMetaCapture(meta, artworkBody));
        when(fetchService.fetchIllustSeriesMeta(42L, "PHPSESSID=8_secret"))
                .thenReturn(new PixivFetchService.IllustSeriesMeta(
                        "系列简介", "https://i.pximg.net/series-cover.jpg"));
        when(fetchService.resolveArtworkPages("123", "PHPSESSID=8_secret"))
                .thenReturn(new PixivFetchService.ArtworkPages(imageUrls, pagesBody));
        when(artworkDownloader.downloadImagesBlocking(
                anyLong(), anyString(), anyList(), anyString(),
                any(DownloadRequest.Other.class), eq("PHPSESSID=8_secret"), isNull()))
                .thenReturn(true);
        ScheduledTaskDefinition task = task("""
                {"kind":"illust","source":{"seriesId":"42","username":"source reader","acquisitionMode":%s},"filters":{},
                 "download":{"fileNameTemplate":"{artwork_id}_p{page}",
                             "bookmark":true,"collectionId":"88","imageDelayMs":345,
                             "imageFormats":"webp","ugoiraFormats":"zip,webp",
                             "mediaQuality":73,"mediaWebpLossless":true,"mediaMaximumEdge":1280}}
                """.formatted(mode == null ? "null" : "\"" + mode + "\""));

        ScheduledWorkResult result = executor().execute(
                work("123"), context(task, ScheduledNetworkRoute.direct()).context());

        ArgumentCaptor<DownloadRequest.Other> otherCaptor =
                ArgumentCaptor.forClass(DownloadRequest.Other.class);
        verify(artworkDownloader).downloadImagesBlocking(
                eq(123L),
                eq("映射标题"),
                eq(imageUrls),
                eq("https://www.pixiv.net/artworks/123"),
                otherCaptor.capture(),
                eq("PHPSESSID=8_secret"),
                isNull());
        DownloadRequest.Other other = otherCaptor.getValue();
        assertThat(other.getAuthorId()).isEqualTo(9L);
        assertThat(other.getAuthorName()).isEqualTo("映射作者");
        assertThat(other.getXRestrict()).isEqualTo(2);
        assertThat(other.isAi()).isTrue();
        assertThat(other.getDescription()).isEqualTo("映射简介");
        assertThat(other.getTags()).isEqualTo(tags);
        assertThat(other.getSeriesId()).isEqualTo(42L);
        assertThat(other.getSeriesOrder()).isEqualTo(7L);
        assertThat(other.getSeriesTitle()).isEqualTo("映射系列");
        assertThat(other.getSeriesDescription()).isEqualTo("系列简介");
        assertThat(other.getSeriesCoverUrl()).isEqualTo(
                "https://i.pximg.net/series-cover.jpg");
        assertThat(other.getIllustType()).isEqualTo(1);
        assertThat(other.getFileNameTemplate()).isEqualTo("{artwork_id}_p{page}");
        assertThat(other.isBookmark()).isTrue();
        assertThat(other.getCollectionId()).isEqualTo(88L);
        assertThat(other.getDelayMs()).isEqualTo(345);
        assertThat(other.getImageFormats()).isEqualTo("webp");
        assertThat(other.getUgoiraFormats()).isEqualTo("zip,webp");
        assertThat(other.getMediaQuality()).isEqualTo(73);
        assertThat(other.isMediaWebpLossless()).isTrue();
        assertThat(other.getMediaMaximumEdge()).isEqualTo(1280);
        assertThat(other.isUgoira()).isFalse();
        assertThat(other.getUgoiraZipUrl()).isNull();
        assertThat(other.getUgoiraDelays()).isNull();
        assertThat(other.isUserDownload()).isFalse();
        assertThat(other.getUsername()).isEqualTo("source reader");
        assertThat(other.directoryMode()).isEqualTo(mode);
        assertThat(other.getFileNames()).isNull();
        assertThat(other.getFileNameTimestamp()).isNull();
        assertThat(other.getRawMetaJson()).isNull();
        assertThat(result.outcome()).isEqualTo(ScheduledWorkResult.Outcome.COMPLETED);
        verify(workMetadataCapture).capture(
                WorkType.ARTWORK,
                123L,
                artworkBody.toString(),
                pagesBody.toString(),
                "schedule");
    }

    @Test
    @DisplayName("负数图片间隔归零后再交给同步下载器")
    void clampsNegativeImageDelayBeforeBlockingDownload() throws Exception {
        stubSingleArtwork();
        when(artworkDownloader.downloadImagesBlocking(
                anyLong(), anyString(), anyList(), anyString(),
                any(DownloadRequest.Other.class), eq("PHPSESSID=8_secret"), isNull()))
                .thenReturn(true);
        ScheduledTaskDefinition task = task("""
                {"kind":"illust","source":{},"filters":{},
                 "download":{"imageDelayMs":-25}}
                """);

        executor().execute(work("123"), context(task, ScheduledNetworkRoute.direct()).context());

        ArgumentCaptor<DownloadRequest.Other> otherCaptor =
                ArgumentCaptor.forClass(DownloadRequest.Other.class);
        verify(artworkDownloader).downloadImagesBlocking(
                anyLong(), anyString(), anyList(), anyString(), otherCaptor.capture(),
                eq("PHPSESSID=8_secret"), isNull());
        assertThat(otherCaptor.getValue().getDelayMs()).isZero();
    }

    @Test
    @DisplayName("动图把压缩包地址和逐帧延迟完整交给同步下载器")
    void mapsUgoiraPayloadToBlockingDownload() throws Exception {
        JsonNode body = objectMapper.createObjectNode().put("illustType", 2);
        String zipUrl = "https://i.pximg.net/ugoira.zip";
        List<Integer> delays = List.of(80, 120, 160);
        PixivFetchService.ArtworkMeta meta = new PixivFetchService.ArtworkMeta(
                2,
                "动图标题",
                0,
                false,
                9L,
                "作者",
                null,
                null,
                10,
                1,
                List.of(),
                "动图简介",
                null);
        when(fetchService.fetchArtworkMetaCapture("123", "PHPSESSID=8_secret"))
                .thenReturn(new PixivFetchService.ArtworkMetaCapture(meta, body));
        when(fetchService.resolveUgoira("123", "PHPSESSID=8_secret"))
                .thenReturn(new PixivFetchService.UgoiraInfo(zipUrl, delays));
        when(artworkDownloader.downloadImagesBlocking(
                anyLong(), anyString(), anyList(), anyString(),
                any(DownloadRequest.Other.class), eq("PHPSESSID=8_secret"), isNull()))
                .thenReturn(true);

        ScheduledWorkResult result = executor().execute(
                work("123"), context(task(), ScheduledNetworkRoute.direct()).context());

        ArgumentCaptor<DownloadRequest.Other> otherCaptor =
                ArgumentCaptor.forClass(DownloadRequest.Other.class);
        verify(artworkDownloader).downloadImagesBlocking(
                eq(123L),
                eq("动图标题"),
                eq(List.of(zipUrl)),
                eq("https://www.pixiv.net/artworks/123"),
                otherCaptor.capture(),
                eq("PHPSESSID=8_secret"),
                isNull());
        DownloadRequest.Other other = otherCaptor.getValue();
        assertThat(other.isUgoira()).isTrue();
        assertThat(other.getUgoiraZipUrl()).isEqualTo(zipUrl);
        assertThat(other.getUgoiraDelays()).isEqualTo(delays);
        assertThat(other.getIllustType()).isEqualTo(2);
        assertThat(result.outcome()).isEqualTo(ScheduledWorkResult.Outcome.COMPLETED);
        verify(fetchService, never()).resolveArtworkPages(anyString(), anyString());
        verify(workMetadataCapture).capture(
                WorkType.ARTWORK, 123L, body.toString(), null, "schedule");
    }

    @Test
    @DisplayName("同步下载失败保持可重试且不捕获作品元数据")
    void failedBlockingDownloadDoesNotCaptureMetadata() throws Exception {
        stubSingleArtwork();
        ContextFixture fixture = context(task(), ScheduledNetworkRoute.direct());
        when(artworkDownloader.downloadImagesBlocking(
                anyLong(), anyString(), anyList(), anyString(),
                any(DownloadRequest.Other.class), eq("PHPSESSID=8_secret"), isNull()))
                .thenReturn(false);

        ScheduledExecutionException failure = catchThrowableOfType(
                () -> executor().execute(work("123"), fixture.context()),
                ScheduledExecutionException.class);

        assertThat(failure).isNotNull();
        assertThat(failure.category()).isEqualTo(ScheduledFailure.Category.RETRYABLE_NETWORK);
        assertThat(failure.code()).isEqualTo("pixiv.illust.download-failed");
        assertThat(fixture.credential().lastCopy()).containsOnly('\0');
        assertThat(OutboundProxyOverride.isActive()).isFalse();
        verifyNoInteractions(workMetadataCapture);
    }

    @Test
    @DisplayName("元数据捕获失败不应反报已经完成的下载")
    void metadataCaptureFailureDoesNotFailCompletedDownload() throws Exception {
        JsonNode body = stubSingleArtwork();
        when(artworkDownloader.downloadImagesBlocking(
                anyLong(), anyString(), anyList(), anyString(),
                any(DownloadRequest.Other.class), eq("PHPSESSID=8_secret"), isNull()))
                .thenReturn(true);
        doThrow(new IllegalStateException("boom")).when(workMetadataCapture).capture(
                WorkType.ARTWORK, 123L, body.toString(), body.toString(), "schedule");

        ScheduledWorkResult result = executor().execute(
                work("123"), context(task(), ScheduledNetworkRoute.direct()).context());

        assertThat(result.outcome()).isEqualTo(ScheduledWorkResult.Outcome.COMPLETED);
    }

    @Test
    @DisplayName("插画计划元数据写入缺库时不返回完成结果")
    void metadataUnavailableDoesNotCompleteScheduledWork() throws Exception {
        JsonNode body = stubSingleArtwork();
        when(artworkDownloader.downloadImagesBlocking(anyLong(), anyString(), anyList(), anyString(),
                any(DownloadRequest.Other.class), eq("PHPSESSID=8_secret"), isNull())).thenReturn(true);
        doThrow(new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException()).when(workMetadataCapture)
                .capture(WorkType.ARTWORK, 123L, body.toString(), body.toString(), "schedule");

        assertThatThrownBy(() -> executor().execute(work("123"),
                context(task(), ScheduledNetworkRoute.direct()).context()))
                .isInstanceOf(top.sywyar.pixivdownload.core.database.DatabaseUnavailableException.class);
    }


    @Test
    void explicitArtworkUsesOnlyItsOwnPagesAndSourceIdentity() throws Exception {
        stubSingleArtwork();
        when(artworkDownloader.downloadImagesBlocking(anyLong(), anyString(), anyList(), anyString(), any(), anyString(), isNull())).thenReturn(true);
        var task = task("""
                {"kind":"mixed","source":{"acquisitionMode":"single-import","works":[
                  {"kind":"novel","id":"123","username":"other"},
                  {"kind":"illust","id":"123","pages":[0],"acquisitionMode":"user","username":"reader"}]}}
                """);
        executor().execute(work("123"), context(task, ScheduledNetworkRoute.direct()).context());
        var other = ArgumentCaptor.forClass(DownloadRequest.Other.class);
        verify(artworkDownloader).downloadImagesBlocking(eq(123L), anyString(), anyList(), anyString(),
                other.capture(), anyString(), isNull());
        assertThat(other.getValue().getSelectedPages()).containsExactly(0);
        assertThat(other.getValue().directoryMode()).isEqualTo("user");
        assertThat(other.getValue().getUsername()).isEqualTo("reader");
    }

    @ParameterizedTest
    @ValueSource(strings = {"download.selection.layout-changed", "download.selection.library-registered",
            "download.rebuild.target-exists", "download.rebuild.output-in-use", ""})
    void localOutputConflictsUseTheAttemptCodeAndNetworkFailuresRemainRetryable(String code) throws Exception {
        stubSingleArtwork();
        var task = task("""
                {"kind":"mixed","source":{"acquisitionMode":"single-import",
                  "works":[{"kind":"illust","id":"123","pages":[0]}]}}
                """);
        var status = mock(top.sywyar.pixivdownload.download.DownloadStatus.class);
        when(status.getErrorCode()).thenReturn(code.isEmpty() ? null : code);
        when(artworkDownloader.getScheduleStatus(123L, Long.toString(task.taskId()))).thenReturn(status);

        assertThatThrownBy(() -> executor().execute(work("123"), context(task, ScheduledNetworkRoute.direct()).context()))
                .isInstanceOfSatisfying(ScheduledExecutionException.class, failure -> {
                    assertThat(failure.category()).isEqualTo(code.isEmpty() ? ScheduledFailure.Category.RETRYABLE_NETWORK
                            : ScheduledFailure.Category.OUTPUT_CONFLICT);
                    assertThat(failure.code()).isEqualTo(code.isEmpty() ? "pixiv.illust.download-failed" : code);
                });
    }

    @Test
    void selectedPageMissingFromCurrentArtworkFailsOnlyThisWork() throws Exception {
        stubSingleArtwork();
        var task = task("""
                {"kind":"mixed","source":{"acquisitionMode":"single-import",
                  "works":[{"kind":"illust","id":"123","pages":[1]}]}}
                """);
        assertThatThrownBy(() -> executor().execute(work("123"), context(task, ScheduledNetworkRoute.direct()).context()))
                .isInstanceOfSatisfying(ScheduledExecutionException.class, failure -> {
                    assertThat(failure.category()).isEqualTo(ScheduledFailure.Category.NOT_FOUND);
                    assertThat(failure.code()).isEqualTo("pixiv.illust.page-selection-invalid");
                });
        verifyNoInteractions(artworkDownloader);
    }

    @Test
    void downloadedArtworkFillsMissingMetadataWithoutRequestingMedia() throws Exception {
        when(localWorkLookup.isAlreadyCompleted(eq(work("123").key()), any())).thenReturn(true);
        when(backfill.needsMetadata(123L)).thenReturn(true);
        when(fetchService.fetchArtworkMetaCapture("123", "PHPSESSID=8_secret"))
                .thenReturn(new PixivFetchService.ArtworkMetaCapture(meta(null), objectMapper.createObjectNode()));
        var task = task("""
                {"kind":"illust","source":{"seriesId":"42"},"download":{"verifyFiles":true}}
                """);
        var result = executor().execute(work("123"), context(task, ScheduledNetworkRoute.direct()).context());
        assertThat(result.outcome()).isEqualTo(ScheduledWorkResult.Outcome.ALREADY_COMPLETED);
        verify(backfill).fill(123L, "标题", 9L, "作者", 0, false, "简介", 1);
        verify(fetchService, never()).resolveArtworkPages(anyString(), anyString());
        verifyNoInteractions(artworkDownloader);
    }

    private JsonNode stubSingleArtwork() throws Exception {
        JsonNode body = objectMapper.createObjectNode();
        when(fetchService.fetchArtworkMetaCapture("123", "PHPSESSID=8_secret"))
                .thenReturn(new PixivFetchService.ArtworkMetaCapture(meta(null), body));
        when(fetchService.resolveArtworkPages("123", "PHPSESSID=8_secret"))
                .thenReturn(new PixivFetchService.ArtworkPages(
                        List.of("https://i.pximg.net/original.jpg"), body));
        return body;
    }

    private void stubSeriesArtwork() throws Exception {
        JsonNode body = objectMapper.createObjectNode();
        when(fetchService.fetchArtworkMetaCapture(anyString(), eq("PHPSESSID=8_secret")))
                .thenReturn(new PixivFetchService.ArtworkMetaCapture(meta(42L), body));
        when(fetchService.fetchIllustSeriesMeta(42L, "PHPSESSID=8_secret"))
                .thenReturn(new PixivFetchService.IllustSeriesMeta("系列简介", "https://cover"));
        when(fetchService.resolveArtworkPages(anyString(), eq("PHPSESSID=8_secret")))
                .thenReturn(new PixivFetchService.ArtworkPages(
                        List.of("https://i.pximg.net/original.jpg"), body));
    }

    private PixivScheduledIllustWorkExecutor executor() {
        return new PixivScheduledIllustWorkExecutor(
                fetchService,
                artworkDownloader,
                localWorkLookup,
                backfill,
                workMetadataCapture,
                new PixivSchedulePersistenceCodec(objectMapper),
                objectMapper,
                mock(DownloadSettings.class));
    }

    private ContextFixture context(
            ScheduledTaskDefinition task,
            ScheduledNetworkRoute route) {
        RecordingCredential credential = new RecordingCredential("PHPSESSID=8_secret");
        ScheduledWorkContext context = mock(ScheduledWorkContext.class);
        when(context.task()).thenReturn(task);
        lenient().when(context.route()).thenReturn(route);
        lenient().when(context.credential()).thenReturn(credential);
        lenient().when(context.cancellation()).thenReturn((ScheduledCancellation) () -> false);
        return new ContextFixture(context, credential);
    }

    private ScheduledWorkRunContext runContext(ScheduledTaskDefinition task) {
        ScheduledWorkRunContext context = mock(ScheduledWorkRunContext.class);
        when(context.task()).thenReturn(task);
        return context;
    }

    private ScheduledTaskDefinition task() {
        return task("""
                {"kind":"illust","source":{"seriesId":"42"},
                 "filters":{},"download":{}}
                """);
    }

    private ScheduledTaskDefinition task(String definitionJson) {
        return new ScheduledTaskDefinition(
                7L,
                "series",
                PixivSchedulePersistenceCodec.DEFINITION_SCHEMA,
                PixivSchedulePersistenceCodec.DEFINITION_VERSION,
                definitionJson,
                ScheduledTaskPresentation.empty());
    }

    private PixivFetchService.ArtworkMeta meta(Long seriesId) {
        return new PixivFetchService.ArtworkMeta(
                0,
                "标题",
                0,
                false,
                9L,
                "作者",
                seriesId,
                seriesId == null ? null : 1L,
                100,
                1,
                List.of(),
                "简介",
                seriesId == null ? null : "系列标题");
    }

    private static ScheduledWork work(String id) {
        return work(id, "{\"workId\":\"" + id + "\"}");
    }

    private static ScheduledWork work(String id, String payload) {
        return new ScheduledWork(
                new ScheduledWorkKey("illust", id),
                PixivSchedulePersistenceCodec.WORK_PAYLOAD_SCHEMA,
                PixivSchedulePersistenceCodec.WORK_PAYLOAD_VERSION,
                payload,
                ScheduledWorkPresentation.empty(),
                List.of());
    }

    private static PixivAjaxException httpFailure(int status) {
        return new PixivAjaxException(PixivAjaxFailure.HTTP_STATUS, status);
    }

    private static void assertProxyScope() {
        assertThat(OutboundProxyOverride.isActive()).isTrue();
        assertThat(OutboundProxyOverride.current()).isNotNull();
        assertThat(OutboundProxyOverride.current().getHostName()).isEqualTo("proxy.local");
        assertThat(OutboundProxyOverride.current().getPort()).isEqualTo(7890);
    }

    private record ContextFixture(
            ScheduledWorkContext context,
            RecordingCredential credential) {
    }

    private static final class RecordingCredential implements ScheduledCredentialHandle {
        private final String secret;
        private char[] lastCopy;

        private RecordingCredential(String secret) {
            this.secret = secret;
        }

        @Override
        public boolean isPresent() {
            return true;
        }

        @Override
        public String reference() {
            return "credential-reference";
        }

        @Override
        public String accountKey() {
            return "8";
        }

        @Override
        public char[] copySecret() {
            lastCopy = secret.toCharArray();
            return lastCopy;
        }

        @Override
        public void close() {
        }

        private char[] lastCopy() {
            return lastCopy;
        }
    }
}
