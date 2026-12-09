package top.sywyar.pixivdownload.novel.download;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import top.sywyar.pixivdownload.core.asset.storage.WorkUploadProgress;

import top.sywyar.pixivdownload.plugin.api.download.task.DownloadTaskProgress;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.TaskScheduler;
import top.sywyar.pixivdownload.core.collection.CollectionDownloadRootResolver;
import top.sywyar.pixivdownload.core.collection.WorkCollectionMembership;
import top.sywyar.pixivdownload.plugin.api.download.queue.QueueGenerationDrain;
import top.sywyar.pixivdownload.plugin.api.download.queue.QueueNotAcceptingException;
import top.sywyar.pixivdownload.plugin.api.download.queue.QueueTaskTracker;
import top.sywyar.pixivdownload.core.pixiv.PixivBookmarkActions;
import top.sywyar.pixivdownload.core.pixiv.PixivImageDownloader;
import top.sywyar.pixivdownload.core.pixiv.PixivImageTransferObserver;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.service.AuthorObservationService;
import top.sywyar.pixivdownload.core.work.service.DownloadPathGuard;
import top.sywyar.pixivdownload.core.work.service.WorkFileNameCatalog;
import top.sywyar.pixivdownload.core.work.service.WorkMetadataCapture;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.novel.testsupport.NovelTestMessages;
import top.sywyar.pixivdownload.novel.NovelSeriesService;
import top.sywyar.pixivdownload.novel.db.NovelDatabase;
import top.sywyar.pixivdownload.novel.request.NovelDownloadRequest;
import top.sywyar.pixivdownload.novel.translation.NovelAutoTranslateService;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("NovelDownloadService 交互式下载转发捕获")
class NovelDownloadServiceTest {
    private final java.util.concurrent.atomic.AtomicBoolean databaseAvailable = new java.util.concurrent.atomic.AtomicBoolean(true);

    private static final MessageResolver NOVEL_MESSAGES = NovelTestMessages.messageResolver();
    private static final String RAW_META = "{\"uploadDate\":\"2026-06-06T21:27:00+00:00\"}";

    @TempDir
    Path tempDir;

    @Mock
    private top.sywyar.pixivdownload.novel.config.NovelDirectorySettings downloadConfig;
    @Mock
    private WorkFileNameCatalog workFileNameCatalog;
    @Mock
    private DownloadPathGuard downloadPathGuard;
    @Mock
    private NovelDatabase novelDatabase;
    @Mock
    private NovelSeriesService novelSeriesService;
    @Mock
    private AuthorObservationService authorObservationService;
    @Mock
    private WorkCollectionMembership workCollectionMembership;
    @Mock
    private CollectionDownloadRootResolver collectionDownloadRootResolver;
    @Mock
    private PixivBookmarkActions pixivBookmarkActions;
    @Mock
    private PixivImageDownloader pixivImageDownloader;
    @Mock
    private TaskScheduler taskScheduler;
    @Mock
    private NovelAutoTranslateService novelAutoTranslateService;
    @Mock
    private WorkMetadataCapture workMetadataCapture;

    @Mock private top.sywyar.pixivdownload.core.work.service.WorkAssetService workAssets;
    @Mock private top.sywyar.pixivdownload.plugin.api.storage.RuntimePathProvider runtimePaths;
    @Mock private top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadLifecycle downloadLifecycle;
    private NovelDownloadService service;
    private final TaskExecutor downloadTaskExecutor = Runnable::run;

    @BeforeEach
    void setUp() throws Exception {
        lenient().when(runtimePaths.dataDirectory()).thenReturn(tempDir.resolve("runtime"));
        lenient().doAnswer(call -> {
            java.util.Map<Path, Path> files = call.getArgument(2);
            for (var file : files.entrySet()) {
                Files.createDirectories(file.getKey().getParent());
                Files.copy(file.getValue(), file.getKey(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            call.<Runnable>getArgument(3).run();
            return null;
        }).when(workAssets).publishFiles(any(), anyLong(), any(), any());
        LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
        lenient().when(downloadConfig.directoryTemplate(org.mockito.ArgumentMatchers.nullable(String.class))).thenAnswer(call ->
                tempDir + ("user".equals(call.getArgument(0)) ? "/{username}/{R18}/novel-{artwork_id}" : "/novel-{artwork_id}"));
        lenient().when(downloadPathGuard.claimDirectoryIf(any(), anyLong(), any(), any()))
                .thenAnswer(call -> call.<java.util.function.BooleanSupplier>getArgument(3).getAsBoolean());
        lenient().when(taskScheduler.schedule(any(Runnable.class), any(Instant.class)))
                .thenReturn(org.mockito.Mockito.mock(ScheduledFuture.class));
        service = newService(downloadTaskExecutor);
    }

    @AfterEach
    void tearDown() {
        LocaleContextHolder.resetLocaleContext();
    }

    private NovelDownloadService newService(TaskExecutor taskExecutor) {
        return newService(taskExecutor, new QueueTaskTracker("novel"));
    }

    private NovelDownloadService newService(TaskExecutor taskExecutor, QueueTaskTracker taskTracker) {
        NovelDownloadExecutionLane executionLane = new NovelDownloadExecutionLane(taskExecutor, 1);
        return new NovelDownloadService(downloadConfig, workFileNameCatalog, downloadPathGuard, novelDatabase,
                novelSeriesService, authorObservationService, workCollectionMembership,
                collectionDownloadRootResolver, pixivBookmarkActions,
                pixivImageDownloader, taskScheduler, executionLane, NOVEL_MESSAGES,
                novelAutoTranslateService, workMetadataCapture, taskTracker, workAssets, runtimePaths, downloadLifecycle, databaseAvailable::get);
    }

    /** 构造一个最简的 TXT 交互式小说下载请求（无封面 / 无内嵌图 / 无系列 / 无收藏）。 */
    private NovelDownloadRequest txtRequest(long novelId, String rawMetaJson) {
        NovelDownloadRequest request = new NovelDownloadRequest();
        request.setNovelId(novelId);
        request.setTitle("标题");
        request.setContent("正文内容");
        NovelDownloadRequest.Other other = new NovelDownloadRequest.Other();
        other.setFormat("txt");
        other.setRawMetaJson(rawMetaJson);
        request.setOther(other);
        return request;
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    @DisplayName("同步小说下载与提交拒绝在终结失败后保留致命主失败和原始诊断")
    void preservesFailureAcrossTermination(boolean blocking, boolean primaryFatal) {
        var tracker = new QueueTaskTracker("novel");
        var downloads = newService(downloadTaskExecutor, tracker);
        Throwable original = primaryFatal ? new ThreadDeath() : new IllegalStateException("original");
        Throwable termination = primaryFatal ? new IllegalArgumentException("termination") : new ThreadDeath();
        AtomicInteger terminated = new AtomicInteger();
        org.mockito.Mockito.doAnswer(call -> {
            QueueTaskTracker.Task task = call.getArgument(1);
            task.onTermination(() -> {
                terminated.incrementAndGet();
                if (termination instanceof Error error) throw error;
                throw (RuntimeException) termination;
            });
            throw original;
        }).when(downloadLifecycle).track(any(), any(), any(), eq("novel"), any(), org.mockito.ArgumentMatchers.anyBoolean(), any(java.nio.file.Path.class));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> {
            if (blocking) downloads.downloadBlocking(txtRequest(92L, null), "owner");
            else downloads.download(txtRequest(92L, null), "owner");
        }).isSameAs(primaryFatal ? original : termination);
        assertThat((primaryFatal ? original : termination).getSuppressed())
                .containsExactly(primaryFatal ? termination : original);
        assertThat(tracker.activeTaskCount()).isZero();
        assertThat(terminated).hasValue(1);
    }

    @Test
    void coverAndEmbeddedImagesReportTheirOwnMeasurements() {
        var status = new NovelDownloadStatus(1L, "Novel", "epub", null);
        status.plan(true, true, false, false);
        status.setStage("preparing");
        status.setStage("downloading-images");
        status.setEmbeddedTotal(2);
        status.setEmbeddedDone(1);
        assertThat(status.currentStep().namespace()).isEqualTo("novel");
        assertThat(status.currentStep().labelKey()).isEqualTo("queue.novel-images.label");
        int embeddedPercent = status.overallPercent();
        assertThat(embeddedPercent).isBetween(1, 98);
        status.setStage("downloading-cover");
        status.setCoverDownloadedBytes(4);
        assertThat(status.currentStep().total()).isZero();
        assertThat(status.currentStep().completed()).isEqualTo(4);
        status.setCoverTotalBytes(8);
        assertThat(status.overallPercent()).isBetween(embeddedPercent + 1, 98);
        status.setStage("writing");
        assertThat(status.currentStep().detail()).isEqualTo("EPUB");
        assertThat(status.currentStep().total()).isZero();
        status.complete();
        assertThat(status.overallPercent()).isEqualTo(100);
    }

    @Test
    @DisplayName("小说提交失败的事件发布再失败时仍终结任务并保留全部诊断")
    void finishesRejectedTaskWhenFailurePublicationAlsoFails() {
        var tracker = new QueueTaskTracker("novel");
        var downloads = newService(downloadTaskExecutor, tracker);
        var original = new IllegalStateException("original");
        var publication = new ThreadDeath();
        var termination = new IllegalArgumentException("termination");
        org.mockito.Mockito.doAnswer(call -> {
            call.<QueueTaskTracker.Task>getArgument(1).onTermination(() -> { throw termination; });
            throw original;
        }).when(downloadLifecycle).track(any(), any(), any(), eq("novel"), any(), org.mockito.ArgumentMatchers.anyBoolean(), any(java.nio.file.Path.class));
        doThrow(publication).when(downloadLifecycle).publish(any());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> downloads.download(txtRequest(93L, null), "owner"))
                .isSameAs(publication);
        assertThat(publication.getSuppressed()).containsExactly(original, termination);
        assertThat(tracker.activeTaskCount()).isZero();
    }

    @Test
    @DisplayName("内嵌图传输后数据库失效时停止后续图片和正文发布")
    void databaseFailureStopsInFlightNovel() throws Exception {
        var request = txtRequest(88L, null);
        request.setContent("[uploadedimage:11] [uploadedimage:12]");
        request.getOther().setEmbeddedImages(Map.of("11", "https://i.pximg.net/first.png", "12", "https://i.pximg.net/second.png"));
        when(pixivImageDownloader.downloadImage(any(), any(), any(), any(), any())).thenAnswer(call -> {
            databaseAvailable.set(false);
            return "png";
        });
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.downloadBlocking(request, null))
                .isInstanceOf(top.sywyar.pixivdownload.core.database.DatabaseUnavailableException.class);
        verify(pixivImageDownloader).downloadImage(any(), any(), any(), any(), any());
        verify(workAssets, never()).publishFiles(any(), anyLong(), any(), any());
        assertThat(service.getStatus(88L).isFailed()).isTrue();
    }

    @Test
    @DisplayName("系列观察后数据库失效时停止收藏、配额和翻译")
    void databaseFailureStopsPostDownloadActions() throws Exception {
        var request = txtRequest(91L, null);
        request.getOther().setSeriesId(42L);
        request.getOther().setBookmark(true);
        request.getOther().setAutoTranslate(true);
        org.mockito.Mockito.doAnswer(call -> { databaseAvailable.set(false); return null; })
                .when(novelDatabase).observeSeries(eq(42L), any(), any());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.downloadBlocking(request, null))
                .isInstanceOf(top.sywyar.pixivdownload.core.database.DatabaseUnavailableException.class);
        verify(novelDatabase).observeSeries(eq(42L), any(), any());
        org.mockito.Mockito.verifyNoInteractions(pixivBookmarkActions, novelAutoTranslateService);
        assertThat(service.getStatus(91L).isFailed()).isTrue();
    }

    @Test
    @DisplayName("选项扩展影响实际小说文件，统一事件与执行结果一致")
    void appliesOptionsAndReportsCompletion() throws Exception {
        when(downloadLifecycle.options(any(), any())).thenReturn(Map.of("format", "html", "fileNameTemplate", "hooked"));
        var request = txtRequest(89L, null);
        assertThat(service.downloadBlocking(request, null)).isTrue();
        verify(downloadLifecycle).track(any(), any(), any(), eq("novel"), eq(request.getTitle()), eq(false),
                eq(tempDir.resolve("novel-89")));
        assertThat(tempDir.resolve("novel-89/hooked.html")).exists();
        var events = org.mockito.ArgumentCaptor.forClass(
                top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadEvent.class);
        verify(downloadLifecycle, times(2)).publish(events.capture());
        assertThat(events.getAllValues()).extracting(event -> event.phase().name())
                .containsExactly("STARTED", "COMPLETED");
        assertThat(events.getAllValues()).extracting(event -> event.attempt())
                .containsOnly(events.getValue().attempt());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "MISSING_CREDENTIALS,true,ACCESS_UNAVAILABLE",
            "ACCESS_DENIED,true,ACCESS_UNAVAILABLE",
            "NETWORK,false,ACCESS_UNAVAILABLE",
            "NETWORK,true,RETRYABLE_NETWORK"
    })
    void projectsStorageFailureToInteractiveStatus(
            top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException.Reason reason,
            boolean transientFailure,
            top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledFailure.Category category) throws Exception {
        var failure = new top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException(
                "s3", reason, new java.io.IOException("private endpoint token=private-value"), transientFailure);
        doThrow(failure).when(workAssets).publishFiles(any(), anyLong(), any(), any());
        var logger = (Logger) LoggerFactory.getLogger(NovelDownloadService.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            assertThat(service.downloadBlocking(txtRequest(90L, null), "owner")).isFalse();
        } finally {
            logger.detachAppender(events);
            events.stop();
        }

        var status = service.getStatus(90L, "owner");
        String key = reason.messageKey();
        var hostMessages = org.mockito.Mockito.mock(MessageResolver.class);
        when(hostMessages.get(key)).thenReturn("Localized storage failure");
        assertThat(status.isFailed()).isTrue();
        assertThat(status.getErrorCode()).isEqualTo(key);
        assertThat(status.errorMessage(hostMessages)).isEqualTo("Localized storage failure")
                .doesNotContain("private-value", "private endpoint");
        assertThat(status.getStorageFailure().category()).isEqualTo(category);
        assertThat(status.getStorageFailure().retryAfterMillis()).isZero();
        assertThat(events.list).filteredOn(event -> event.getFormattedMessage().startsWith("Novel download storage failed:"))
                .singleElement().satisfies(event -> {
                    assertThat(event.getFormattedMessage()).contains("reason=" + reason)
                            .doesNotContain("private-value", "private endpoint");
                    assertThat(event.getThrowableProxy()).isNull();
                });
        verify(novelDatabase, never()).saveFileBaseName(anyLong(), anyString());
    }

    @Test
    @DisplayName("落盘失败只发布失败终态，不产生完成事件")
    void reportsPublicationFailure() throws Exception {
        org.mockito.Mockito.doAnswer(call -> {
            var tracker = WorkUploadProgress.CURRENT.get();
            tracker.schedule(10);
            tracker.acknowledge(4);
            throw new java.io.IOException("internal-probe C:/private/novel token=private-value");
        }).when(workAssets).publishFiles(any(), anyLong(), any(), any());
        assertThat(service.downloadBlocking(txtRequest(90L, null), null)).isFalse();
        assertThat(service.getStatus(90L).getUploadProgress()).isEqualTo(new WorkUploadProgress(4, 10));
        assertThat(service.getStatus(90L).getErrorMessage())
                .isEqualTo(NOVEL_MESSAGES.get("error.unexpected"))
                .doesNotContain("internal-probe", "private-value", "IOException");
        var events = org.mockito.ArgumentCaptor.forClass(
                top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadEvent.class);
        verify(downloadLifecycle, times(2)).publish(events.capture());
        assertThat(events.getAllValues()).extracting(event -> event.phase().name())
                .containsExactly("STARTED", "FAILED");
    }

    @Test
    @DisplayName("小说发布失败时保留旧正文，暂存图片不提前修改数据库")
    void failedPublicationPreservesExistingNovel() throws Exception {
        NovelDownloadRequest request = txtRequest(7L, null);
        assertThat(service.downloadBlocking(request, null)).isTrue();
        Path body;
        try (var files = Files.list(tempDir.resolve("novel-7"))) {
            body = files.filter(file -> file.toString().endsWith(".txt")).findFirst().orElseThrow();
        }
        String original = Files.readString(body);
        org.mockito.Mockito.clearInvocations(novelDatabase);
        request.setContent("replacement [uploadedimage:123]");
        request.getOther().setEmbeddedImages(Map.of("123", "https://i.pximg.net/embed.png"));
        when(pixivImageDownloader.downloadImage(any(), any(), any(), any(), any())).thenAnswer(call -> {
            Path stem = call.getArgument(2);
            assertThat(stem.getParent().getParent()).isEqualTo(tempDir.resolve("runtime/temp/download-staging"));
            Files.writeString(stem.resolveSibling(stem.getFileName() + ".png"), "image");
            return "png";
        });
        org.mockito.Mockito.doThrow(new java.io.IOException("publication failed"))
                .when(workAssets).publishFiles(any(), anyLong(), any(), any());
        assertThat(service.downloadBlocking(request, null)).isFalse();
        assertThat(Files.readString(body)).isEqualTo(original);
        assertThat(tempDir.resolve("novel-7/embed_123.png")).doesNotExist();
        verify(novelDatabase, never()).clearNovelImages(7L);
        verify(novelDatabase, never()).saveNovelImage(anyLong(), any(), any());
        try (var files = Files.list(tempDir.resolve("runtime/temp/download-staging"))) { assertThat(files).isEmpty(); }
    }

    @ParameterizedTest
    @ValueSource(strings = {"txt", "html", "epub"})
    @DisplayName("下载格式应同时决定输出扩展名与数据库格式")
    void shouldPersistRequestedFormat(String format) throws Exception {
        NovelDownloadRequest request = txtRequest(120L, null);
        request.getOther().setFormat(format);

        assertThat(service.downloadBlocking(request, null)).isTrue();
        try (var files = Files.list(tempDir.resolve("novel-120"))) {
            assertThat(files).anyMatch(path -> path.getFileName().toString().endsWith("." + format));
        }
        verify(novelDatabase).insertNovel(
                eq(120L), any(), any(), anyInt(), eq(format), anyLong(), any(), any(),
                any(), any(), anyLong(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), eq(180));
    }

    @Test
    @DisplayName("下载成功且带 rawMetaJson 时应旁路转发捕获")
    void shouldCaptureForwardedNovelWhenPresent() {
        boolean ok = service.downloadBlocking(txtRequest(101L, RAW_META), null);

        assertThat(ok).isTrue();
        verify(workMetadataCapture).captureForwarded(WorkType.NOVEL, 101L, RAW_META);
    }

    @Test
    @DisplayName("未带 rawMetaJson 时不应触发转发捕获")
    void shouldNotCaptureWhenRawMetaJsonAbsent() {
        boolean ok = service.downloadBlocking(txtRequest(102L, null), null);

        assertThat(ok).isTrue();
        verify(workMetadataCapture, never()).captureForwarded(any(), anyLong(), any());
        verify(novelDatabase, never()).clearNovelTags(102L);
    }

    @Test
    @DisplayName("下载完成后应通过核心端口记录作者、收藏关系与保存路径")
    void shouldRecordCoreFactsThroughPorts() {
        when(downloadConfig.directoryTemplate(null)).thenReturn(tempDir + "/{collection_name}/{collection_id}/{series_id}/{series_title}/{series_order}/novel-{artwork_id}");
        NovelDownloadRequest request = txtRequest(103L, null);
        request.getOther().setAuthorId(42L);
        request.getOther().setAuthorName("Writer");
        request.getOther().setCollectionId(7L);
        request.getOther().setSeriesId(42L);
        request.getOther().setSeriesTitle("系列/one");
        request.getOther().setSeriesOrder(0L);
        request.getOther().setUsername("来源/User");
        request.getOther().setFileNameTemplate("{collection_name}_{collection_id}_{series_id}_{series_name}_{series_order}_{username}_{artwork_id}");
        when(collectionDownloadRootResolver.resolve(7L, tempDir)).thenReturn(
                new CollectionDownloadRootResolver.Context(tempDir, "收藏😀/unsafe"));
        when(workCollectionMembership.addWork(WorkType.NOVEL, 7L, 103L)).thenReturn(true);

        boolean ok = service.downloadBlocking(request, "visitor-1");

        assertThat(ok).isTrue();
        verify(collectionDownloadRootResolver).resolve(7L, tempDir);
        verify(authorObservationService).observe(42L, "Writer");
        verify(workCollectionMembership).addWork(WorkType.NOVEL, 7L, 103L);
        assertThat(tempDir.resolve("收藏😀_unsafe/7/42/系列_one/0/novel-103/收藏😀_unsafe_7_42_系列_one_0_来源_User_103.txt")).exists();
        verify(novelDatabase).saveFileBaseName(103L, "收藏😀_unsafe_7_42_系列_one_0_来源_User_103");
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.NullSource
    @ValueSource(longs = 42L)
    @DisplayName("小说按元数据展开系列，缺省收藏夹与系列目录层可省略")
    void optionalDirectoryContexts(Long seriesId) throws Exception {
        when(downloadConfig.directoryTemplate(null)).thenReturn(tempDir + "/{collection_name}/{collection_id}/{series_id}/{series_name}/{series_title}/{series_order}/novel-{artwork_id}");
        var request = txtRequest(104L, null);
        request.getOther().setSeriesId(seriesId);
        request.getOther().setFileNameTemplate("{artwork_id}_{artwork_title}");

        assertThat(service.downloadBlocking(request, null)).isTrue();
        var folder = tempDir.resolve(seriesId == null ? "novel-104" : "42/novel-104");
        assertThat(folder.resolve("104_标题.txt")).exists();
        verify(downloadConfig).directoryTemplate(null);
        verify(downloadPathGuard).claimDirectoryIf(eq(WorkType.NOVEL), eq(104L), eq(folder), any());
        verifyNoInteractions(collectionDownloadRootResolver);
    }

    @Test
    @DisplayName("下载服务应把 R18G 分级写入小说记录")
    void shouldPersistNovelAgeRating() {
        NovelDownloadRequest request = txtRequest(108L, null);
        request.getOther().setXRestrict(2);

        boolean ok = service.downloadBlocking(request, null);

        assertThat(ok).isTrue();
        ArgumentCaptor<Integer> rating = ArgumentCaptor.forClass(Integer.class);
        verify(novelDatabase).insertNovel(
                eq(108L), any(), any(), anyInt(), any(), anyLong(), rating.capture(), any(),
                any(), any(), anyLong(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), eq(180));
        assertThat(rating.getValue()).isEqualTo(2);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void packetCancellationStopsAnAnonymousImageTransferAndReleasesTheDownloadSlot(boolean cover) throws Exception {
        var request = txtRequest(119L, null);
        request.getOther().setCoverUrl("https://i.pximg.net/novel-cover-master/cover.png");
        if (!cover) {
            request.setContent("[uploadedimage:123] [uploadedimage:456]");
            request.getOther().setEmbeddedImages(Map.of(
                    "123", "https://i.pximg.net/img-original/first.png",
                    "456", "https://i.pximg.net/img-original/second.png"));
        }
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        var tracker = new QueueTaskTracker("novel");
        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var downloader = newService(pool::execute, tracker);
            when(pixivImageDownloader.downloadImage(any(), any(), any(), isNull(), any()))
                    .thenAnswer(call -> {
                        PixivImageTransferObserver observer = call.getArgument(4);
                        observer.checkCancelled();
                        observer.onContentLength(20);
                        observer.onBytesTransferred(10);
                        cancelled.set(true);
                        observer.checkCancelled();
                        throw new AssertionError("cancelled media continued transferring");
                    });

            boolean completed = top.sywyar.pixivdownload.core.download.DownloadCancellation.call(
                    cancelled::get, () -> downloader.downloadBlocking(request, null));

            assertThat(completed).isFalse();
            verify(pixivImageDownloader).downloadImage(any(), any(), any(), isNull(), any());
            assertThat(downloader.getStatus(119L).isCancelled()).isTrue();
            var retention = ArgumentCaptor.forClass(Runnable.class);
            verify(taskScheduler).schedule(retention.capture(), any(Instant.class));
            retention.getValue().run();
            assertThat(tracker.activeTaskCount()).isZero();
            assertThat(downloader.downloadBlocking(txtRequest(120L, null), null)).isTrue();
        }
    }

    @Test
    @DisplayName("封面与正文内嵌图使用经验证的扩展并保留进度语义")
    void shouldKeepOwnedImageProjectionAndProgress() throws Exception {
        NovelDownloadRequest request = txtRequest(110L, null);
        request.setCookie("PHPSESSID=test");
        request.setContent("before [uploadedimage:123] after");
        request.getOther().setEmbeddedImages(Map.of(
                "123", "https://i.pximg.net/img-original/embed.gif"));
        request.getOther().setCoverUrl(
                "https://i.pximg.net/c/600x600/novel-cover-master/cover.png");
        when(pixivImageDownloader.downloadImage(any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    PixivImageTransferObserver observer = invocation.getArgument(4);
                    observer.onContentLength(20);
                    observer.onBytesTransferred(12);
                    URI source = invocation.getArgument(0);
                    String extension = source.getPath().endsWith(".gif") ? "gif" : "png";
                    Path stem = invocation.getArgument(2);
                    Files.writeString(stem.resolveSibling(stem.getFileName() + "." + extension), "image");
                    return extension;
                });

        boolean ok = service.downloadBlocking(request, null);

        assertThat(ok).isTrue();
        ArgumentCaptor<URI> sources = ArgumentCaptor.forClass(URI.class);
        ArgumentCaptor<URI> referers = ArgumentCaptor.forClass(URI.class);
        ArgumentCaptor<Path> targets = ArgumentCaptor.forClass(Path.class);
        verify(pixivImageDownloader, times(2)).downloadImage(
                sources.capture(), referers.capture(), targets.capture(), eq("PHPSESSID=test"), any());
        assertThat(sources.getAllValues())
                .extracting(URI::toString)
                .containsExactly(
                        "https://i.pximg.net/img-original/embed.gif",
                        "https://i.pximg.net/novel-cover-master/cover.png");
        assertThat(referers.getAllValues())
                .extracting(URI::toString)
                .containsOnly("https://www.pixiv.net/novel/show.php?id=110");
        assertThat(targets.getAllValues().get(0).getFileName().toString())
                .isEqualTo("embed_123");
        assertThat(targets.getAllValues().get(1).getFileName().toString())
                .endsWith("_thumb");
        verify(novelDatabase).saveNovelImage(110L, "123", "gif");
        verify(downloadLifecycle).reportProgress(any(), any(), eq(new DownloadTaskProgress(DownloadTaskProgress.Unit.IMAGES, 1, 1)));
        verify(downloadLifecycle).reportProgress(any(), any(), eq(new DownloadTaskProgress(DownloadTaskProgress.Unit.BYTES, 12, 20)));
        assertThat(service.getStatus(110L).getCoverTotalBytes()).isEqualTo(20);
        assertThat(service.getStatus(110L).getCoverDownloadedBytes()).isEqualTo(12);
    }

    @Test
    void logsNovelMediaFailuresWithWorkIdsOnly() throws Exception {
        var request = txtRequest(115L, null);
        request.setCookie("PHPSESSID=fixture-cookie");
        request.setContent("[uploadedimage:123]");
        request.getOther().setEmbeddedImages(Map.of("123", "https://i.pximg.net/image.png?token=fixture-query"));
        request.getOther().setCoverUrl("https://i.pximg.net/novel-cover-master/cover.png?token=fixture-query");
        when(pixivImageDownloader.downloadImage(any(), any(), any(), any(), any()))
                .thenThrow(new java.io.IOException("fixture-cookie fixture-query"));
        var logger = (Logger) LoggerFactory.getLogger(NovelDownloadMediaDownloader.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            assertThat(service.downloadBlocking(request, null)).isTrue();
            var messages = events.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(messages).anyMatch(message -> message.contains("Novel embedded image download failed")
                    && message.contains("novelId=115, imageId=123, errorType=IOException"));
            assertThat(messages).anyMatch(message -> message.contains("Novel cover download failed: novelId=115"));
            assertThat(messages).noneMatch(message -> message.contains("fixture-cookie") || message.contains("fixture-query"));
            assertThat(events.list).allMatch(event -> event.getThrowableProxy() == null);
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test
    @DisplayName("小说图片耗尽累计预算后不再下载封面")
    void shouldStopNovelImagesAfterTaskBudgetIsExhausted() throws Exception {
        NovelDownloadRequest request = txtRequest(111L, null);
        StringBuilder content = new StringBuilder();
        Map<String, String> images = new LinkedHashMap<>();
        for (int index = 0; index < 11; index++) {
            content.append("[uploadedimage:").append(index).append("]");
            images.put(Integer.toString(index),
                    "https://i.pximg.net/img-original/embed_" + index + ".jpg");
        }
        request.setContent(content.toString());
        request.getOther().setEmbeddedImages(images);
        request.getOther().setCoverUrl("https://i.pximg.net/novel-cover-master/cover.jpg");
        AtomicLong transferredBytes = new AtomicLong();
        when(pixivImageDownloader.downloadImage(any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    PixivImageTransferObserver observer = invocation.getArgument(4);
                    long maximumBytes = observer.maximumBytes();
                    transferredBytes.addAndGet(maximumBytes);
                    observer.onBytesTransferred(maximumBytes);
                    return "jpg";
                });

        boolean ok = service.downloadBlocking(request, null);

        assertThat(ok).isTrue();
        assertThat(transferredBytes).hasValue(PixivImageTransferObserver.MAX_TASK_BYTES);
        verify(pixivImageDownloader, times(11)).downloadImage(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("下载路径与文件名字典通过核心端口解析并写入小说记录")
    void shouldResolvePathAndFileNameFactsThroughCorePorts() {
        NovelDownloadRequest request = txtRequest(109L, null);
        request.getOther().setUserDownload(true);
        request.getOther().setUsername("reader");
        request.getOther().setAuthorId(42L);
        request.getOther().setAuthorName("Writer");
        request.getOther().setFileNameTemplate("{author_name}_{artwork_id}");
        when(workFileNameCatalog.getOrCreateTemplateId("{author_name}_{artwork_id}"))
                .thenReturn(17L);
        when(workFileNameCatalog.getOrCreateAuthorNameId("Writer")).thenReturn(23L);

        boolean ok = service.downloadBlocking(request, null);

        assertThat(ok).isTrue();
        Path root = tempDir.toAbsolutePath().normalize();
        Path downloadPath = root.resolve("reader").resolve("novel-109");
        verify(downloadPathGuard, times(2)).requireWithinRoot(root, downloadPath);
        verify(workFileNameCatalog).getOrCreateTemplateId("{author_name}_{artwork_id}");
        verify(workFileNameCatalog).getOrCreateAuthorNameId("Writer");
        verify(novelDatabase).insertNovel(
                eq(109L), any(), eq(downloadPath.toString()), anyInt(), any(), anyLong(), any(), any(),
                eq(42L), any(), eq(17L), eq(23L), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), eq(180));
    }

    @Test
    @DisplayName("转发捕获抛异常不影响已成功的下载")
    void shouldKeepDownloadSucceededWhenCaptureThrows() {
        doThrow(new RuntimeException("boom")).when(workMetadataCapture)
                .captureForwarded(any(), anyLong(), any());

        boolean ok = service.downloadBlocking(txtRequest(103L, RAW_META), null);

        assertThat(ok).isTrue();
        verify(workMetadataCapture).captureForwarded(eq(WorkType.NOVEL), eq(103L), any());
    }

    @Test
    @DisplayName("元数据明确缺库时下载不返回成功也不提交后续自动翻译")
    void shouldStopAfterUnavailableMetadataCapture() {
        var logger = (Logger) LoggerFactory.getLogger(NovelDownloadService.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            doThrow(new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException())
                    .when(workMetadataCapture).captureForwarded(any(), anyLong(), any());
            NovelDownloadRequest request = txtRequest(103L, RAW_META);
            request.getOther().setAutoTranslate(true);

            org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.downloadBlocking(request, null))
                    .isInstanceOf(top.sywyar.pixivdownload.core.database.DatabaseUnavailableException.class);
            assertThat(service.getStatus(103L).isFailed()).isTrue();
            org.mockito.Mockito.verifyNoInteractions(novelAutoTranslateService);
            assertThat(events.list).anyMatch(event -> event.getLevel() == ch.qos.logback.classic.Level.ERROR
                    && event.getFormattedMessage().contains("reason=database-unavailable"));
            assertThat(events.list).noneMatch(event -> event.getFormattedMessage().contains("Novel download completed:"));
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test
    @DisplayName("下载中取消保留取消终态并清理暂存文件")
    void cancellationPreservesTerminalStatus() throws Exception {
        LocaleContextHolder.setLocale(Locale.ENGLISH);
        when(workFileNameCatalog.getOrCreateTemplateId(any()))
                .thenThrow(new CancellationException("cancelled by task"));

        assertThat(service.downloadBlocking(txtRequest(112L, null), "owner-a")).isFalse();

        assertCancelled(service.getStatus(112L, "owner-a"));
        var events = ArgumentCaptor.forClass(
                top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadEvent.class);
        verify(downloadLifecycle, times(2)).publish(events.capture());
        assertThat(events.getAllValues()).extracting(event -> event.phase().name())
                .containsExactly("STARTED", "CANCELLED");
        verify(workAssets, never()).publishFiles(any(), anyLong(), any(), any());
        try (var files = Files.list(tempDir.resolve("runtime/temp/download-staging"))) {
            assertThat(files).isEmpty();
        }
    }

    @Test
    @DisplayName("按 owner 清理已完成状态不影响其它 owner，全部清理返回剩余状态数")
    void clearCompletedStatusesKeepsOwnerIsolation() {
        LocaleContextHolder.setLocale(Locale.ENGLISH);
        assertThat(service.downloadBlocking(txtRequest(113L, null), "owner-a")).isTrue();
        assertThat(service.downloadBlocking(txtRequest(113L, null), "owner-b")).isTrue();
        NovelDownloadStatus first = service.getStatus(113L, "owner-a");
        NovelDownloadStatus second = service.getStatus(113L, "owner-b");

        assertThat(service.forceClearDownloadsForOwner("owner-a")).isEqualTo(1);

        assertCancelled(first);
        assertThat(service.getStatus(113L, "owner-a")).isNull();
        assertThat(service.getStatus(113L, "owner-b")).isSameAs(second);
        assertThat(second.isCancelled()).isFalse();
        assertThat(service.forceClearDownloads()).isEqualTo(1);
        assertCancelled(second);
        assertThat(service.getStatus(113L)).isNull();
        assertThat(service.forceClearDownloads()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("取消回调抛错后仍清理匹配状态并原样传播错误")
    void cancellationFailureStillClearsMatchingStatuses(boolean allOwners) {
        LocaleContextHolder.setLocale(Locale.ENGLISH);
        QueueTaskTracker tracker = new QueueTaskTracker("novel");
        NovelDownloadService downloads = newService(Runnable::run, tracker);
        assertThat(downloads.downloadBlocking(txtRequest(114L, null), "owner-a")).isTrue();
        assertThat(downloads.downloadBlocking(txtRequest(115L, null), "owner-b")).isTrue();
        NovelDownloadStatus first = downloads.getStatus(114L, "owner-a");
        NovelDownloadStatus second = downloads.getStatus(115L, "owner-b");
        QueueTaskTracker.Task failing = tracker.prepareQueued(NovelQueueTaskOwners.download("owner-a"));
        LinkageError failure = new LinkageError("cancellation failed");
        failing.onCancellation(() -> { throw failure; });

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> {
            if (allOwners) downloads.forceClearDownloads();
            else downloads.forceClearDownloadsForOwner("owner-a");
        }).isSameAs(failure);

        assertCancelled(first);
        assertThat(downloads.getStatus(114L, "owner-a")).isNull();
        assertThat(tracker.isAccepting()).isTrue();
        if (allOwners) {
            assertCancelled(second);
            assertThat(downloads.getStatus(115L, "owner-b")).isNull();
            assertThat(tracker.activeTaskCount()).isZero();
        } else {
            assertThat(downloads.getStatus(115L, "owner-b")).isSameAs(second);
            assertThat(second.isCancelled()).isFalse();
            assertThat(tracker.activeTaskCount()).isEqualTo(1);
            assertThat(downloads.forceClearDownloads()).isEqualTo(1);
        }
    }

    private void assertCancelled(NovelDownloadStatus status) {
        assertThat(status.isCancelled()).isTrue();
        assertThat(status.isCompleted()).isTrue();
        assertThat(status.isFailed()).isFalse();
        assertThat(status.getStage()).isEqualTo("cancelled");
        assertThat(status.getErrorMessage()).isEqualTo(NOVEL_MESSAGES.get("download.cancelled"));
    }

    @Test
    @DisplayName("普通下载清空只取消下载任务并继续接收，不影响自动翻译")
    void ordinaryClearKeepsAutoTranslationTask() {
        QueueTaskTracker taskTracker = new QueueTaskTracker("novel");
        AtomicReference<Runnable> submittedDownload = new AtomicReference<>();
        AtomicInteger translationRuns = new AtomicInteger();
        QueueTaskTracker.Task translation = taskTracker.prepareQueued(
                NovelQueueTaskOwners.autoTranslate(900L));
        translation.bind(translationRuns::incrementAndGet);
        NovelDownloadService queued = newService(submittedDownload::set, taskTracker);
        queued.download(txtRequest(104L, null), "owner-a");

        assertThat(queued.forceClearDownloads()).isEqualTo(1);

        assertThat(taskTracker.isAccepting()).isTrue();
        assertThat(taskTracker.activeTaskCount()).isEqualTo(1);
        submittedDownload.get().run();
        translation.run();
        assertThat(translationRuns.get()).isEqualTo(1);
        assertThat(taskTracker.activeTaskCount()).isZero();
        assertThat(queued.getStatus(104L, "owner-a")).isNull();
    }

    @Test
    @DisplayName("无 owner 与字面 null 的下载清退键互不碰撞")
    void ownerKeysKeepNullAndLiteralNullSeparate() {
        QueueTaskTracker taskTracker = new QueueTaskTracker("novel");
        AtomicInteger literalRuns = new AtomicInteger();
        AtomicInteger adminRuns = new AtomicInteger();
        QueueTaskTracker.Task withoutOwner = taskTracker.prepareQueued(
                NovelQueueTaskOwners.download(null));
        QueueTaskTracker.Task literalNull = taskTracker.prepareQueued(
                NovelQueueTaskOwners.download("null"));
        QueueTaskTracker.Task admin = taskTracker.prepareQueued(
                NovelQueueTaskOwners.download("admin"));
        withoutOwner.bind(() -> { });
        literalNull.bind(literalRuns::incrementAndGet);
        admin.bind(adminRuns::incrementAndGet);
        NovelDownloadService queued = newService(Runnable::run, taskTracker);

        assertThat(queued.forceClearDownloadsForOwner(null)).isEqualTo(1);
        assertThat(taskTracker.activeTaskCount()).isEqualTo(2);

        withoutOwner.run();
        literalNull.run();
        admin.run();
        assertThat(literalRuns.get()).isEqualTo(1);
        assertThat(adminRuns.get()).isEqualTo(1);
        assertThat(taskTracker.activeTaskCount()).isZero();
    }

    @Test
    @DisplayName("按 owner 清空同时取消同命名空间的状态保留任务")
    void ownerClearCancelsStatusRetentionTask() {
        ScheduledFuture<?> retentionFuture = org.mockito.Mockito.mock(ScheduledFuture.class);
        org.mockito.Mockito.doReturn(retentionFuture).when(taskScheduler)
                .schedule(any(Runnable.class), any(Instant.class));

        assertThat(service.downloadBlocking(txtRequest(105L, null), "owner-a")).isTrue();
        assertThat(service.getStatus(105L, "owner-a")).isNotNull();

        assertThat(service.forceClearDownloadsForOwner("owner-a")).isEqualTo(1);
        verify(retentionFuture).cancel(false);
        assertThat(service.getStatus(105L, "owner-a")).isNull();
        assertThat(service.prepareQuiesceRuntimeTasks().isDrained()).isTrue();
    }

    @Test
    @DisplayName("提交后状态创建前 quiesce 应取消小说宿主任务")
    void shouldCancelPendingTaskBeforeStatusCreation() {
        AtomicReference<Runnable> submitted = new AtomicReference<>();
        QueueTaskTracker taskTracker = new QueueTaskTracker("novel");
        AtomicInteger translationRuns = new AtomicInteger();
        QueueTaskTracker.Task translation = taskTracker.prepareQueued(
                NovelQueueTaskOwners.autoTranslate(999L));
        translation.bind(translationRuns::incrementAndGet);
        NovelDownloadService queued = newService(submitted::set, taskTracker);

        queued.download(txtRequest(104L, null), "owner-a");
        assertThat(taskTracker.activeTaskCount()).isEqualTo(2);
        QueueGenerationDrain drain = queued.prepareQuiesceRuntimeTasks();
        queued.cancelQuiescedRuntimeTasks();
        submitted.get().run();
        translation.run();

        assertThat(drain.isDrained()).isTrue();
        assertThat(translationRuns.get()).isZero();
        assertThat(queued.getStatus(104L, "owner-a")).isNull();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> queued.download(txtRequest(105L, null), "owner-a"))
                .isInstanceOf(QueueNotAcceptingException.class)
                .satisfies(error -> assertThat(((QueueNotAcceptingException) error).queueType())
                        .isEqualTo("novel"));
    }

    @Test
    @DisplayName("小说父执行器拒绝提交时应归还 permit")
    void shouldReleasePermitWhenExecutorRejects() {
        RejectedExecutionException rejected = new RejectedExecutionException("full");
        NovelDownloadService rejecting = newService(task -> { throw rejected; });

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> rejecting.download(txtRequest(106L, null), null))
                .isSameAs(rejected);

        QueueGenerationDrain drain = rejecting.prepareQuiesceRuntimeTasks();
        rejecting.cancelQuiescedRuntimeTasks();
        assertThat(drain.isDrained()).isTrue();
    }

    @Test
    @DisplayName("运行中的小说任务必须等执行线程退出才归零")
    void shouldWaitForRunningDownloadToExit() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(workFileNameCatalog.getOrCreateTemplateId(any())).thenAnswer(invocation -> {
            entered.countDown();
            release.await();
            return 1L;
        });
        NovelDownloadService running = newService(task -> {
            Thread worker = new Thread(task, "novel-drain-test");
            worker.setDaemon(true);
            worker.start();
        });

        running.download(txtRequest(107L, null), null);
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        QueueGenerationDrain drain = running.prepareQuiesceRuntimeTasks();
        running.cancelQuiescedRuntimeTasks();
        assertThat(drain.awaitDrained(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(20))).isFalse();

        release.countDown();
        assertThat(drain.awaitDrained(System.nanoTime() + TimeUnit.SECONDS.toNanos(2))).isTrue();
    }
}
