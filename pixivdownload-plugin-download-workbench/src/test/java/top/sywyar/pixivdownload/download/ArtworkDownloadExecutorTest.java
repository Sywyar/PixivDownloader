package top.sywyar.pixivdownload.download;

import top.sywyar.pixivdownload.download.state.BatchPacing;
import top.sywyar.pixivdownload.core.download.ManualPacketExecution;
import top.sywyar.pixivdownload.core.download.DownloadStepProgress;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import top.sywyar.pixivdownload.core.asset.storage.WorkUploadProgress;

import top.sywyar.pixivdownload.plugin.api.download.task.DownloadTaskProgress;

import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.download.media.TestMediaTransactions;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;
import top.sywyar.pixivdownload.config.DownloadSettings;
import top.sywyar.pixivdownload.core.collection.CollectionDownloadRootResolver;
import top.sywyar.pixivdownload.core.collection.WorkCollectionMembership;
import top.sywyar.pixivdownload.core.download.InteractiveDownloadExecutionLane;
import top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadEvent;
import top.sywyar.pixivdownload.plugin.api.download.queue.QueueGenerationDrain;
import top.sywyar.pixivdownload.plugin.api.download.queue.QueueNotAcceptingException;
import top.sywyar.pixivdownload.plugin.api.download.queue.QueueTaskTracker;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopControlCenterAvailability;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopRunningTaskContribution;
import top.sywyar.pixivdownload.core.hash.ArtworkHashIndexMaintenance;
import top.sywyar.pixivdownload.core.pixiv.PixivBookmarkActions;
import top.sywyar.pixivdownload.core.pixiv.PixivImageDownloader;
import top.sywyar.pixivdownload.core.pixiv.PixivImageTransferObserver;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkAuthorLookup;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkDownloadCompletion;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkDownloadHistory;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkDownloadLookup;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkDownloadStatistics;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkDownloadStatistics.DailyOutcomes;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkSeriesObservation;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkSeriesObserver;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.model.WorkTag;
import top.sywyar.pixivdownload.core.work.service.AuthorObservationService;
import top.sywyar.pixivdownload.core.work.service.DownloadPathGuard;
import top.sywyar.pixivdownload.core.work.service.WorkMetadataCapture;
import top.sywyar.pixivdownload.download.request.DownloadRequest;
import top.sywyar.pixivdownload.download.web.LocalizedException;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.download.testsupport.WorkbenchTestMessages;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import top.sywyar.pixivdownload.core.artwork.download.PartialArtwork;
import top.sywyar.pixivdownload.core.asset.ArtworkMediaManifest;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("ArtworkDownloadExecutor 单元测试")
class ArtworkDownloadExecutorTest {
    private final java.util.concurrent.atomic.AtomicBoolean databaseAvailable = new java.util.concurrent.atomic.AtomicBoolean(true);
    private static final MessageResolver MESSAGES = WorkbenchTestMessages.messages();

    @TempDir
    Path tempDir;

    @Mock
    private DownloadSettings downloadSettings;
    @Mock
    private ApplicationEventPublisher eventPublisher;
    @Mock
    private ArtworkDownloadHistory artworkDownloadHistory;
    @Mock
    private ArtworkDownloadLookup artworkDownloadLookup;
    @Mock
    private ArtworkDownloadStatistics artworkDownloadStatistics;
    @Mock
    private PixivImageDownloader pixivImageDownloader;
    @Mock
    private TaskScheduler taskScheduler;
    @Mock
    private PixivBookmarkActions pixivBookmarkActions;
    @Mock
    private UgoiraService ugoiraService;
    @Mock
    private AuthorObservationService authorObservationService;
    @Mock
    private ArtworkAuthorLookup artworkAuthorLookup;
    @Mock
    private DownloadPathGuard downloadPathGuard;
    @Mock
    private CollectionDownloadRootResolver collectionDownloadRootResolver;
    @Mock
    private WorkCollectionMembership workCollectionMembership;
    @Mock
    private ArtworkSeriesObserver artworkSeriesObserver;
    @Mock
    private ArtworkHashIndexMaintenance artworkHashIndexMaintenance;
    @Mock
    private WorkMetadataCapture workMetadataCapture;
    @Mock
    private top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadLifecycle downloadLifecycle;
    private final top.sywyar.pixivdownload.download.media.MemoryMediaStore mediaStore = new top.sywyar.pixivdownload.download.media.MemoryMediaStore();
    @Mock private top.sywyar.pixivdownload.plugin.api.storage.RuntimePathProvider paths;
    @Mock private top.sywyar.pixivdownload.core.asset.storage.WorkStorageAccess storage;
    @org.mockito.Spy private TestMediaTransactions fileTransactions = new TestMediaTransactions();
    private BatchPacing pacing;
    private ArtworkDownloadExecutor artworkDownloadExecutor;
    private boolean realDelay;
    private final ConcurrentLinkedQueue<Long> delays = new ConcurrentLinkedQueue<>();
    private final InteractiveDownloadExecutionLane downloadTaskExecutor = Runnable::run;

    @BeforeEach
    void setUp() throws Exception {
        pacing = new BatchPacing(tempDir.resolve("pacing.json"));
        LocaleContextHolder.setLocale(Locale.US);
        lenient().when(ugoiraService.outputFormats(any())).thenReturn(List.of("webp"));
        lenient().when(paths.dataDirectory()).thenReturn(tempDir.resolve("runtime"));
        lenient().when(taskScheduler.schedule(any(Runnable.class), any(java.time.Instant.class)))
                .thenReturn(mock(ScheduledFuture.class));
        lenient().when(downloadPathGuard.reserveOutputs(anyLong(), anyCollection())).thenReturn(() -> {});
        lenient().when(downloadPathGuard.claimDirectoryIf(any(), anyLong(), any(), any()))
                .thenAnswer(call -> call.<java.util.function.BooleanSupplier>getArgument(3).getAsBoolean());
        lenient().when(artworkDownloadStatistics.today()).thenReturn(new DailyOutcomes(0, 0));
        artworkDownloadExecutor = newExecutor(downloadTaskExecutor);
    }

    @AfterEach
    void tearDown() {
        LocaleContextHolder.resetLocaleContext();
    }

    private ArtworkDownloadExecutor newExecutor(InteractiveDownloadExecutionLane taskExecutor) {
        return new ArtworkDownloadExecutor(downloadSettings, eventPublisher,
                artworkDownloadHistory, artworkDownloadLookup, artworkDownloadStatistics, pixivImageDownloader, taskScheduler, taskExecutor,
                pixivBookmarkActions, ugoiraService,
                new top.sywyar.pixivdownload.download.media.ImageOutputService(
                        mock(top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner.class), JsonMapper.builderWithJackson2Defaults().build(), mediaStore, new TestMediaTransactions()),
                authorObservationService, artworkAuthorLookup, downloadPathGuard,
                collectionDownloadRootResolver, workCollectionMembership,
                artworkSeriesObserver, artworkHashIndexMaintenance,
                workMetadataCapture, MESSAGES, downloadLifecycle, databaseAvailable::get, paths, fileTransactions,
                storage, pacing) {
            @Override
            void sleepCancellable(long millis, java.util.function.BooleanSupplier cancelled) {
                delays.add(millis);
                super.sleepCancellable(realDelay ? millis : 0L, cancelled);
            }
        };
    }

    @Test
    @DisplayName("重试退避期间再次检查取消请求")
    void retryDelayChecksCancellationBetweenSlices() {
        realDelay = true;
        AtomicInteger checks = new AtomicInteger();
        assertThatThrownBy(() -> artworkDownloadExecutor.sleepCancellable(2_000, () -> checks.incrementAndGet() > 1))
                .isInstanceOf(CancellationException.class);
    }

    @Test
    @DisplayName("重试退避收到中断时取消下载并恢复中断标记")
    void interruptedRetryKeepsInterruptStatus() {
        realDelay = true;
        try {
            assertThatThrownBy(() -> artworkDownloadExecutor.sleepCancellable(2_000, () -> {
                Thread.currentThread().interrupt();
                return false;
            })).isInstanceOf(CancellationException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    private ArtworkDownloadCompletion capturedDownloadCompletion() {
        org.mockito.ArgumentCaptor<ArtworkDownloadCompletion> completion =
                org.mockito.ArgumentCaptor.forClass(ArtworkDownloadCompletion.class);
        verify(artworkDownloadHistory).record(completion.capture());
        return completion.getValue();
    }

    @Test
    @DisplayName("后台下载失败保留终态与进度事件但不将内部诊断写入用户状态")
    void downloadFailureDoesNotExposeInternalDetails() {
        stubSuccessfulUgoiraDownload(true);
        doThrow(new IllegalStateException("internal-probe C:/private/download token=private-value"))
                .when(ugoiraService).stageUgoira(anyLong(), any(), any(), anyString(), any(), any(), any(), any(), any());
        var other = new DownloadRequest.Other();
        other.setUgoira(true);
        other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
        other.setUgoiraDelays(List.of(100));

        artworkDownloadExecutor.downloadImages(12345L, "test", List.of(other.getUgoiraZipUrl()),
                "https://www.pixiv.net/", other, null, null);

        DownloadStatus status = artworkDownloadExecutor.getDownloadStatus(12345L);
        assertThat(status.isCompleted()).isTrue();
        assertThat(status.isFailed()).isTrue();
        assertThat(status.getErrorMessage()).isEqualTo(MESSAGES.get(Locale.getDefault(), "error.unexpected"));
        assertThat(MESSAGES.get(status.getStatusMessageCode(), status.getStatusMessageArgs()))
                .doesNotContain("internal-probe", "private-value", "IllegalStateException");
        verify(eventPublisher, atLeastOnce()).publishEvent(any(DownloadProgressEvent.class));
    }

    private void stubSuccessfulUgoiraDownload(boolean flatFolder) {
        lenient().when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        lenient().when(downloadSettings.directoryTemplate(nullable(String.class))).thenAnswer(invocation ->
                tempDir + (!flatFolder && "user".equals(invocation.getArgument(0))
                        ? "/{username}/{R18}/{artwork_id}" : "/{artwork_id}"));
        lenient().doAnswer(call -> {
            Path stem = call.<Path>getArgument(2).resolve(call.<DownloadRequest.Other>getArgument(1).getFileNames().getFirst());
            Files.write(stem.resolveSibling(stem.getFileName() + ".webp"), new byte[]{1});
            call.<top.sywyar.pixivdownload.download.media.ImageOutputService.MediaSink>getArgument(7)
                    .save(0, stem, new ArtworkMediaManifest("zip", List.of("webp"), false, false));
            return 1;
        }).when(ugoiraService).stageUgoira(anyLong(), any(), any(), anyString(), any(), any(), any(), any(), any());
        lenient().when(artworkDownloadHistory.allocateRecordTime(0L)).thenReturn(1700000100L);
    }

    private void stubSuccessfulImageDownload(String sourceUrl, byte[] payload) throws Exception {
        doAnswer(invocation -> {
            Path fileStem = invocation.getArgument(2);
            PixivImageTransferObserver observer = invocation.getArgument(4);
            observer.checkCancelled();
            observer.onContentLength(payload.length);
            observer.onBytesTransferred(0L);
            Files.write(fileStem.resolveSibling(fileStem.getFileName() + ".jpg"), payload);
            observer.onBytesTransferred(payload.length);
            return "jpg";
        }).when(pixivImageDownloader).downloadImage(
                eq(URI.create(sourceUrl)), any(URI.class), any(Path.class), nullable(String.class), any());
    }

    @Test
    @DisplayName("手动下载包在下一张图片开始前应用更新后的等待间隔")
    void manualPacketUsesTheNewImageIntervalBeforeTheNextDownload() throws Exception {
        realDelay = true;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        var starts = new java.util.ArrayList<Long>();
        when(pixivImageDownloader.downloadImage(any(), any(), any(), nullable(String.class), any())).thenAnswer(call -> {
            starts.add(System.nanoTime());
            if (starts.size() == 2) pacing.update(JsonMapper.shared().readTree("{\"imageDelayMs\":90}"));
            Path stem = call.getArgument(2);
            Files.write(stem.resolveSibling(stem.getFileName() + ".jpg"), new byte[]{42});
            return "jpg";
        });
        var other = new DownloadRequest.Other();
        other.setDelayMs(60000);
        var urls = List.of("https://i.pximg.net/first.jpg", "https://i.pximg.net/second.jpg", "https://i.pximg.net/third.jpg");
        ManualPacketExecution.call(() -> artworkDownloadExecutor.downloadImagesBlocking(
                77L, "title", urls, "https://www.pixiv.net/artworks/77", other, null, "owner"));
        assertThat(starts).hasSize(3);
        assertThat(delays).endsWith(90L);
        assertThat(starts.get(2) - starts.get(1)).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(89));
    }

    @Test
    @DisplayName("第一页后数据库失效时不下载下一页或记录成功")
    void databaseFailureStopsInFlightPages() throws Exception {
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        when(pixivImageDownloader.downloadImage(any(), any(), any(), nullable(String.class), any()))
                .thenAnswer(call -> { databaseAvailable.set(false); return "jpg"; });
        var executor = newExecutor(Runnable::run);
        executor.downloadImages(77L, "title", List.of("https://i.pximg.net/first.jpg", "https://i.pximg.net/second.jpg"),
                "https://www.pixiv.net/artworks/77", new DownloadRequest.Other(), null, "owner");
        verify(pixivImageDownloader).downloadImage(any(), any(), any(), nullable(String.class), any());
        verify(artworkDownloadHistory, never()).record(any());
        assertThat(executor.getDownloadStatus(77L).isFailed()).isTrue();
    }

    @Test
    void publicationBusyPreservesRetryableStatusAndDoesNotReplayDownload() throws Exception {
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        stubSuccessfulImageDownload("https://i.pximg.net/fixture.jpg", new byte[]{1});
        doThrow(new top.sywyar.pixivdownload.core.database.DatabaseBusyException()).when(artworkDownloadHistory).record(any());
        var executor = newExecutor(Runnable::run);
        executor.downloadImages(78L, "title", List.of("https://i.pximg.net/fixture.jpg"),
                "https://www.pixiv.net/artworks/78", new DownloadRequest.Other(), null, "owner");
        var status = executor.getDownloadStatus(78L);
        assertThat(status.isFailed()).isTrue();
        assertThat(status.getErrorCode()).isEqualTo("DATABASE_BUSY");
        assertThat(status.getErrorMessageKey()).isEqualTo("download.error.database-busy");
        verify(downloadLifecycle).publish(argThat(event -> event != null
                && event.failureReason() == top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadEvent.FailureReason.DATABASE_BUSY));
        verify(artworkDownloadHistory).record(any());
        verify(pixivImageDownloader).downloadImage(any(), any(), any(), nullable(String.class), any());
    }

    @Test
    @DisplayName("历史写入后数据库失效时不执行后置收藏或索引维护")
    void databaseFailureStopsPostDownloadActions() throws Exception {
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        stubSuccessfulImageDownload("https://i.pximg.net/fixture.jpg", new byte[]{1});
        doAnswer(call -> { databaseAvailable.set(false); return null; }).when(artworkDownloadHistory).record(any());
        var options = new DownloadRequest.Other();
        options.setBookmark(true);
        var executor = newExecutor(Runnable::run);
        assertThatThrownBy(() -> executor.downloadImages(78L, "title", List.of("https://i.pximg.net/fixture.jpg"),
                "https://www.pixiv.net/artworks/78", options, null, "owner"))
                .isInstanceOf(top.sywyar.pixivdownload.core.database.DatabaseUnavailableException.class);
        verify(artworkDownloadHistory).record(any());
        verifyNoInteractions(pixivBookmarkActions, artworkHashIndexMaintenance, authorObservationService, artworkSeriesObserver);
        assertThat(executor.getDownloadStatus(78L).isFailed()).isTrue();
    }

    @Nested
    @DisplayName("队列生命周期")
    class QueueLifecycleTests {

        @ParameterizedTest
        @CsvSource({"true,true", "true,false", "false,true", "false,false"})
        @DisplayName("同步下载与提交拒绝在终结失败后保留致命主失败和原始诊断")
        void preservesFailureAcrossTermination(boolean blocking, boolean primaryFatal) {
            when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
            Throwable original = primaryFatal ? new ProbeVmError() : new IllegalStateException("original");
            Throwable termination = primaryFatal ? new IllegalArgumentException("termination") : new ProbeVmError();
            AtomicInteger terminated = new AtomicInteger();
            doAnswer(call -> {
                QueueTaskTracker.Task task = call.getArgument(1);
                task.onTermination(() -> {
                    terminated.incrementAndGet();
                    if (termination instanceof Error error) throw error;
                    throw (RuntimeException) termination;
                });
                throw original;
            }).when(downloadLifecycle).track(any(), any(), anyString(), eq("illust"), anyString(), anyBoolean(), any(Path.class));

            assertThatThrownBy(() -> {
                if (blocking) {
                    artworkDownloadExecutor.downloadImagesBlocking(1007L, "title", List.of(), null,
                            new DownloadRequest.Other(), null, "owner");
                } else {
                    artworkDownloadExecutor.downloadImages(1007L, "title", List.of(), null,
                            new DownloadRequest.Other(), null, "owner");
                }
            }).isSameAs(primaryFatal ? original : termination);
            assertThat((primaryFatal ? original : termination).getSuppressed())
                    .containsExactly(primaryFatal ? termination : original);
            assertThat(artworkDownloadExecutor.prepareQuiesceDownloads().isDrained()).isTrue();
            assertThat(terminated).hasValue(1);
        }

        @Test
        @DisplayName("提交失败的事件发布再失败时仍终结任务并保留全部诊断")
        void finishesRejectedTaskWhenFailurePublicationAlsoFails() {
            when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
            var original = new IllegalStateException("original");
            var publication = new ProbeVmError();
            var termination = new IllegalArgumentException("termination");
            doAnswer(call -> {
                call.<QueueTaskTracker.Task>getArgument(1).onTermination(() -> { throw termination; });
                throw original;
            }).when(downloadLifecycle).track(any(), any(), anyString(), eq("illust"), anyString(), anyBoolean(), any(Path.class));
            doThrow(publication).when(downloadLifecycle).publish(any());

            assertThatThrownBy(() -> artworkDownloadExecutor.downloadImages(1008L, "title", List.of(), null,
                    new DownloadRequest.Other(), null, "owner")).isSameAs(publication);
            assertThat(publication.getSuppressed()).containsExactly(original, termination);
            assertThat(artworkDownloadExecutor.prepareQuiesceDownloads().isDrained()).isTrue();
        }

        @Test
        @DisplayName("桌面快照只投影真实排队计数与尚未终结的下载状态")
        void desktopSnapshotProjectsOnlyActiveRuntimeFacts() throws Exception {
            AtomicReference<Runnable> submitted = new AtomicReference<>();
            ArtworkDownloadExecutor executor = newExecutor(submitted::set);
            String imageUrl = "https://i.pximg.net/img-original/img/2024/01/01/00/00/00/1000_p0.jpg";
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
            when(pixivImageDownloader.downloadImage(
                    eq(URI.create(imageUrl)), any(URI.class), any(Path.class), nullable(String.class), any()))
                    .thenAnswer(invocation -> {
                        entered.countDown();
                        assertThat(release.await(2, TimeUnit.SECONDS)).isTrue();
                        return "jpg";
                    });

            var metadata = new DownloadRequest.Other();
            metadata.setXRestrict(1);
            metadata.setAi(true);
            metadata.setIllustType(1);
            executor.downloadImages(1000L, "runtime title", List.of(imageUrl),
                    "https://www.pixiv.net/artworks/1000", metadata, null, "owner-a");

            assertThat(executor.snapshot().cards())
                    .filteredOn(card -> card.cardId().equals("waiting-queue"))
                    .singleElement()
                    .satisfies(card -> {
                        assertThat(card.primaryValue().fallback()).isEqualTo("1");
                        assertThat(card.availability()).isEqualTo(DesktopControlCenterAvailability.AVAILABLE);
                    });
            assertThat(executor.snapshot().runningTasks()).isEmpty();

            Thread worker = new Thread(submitted.get(), "desktop-download-snapshot-test");
            worker.start();
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

            assertThat(executor.getDownloadStatus(1000L)).satisfies(status -> {
                assertThat(status.isCompleted()).isFalse();
                assertThat(status.getTitle()).isEqualTo("runtime title");
                assertThat(status.getPresentationAttributes()).containsExactlyInAnyOrderEntriesOf(
                        java.util.Map.of("xRestrict", "1", "ai", "true", "illustType", "1"));
            });
            assertThat(executor.snapshot().runningTasks()).singleElement().satisfies(task -> {
                assertThat(task.taskId()).startsWith("illust:").doesNotContain("owner-a");
                assertThat(task.title().fallback()).isEqualTo("runtime title");
                assertThat(task.status()).isEqualTo(DesktopRunningTaskContribution.Status.RUNNING);
                assertThat(task.progress()).isZero();
            });

            release.countDown();
            worker.join(2_000);
            assertThat(worker.isAlive()).isFalse();
            assertThat(executor.getDownloadStatus(1000L)).isNotNull().satisfies(status ->
                    assertThat(status.isCompleted()).isTrue());
            assertThat(executor.snapshot().runningTasks()).isEmpty();
            assertThat(executor.snapshot().cards())
                    .filteredOn(card -> card.cardId().equals("waiting-queue"))
                    .singleElement()
                    .satisfies(card -> assertThat(card.primaryValue().fallback()).isEqualTo("0"));
        }

        @Test
        @DisplayName("桌面快照应投影持久化的今日下载数与成功率")
        void desktopSnapshotProjectsDailyOutcomes() {
            when(artworkDownloadStatistics.today()).thenReturn(new DailyOutcomes(3, 1));

            assertThat(artworkDownloadExecutor.snapshot().cards())
                    .filteredOn(card -> card.cardId().equals("today-downloads"))
                    .singleElement()
                    .satisfies(card -> {
                        assertThat(card.primaryValue().fallback()).isEqualTo("3");
                        assertThat(card.supportingText().fallback())
                                .isEqualTo("{0} completed, {1} failed today");
                        assertThat(card.availability())
                                .isEqualTo(DesktopControlCenterAvailability.AVAILABLE);
                    });
            assertThat(artworkDownloadExecutor.snapshot().cards())
                    .filteredOn(card -> card.cardId().equals("success-rate"))
                    .singleElement()
                    .satisfies(card -> {
                        assertThat(card.primaryValue().fallback()).isEqualTo("75%");
                        assertThat(card.availability())
                                .isEqualTo(DesktopControlCenterAvailability.AVAILABLE);
                    });
        }

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("提交后状态创建前 quiesce 应取消宿主任务且不发布残留状态")
        void shouldCancelPendingTaskBeforeStatusCreation() {
            when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
            AtomicReference<Runnable> submitted = new AtomicReference<>();
            ArtworkDownloadExecutor executor = newExecutor(submitted::set);

            executor.downloadImages(1001L, "title", List.of("https://i.pximg.net/a.jpg"),
                    "https://www.pixiv.net/artworks/1001", new DownloadRequest.Other(), null, "owner-a");
            QueueGenerationDrain drain = executor.prepareQuiesceDownloads();
            executor.cancelQuiescedDownloads();
            submitted.get().run();

            ConcurrentHashMap<String, DownloadStatus> statuses =
                    (ConcurrentHashMap<String, DownloadStatus>) ReflectionTestUtils
                            .getField(executor, "downloadStatusMap");
            assertThat(drain.isDrained()).isTrue();
            assertThat(statuses).isEmpty();
            assertThatThrownBy(() -> executor.downloadImages(1002L, "title", List.of("https://i.pximg.net/b.jpg"),
                    "https://www.pixiv.net/artworks/1002", new DownloadRequest.Other(), null, "owner-a"))
                    .isInstanceOf(QueueNotAcceptingException.class)
                    .satisfies(error -> assertThat(((QueueNotAcceptingException) error).queueType())
                            .isEqualTo("illust"));
        }

        @Test
        @DisplayName("父执行器拒绝提交时应归还 permit")
        void shouldReleasePermitWhenExecutorRejects() {
            when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
            RejectedExecutionException rejected = new RejectedExecutionException("full");
            ArtworkDownloadExecutor executor = newExecutor(task -> { throw rejected; });

            assertThatThrownBy(() -> executor.downloadImages(1003L, "title", List.of("https://i.pximg.net/c.jpg"),
                    "https://www.pixiv.net/artworks/1003", new DownloadRequest.Other(), null, null))
                    .isSameAs(rejected);

            QueueGenerationDrain drain = executor.prepareQuiesceDownloads();
            executor.cancelQuiescedDownloads();
            assertThat(drain.isDrained()).isTrue();
        }

        @Test
        @DisplayName("运行中的插画任务协作取消后必须等执行线程退出")
        void shouldWaitForRunningDownloadToExit() throws Exception {
            when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicBoolean blockFirstEvent =
                    new java.util.concurrent.atomic.AtomicBoolean(true);
            doAnswer(invocation -> {
                if (blockFirstEvent.compareAndSet(true, false)) {
                    entered.countDown();
                    release.await();
                }
                return null;
            }).when(eventPublisher).publishEvent(any());
            ArtworkDownloadExecutor executor = newExecutor(task -> {
                Thread worker = new Thread(task, "illust-drain-test");
                worker.setDaemon(true);
                worker.start();
            });

            executor.downloadImages(1004L, "title", List.of("https://i.pximg.net/d.jpg"),
                    "https://www.pixiv.net/artworks/1004", new DownloadRequest.Other(), null, null);
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

            QueueGenerationDrain drain = executor.prepareQuiesceDownloads();
            executor.cancelQuiescedDownloads();
            assertThat(drain.awaitDrained(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(20))).isFalse();

            release.countDown();
            assertThat(drain.awaitDrained(System.nanoTime() + TimeUnit.SECONDS.toNanos(2))).isTrue();
        }

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("tracker 致命取消与状态清理普通失败并存时保留致命主失败且完成清理")
        void shouldPreserveTrackerFatalAcrossStatusCleanupFailure() {
            QueueTaskTracker tracker = (QueueTaskTracker) ReflectionTestUtils
                    .getField(artworkDownloadExecutor, "taskTracker");
            QueueTaskTracker.Task task = tracker.prepareQueued("owner-a");
            ProbeVmError fatal = new ProbeVmError();
            task.onCancellation(() -> { throw fatal; });
            task.bind(() -> { });
            ConcurrentHashMap<String, DownloadStatus> statuses =
                    (ConcurrentHashMap<String, DownloadStatus>) ReflectionTestUtils
                            .getField(artworkDownloadExecutor, "downloadStatusMap");
            DownloadStatus status = new DownloadStatus(1005L, "title", 1);
            status.setOwnerUuid("owner-a");
            statuses.put("owner-a:1005", status);
            IllegalStateException cleanupFailure = new IllegalStateException("status-publish-failed");
            doThrow(cleanupFailure).when(eventPublisher).publishEvent(any());

            QueueGenerationDrain drain = artworkDownloadExecutor.prepareQuiesceDownloads();
            assertThatThrownBy(artworkDownloadExecutor::cancelQuiescedDownloads).isSameAs(fatal);

            assertThat(fatal.getSuppressed()).contains(cleanupFailure);
            assertThat(statuses).isEmpty();
            assertThat(drain.isDrained()).isTrue();
        }

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("普通 force clear 在任务取消失败后仍移除状态并保留致命主失败")
        void ordinaryForceClearStillCleansStatusesAfterCancellationFailure() {
            QueueTaskTracker tracker = (QueueTaskTracker) ReflectionTestUtils
                    .getField(artworkDownloadExecutor, "taskTracker");
            QueueTaskTracker.Task task = tracker.prepareQueued("owner-a");
            ProbeVmError fatal = new ProbeVmError();
            task.onCancellation(() -> { throw fatal; });
            task.bind(() -> { });
            ConcurrentHashMap<String, DownloadStatus> statuses =
                    (ConcurrentHashMap<String, DownloadStatus>) ReflectionTestUtils
                            .getField(artworkDownloadExecutor, "downloadStatusMap");
            DownloadStatus status = new DownloadStatus(1006L, "title", 1);
            status.setOwnerUuid("owner-a");
            statuses.put("owner-a:1006", status);
            IllegalStateException cleanupFailure = new IllegalStateException("ordinary-clear-publish-failed");
            doThrow(cleanupFailure).when(eventPublisher).publishEvent(any());

            assertThatThrownBy(artworkDownloadExecutor::forceClearDownloads).isSameAs(fatal);

            assertThat(fatal.getSuppressed()).contains(cleanupFailure);
            assertThat(statuses).isEmpty();
            assertThat(tracker.activeTaskCount()).isZero();
        }
    }

    @Nested
    @DisplayName("来源用户名目录变量")
    class ValidateUserDownloadFolderTests {

        @ParameterizedTest
        @ValueSource(strings = {"", " ", ".", ".."})
        @DisplayName("模板必需的来源用户名清洗后为空时拒绝下载")
        void shouldRejectUnsafeUsernameFolder(String username) {
            DownloadRequest.Other other = new DownloadRequest.Other();
            other.setUserDownload(true);
            other.setUsername(username);
            stubSuccessfulUgoiraDownload(false);
            assertThatThrownBy(() -> artworkDownloadExecutor.downloadImagesBlocking(123L, "title",
                    List.of("https://i.pximg.net/test.jpg"), "https://www.pixiv.net/", other, null, null))
                    .isInstanceOf(top.sywyar.pixivdownload.core.work.directory.DirectoryTemplateException.class);
        }

        @Test
        @DisplayName("来源用户名清洗为目录段，不能改变固定锚点")
        void shouldAcceptPlainUsernameFolder() {
            DownloadRequest.Other other = new DownloadRequest.Other();
            other.setUserDownload(true);
            other.setUsername("../reader");
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));
            stubSuccessfulUgoiraDownload(false);
            assertThat(artworkDownloadExecutor.downloadImagesBlocking(123L, "title",
                    List.of(other.getUgoiraZipUrl()), "https://www.pixiv.net/", other, null, null)).isTrue();
            assertThat(capturedDownloadCompletion().folder()).isEqualTo(tempDir.resolve(".._reader/123"));
        }
    }

    @Nested
    @DisplayName("download status ownership")
    class DownloadStatusOwnershipTests {

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("same artwork id is isolated by owner")
        void shouldIsolateSameArtworkIdByOwner() {
            ConcurrentHashMap<String, DownloadStatus> statuses =
                    (ConcurrentHashMap<String, DownloadStatus>) ReflectionTestUtils
                            .getField(artworkDownloadExecutor, "downloadStatusMap");
            DownloadStatus ownerA = new DownloadStatus(123L, "owner-a-title", 1, "owner-a");
            DownloadStatus ownerB = new DownloadStatus(123L, "owner-b-title", 1, "owner-b");
            statuses.put("owner-a:123", ownerA);
            statuses.put("owner-b:123", ownerB);

            assertThat(artworkDownloadExecutor.getDownloadStatus(123L, "owner-a", false)).isSameAs(ownerA);
            assertThat(artworkDownloadExecutor.getDownloadStatus(123L, "owner-b", false)).isSameAs(ownerB);
            assertThat(artworkDownloadExecutor.getDownloadStatus("owner-a", false)).containsExactly(123L);

            artworkDownloadExecutor.cancelDownload(123L, "owner-a", false);

            assertThat(ownerA.isCancelled()).isTrue();
            assertThat(ownerB.isCancelled()).isFalse();
        }

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("进度恢复过滤 owner 与终态，空身份不能读取或取消管理员任务")
        void activeMediaStatusDoesNotCrossOwners() {
            var statuses = (ConcurrentHashMap<String, DownloadStatus>) ReflectionTestUtils
                    .getField(artworkDownloadExecutor, "downloadStatusMap");
            var admin = new DownloadStatus(123L, "admin", 1);
            var owner = new DownloadStatus(123L, "owner", 1, "owner-a");
            var finished = new DownloadStatus(456L, "finished", 1, "owner-a");
            finished.setCompleted(true);
            statuses.put("admin:123", admin);
            statuses.put("owner-a:123", owner);
            statuses.put("owner-a:456", finished);
            owner.setCurrentImageIndex(0);
            owner.setImageProgress(ImageDownloadProgress.builder().phase("ffmpeg-waiting")
                    .processingStep(new top.sywyar.pixivdownload.download.media.ImageOutputService.Progress(
                            "ffmpeg-waiting", null, null, null).step()).build());
            assertThat(artworkDownloadExecutor.snapshot().runningTasks())
                    .anySatisfy(task -> {
                        assertThat(task.status()).isEqualTo(DesktopRunningTaskContribution.Status.QUEUED);
                        assertThat(task.supportingText().key()).isEqualTo("queue.media.waiting");
                        assertThat(task.progress()).isNull();
                    });
            assertThat(artworkDownloadExecutor.activeStatuses("owner-a", false)).containsExactly(owner);
            assertThat(artworkDownloadExecutor.activeStatuses(null, true)).containsExactlyInAnyOrder(owner, admin);
            assertThat(artworkDownloadExecutor.activeStatuses(null, false)).isEmpty();
            assertThat(artworkDownloadExecutor.getDownloadStatus(123L, null, false)).isNull();
            assertThat(artworkDownloadExecutor.getDownloadStatus(123L, "other", false)).isNull();
            artworkDownloadExecutor.cancelDownload(123L, null, false);
            artworkDownloadExecutor.cancelDownload(123L, "other", false);
            assertThat(admin.isCancelled()).isFalse();
            assertThat(owner.isCancelled()).isFalse();
        }

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("force clear removes only matching owner statuses")
        void shouldForceClearOnlyMatchingOwnerStatuses() {
            ConcurrentHashMap<String, DownloadStatus> statuses =
                    (ConcurrentHashMap<String, DownloadStatus>) ReflectionTestUtils
                            .getField(artworkDownloadExecutor, "downloadStatusMap");
            DownloadStatus ownerA = new DownloadStatus(123L, "owner-a-title", 1, "owner-a");
            DownloadStatus ownerB = new DownloadStatus(123L, "owner-b-title", 1, "owner-b");
            statuses.put("owner-a:123", ownerA);
            statuses.put("owner-b:123", ownerB);

            int cleared = artworkDownloadExecutor.forceClearDownloadsForOwner("owner-a");

            assertThat(cleared).isEqualTo(1);
            assertThat(ownerA.isCancelled()).isTrue();
            assertThat(ownerA.isCompleted()).isTrue();
            assertThat(statuses).containsOnlyKeys("owner-b:123");
            assertThat(ownerB.isCancelled()).isFalse();
            verify(eventPublisher).publishEvent(argThat(event -> event instanceof DownloadProgressEvent progress
                    && progress.getArtworkId().equals(123L)
                    && progress.getDownloadStatus().isCancelled()));
        }
    }

    // ========== validatePixivUrl (SSRF 防护) ==========

    @Nested
    @DisplayName("validatePixivUrl - SSRF 防护")
    class ValidatePixivUrlTests {

        @Test
        @DisplayName("合法的 Pixiv 图片 URL 应通过校验")
        void shouldAcceptValidPixivUrl() {
            assertThatCode(() -> ArtworkDownloadExecutor.validatePixivUrl(
                    "https://i.pximg.net/img-original/img/2024/01/01/00/00/00/12345_p0.jpg"
            )).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("null 和空字符串应跳过校验")
        void shouldSkipNullOrBlank() {
            assertThatCode(() -> ArtworkDownloadExecutor.validatePixivUrl(null)).doesNotThrowAnyException();
            assertThatCode(() -> ArtworkDownloadExecutor.validatePixivUrl("")).doesNotThrowAnyException();
            assertThatCode(() -> ArtworkDownloadExecutor.validatePixivUrl("   ")).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("HTTP 协议应被拒绝（仅允许 HTTPS）")
        void shouldRejectHttpUrl() {
            assertThatThrownBy(() -> ArtworkDownloadExecutor.validatePixivUrl(
                    "http://i.pximg.net/img/12345.jpg"
            )).isInstanceOf(LocalizedException.class)
              .satisfies(error -> assertThat(((LocalizedException) error).messageCode())
                      .isEqualTo("download.url.https-only"))
              .hasMessageContaining("只允许 HTTPS 协议");
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "https://evil.com/img.jpg",
                "https://pximg.net.evil.com/img.jpg",
                "https://notpximg.net/img.jpg",
                "https://example.com/fake.pximg.net/img.jpg"
        })
        @DisplayName("非 pximg.net 域名应被拒绝")
        void shouldRejectNonPixivDomain(String url) {
            assertThatThrownBy(() -> ArtworkDownloadExecutor.validatePixivUrl(url))
                    .isInstanceOf(LocalizedException.class)
                    .satisfies(error -> assertThat(((LocalizedException) error).messageCode())
                            .isEqualTo("download.url.host.not-allowed"))
                    .hasMessageContaining("域名不在白名单内");
        }

        @Test
        @DisplayName("FTP 等非 HTTPS 协议应被拒绝")
        void shouldRejectFtpProtocol() {
            assertThatThrownBy(() -> ArtworkDownloadExecutor.validatePixivUrl(
                    "ftp://i.pximg.net/img.jpg"
            )).isInstanceOf(LocalizedException.class)
              .satisfies(error -> assertThat(((LocalizedException) error).messageCode())
                      .isEqualTo("download.url.https-only"))
              .hasMessageContaining("只允许 HTTPS 协议");
        }

        @Test
        @DisplayName("无效 URL 格式应被拒绝")
        void shouldRejectInvalidUrl() {
            assertThatThrownBy(() -> ArtworkDownloadExecutor.validatePixivUrl(
                    "not a url at all %%"
            )).isInstanceOf(LocalizedException.class)
              .satisfies(error -> assertThat(((LocalizedException) error).messageCode())
                      .isEqualTo("download.url.invalid"));
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "https://i.pximg.net/img-master/img/2024/01/01/00/00/00/12345_p0_master1200.jpg",
                "https://i-f.pximg.net/img-original/img/2024/01/01/00/00/00/12345_p0.png",
                "https://public-img-zip.pximg.net/works/12345/2024/01/01/00/00/00/12345_ugoira600x600.zip"
        })
        @DisplayName("各种合法 pximg.net 子域名应通过")
        void shouldAcceptVariousPixivSubdomains(String url) {
            assertThatCode(() -> ArtworkDownloadExecutor.validatePixivUrl(url))
                    .doesNotThrowAnyException();
        }
    }

    // ========== getDownloadStatus ==========

    @Nested
    @DisplayName("getDownloadStatus")
    class GetDownloadStatusTests {

        @Test
        @DisplayName("不存在的作品ID应返回 null")
        void shouldReturnNullForUnknownArtwork() {
            assertThat(artworkDownloadExecutor.getDownloadStatus(99999L)).isNull();
        }

        @Test
        @DisplayName("getDownloadStatus() 无参版本应返回空列表（无活跃下载时）")
        void shouldReturnEmptyListWhenNoActiveDownloads() {
            List<Long> active = artworkDownloadExecutor.getDownloadStatus();
            assertThat(active).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        @SuppressWarnings("unchecked")
        @DisplayName("状态较多时仍完整去重并按当前身份返回作品")
        void shouldReturnEveryVisibleArtwork(boolean admin) throws Exception {
            var statuses = (ConcurrentHashMap<String, DownloadStatus>) ReflectionTestUtils
                    .getField(artworkDownloadExecutor, "downloadStatusMap");
            int count = 8192;
            for (long id = 1; id <= count; id++) {
                statuses.put("owner-b:" + id, new DownloadStatus(id, "other", 1, "owner-b"));
                if (id % 2 == 1) {
                    var own = new DownloadStatus(id, "own", 1, "owner-a");
                    own.setCompleted(true);
                    statuses.put("owner-a:" + id, own);
                }
            }
            var expected = java.util.stream.LongStream.rangeClosed(1, count)
                    .filter(id -> admin || id % 2 == 1).boxed().toList();
            var pool = new java.util.concurrent.ForkJoinPool(4);
            try {
                var actual = pool.submit(() -> admin
                                ? artworkDownloadExecutor.getDownloadStatus()
                                : artworkDownloadExecutor.getDownloadStatus("owner-a", false))
                        .get(10, TimeUnit.SECONDS);
                assertThat(actual.size()).isEqualTo(expected.size());
                assertThat(actual).containsExactlyInAnyOrderElementsOf(expected);
                assertThat(artworkDownloadExecutor.getDownloadStatus("owner-a", true))
                        .containsExactlyInAnyOrderElementsOf(java.util.stream.LongStream.rangeClosed(1, count)
                                .boxed().toList());
                assertThat(artworkDownloadExecutor.getDownloadStatus(null, false)).isEmpty();
                assertThat(artworkDownloadExecutor.getDownloadStatus("missing-owner", false)).isEmpty();
            } finally {
                pool.shutdownNow();
                assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    // ========== cancelDownload ==========

    @Nested
    @DisplayName("cancelDownload")
    class CancelDownloadTests {

        @Test
        @DisplayName("取消不存在的下载任务应无异常")
        void shouldNotThrowWhenCancellingNonExistentDownload() {
            assertThatCode(() -> artworkDownloadExecutor.cancelDownload(99999L))
                    .doesNotThrowAnyException();
        }
    }

    @Nested
    @DisplayName("author handling")
    class AuthorHandlingTests {

        @BeforeEach
        void setupDownloadPath() {
            stubSuccessfulUgoiraDownload(true);
        }

        @Test
        @DisplayName("authorId 为空时应触发异步补齐")
        void shouldLookupMissingAuthorWhenAuthorIdMissing() {
            DownloadRequest.Other other = new DownloadRequest.Other();
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));

            artworkDownloadExecutor.downloadImages(12345L, "test", List.of("https://public-img-zip.pximg.net/test.zip"),
                    "https://www.pixiv.net/", other, "cookie=value", null);

            verify(artworkAuthorLookup).resolveMissing(12345L, "cookie=value");
            verify(authorObservationService, never()).observe(anyLong(), any());
        }

        @Test
        @DisplayName("authorId 非空时应上报作者信息")
        void shouldObserveAuthorWhenAuthorIdPresent() {
            DownloadRequest.Other other = new DownloadRequest.Other();
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));
            other.setAuthorId(999L);
            other.setAuthorName("author");

            artworkDownloadExecutor.downloadImages(12345L, "test", List.of("https://public-img-zip.pximg.net/test.zip"),
                    "https://www.pixiv.net/", other, null, null);

            verify(authorObservationService).observe(999L, "author");
            verifyNoInteractions(artworkAuthorLookup);
        }

        @Test
        @DisplayName("作者信息记录异常不应阻断下载记录")
        void shouldIgnoreAuthorRecordFailure() {
            DownloadRequest.Other other = new DownloadRequest.Other();
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));
            other.setAuthorId(999L);
            doThrow(new RuntimeException("boom")).when(authorObservationService).observe(999L, null);

            artworkDownloadExecutor.downloadImages(12345L, "test", List.of("https://public-img-zip.pximg.net/test.zip"),
                    "https://www.pixiv.net/", other, null, null);

            ArtworkDownloadCompletion record = capturedDownloadCompletion();
            assertThat(record.artworkId()).isEqualTo(12345L);
            assertThat(record.folder()).isEqualTo(tempDir.resolve("12345").toAbsolutePath());
            assertThat(record.authorId()).isEqualTo(999L);
        }
    }

    @Nested
    @DisplayName("series handling")
    class SeriesHandlingTests {

        @BeforeEach
        void setupDownloadPath() {
            stubSuccessfulUgoiraDownload(true);
        }

        @Test
        @DisplayName("应把已知系列事实与短生命周期凭证分开提交")
        void submitsKnownSeriesObservationWithoutEmbeddingCredential() {
            DownloadRequest.Other other = new DownloadRequest.Other();
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));
            other.setSeriesId(7L);
            other.setSeriesTitle("series");
            other.setSeriesDescription("description");
            other.setSeriesCoverUrl("https://i.pximg.net/cover.jpg");
            other.setAuthorId(8L);

            artworkDownloadExecutor.downloadImages(
                    12345L,
                    "title",
                    List.of("https://public-img-zip.pximg.net/test.zip"),
                    "https://www.pixiv.net/",
                    other,
                    "credential",
                    null
            );

            org.mockito.ArgumentCaptor<ArtworkSeriesObservation> observation =
                    org.mockito.ArgumentCaptor.forClass(ArtworkSeriesObservation.class);
            verify(artworkSeriesObserver).observe(observation.capture(), eq("credential"));
            assertThat(observation.getValue()).isEqualTo(new ArtworkSeriesObservation(
                    12345L,
                    true,
                    7L,
                    "series",
                    8L,
                    "description",
                    "https://i.pximg.net/cover.jpg"
            ));
            assertThat(observation.getValue().toString()).doesNotContain("credential");
        }

        @Test
        @DisplayName("明确非漫画且无系列时应禁止联网补齐")
        void disablesMissingSeriesLookupForKnownNonManga() {
            DownloadRequest.Other other = new DownloadRequest.Other();
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));
            other.setIllustType(0);

            artworkDownloadExecutor.downloadImages(
                    12346L,
                    "title",
                    List.of("https://public-img-zip.pximg.net/test.zip"),
                    "https://www.pixiv.net/",
                    other,
                    null,
                    null
            );

            verify(artworkSeriesObserver).observe(
                    argThat(observation -> observation.artworkId() == 12346L
                            && !observation.lookupWhenMissing()
                            && observation.seriesId() == null),
                    isNull()
            );
        }
    }

    @Nested
    @DisplayName("xRestrict 子目录分支")
    class XRestrictDirectoryTests {

        @BeforeEach
        void setupDownloadPath() {
            stubSuccessfulUgoiraDownload(false);
        }

        private DownloadRequest.Other userOther(int xRestrict) {
            DownloadRequest.Other other = new DownloadRequest.Other();
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));
            other.setUserDownload(true);
            other.setUsername("alice");
            other.setXRestrict(xRestrict);
            return other;
        }

        @Test
        @DisplayName("xRestrict==1 时下载目录应进入 R18 子目录")
        void shouldRouteToR18WhenXRestrictIsOne() {
            DownloadRequest.Other other = userOther(1);

            artworkDownloadExecutor.downloadImages(12345L, "title", List.of("https://public-img-zip.pximg.net/test.zip"),
                    "https://www.pixiv.net/", other, null, null);

            Path expected = tempDir.resolve("alice").resolve("R18").resolve("12345");
            ArtworkDownloadCompletion record = capturedDownloadCompletion();
            assertThat(record.artworkId()).isEqualTo(12345L);
            assertThat(record.folder()).isEqualTo(expected.toAbsolutePath());
            assertThat(record.restriction()).isEqualTo(1);
        }

        @Test
        @DisplayName("xRestrict==2 时下载目录应进入 R18G 子目录")
        void shouldRouteToR18gWhenXRestrictIsTwo() {
            DownloadRequest.Other other = userOther(2);

            artworkDownloadExecutor.downloadImages(22345L, "title", List.of("https://public-img-zip.pximg.net/test.zip"),
                    "https://www.pixiv.net/", other, null, null);

            Path expected = tempDir.resolve("alice").resolve("R18G").resolve("22345");
            ArtworkDownloadCompletion record = capturedDownloadCompletion();
            assertThat(record.artworkId()).isEqualTo(22345L);
            assertThat(record.folder()).isEqualTo(expected.toAbsolutePath());
            assertThat(record.restriction()).isEqualTo(2);
        }

        @Test
        @DisplayName("xRestrict==0 时不应再插入 R18/R18G 子目录")
        void shouldNotAddR18FolderWhenSafeWork() {
            DownloadRequest.Other other = userOther(0);

            artworkDownloadExecutor.downloadImages(32345L, "title", List.of("https://public-img-zip.pximg.net/test.zip"),
                    "https://www.pixiv.net/", other, null, null);

            Path expected = tempDir.resolve("alice").resolve("32345");
            ArtworkDownloadCompletion record = capturedDownloadCompletion();
            assertThat(record.artworkId()).isEqualTo(32345L);
            assertThat(record.folder()).isEqualTo(expected.toAbsolutePath());
            assertThat(record.restriction()).isZero();
        }

        @Test
        @DisplayName("User 模式回退默认模板时不隐式追加用户名或分级目录")
        void shouldRespectFlatFolderEvenWhenXRestrictIsR18g() {
            when(downloadSettings.directoryTemplate("user")).thenReturn(tempDir + "/{artwork_id}");
            DownloadRequest.Other other = userOther(2);

            artworkDownloadExecutor.downloadImages(42345L, "title", List.of("https://public-img-zip.pximg.net/test.zip"),
                    "https://www.pixiv.net/", other, null, null);

            Path expected = tempDir.resolve("42345");
            ArtworkDownloadCompletion record = capturedDownloadCompletion();
            assertThat(record.artworkId()).isEqualTo(42345L);
            assertThat(record.folder()).isEqualTo(expected.toAbsolutePath());
            assertThat(record.restriction()).isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("collection download root")
    class CollectionDownloadRootTests {

        @BeforeEach
        void setupDownloadPath() {
            stubSuccessfulUgoiraDownload(true);
        }

        @Test
        @DisplayName("收藏夹只替换模式模板前缀，目录与文件名共用同一次收藏夹快照")
        void collectionPreservesSelectedTemplateSuffix() {
            when(downloadSettings.directoryTemplate("user")).thenReturn(tempDir + "/{username}/{R18}/{artwork_id}/pages");
            var other = new DownloadRequest.Other();
            other.setAcquisitionMode("user");
            other.setUsername("reader");
            other.setAuthorName("different author");
            other.setXRestrict(2);
            other.setCollectionId(7L);
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));
            when(collectionDownloadRootResolver.resolve(7L, tempDir)).thenReturn(
                    new CollectionDownloadRootResolver.Context(tempDir.resolve("favorites"), "snapshot"));
            artworkDownloadExecutor.downloadImages(12345L, "title", List.of(other.getUgoiraZipUrl()),
                    "https://www.pixiv.net/", other, null, null);
            assertThat(capturedDownloadCompletion().folder()).isEqualTo(tempDir.resolve("favorites/reader/R18G/12345/pages"));
            verify(collectionDownloadRootResolver, times(1)).resolve(7L, tempDir);
        }

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.NullSource
        @org.junit.jupiter.params.provider.ValueSource(strings = {"series", "search", "quick", "single-import"})
        @DisplayName("按实际请求模式选择独立模板，系列元数据不改变来源")
        void explicitModeOverridesWithoutInferringSeries(String mode) {
            when(downloadSettings.directoryTemplate(mode)).thenReturn(tempDir + "/selected/{series_id}/{series_name}/{series_order}/works-{artwork_id}/content");
            var other = new DownloadRequest.Other();
            other.setAcquisitionMode(mode);
            other.setSeriesId(8L);
            other.setSeriesTitle("系列/one");
            other.setSeriesOrder(0L);
            other.setUsername("来源/User");
            other.setAuthorName("Author");
            other.setFileNameTemplate("{series_id}_{series_title}_{series_order}_{username}_{author_name}_{artwork_id}");
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));
            artworkDownloadExecutor.downloadImages(12345L, "title", List.of(other.getUgoiraZipUrl()),
                    "https://www.pixiv.net/", other, null, null);
            var completion = capturedDownloadCompletion();
            assertThat(completion.folder()).isEqualTo(tempDir.resolve("selected/8/系列_one/0/works-12345/content"));
            assertThat(completion.fileNames()).containsExactly("8_系列_one_0_来源_User_Author_12345");
            assertThat(other.getFileNames()).isEqualTo(completion.fileNames());
            verify(downloadSettings).directoryTemplate(mode);
        }

        @Test
        @DisplayName("无收藏夹和系列时省略对应目录层并保留默认文件名")
        void missingContextsOmitDirectoryLayers() {
            when(downloadSettings.directoryTemplate(null)).thenReturn(tempDir + "/{collection_name}/{collection_id}/{series_id}/{series_name}/{series_title}/{series_order}/{R18}/{artwork_id}");
            var other = new DownloadRequest.Other();
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));
            artworkDownloadExecutor.downloadImages(12345L, "title", List.of(other.getUgoiraZipUrl()),
                    "https://www.pixiv.net/", other, null, null);
            var record = capturedDownloadCompletion();
            assertThat(record.folder()).isEqualTo(tempDir.resolve("12345"));
            assertThat(record.fileNames()).containsExactly("12345_p0");
            verifyNoInteractions(collectionDownloadRootResolver);
        }

        @Test
        @DisplayName("批量下载指定收藏夹时应使用收藏夹下载根目录")
        void shouldUseCollectionDownloadRootWhenCollectionIdIsProvided() {
            when(downloadSettings.directoryTemplate(null)).thenReturn(tempDir + "/{collection_name}/{collection_id}/{artwork_id}");
            DownloadRequest.Other other = new DownloadRequest.Other();
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));
            other.setCollectionId(7L);
            other.setFileNameTemplate("{collection_name}_{collection_id}_{artwork_id}_p{page}");
            Path collectionRoot = tempDir.resolve("收藏😀");
            when(collectionDownloadRootResolver.resolve(7L, tempDir)).thenReturn(
                    new CollectionDownloadRootResolver.Context(collectionRoot, "收藏😀/unsafe"));

            artworkDownloadExecutor.downloadImages(12345L, "test", List.of("https://public-img-zip.pximg.net/test.zip"),
                    "https://www.pixiv.net/", other, null, null);

            Path expectedPath = collectionRoot.resolve("收藏😀_unsafe/7/12345");
            verify(ugoiraService).stageUgoira(
                    eq(12345L),
                    same(other),
                    argThat(path -> !path.equals(expectedPath)),
                    eq("https://www.pixiv.net/"),
                    isNull(),
                    any(),
                    any(),
                    any(),
                    any()
            );
            ArtworkDownloadCompletion record = capturedDownloadCompletion();
            assertThat(record.artworkId()).isEqualTo(12345L);
            assertThat(record.folder()).isEqualTo(expectedPath.toAbsolutePath());
            assertThat(record.fileNames()).containsExactly("收藏😀_unsafe_7_12345_p0");
            assertThat(other.getFileNames()).isEqualTo(record.fileNames());
            verify(workCollectionMembership).addWork(WorkType.ARTWORK, 7L, 12345L);
        }
    }

    @Nested
    @DisplayName("前端转发原始 meta 旁路捕获")
    class ForwardedMetaCaptureTests {

        @BeforeEach
        void setupDownloadPath() {
            stubSuccessfulUgoiraDownload(true);
        }

        private DownloadRequest.Other ugoiraOther() {
            DownloadRequest.Other other = new DownloadRequest.Other();
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));
            return other;
        }

        @Test
        @DisplayName("下载成功且带 rawMetaJson 时应旁路转发捕获")
        void shouldCaptureForwardedMetaWhenPresent() {
            DownloadRequest.Other other = ugoiraOther();
            other.setRawMetaJson("{\"uploadDate\":\"2026-06-06T21:27:00+00:00\"}");

            artworkDownloadExecutor.downloadImages(12345L, "title", List.of("https://public-img-zip.pximg.net/test.zip"),
                    "https://www.pixiv.net/", other, null, null);

            verify(workMetadataCapture).captureForwarded(WorkType.ARTWORK, 12345L,
                    "{\"uploadDate\":\"2026-06-06T21:27:00+00:00\"}");
        }

        @Test
        @DisplayName("未带 rawMetaJson 时不应触发转发捕获")
        void shouldNotCaptureWhenRawMetaJsonAbsent() {
            artworkDownloadExecutor.downloadImages(22345L, "title", List.of("https://public-img-zip.pximg.net/test.zip"),
                    "https://www.pixiv.net/", ugoiraOther(), null, null);

            verify(workMetadataCapture, never()).captureForwarded(any(), anyLong(), any());
        }

        @Test
        @DisplayName("元数据写入明确缺库时同步下载不返回成功且保留已写历史")
        void shouldPropagateUnavailableMetadataAfterDownload() {
            var logger = (Logger) LoggerFactory.getLogger(ArtworkDownloadExecutor.class);
            var events = new ListAppender<ILoggingEvent>();
            events.start();
            logger.addAppender(events);
            try {
                DownloadRequest.Other other = ugoiraOther();
                other.setRawMetaJson("{\"illustTitle\":\"fixture\"}");
                doThrow(new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException())
                        .when(workMetadataCapture).captureForwarded(any(), anyLong(), any());

                assertThatThrownBy(() -> artworkDownloadExecutor.downloadImagesBlocking(12345L, "title",
                        List.of("https://public-img-zip.pximg.net/test.zip"), "https://www.pixiv.net/", other, null, null))
                        .isInstanceOf(top.sywyar.pixivdownload.core.database.DatabaseUnavailableException.class);
                assertThat(capturedDownloadCompletion().artworkId()).isEqualTo(12345L);
                assertThat(events.list).anyMatch(event -> event.getLevel() == ch.qos.logback.classic.Level.ERROR
                        && event.getFormattedMessage().contains("reason=database-unavailable"));
                assertThat(events.list).noneMatch(event -> event.getFormattedMessage().contains("Download completed:"));
            } finally {
                logger.detachAppender(events);
                events.stop();
            }
        }
    }

    // ========== DownloadStatus ==========

    @Nested
    @DisplayName("DownloadStatus")
    class DownloadStatusTests {

        @Test
        @DisplayName("初始状态应正确")
        void shouldHaveCorrectInitialState() {
            DownloadStatus status = new DownloadStatus(12345L, "测试", 5);

            assertThat(status.getArtworkId()).isEqualTo(12345L);
            assertThat(status.getTitle()).isEqualTo("测试");
            assertThat(status.getTotalImages()).isEqualTo(5);
            assertThat(status.getDownloadedCount()).isZero();
            assertThat(status.getCurrentImageIndex()).isEqualTo(-1);
            assertThat(status.isCompleted()).isFalse();
            assertThat(status.isFailed()).isFalse();
            assertThat(status.isCancelled()).isFalse();
        }

        @Test
        @DisplayName("进度百分比计算")
        void shouldCalculateProgressPercentage() {
            DownloadStatus status = new DownloadStatus(1L, "test", 10);
            assertThat(status.getProgressPercentage()).isEqualTo(0.0);

            status.setDownloadedCount(5);
            assertThat(status.getProgressPercentage()).isEqualTo(50.0);

            status.setDownloadedCount(10);
            assertThat(status.getProgressPercentage()).isEqualTo(100.0);
        }

        @Test
        @DisplayName("totalImages 为 0 时进度百分比应为 0")
        void shouldReturnZeroProgressWhenNoImages() {
            DownloadStatus status = new DownloadStatus(1L, "test", 0);
            assertThat(status.getProgressPercentage()).isEqualTo(0.0);
        }

        @Test
        @DisplayName("状态描述应随状态变化")
        void shouldReturnCorrectStatusDescription() {
            DownloadStatus status = new DownloadStatus(1L, "test", 5);

            assertThat(status.getStatusMessageCode()).isEqualTo("download.status.pending");
            assertThat(MESSAGES.get(status.getStatusMessageCode(), status.getStatusMessageArgs()))
                    .isEqualTo("Waiting to start");

            status.setCurrentImageIndex(2);
            assertThat(status.getStatusMessageCode()).isEqualTo("download.status.in-progress");
            assertThat(MESSAGES.get(status.getStatusMessageCode(), status.getStatusMessageArgs()))
                    .isEqualTo("Downloading (3/5)");

            status.setCompleted(true);
            status.setSuccessCount(5);
            assertThat(status.getStatusMessageCode()).isEqualTo("download.status.completed");
            assertThat(MESSAGES.get(status.getStatusMessageCode(), status.getStatusMessageArgs()))
                    .isEqualTo("Completed (5/5)");

            status.setCompleted(false);
            status.setCancelled(true);
            assertThat(status.getStatusMessageCode()).isEqualTo("download.status.cancelled");
            assertThat(MESSAGES.get(status.getStatusMessageCode(), status.getStatusMessageArgs()))
                    .isEqualTo("Cancelled");

            status.setCancelled(false);
            status.setFailed(true);
            status.setErrorMessage("Network timeout");
            assertThat(status.getStatusMessageCode()).isEqualTo("download.status.failed");
            assertThat(MESSAGES.get(status.getStatusMessageCode(), status.getStatusMessageArgs()))
                    .isEqualTo("Failed: Network timeout");
        }
    }

    @Nested
    @DisplayName("普通图片下载落盘")
    class PartTempFileTests {
        @Test
        @DisplayName("准入规则拒绝时不产生网络请求、目录或下载历史")
        void rejectsBeforeSideEffects() {
            doThrow(new top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadAdmissionRejectedException())
                    .when(downloadLifecycle).checkAdmission(any());
            assertThatThrownBy(() -> artworkDownloadExecutor.downloadImages(12345L, "title", List.of(IMAGE_URL),
                    "https://www.pixiv.net/", new DownloadRequest.Other(), null, null))
                    .isInstanceOf(top.sywyar.pixivdownload.download.web.LocalizedException.class);
            verifyNoInteractions(pixivImageDownloader);
            verify(artworkDownloadHistory, never()).record(any());
            verify(downloadLifecycle, never()).publish(any());
            assertThat(tempDir.resolve("12345")).doesNotExist();
        }

        private static final String IMAGE_URL =
                "https://i.pximg.net/img-original/img/2024/01/01/00/00/00/12345_p0.jpg";

        @BeforeEach
        void setupDownloadPath() {
            lenient().when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
            lenient().when(downloadSettings.directoryTemplate("user")).thenReturn(tempDir + "/{username}/{R18}/{artwork_id}");
            lenient().when(artworkDownloadHistory.allocateRecordTime(0L)).thenReturn(1700000100L);
        }

        @Test
        @DisplayName("下载执行器完整发布转换阶段并在媒体保存后才计入成功")
        void mediaOutputProgressPrecedesDownloadCompletion() throws Exception {
            var bytes = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(17, 13,
                    java.awt.image.BufferedImage.TYPE_INT_RGB), "jpg", bytes);
            stubSuccessfulImageDownload(IMAGE_URL, bytes.toByteArray());
            var media = new java.util.ArrayList<ImageDownloadProgress>();
            doAnswer(invocation -> {
                Object event = invocation.getArgument(0);
                if (event instanceof DownloadProgressEvent progress) {
                    var status = progress.getDownloadStatus();
                    var image = status.getImageProgress();
                    image = image == null || image.getProcessing() == null ? null : image.getProcessing().get(0);
                    if (image != null && (media.isEmpty() || media.get(media.size() - 1) != image)) {
                        media.add(image);
                        assertThat(status.isCompleted()).isFalse();
                        assertThat(status.getDownloadedCount()).isZero();
                        assertThat(image.getDownloadedBytes()).isNull();
                        assertThat(image.getProgress()).isNull();
                    }
                }
                return null;
            }).when(eventPublisher).publishEvent(any(org.springframework.context.ApplicationEvent.class));
            top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner runner =
                    (tool, args, cwd, output, limit, timeout, cancelled, progress) -> {
                        progress.accept(top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner.Phase.WAITING);
                        progress.accept(top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner.Phase.RUNNING);
                        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(17, 13,
                                java.awt.image.BufferedImage.TYPE_INT_RGB), "png", output.toFile());
                        return "";
                    };
            ReflectionTestUtils.setField(artworkDownloadExecutor, "imageOutputService",
                    new top.sywyar.pixivdownload.download.media.ImageOutputService(runner, JsonMapper.builderWithJackson2Defaults().build(), new top.sywyar.pixivdownload.download.media.MemoryMediaStore(), new TestMediaTransactions()));
            var other = new DownloadRequest.Other();
            other.setMediaOutputEnabled(true);
            other.setImageFormats("png");
            assertThat(artworkDownloadExecutor.downloadImagesBlocking(12345L, "title", List.of(IMAGE_URL),
                    "https://www.pixiv.net/", other, null, null)).isTrue();
            assertThat(media).extracting(ImageDownloadProgress::getPhase)
                    .containsExactly("verifying", "ffmpeg-waiting", "ffmpeg", "verifying", "finalizing");
            var status = artworkDownloadExecutor.getDownloadStatus(12345L);
            assertThat(status.isCompleted()).isTrue();
            assertThat(status.getDownloadedCount()).isEqualTo(1);
            assertThat(status.getImageProgress()).isNull();
            assertThat(capturedDownloadCompletion().extensions()).containsExactly("png");
        }

        @Test
        @DisplayName("下载与转码重叠且两张背压阻止第三张下载，全部输出后才写历史并清理原图")
        void pipelineOverlapsAndBoundsInFlightImages() throws Exception {
            exercisePipeline(false);
        }

        @Test
        @DisplayName("停用作品队列必须等待转码线程退出且保留原图，不写历史")
        void pipelineQuiesceDrainsBeforeReturning() throws Exception {
            exercisePipeline(true);
        }

        private void exercisePipeline(boolean cancel) throws Exception {
            var firstEncoding = new CountDownLatch(1);
            var bothEncoding = new CountDownLatch(2);
            var release = new CountDownLatch(1);
            var downloaded = new AtomicInteger();
            var separateProgress = new java.util.concurrent.atomic.AtomicBoolean();
            var sources = new java.util.concurrent.CopyOnWriteArrayList<Path>();
            var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
            var pixels = new java.awt.image.BufferedImage(17, 13, java.awt.image.BufferedImage.TYPE_INT_RGB);
            when(pixivImageDownloader.downloadImage(any(), any(), any(), nullable(String.class), any()))
                    .thenAnswer(invocation -> {
                        int number = downloaded.incrementAndGet();
                        if (number == 2) assertThat(firstEncoding.await(5, TimeUnit.SECONDS)).isTrue();
                        Path stem = invocation.getArgument(2);
                        Path source = stem.resolveSibling(stem.getFileName() + ".jpg");
                        javax.imageio.ImageIO.write(pixels, "jpg", source.toFile());
                        sources.add(source);
                        PixivImageTransferObserver observer = invocation.getArgument(4);
                        observer.onContentLength(Files.size(source));
                        observer.onBytesTransferred(Files.size(source));
                        return "jpg";
                    });
            doAnswer(invocation -> {
                if (invocation.getArgument(0) instanceof DownloadProgressEvent event) {
                    var image = event.getDownloadStatus().getImageProgress();
                    if (image != null && Integer.valueOf(2).equals(image.getImageNumber())
                            && image.getProcessing() != null && !image.getProcessing().isEmpty()) {
                        separateProgress.set(true);
                    }
                }
                return null;
            }).when(eventPublisher).publishEvent(any(org.springframework.context.ApplicationEvent.class));
            top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner runner =
                    (tool, args, cwd, output, limit, timeout, cancelled, progress) -> {
                        progress.accept(top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner.Phase.RUNNING);
                        firstEncoding.countDown();
                        bothEncoding.countDown();
                        boolean interrupted = false;
                        while (release.getCount() > 0) {
                            try { release.await(50, TimeUnit.MILLISECONDS); }
                            catch (InterruptedException ex) { interrupted = true; }
                        }
                        if (interrupted) Thread.currentThread().interrupt();
                        if (cancelled.getAsBoolean()) throw new java.util.concurrent.CancellationException();
                        javax.imageio.ImageIO.write(pixels, "png", output.toFile());
                        return "";
                    };
            ReflectionTestUtils.setField(artworkDownloadExecutor, "imageOutputService",
                    new top.sywyar.pixivdownload.download.media.ImageOutputService(runner, JsonMapper.builderWithJackson2Defaults().build(), new top.sywyar.pixivdownload.download.media.MemoryMediaStore(), new TestMediaTransactions()));
            var other = new DownloadRequest.Other();
            other.setMediaOutputEnabled(true);
            other.setImageFormats("png");
            var urls = List.of(IMAGE_URL, IMAGE_URL.replace("p0", "p1"), IMAGE_URL.replace("p0", "p2"));
            var result = worker.submit(() -> artworkDownloadExecutor.downloadImagesBlocking(
                    12345L, "pipeline", urls, "https://www.pixiv.net/", other, null, "owner"));
            try {
                assertThat(bothEncoding.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(downloaded.get()).isEqualTo(2);
                assertThat(separateProgress.get()).isTrue();
                assertThat(result.isDone()).isFalse();
                verify(artworkDownloadHistory, never()).record(any());
                if (cancel) {
                    Path folder = Path.of(artworkDownloadExecutor.getDownloadStatus(12345L, "owner", false).getDownloadPath());
                    QueueGenerationDrain drain = artworkDownloadExecutor.prepareQuiesceDownloads();
                    artworkDownloadExecutor.cancelQuiescedDownloads();
                    assertThat(drain.awaitDrained(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(150))).isFalse();
                    assertThat(result.isDone()).isFalse();
                    release.countDown();
                    assertThat(result.get(5, TimeUnit.SECONDS)).isFalse();
                    assertThat(drain.awaitDrained(System.nanoTime() + TimeUnit.SECONDS.toNanos(1))).isTrue();
                    assertThat(downloaded.get()).isEqualTo(2);
                    Path originals = tempDir.resolve("runtime/artwork-rebuild/12345-originals");
                    for (int page = 0; page < sources.size(); page++) {
                        assertThat(originals.resolve(Integer.toString(page))).isNotEmptyFile();
                        assertThat(folder.resolve(sources.get(page).getFileName())).doesNotExist();
                    }
                    verify(artworkDownloadHistory, never()).record(any());
                } else {
                    release.countDown();
                    assertThat(result.get(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(downloaded.get()).isEqualTo(3);
                    assertThat(capturedDownloadCompletion().extensions()).containsExactly("png");
                    assertThat(sources).noneMatch(Files::exists);
                }
                try (var files = Files.walk(tempDir)) {
                    assertThat(files.filter(path -> path.getFileName().toString().startsWith(".media-"))).isEmpty();
                }
            } finally {
                release.countDown();
                worker.shutdownNow();
                assertThat(worker.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }

        @Test
        @DisplayName("异步转码失败保留原图并拒绝写入完成历史")
        void pipelineFailurePreservesOriginal() throws Exception {
            var bytes = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(17, 13,
                    java.awt.image.BufferedImage.TYPE_INT_RGB), "jpg", bytes);
            stubSuccessfulImageDownload(IMAGE_URL, bytes.toByteArray());
            top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner runner =
                    (tool, args, cwd, output, limit, timeout, cancelled, progress) -> {
                        throw new IOException("encoding failed");
                    };
            ReflectionTestUtils.setField(artworkDownloadExecutor, "imageOutputService",
                    new top.sywyar.pixivdownload.download.media.ImageOutputService(runner, JsonMapper.builderWithJackson2Defaults().build(), new top.sywyar.pixivdownload.download.media.MemoryMediaStore(), new TestMediaTransactions()));
            var other = new DownloadRequest.Other();
            other.setMediaOutputEnabled(true);
            other.setImageFormats("png");
            assertThat(artworkDownloadExecutor.downloadImagesBlocking(12345L, "failed", List.of(IMAGE_URL),
                    "https://www.pixiv.net/", other, null, null)).isFalse();
            var status = artworkDownloadExecutor.getDownloadStatus(12345L);
            assertThat(status.isFailed()).isTrue();
            assertThat(status.getDownloadedCount()).isZero();
            assertThat(status.getImageProgress()).isNull();
            Path original = tempDir.resolve("runtime/artwork-rebuild/12345-originals/0");
            assertThat(Files.readAllBytes(original)).isEqualTo(bytes.toByteArray());
            assertThat(Path.of(status.getDownloadPath()).resolve(other.getFileNames().get(0) + ".jpg")).doesNotExist();
            verify(artworkDownloadHistory, never()).record(any());
        }

        @Test
        @DisplayName("下载成功后最终文件就位且不残留临时文件")
        void shouldRenamePartToFinalAndLeaveNoTempFile() throws Exception {
            byte[] payload = {1, 2, 3, 4, 5};
            stubSuccessfulImageDownload(IMAGE_URL, payload);
            when(downloadLifecycle.options(any(), any())).thenReturn(java.util.Map.of("fileNameTemplate", "hooked"));

            var receipt = artworkDownloadExecutor.submitImages(null, 12345L, "title", List.of(IMAGE_URL),
                    "https://www.pixiv.net/", new DownloadRequest.Other(), null, null);

            var events = org.mockito.ArgumentCaptor.forClass(
                    top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadEvent.class);
            var order = org.mockito.Mockito.inOrder(downloadLifecycle, artworkDownloadHistory);
            order.verify(downloadLifecycle).checkAdmission(any());
            order.verify(downloadLifecycle).track(any(), any(), isNull(), eq("illust"), eq("title"), eq(true), eq(tempDir.resolve("12345")));
            order.verify(downloadLifecycle).publish(events.capture());
            order.verify(artworkDownloadHistory).record(any());
            order.verify(downloadLifecycle).publish(events.capture());
            assertThat(events.getAllValues()).extracting(event -> event.phase().name())
                    .containsExactly("STARTED", "COMPLETED");
            assertThat(events.getAllValues()).extracting(event -> event.attempt().attemptId())
                    .containsOnly(receipt.attemptId());

            Path artworkDir = tempDir.resolve("12345");
            try (var stream = Files.list(artworkDir)) {
                List<Path> files = stream.toList();
                assertThat(files).hasSize(1);
                Path finalFile = files.get(0);
                assertThat(finalFile.getFileName().toString()).isEqualTo("hooked.jpg");
                assertThat(Files.readAllBytes(finalFile)).containsExactly(payload);
            }
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = "   ")
        @DisplayName("空 Referer 应回退到 Pixiv 首页")
        void shouldFallbackToPixivHomeForBlankReferer(String referer) throws Exception {
            byte[] payload = {6, 7, 8};
            stubSuccessfulImageDownload(IMAGE_URL, payload);

            boolean succeeded = artworkDownloadExecutor.downloadImagesBlocking(
                    22345L, "title", List.of(IMAGE_URL), referer,
                    new DownloadRequest.Other(), null, null);

            assertThat(succeeded).isTrue();
            verify(pixivImageDownloader).downloadImage(
                    eq(URI.create(IMAGE_URL)),
                    eq(URI.create("https://www.pixiv.net/")),
                    any(Path.class), isNull(), any());
        }

        @Test
        @DisplayName("图片端口返回失败后应退避并重试")
        void shouldRetryWhenImagePortReturnsFalse() throws Exception {
            LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
            String url = IMAGE_URL + "?signed=fixture-query";
            byte[] payload = {9, 10};
            AtomicInteger attempts = new AtomicInteger();
            when(pixivImageDownloader.downloadImage(
                    eq(URI.create(url)), any(URI.class), any(Path.class),
                    nullable(String.class), any()))
                    .thenAnswer(invocation -> {
                        if (attempts.incrementAndGet() == 1) {
                            return null;
                        }
                        Path fileStem = invocation.getArgument(2);
                        Files.write(fileStem.resolveSibling(fileStem.getFileName() + ".jpg"), payload);
                        return "jpg";
                    });

            var logger = (Logger) LoggerFactory.getLogger(ArtworkDownloadExecutor.class);
            var events = new ListAppender<ILoggingEvent>();
            events.start();
            logger.addAppender(events);
            try {
                boolean succeeded = artworkDownloadExecutor.downloadImagesBlocking(
                        32345L, "title", List.of(url), "https://www.pixiv.net/",
                        new DownloadRequest.Other(), null, null);
                assertThat(succeeded).isTrue();
                assertThat(attempts).hasValue(2);
                assertThat(delays).containsExactly(2_000L);
                var messages = events.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
                assertThat(messages).anyMatch(message -> message.contains("artworkId=32345 page=1")
                        && message.contains("reason=TRANSFER_INCOMPLETE"));
                assertThat(messages).anyMatch(message -> message.contains("Download completed"));
                assertThat(messages).noneMatch(message -> message.contains("fixture-query") || message.contains(tempDir.toString()));
                var status = artworkDownloadExecutor.getDownloadStatus(32345L);
                assertThat(MESSAGES.get(status.getStatusMessageCode(), status.getStatusMessageArgs())).contains("已完成");
            } finally {
                logger.detachAppender(events);
                events.stop();
            }
        }

        @Test
        @DisplayName("图片端口抛出瞬时异常后应重试并成功")
        @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
        void shouldRetryAfterTransientImagePortException(org.springframework.boot.test.system.CapturedOutput output) throws Exception {
            byte[] payload = {11, 12};
            AtomicInteger attempts = new AtomicInteger();
            when(pixivImageDownloader.downloadImage(
                    eq(URI.create(IMAGE_URL)), any(URI.class), any(Path.class),
                    nullable(String.class), any()))
                    .thenAnswer(invocation -> {
                        if (attempts.incrementAndGet() == 1) {
                            throw new IOException("private-transport-detail");
                        }
                        Path fileStem = invocation.getArgument(2);
                        Files.write(fileStem.resolveSibling(fileStem.getFileName() + ".jpg"), payload);
                        return "jpg";
                    });

            boolean succeeded = artworkDownloadExecutor.downloadImagesBlocking(
                    42345L, "title", List.of(IMAGE_URL), "https://www.pixiv.net/",
                    new DownloadRequest.Other(), null, null);

            assertThat(succeeded).isTrue();
            assertThat(attempts).hasValue(2);
            assertThat(output.getAll()).contains("reason=IOException")
                    .doesNotContain(IMAGE_URL, "private-transport-detail");
        }

        @Test
        @DisplayName("单个多页作品耗尽累计图片预算后不再发起后续传输")
        void shouldStopAfterArtworkImageBudgetIsExhausted() throws Exception {
            List<String> imageUrls = java.util.stream.IntStream.range(0, 12)
                    .mapToObj(index -> "https://i.pximg.net/img-original/budget_p" + index + ".jpg")
                    .toList();
            List<Long> maxima = new java.util.ArrayList<>();
            when(pixivImageDownloader.downloadImage(any(URI.class), any(URI.class), any(Path.class),
                    nullable(String.class), any()))
                    .thenAnswer(invocation -> {
                        PixivImageTransferObserver observer = invocation.getArgument(4);
                        long maximumBytes = observer.maximumBytes();
                        maxima.add(maximumBytes);
                        observer.onContentLength(maximumBytes);
                        observer.onBytesTransferred(maximumBytes);
                        return "jpg";
                    });

            boolean succeeded = artworkDownloadExecutor.downloadImagesBlocking(
                    52345L, "title", imageUrls, "https://www.pixiv.net/",
                    new DownloadRequest.Other(), null, null);

            assertThat(succeeded).isFalse();
            assertThat(maxima).hasSize(11);
            assertThat(maxima).allMatch(maximum -> maximum <= PixivImageTransferObserver.MAX_IMAGE_BYTES);
            assertThat(maxima.stream().mapToLong(Long::longValue).sum())
                    .isEqualTo(PixivImageTransferObserver.MAX_TASK_BYTES);
            verify(artworkDownloadHistory, never()).record(any());
        }
    }

    @Nested
    @DisplayName("下载历史兼容容错")
    class DownloadHistoryCompatibilityTests {

        @Test
        @DisplayName("授权前不提交下载，截断后记录可重建的实际长度")
        void pathChoicePrecedesDownloadAndRecordsLength() {
            when(downloadPathGuard.pathSupport(any())).thenReturn(
                    new top.sywyar.pixivdownload.core.work.service.DownloadPathLimits(90, 0, true)::accepts);
            DownloadRequest.Other other = new DownloadRequest.Other();
            other.setFileNameTemplate("{artwork_title}");
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));
            String title = "作品".repeat(90);
            assertThatThrownBy(() -> artworkDownloadExecutor.downloadImagesBlocking(
                    52347L, title, List.of(other.getUgoiraZipUrl()), "https://www.pixiv.net/", other, null, null))
                    .isInstanceOf(top.sywyar.pixivdownload.core.work.service.DownloadPathPlan.NeedsAction.class);
            verify(artworkDownloadHistory, never()).record(any());
            other.setPathOverflowAction("TRUNCATE");
            assertThat(artworkDownloadExecutor.downloadImagesBlocking(
                    52347L, title, List.of(other.getUgoiraZipUrl()), "https://www.pixiv.net/", other, null, null)).isTrue();
            assertThat(capturedDownloadCompletion().fileNameMaxLength()).isBetween(1, 90);
        }

        @BeforeEach
        void setupDownloadPath() {
            stubSuccessfulUgoiraDownload(true);
        }

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("标签列表中的 null 元素应被忽略且保留其它标签")
        void shouldIgnoreNullTagElements() {
            DownloadRequest.Other other = new DownloadRequest.Other();
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));
            other.setTags(java.util.Arrays.asList(
                    null, new WorkTag(7L, "tag", "translated")));

            artworkDownloadExecutor.downloadImages(
                    52345L, "title", List.of("https://public-img-zip.pximg.net/test.zip"),
                    "https://www.pixiv.net/", other, null, null);

            ArtworkDownloadCompletion record = capturedDownloadCompletion();
            assertThat(record.tags()).singleElement().satisfies(tag -> {
                assertThat(tag.tagId()).isEqualTo(7L);
                assertThat(tag.name()).isEqualTo("tag");
                assertThat(tag.translatedName()).isEqualTo("translated");
            });
        }

        @Test
        @DisplayName("下载事实应提交文件名语义而不是宿主数据库标识")
        void shouldSubmitFileNameSemanticsInsteadOfDatabaseIds() {
            DownloadRequest.Other other = new DownloadRequest.Other();
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));
            other.setFileNameTemplate("{artwork_title}_p{page}");
            other.setAuthorName("author");

            artworkDownloadExecutor.downloadImages(
                    52346L, "title", List.of("https://public-img-zip.pximg.net/test.zip"),
                    "https://www.pixiv.net/", other, null, null);

            ArtworkDownloadCompletion completion = capturedDownloadCompletion();
            assertThat(completion.fileNameTemplate()).isEqualTo("{artwork_title}_p{page}");
            assertThat(completion.normalizedAuthorName()).isEqualTo("author");
        }
    }

    @Nested
    @DisplayName("下载事实与后置事实处理")
    class PostDownloadFactFailureTests {

        @BeforeEach
        void setupDownloadPath() {
            stubSuccessfulUgoiraDownload(true);
        }

        @Test
        @DisplayName("历史端口失败时不得报告作品下载完成")
        void historyFailureFailsCompletedDownload() {
            doThrow(new RuntimeException("history failed"))
                    .when(artworkDownloadHistory).record(any());

            DownloadRequest.Other other = new DownloadRequest.Other();
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));

            boolean succeeded = artworkDownloadExecutor.downloadImagesBlocking(
                    62345L,
                    "title",
                    List.of("https://public-img-zip.pximg.net/test.zip"),
                    "https://www.pixiv.net/",
                    other,
                    null,
                    null
            );

            assertThat(succeeded).isFalse();
            DownloadStatus status = artworkDownloadExecutor.getDownloadStatus(62345L);
            assertThat(status.isCompleted()).isTrue();
            assertThat(status.isFailed()).isTrue();
            assertThat(status.getErrorMessage()).isEqualTo(MESSAGES.get(Locale.getDefault(), "error.unexpected"))
                    .doesNotContain("history failed");
            verify(artworkDownloadStatistics, never()).recordCompleted(anyInt());
            verify(artworkDownloadStatistics).recordFailed();
        }

        @Test
        @DisplayName("哈希索引失败会记录已脱敏的告警，仍完成本次下载和索引进度")
        void hashIndexFailureWarnsWithoutFailingDownload() {
            long artworkId = 62349L;
            doThrow(new IllegalStateException("token=private-index-secret"))
                    .when(artworkHashIndexMaintenance).rebuildArtwork(artworkId);
            var logger = (Logger) LoggerFactory.getLogger(ArtworkDownloadExecutor.class);
            var events = new ListAppender<ILoggingEvent>();
            events.start();
            logger.addAppender(events);
            try {
                assertCompletedDownload(artworkId);
                assertThat(artworkDownloadExecutor.getDownloadStatus(artworkId).indexing().percent()).isEqualTo(100);
                var lifecycle = org.mockito.ArgumentCaptor.forClass(DownloadEvent.class);
                verify(downloadLifecycle, atLeastOnce()).publish(lifecycle.capture());
                var completed = lifecycle.getValue();
                assertThat(completed.phase()).isEqualTo(DownloadEvent.Phase.COMPLETED);
                assertThat(events.list).allSatisfy(event -> {
                    assertThat(event.getFormattedMessage()).doesNotContain("private-index-secret");
                    if (event.getThrowableProxy() != null) {
                        assertThat(ch.qos.logback.classic.spi.ThrowableProxyUtil.asString(event.getThrowableProxy()))
                                .doesNotContain("private-index-secret");
                    }
                });
                assertThat(events.list).filteredOn(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN)
                        .extracting(ILoggingEvent::getFormattedMessage)
                        .anySatisfy(message -> assertThat(message).contains("artwork=" + artworkId,
                                "attempt=" + completed.attempt().attemptId(), "reason=IllegalStateException"));
            } finally {
                logger.detachAppender(events);
                events.stop();
            }
        }

        @Test
        @DisplayName("统计端口失败不应翻转已完成媒体下载")
        void statisticsFailureDoesNotFailCompletedDownload() {
            doThrow(new RuntimeException("statistics failed"))
                    .when(artworkDownloadStatistics).recordCompleted(1);

            assertCompletedDownload(62346L);
        }

        @Test
        @DisplayName("作者补齐端口失败不应翻转已完成媒体下载")
        void authorLookupFailureDoesNotFailCompletedDownload() {
            doThrow(new RuntimeException("author failed"))
                    .when(artworkAuthorLookup).resolveMissing(62347L, null);

            assertCompletedDownload(62347L);
        }

        @Test
        @DisplayName("系列观察端口失败不应翻转已完成媒体下载")
        void seriesObservationFailureDoesNotFailCompletedDownload() {
            doThrow(new RuntimeException("series failed"))
                    .when(artworkSeriesObserver).observe(any(), nullable(String.class));

            assertCompletedDownload(62348L);
        }

        private void assertCompletedDownload(long artworkId) {
            DownloadRequest.Other other = new DownloadRequest.Other();
            other.setUgoira(true);
            other.setUgoiraZipUrl("https://public-img-zip.pximg.net/test.zip");
            other.setUgoiraDelays(List.of(100));

            boolean succeeded = artworkDownloadExecutor.downloadImagesBlocking(
                    artworkId,
                    "title",
                    List.of("https://public-img-zip.pximg.net/test.zip"),
                    "https://www.pixiv.net/",
                    other,
                    null,
                    null
            );

            assertThat(succeeded).isTrue();
            DownloadStatus status = artworkDownloadExecutor.getDownloadStatus(artworkId);
            assertThat(status.isCompleted()).isTrue();
            assertThat(status.isFailed()).isFalse();
            verify(artworkDownloadStatistics).recordCompleted(1);
            verify(artworkDownloadStatistics, never()).recordFailed();
        }
    }

    @Test
    @DisplayName("插画判重应保留 verifyFiles 参数")
    void delegatesDownloadedLookupWithVerificationFlag() {
        when(artworkDownloadLookup.isDownloaded(42L, true)).thenReturn(true);

        assertThat(artworkDownloadExecutor.isArtworkDownloaded(42L, true)).isTrue();
        assertThat(artworkDownloadExecutor.isArtworkDownloaded(43L, false)).isFalse();

        verify(artworkDownloadLookup).isDownloaded(42L, true);
        verify(artworkDownloadLookup).isDownloaded(43L, false);
    }

    private AtomicReference<PartialArtwork> trackPartialArtwork(long id) {
        var savedLayout = new AtomicReference<PartialArtwork>();
        when(artworkDownloadHistory.startPartial(any())).thenAnswer(call -> {
            savedLayout.set(call.getArgument(0));
            return true;
        });
        when(artworkDownloadHistory.partial(id)).thenAnswer(call -> {
            var layout = savedLayout.get();
            if (layout == null) return null;
            var outputs = new java.util.HashMap<Integer, ArtworkMediaManifest>();
            for (int page = 0; page < layout.totalPages(); page++) {
                var media = mediaStore.partial(id, page);
                if (media.isPresent()) outputs.put(page, media.get());
            }
            return new PartialArtwork(id, layout.folder(),
                    layout.totalPages(), layout.template(), layout.maxLength(), layout.outputSettings(), layout.sourceRevision(),
                    layout.baseNames(), outputs, mediaStore.fingerprints(id));
        });
        return savedLayout;
    }

    private boolean download(long id, List<String> urls, DownloadRequest.Other options) {
        return newExecutor(Runnable::run).downloadImagesBlocking(id, "title", urls, "https://www.pixiv.net/",
                options, null, null);
    }

    private DownloadRequest.Other stagedAnimation(boolean retainArchive, java.util.concurrent.atomic.AtomicBoolean failTransfer) {
        var options = new DownloadRequest.Other();
        options.setFileNameTemplate("animation");
        options.setUgoira(true);
        options.setUgoiraZipUrl("https://public-img-zip.pximg.net/animation.zip");
        options.setUgoiraFormats(retainArchive ? "zip,webp" : "webp");
        var formats = retainArchive ? List.of("zip", "webp") : List.of("webp");
        doReturn(formats).when(ugoiraService).outputFormats(any());
        doAnswer(call -> {
            if (failTransfer.getAndSet(false)) return 0;
            Path stage = call.getArgument(2);
            Path stem = stage.resolve("animation");
            Files.writeString(stage.resolve("animation.webp"), "new movie");
            Files.writeString(stage.resolve("animation_thumb.jpg"), "generated thumb");
            if (retainArchive) {
                Path zip = Files.writeString(stage.resolve("incoming.zip"), "frame archive");
                Path timing = Files.writeString(stage.resolve("timing"), "a.jpg=25\nb.jpg=70\n");
                call.<UgoiraService.FrameArchiveSink>getArgument(8).stage(stem, zip, timing);
            }
            call.<top.sywyar.pixivdownload.download.media.ImageOutputService.MediaSink>getArgument(7)
                    .save(0, stem, new ArtworkMediaManifest("zip", formats, retainArchive, true));
            return 1;
        }).when(ugoiraService).stageUgoira(anyLong(), any(), any(), anyString(), any(), any(), any(), any(), any());
        return options;
    }

    @ParameterizedTest
    @ValueSource(strings = {".webp", ".zip", ".frames.properties"})
    void firstAnimationRetryRequiresEveryNewOutputToBeFree(String suffix) throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        var options = stagedAnimation(!suffix.equals(".webp"), new java.util.concurrent.atomic.AtomicBoolean(true));
        var urls = List.of(options.getUgoiraZipUrl());
        var folder = tempDir.resolve("67890");
        assertThat(download(id, urls, options)).isFalse();
        assertThat(mediaStore.find(id, 0)).isEmpty();
        assertThat(folder).doesNotExist();
        Files.createDirectory(folder);
        Path user = Files.writeString(folder.resolve("animation" + suffix), "independent");
        assertThat(download(id, urls, options)).isFalse();
        try (var files = Files.list(folder)) { assertThat(files.toList()).containsExactly(user); }
        assertThat(Files.readString(user)).isEqualTo("independent");
        assertThat(mediaStore.find(id, 0)).isEmpty();
        verify(artworkDownloadHistory, never()).record(any());
        verify(downloadLifecycle).publish(argThat(event -> event != null && event.failureReason() != null
                && event.failureReason().name().equals("OUTPUT_FILE_CONFLICT")));
        Files.delete(user);
        assertThat(download(id, urls, options)).isTrue();
        assertThat(Files.readString(folder.resolve("animation.webp"))).isEqualTo("new movie");
        assertThat(mediaStore.find(id, 0).orElseThrow().thumbnailOwned()).isTrue();
        assertThat(capturedDownloadCompletion().extensions()).containsExactlyInAnyOrderElementsOf(
                suffix.equals(".webp") ? List.of("webp") : List.of("zip", "webp"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("动画登记失败后保留帧包，重试只接管本次生成的缩略图")
    @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
    void failedAnimationHistoryRollsBackTheSetAndRetryKeepsOnlyItsOwnThumbnail(boolean replaced,
            org.springframework.boot.test.system.CapturedOutput output) throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        var options = stagedAnimation(true, new java.util.concurrent.atomic.AtomicBoolean());
        var urls = List.of(options.getUgoiraZipUrl());
        var folder = tempDir.resolve("67890");
        var thumb = folder.resolve("animation_thumb.jpg");
        var failHistory = new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(call -> {
            assertThat(Files.readString(folder.resolve("animation.webp"))).isEqualTo("new movie");
            assertThat(Files.readString(folder.resolve("animation.zip"))).isEqualTo("frame archive");
            assertThat(Files.readString(folder.resolve("animation.frames.properties"))).contains("b.jpg=70");
            if (failHistory.getAndSet(false)) throw new IllegalStateException("history failure");
            return null;
        }).when(artworkDownloadHistory).record(any());
        assertThat(download(id, urls, options)).isFalse();
        try (var files = Files.list(folder)) { assertThat(files.toList()).isEmpty(); }
        Path retained = tempDir.resolve("runtime/artwork-rebuild/67890-originals");
        assertThat(output.getAll().lines().filter(line -> line.contains("Animation frame archive retained:")))
                .singleElement().asString().contains("artwork=" + id, "attempt=").doesNotContain("attempt=null", tempDir.toString());
        assertThat(Files.readString(retained.resolve("animation/frames.zip"))).isEqualTo("frame archive");
        assertThat(Files.readString(retained.resolve("animation/frames.properties"))).contains("a.jpg=25", "b.jpg=70");
        if (replaced) Files.writeString(thumb, "user replacement");
        assertThat(download(id, urls, options)).isTrue();
        assertThat(retained).doesNotExist();
        assertThat(Files.readString(thumb)).isEqualTo(replaced ? "user replacement" : "generated thumb");
        assertThat(mediaStore.find(id, 0).orElseThrow().thumbnailOwned()).isEqualTo(!replaced);
        var registered = new java.util.HashSet<>(Set.of(folder.resolve("animation.webp"), folder.resolve("animation.zip"),
                folder.resolve("animation.frames.properties")));
        if (!replaced) registered.add(thumb);
        when(artworkDownloadLookup.registeredOutputs(id)).thenReturn(java.util.Optional.of(registered));
        assertThat(download(id, urls, options)).isEqualTo(!replaced);
        assertThat(Files.readString(thumb)).isEqualTo(replaced ? "user replacement" : "generated thumb");
        assertThat(mediaStore.find(id, 0).orElseThrow().thumbnailOwned()).isEqualTo(!replaced);
    }

    @ParameterizedTest
    @ValueSource(strings = {"generated thumb", "replaced  thumb"})
    void orphanedAnimationManifestDoesNotClaimAFileByItsCurrentNameAndBytes(String thumbnail) throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        Path folder = Files.createDirectory(tempDir.resolve("67890"));
        Path movie = Files.writeString(folder.resolve("animation.webp"), "new movie");
        Path thumb = Files.writeString(folder.resolve("animation_thumb.jpg"), thumbnail);
        var old = new ArtworkMediaManifest("zip", List.of("webp"), false, true);
        mediaStore.save(id, 0, old);
        var options = stagedAnimation(false, new java.util.concurrent.atomic.AtomicBoolean());
        assertThat(download(id, List.of(options.getUgoiraZipUrl()), options)).isFalse();
        assertThat(Files.readString(movie)).isEqualTo("new movie");
        assertThat(Files.readString(thumb)).isEqualTo(thumbnail);
        assertThat(mediaStore.find(id, 0)).contains(old);
        verify(artworkDownloadHistory, never()).record(any());
        verify(downloadLifecycle).publish(argThat(event -> event != null && event.failureReason() != null
                && event.failureReason().name().equals("OUTPUT_FILE_CONFLICT")));
    }

    @ParameterizedTest
    @CsvSource({"1,1", "2,2", "2,1"})
    void explicitPageSelectionCannotOverwriteRegisteredArtwork(int pageCount, int selectedCount) throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        var urls = List.of("https://i.pximg.net/0.jpg", "https://i.pximg.net/1.jpg").subList(0, pageCount);
        for (var url : urls) stubSuccessfulImageDownload(url, new byte[]{42});
        assertThat(download(id, urls, new DownloadRequest.Other())).isTrue();
        var complete = capturedDownloadCompletion();
        var options = new DownloadRequest.Other();
        options.setSelectedPages(selectedCount == 1 ? Set.of(0) : Set.of(0, 1));
        options.setScheduleRunIdentity("42");
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/other/{artwork_id}");
        when(artworkDownloadHistory.startPartial(any())).thenReturn(false);
        var scheduled = newExecutor(Runnable::run);
        assertThat(scheduled.downloadImagesBlocking(id, "title", urls, "https://www.pixiv.net/", options, null, null)).isFalse();
        assertThat(tempDir.resolve("other")).doesNotExist();
        assertThat(scheduled.getScheduleStatus(id, "42").getErrorCode())
                .isEqualTo("download.selection.library-registered");
        verify(downloadLifecycle).publish(argThat(event -> event != null
                && event.failureReason() == top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadEvent.FailureReason.OUTPUT_ALREADY_REGISTERED));
        for (var url : urls)
            verify(pixivImageDownloader).downloadImage(eq(URI.create(url)), any(), any(), nullable(String.class), any());
        for (var name : complete.fileNames())
            assertThat(Files.readAllBytes(complete.folder().resolve(name + ".jpg"))).containsExactly(42);
    }

    @ParameterizedTest
    @CsvSource({"animation,.webp", "renamed,.zip", "animation,_thumb.jpg", "animation,.frames.properties"})
    void wholeArtworkRebuildProtectsUnregisteredPublicationTargets(String template, String suffix) throws Exception {
        long id = 67890L;
        Path folder = Files.createDirectory(tempDir.resolve(Long.toString(id)));
        Path original = Files.writeString(folder.resolve("animation.jpg"), "original");
        Path conflict = Files.writeString(folder.resolve(template + suffix), "user");
        var originalMedia = new ArtworkMediaManifest("jpg", List.of("jpg"));
        mediaStore.save(id, 0, originalMedia);
        when(artworkDownloadLookup.registeredOutputs(id)).thenReturn(java.util.Optional.of(Set.of(original)));
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        when(paths.dataDirectory()).thenReturn(tempDir.resolve("runtime"));
        var options = new DownloadRequest.Other();
        options.setFileNameTemplate(template);
        options.setUgoira(true);
        options.setUgoiraZipUrl("https://public-img-zip.pximg.net/animation.zip");
        var formats = List.of("zip", "webp");
        doAnswer(call -> {
            Path stage = call.getArgument(2);
            for (String output : List.of(".zip", ".webp", "_thumb.jpg", ".frames.properties"))
                Files.writeString(stage.resolve(template + output), "staged");
            call.<top.sywyar.pixivdownload.download.media.ImageOutputService.MediaSink>getArgument(7)
                    .save(0, stage.resolve(template), new ArtworkMediaManifest("zip", formats, true, true));
            return 1;
        }).when(ugoiraService).stageUgoira(eq(id), any(), any(), any(), any(), any(), any(), any(), any());
        doAnswer(call -> {
            assertThat(call.<Set<Path>>getArgument(2)).contains(conflict);
            throw new java.nio.file.FileAlreadyExistsException(conflict.toString());
        }).when(fileTransactions).changeFiles(anyMap(), eq(Set.of(original)), anySet(), any());

        assertThat(artworkDownloadExecutor.downloadImagesBlocking(id, "title", List.of(options.getUgoiraZipUrl()),
                "https://www.pixiv.net/", options, null, null)).isFalse();
        var status = artworkDownloadExecutor.getDownloadStatus(id);
        assertThat(status.getErrorCode()).isEqualTo("download.rebuild.target-exists");
        assertThat(status.getErrorMessageKey()).isEqualTo("download.rebuild.target-exists");
        assertThat(status.getErrorMessageArgs()).containsExactly(conflict.getFileName().toString());
        verify(downloadLifecycle).publish(argThat(event -> event != null && event.failureReason() != null
                && event.failureReason().name().equals("OUTPUT_FILE_CONFLICT")));
        assertThat(Files.readString(original)).isEqualTo("original");
        assertThat(Files.readString(conflict)).isEqualTo("user");
        assertThat(mediaStore.find(id, 0)).contains(originalMedia);
        verify(artworkDownloadHistory, never()).record(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void registeredArtworkSubmissionPublishesAllPagesOnlyOnSuccess(boolean cancel) throws Exception {
        long id = 67890L;
        String workId = Long.toString(id);
        var urls = List.of("https://i.pximg.net/0.jpg", "https://i.pximg.net/1.jpg");
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        when(paths.dataDirectory()).thenReturn(tempDir.resolve("runtime"));
        for (var url : urls) stubSuccessfulImageDownload(url, new byte[]{1});
        assertThat(download(id, urls, new DownloadRequest.Other())).isTrue();
        var original = capturedDownloadCompletion();
        clearInvocations(fileTransactions);
        doAnswer(call -> {
            var event = call.<top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadEvent>getArgument(0);
            if (event.phase() == top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadEvent.Phase.COMPLETED)
                assertThat(tempDir.resolve("runtime/temp/artwork-rebuild").resolve(workId)).doesNotExist();
            return null;
        }).when(downloadLifecycle).publish(any());
        var files = original.fileNames().stream().map(name -> original.folder().resolve(name + ".jpg")).toList();
        when(artworkDownloadLookup.registeredOutputs(id)).thenReturn(java.util.Optional.of(Set.copyOf(files)));
        var fetch = mock(PixivFetchService.class);
        var meta = new PixivFetchService.ArtworkMeta(1, "Manga", 0, false, 7L, "Author",
                null, null, 0, 2, List.of(), null, null);
        var body = JsonMapper.builderWithJackson2Defaults().build().createObjectNode();
        when(fetch.fetchArtworkMetaCapture(workId, null)).thenReturn(new PixivFetchService.ArtworkMetaCapture(meta, body));
        when(fetch.resolveArtworkPages(workId, null)).thenReturn(new PixivFetchService.ArtworkPages(urls, body));
        var handler = new ArtworkSubmissionHandler(fetch, artworkDownloadExecutor);
        Runnable submit = () -> {
            var request = new top.sywyar.pixivdownload.plugin.api.download.submission.DownloadSubmission(
                    java.util.UUID.randomUUID(), "artwork", workId, Map.of());
            handler.submit(request, new top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadAttempt(
                    request.requestId(), "artwork", workId), null);
        };

        String firstExtension = cancel ? "png" : "jpg";
        doAnswer(call -> {
            Path stem = call.getArgument(2);
            Files.write(stem.resolveSibling(stem.getFileName() + "." + firstExtension), new byte[]{2});
            return firstExtension;
        }).when(pixivImageDownloader).downloadImage(eq(URI.create(urls.getFirst())), any(), any(), nullable(String.class), any());
        doAnswer(call -> {
            if (cancel) {
                artworkDownloadExecutor.cancelDownload(id);
                call.<PixivImageTransferObserver>getArgument(4).checkCancelled();
            }
            return null;
        }).when(pixivImageDownloader).downloadImage(eq(URI.create(urls.getLast())), any(), any(), nullable(String.class), any());
        submit.run();
        var status = artworkDownloadExecutor.getDownloadStatus(id);
        assertThat(cancel ? status.isCancelled() : status.isFailed()).isTrue();
        for (int page = 0; page < files.size(); page++) {
            assertThat(Files.readAllBytes(files.get(page))).containsExactly(1);
            assertThat(mediaStore.find(id, page)).contains(new ArtworkMediaManifest("jpg", List.of("jpg")));
        }
        assertThat(original.folder().resolve(original.fileNames().getFirst() + ".png")).doesNotExist();
        verifyNoInteractions(fileTransactions);
        verify(artworkDownloadHistory, times(1)).record(any());

        stubSuccessfulImageDownload(urls.getLast(), new byte[]{2});
        var reserved = new java.util.concurrent.atomic.AtomicBoolean();
        var targets = new java.util.HashSet<>(files);
        targets.add(original.folder().resolve(original.fileNames().getFirst() + "." + firstExtension));
        when(downloadPathGuard.reserveOutputs(id, targets))
                .thenThrow(new top.sywyar.pixivdownload.core.work.directory.DirectoryTemplateException("occupied", null))
                .thenAnswer(call -> {
                    reserved.set(true);
                    return (java.io.Closeable) () -> reserved.set(false);
                });
        submit.run();
        assertThat(artworkDownloadExecutor.getDownloadStatus(id).getErrorCode()).isEqualTo("download.rebuild.output-in-use");
        verify(downloadLifecycle).publish(argThat(event -> event != null
                && event.failureReason() == top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadEvent.FailureReason.OUTPUT_FILE_CONFLICT));
        for (Path file : files) assertThat(Files.readAllBytes(file)).containsExactly(1);
        verify(artworkDownloadHistory, times(1)).record(any());

        doAnswer(call -> {
            var steps = DownloadStepProgress.CURRENT.get();
            var indexing = new DownloadStepProgress("fixture", "index.layers", "EXR", DownloadStepProgress.Unit.COUNT, 2, 7);
            steps.accept(indexing);
            var visible = artworkDownloadExecutor.getDownloadStatus(id).currentStep().display(
                    (namespace, locale, key) -> java.util.Optional.of(namespace + "/" + key), java.util.Locale.ENGLISH);
            assertThat(visible.label()).isEqualTo("fixture/index.layers");
            assertThat(visible.completed()).isEqualTo(2);
            assertThat(visible.total()).isEqualTo(7);
            steps.accept(null);
            assertThat(artworkDownloadExecutor.getDownloadStatus(id).currentStep()).isNotEqualTo(indexing);
            var tracker = WorkUploadProgress.CURRENT.get();
            tracker.schedule(10);
            tracker.acknowledge(4);
            assertThat(artworkDownloadExecutor.getDownloadStatus(id).getUploadProgress()).isEqualTo(new WorkUploadProgress(4, 10));
            Map<Path, Path> replacements = call.getArgument(0);
            assertThat(reserved).isTrue();
            for (Path file : files) assertThat(Files.readAllBytes(file)).containsExactly(1);
            for (var entry : replacements.entrySet()) {
                Files.createDirectories(entry.getKey().getParent());
                Files.copy(entry.getValue(), entry.getKey(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            for (var file : call.<java.util.Collection<Path>>getArgument(1)) Files.deleteIfExists(file);
            call.<Runnable>getArgument(3).run();
            assertThat(reserved).isTrue();
            artworkDownloadExecutor.cancelDownload(id);
            return null;
        }).when(fileTransactions).changeFiles(anyMap(), anyCollection(), anySet(), any());
        submit.run();
        var completed = org.mockito.ArgumentCaptor.forClass(ArtworkDownloadCompletion.class);
        verify(artworkDownloadHistory, times(2)).record(completed.capture());
        assertThat(reserved).isFalse();
        var replacement = completed.getValue();
        for (int page = 0; page < files.size(); page++) {
            String ext = page == 0 ? firstExtension : "jpg";
            assertThat(Files.readAllBytes(replacement.folder().resolve(replacement.fileNames().get(page) + "." + ext)))
                    .containsExactly(2);
            assertThat(mediaStore.find(id, page)).contains(new ArtworkMediaManifest(ext, List.of(ext)));
        }
        if (cancel) assertThat(files.getFirst()).doesNotExist();
        assertThat(artworkDownloadExecutor.getDownloadStatus(id).isFailed()).isFalse();
        assertThat(artworkDownloadExecutor.getDownloadStatus(id).isCancelled()).isFalse();
        verify(fileTransactions).changeFiles(anyMap(), anyCollection(), anySet(), any());
    }

    @Test
    void partialRebuildClaimsMatchingFilesIndividuallyAndCompletionRequiresTheWholePage() throws Exception {
        var media = new ArtworkMediaManifest("jpg", List.of("jpg", "png"), true, true);
        Path stem = tempDir.resolve("p0");
        Path original = Files.write(tempDir.resolve("p0.jpg"), new byte[]{1});
        Path copy = Files.write(tempDir.resolve("p0.png"), new byte[]{2});
        Path thumbnail = Files.write(tempDir.resolve("p0_thumb.jpg"), new byte[]{3});
        String stamps = PartialArtwork.fingerprint(stem, media);
        var partial = new PartialArtwork(67890, tempDir.toString(), 2, "p{page}", 180, "test", null,
                List.of("p0", "p1"), Map.of(0, media), Map.of(0, stamps));
        assertThat(partial.verifiedFiles()).containsOnlyKeys(0);
        Files.delete(copy);
        assertThat(partial.verifiedFiles()).isEmpty();
        assertThat(partial.verifiedOutputs()).containsOnlyKeys(original, thumbnail);
        Files.write(copy, new byte[]{9});
        Files.write(thumbnail, new byte[]{8});
        assertThat(partial.verifiedFiles()).isEmpty();
        assertThat(partial.verifiedOutputs()).containsOnlyKeys(original);
        assertThat(Files.readAllBytes(copy)).containsExactly(9);
    }

    @Test
    void successiveSinglePagesReadOnlyNewOutputsUntilFinalVerification() throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        trackPartialArtwork(id);
        var urls = java.util.stream.IntStream.range(0, 100).mapToObj(i -> "https://i.pximg.net/" + i + ".jpg").toList();
        for (var url : urls) stubSuccessfulImageDownload(url, new byte[]{42});
        var options = new DownloadRequest.Other();
        try (var digests = mockStatic(java.security.MessageDigest.class, CALLS_REAL_METHODS)) {
            for (int page = 0; page < 99; page++) {
                options.setSelectedPages(Set.of(page));
                assertThat(download(id, urls, options)).isTrue();
            }
            // Each attempt hashes the source layout and its newly written output.
            digests.verify(() -> java.security.MessageDigest.getInstance("SHA-256"), times(198));
            verify(artworkDownloadHistory, never()).completePartial(any());
            options.setSelectedPages(Set.of(99));
            assertThat(download(id, urls, options)).isTrue();
            digests.verify(() -> java.security.MessageDigest.getInstance("SHA-256"), times(300));
            verify(artworkDownloadHistory).completePartial(any());
        }
    }

    @Test
    void corruptUnrequestedPagePreventsFinalRegistrationUntilRepaired() throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        trackPartialArtwork(id);
        var urls = List.of("https://i.pximg.net/0.jpg", "https://i.pximg.net/1.jpg");
        for (var url : urls) stubSuccessfulImageDownload(url, new byte[]{7});
        var selection = new DownloadRequest.Other();
        selection.setSelectedPages(Set.of(0));
        assertThat(download(id, urls, selection)).isTrue();
        var layout = artworkDownloadHistory.partial(id);
        Path first = Path.of(layout.folder(), layout.baseNames().getFirst() + ".jpg");
        Files.write(first, new byte[]{8});
        selection.setSelectedPages(Set.of(1));
        assertThat(download(id, urls, selection)).isTrue();
        verify(artworkDownloadHistory, never()).completePartial(any());
        selection.setSelectedPages(Set.of(0));
        assertThat(download(id, urls, selection)).isTrue();
        assertThat(Files.readAllBytes(first)).containsExactly(7);
        verify(artworkDownloadHistory).completePartial(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"preexisting", "late", "modified-during-repair"})
    void sameLayoutPagePublicationProtectsUnregisteredFilesAndConcurrentEdits(String scenario) throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        trackPartialArtwork(id);
        var urls = List.of("https://i.pximg.net/0.jpg", "https://i.pximg.net/1.jpg");
        var selection = new DownloadRequest.Other();
        selection.setSelectedPages(Set.of(0));
        stubSuccessfulImageDownload(urls.getFirst(), new byte[]{1});
        assertThat(download(id, urls, selection)).isTrue();
        var partial = artworkDownloadHistory.partial(id);
        int page = scenario.equals("modified-during-repair") ? 0 : 1;
        Path target = Path.of(partial.folder(), partial.baseNames().get(page) + ".jpg");
        if (page == 0) Files.write(target, new byte[]{6});
        if (scenario.equals("preexisting")) Files.write(target, new byte[]{8});
        doAnswer(call -> {
            Path stage = call.getArgument(2);
            assertThat(stage.getParent()).isNotEqualTo(target.getParent());
            if (!scenario.equals("preexisting")) Files.write(target, new byte[]{8});
            Files.write(stage.resolveSibling(stage.getFileName() + ".jpg"), new byte[]{1});
            return "jpg";
        }).when(pixivImageDownloader).downloadImage(eq(URI.create(urls.get(page))), any(), any(), nullable(String.class), any());
        selection.setSelectedPages(Set.of(page));
        assertThat(download(id, urls, selection)).isFalse();
        assertThat(Files.readAllBytes(target)).containsExactly(8);
        assertThat(artworkDownloadHistory.partial(id)).isEqualTo(partial);
        verify(downloadLifecycle).publish(argThat(event -> event != null && event.failureReason() != null
                && event.failureReason().name().equals("OUTPUT_FILE_CONFLICT")));
        verify(artworkDownloadHistory, never()).completePartial(any());
    }

    @Test
    void repeatingAnIntactPageNeedsNoStagingOrFileTransaction() throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        trackPartialArtwork(id);
        var urls = List.of("https://i.pximg.net/0.jpg", "https://i.pximg.net/1.jpg");
        var selection = new DownloadRequest.Other();
        selection.setSelectedPages(Set.of(0));
        stubSuccessfulImageDownload(urls.getFirst(), new byte[]{1});
        assertThat(download(id, urls, selection)).isTrue();
        var original = artworkDownloadHistory.partial(id);
        clearInvocations(paths, fileTransactions, pixivImageDownloader);
        assertThat(download(id, urls, selection)).isTrue();
        verifyNoInteractions(paths, fileTransactions, pixivImageDownloader);
        assertThat(artworkDownloadHistory.partial(id)).isEqualTo(original);
    }

    @ParameterizedTest
    @ValueSource(strings = {"resolved", "direct", "direct-without-animation-archive"})
    void wholeRetryAfterTransferFailureProtectsUnregisteredPageThenCompletes(String request) throws Exception {
        long id = 67890L;
        boolean resolved = request.equals("resolved");
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        if (resolved) trackPartialArtwork(id);
        var urls = List.of("https://i.pximg.net/0.jpg", "https://i.pximg.net/1.jpg");
        var options = new DownloadRequest.Other();
        options.setResolvedPageList(resolved);
        options.setUgoira(request.equals("direct-without-animation-archive"));
        options.setFileNameTemplate("p{page}");
        stubSuccessfulImageDownload(urls.getFirst(), new byte[]{1});
        assertThat(download(id, urls, options)).isFalse();
        Path first = tempDir.resolve("67890/p0.jpg");
        Path second = first.resolveSibling("p1.jpg");
        var initial = artworkDownloadHistory.partial(id);
        if (resolved) {
            assertThat(initial.verifiedFiles()).containsOnlyKeys(0);
            assertThat(Files.readAllBytes(first)).containsExactly(1);
        } else {
            assertThat(initial).isNull();
            assertThat(first).doesNotExist();
        }
        assertThat(second).doesNotExist();
        assertThat(mediaStore.find(id, 1)).isEmpty();
        Files.createDirectories(second.getParent());
        Files.write(second, new byte[]{9});
        stubSuccessfulImageDownload(urls.getLast(), new byte[]{2});
        assertThat(download(id, urls, options)).isFalse();
        assertThat(Files.readAllBytes(second)).containsExactly(9);
        assertThat(artworkDownloadHistory.partial(id)).isEqualTo(initial);
        assertThat(mediaStore.find(id, 1)).isEmpty();
        verify(artworkDownloadHistory, never()).completePartial(any());
        verify(artworkDownloadHistory, never()).record(any());
        verify(downloadLifecycle).publish(argThat(event -> event != null && event.failureReason() != null
                && event.failureReason().name().equals("OUTPUT_FILE_CONFLICT")));
        Files.delete(second);
        assertThat(download(id, urls, options)).isTrue();
        assertThat(Files.readAllBytes(first)).containsExactly(1);
        assertThat(Files.readAllBytes(second)).containsExactly(2);
        if (resolved) {
            verify(artworkDownloadHistory).completePartial(any());
            verify(pixivImageDownloader).downloadImage(eq(URI.create(urls.getFirst())), any(), any(), nullable(String.class), any());
        } else {
            verify(artworkDownloadHistory).record(any());
            verify(artworkDownloadHistory, never()).startPartial(any());
        }
    }

    @Test
    void orphanMediaRowWithoutPageLocationAndFingerprintCannotAuthorizeOverwrite() throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        trackPartialArtwork(id);
        var urls = List.of("https://i.pximg.net/0.jpg", "https://i.pximg.net/1.jpg");
        Path directory = Files.createDirectory(tempDir.resolve("67890"));
        Path old = Files.write(directory.resolve("p0.jpg"), new byte[]{1});
        Path user = Files.write(directory.resolve("p1.jpg"), new byte[]{9});
        mediaStore.save(id, 0, new ArtworkMediaManifest("jpg", List.of("jpg")));
        stubSuccessfulImageDownload(urls.getFirst(), new byte[]{1});
        var options = new DownloadRequest.Other();
        options.setResolvedPageList(true);
        options.setFileNameTemplate("p{page}");
        assertThat(download(id, urls, options)).isFalse();
        assertThat(Files.readAllBytes(old)).containsExactly(1);
        assertThat(Files.readAllBytes(user)).containsExactly(9);
        assertThat(artworkDownloadHistory.partial(id).media()).isEmpty();
        verify(artworkDownloadHistory, never()).completePartial(any());
        verify(artworkDownloadHistory, never()).record(any());
    }

    @Test
    void failedLegacyEncodingKeepsOnePrivateOriginalPerPageWhenTheDestinationIsOccupied() throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        Path folder = Files.createDirectory(tempDir.resolve("67890"));
        Path user = Files.write(folder.resolve("p0.jpg"), new byte[]{9});
        Path recovery = tempDir.resolve("runtime/artwork-rebuild/67890-originals");
        for (int generation = 1; generation <= 2; generation++) {
            try (var rebuild = new ArtworkRebuild()) {
                Path stage = rebuild.start(paths, id, null).resolve("p0");
                Files.write(stage.resolveSibling("p0.jpg"), new byte[]{(byte) generation});
                rebuild.downloadedSource(0, stage, "jpg");
                // 模拟首次转码在生成媒体清单前失败。
            }
            assertThat(Files.readAllBytes(user)).containsExactly(9);
            assertThat(Files.readAllBytes(recovery.resolve("0"))).containsExactly(generation);
            try (var files = Files.list(recovery)) { assertThat(files.count()).isOne(); }
        }
        Files.delete(user);
        var urls = List.of("https://i.pximg.net/0.jpg");
        stubSuccessfulImageDownload(urls.getFirst(), new byte[]{3});
        var options = new DownloadRequest.Other();
        options.setFileNameTemplate("p{page}");
        assertThat(download(id, urls, options)).isTrue();
        assertThat(Files.readAllBytes(user)).containsExactly(3);
        assertThat(recovery).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedFirstWholeRegistrationRetainsReadableSourceAndCleansItOnRetry(boolean selectedRetry) throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        trackPartialArtwork(id);
        var urls = List.of("https://i.pximg.net/0.jpg", "https://i.pximg.net/1.jpg");
        var options = new DownloadRequest.Other();
        options.setResolvedPageList(true);
        options.setFileNameTemplate("p{page}");
        var bytes = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(7, 5, java.awt.image.BufferedImage.TYPE_INT_RGB), "jpg", bytes);
        stubSuccessfulImageDownload(urls.getFirst(), bytes.toByteArray());
        var failing = spy(mediaStore);
        doThrow(new IllegalStateException("unavailable storage")).when(failing).savePartial(eq(id), eq(0), any(), anyString());
        ReflectionTestUtils.setField(artworkDownloadExecutor, "imageOutputService",
                new top.sywyar.pixivdownload.download.media.ImageOutputService(mock(top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner.class),
                        JsonMapper.builderWithJackson2Defaults().build(), failing, new TestMediaTransactions()));
        assertThat(artworkDownloadExecutor.downloadImagesBlocking(id, "title", urls, "https://www.pixiv.net/", options, null, null)).isFalse();
        Path privateOriginal = tempDir.resolve("runtime/artwork-rebuild/67890-originals/0");
        assertThat(Files.readAllBytes(privateOriginal)).isEqualTo(bytes.toByteArray());
        assertThat(javax.imageio.ImageIO.read(privateOriginal.toFile()).getWidth()).isEqualTo(7);
        assertThat(tempDir.resolve("67890/p0.jpg")).doesNotExist();
        assertThat(artworkDownloadHistory.partial(id).verifiedFiles()).isEmpty();
        if (selectedRetry) options.setSelectedPages(Set.of(0));
        else stubSuccessfulImageDownload(urls.getLast(), bytes.toByteArray());
        assertThat(download(id, urls, options)).isTrue();
        assertThat(Files.readAllBytes(tempDir.resolve("67890/p0.jpg"))).isEqualTo(bytes.toByteArray());
        assertThat(privateOriginal.getParent()).doesNotExist();
        if (selectedRetry) verify(artworkDownloadHistory, never()).completePartial(any());
        else verify(artworkDownloadHistory).completePartial(any());
    }

    @Test
    void selectedRetryKeepsAnUnpublishedSiblingOriginalUntilItIsReused() throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        trackPartialArtwork(id);
        var urls = List.of("https://i.pximg.net/0.jpg", "https://i.pximg.net/1.jpg");
        var options = new DownloadRequest.Other();
        options.setResolvedPageList(true);
        options.setFileNameTemplate("p{page}");
        stubSuccessfulImageDownload(urls.getFirst(), new byte[]{4, 2});
        stubSuccessfulImageDownload(urls.getLast(), new byte[]{4, 3});
        var offline = new IOException("storage unavailable");
        doThrow(offline).doThrow(offline).doCallRealMethod().when(fileTransactions)
                .changeFiles(anyMap(), anyCollection(), anySet(), any());

        assertThat(download(id, urls, options)).isFalse();
        Path originals = tempDir.resolve("runtime/artwork-rebuild/67890-originals");
        assertThat(Files.readAllBytes(originals.resolve("0"))).containsExactly(4, 2);
        assertThat(Files.readAllBytes(originals.resolve("1"))).containsExactly(4, 3);

        options.setSelectedPages(Set.of(0));
        assertThat(download(id, urls, options)).isTrue();
        assertThat(originals.resolve("0")).doesNotExist();
        assertThat(originals.resolve("0.source")).doesNotExist();
        assertThat(Files.readAllBytes(originals.resolve("1"))).containsExactly(4, 3);
        assertThat(originals.resolve("1.source")).exists();
        assertThat(tempDir.resolve("67890/p1.jpg")).doesNotExist();

        options.setSelectedPages(Set.of(1));
        assertThat(download(id, urls, options)).isTrue();
        assertThat(Files.readAllBytes(tempDir.resolve("67890/p1.jpg"))).containsExactly(4, 3);
        for (String url : urls) verify(pixivImageDownloader).downloadImage(
                eq(URI.create(url)), any(), any(), nullable(String.class), any());
        verify(artworkDownloadHistory).completePartial(any());
        assertThat(originals).doesNotExist();
    }

    @Test
    void failedUnresolvedPngDownloadKeepsJpegPrivateUntilRetrySucceeds() throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        var urls = List.of("https://i.pximg.net/0.jpg");
        var options = new DownloadRequest.Other();
        options.setFileNameTemplate("p{page}");
        options.setMediaOutputEnabled(true);
        options.setImageFormats("png");
        var jpeg = new java.io.ByteArrayOutputStream();
        var pixels = new java.awt.image.BufferedImage(7, 5, java.awt.image.BufferedImage.TYPE_INT_RGB);
        javax.imageio.ImageIO.write(pixels, "jpg", jpeg);
        stubSuccessfulImageDownload(urls.getFirst(), jpeg.toByteArray());
        var failures = new java.util.concurrent.atomic.AtomicInteger(2);
        top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner encoder = (tool, args, cwd, out, limit, timeout, cancel, progress) -> {
            if (failures.getAndDecrement() > 0) throw new IOException("encoding failed");
            javax.imageio.ImageIO.write(pixels, "png", out.toFile());
            return "";
        };
        ReflectionTestUtils.setField(artworkDownloadExecutor, "imageOutputService",
                new top.sywyar.pixivdownload.download.media.ImageOutputService(encoder,
                        JsonMapper.builderWithJackson2Defaults().build(), mediaStore, new TestMediaTransactions()));
        for (int retry = 0; retry < 2; retry++) {
            assertThat(artworkDownloadExecutor.downloadImagesBlocking(id, "title", urls, "https://www.pixiv.net/",
                    options, null, null)).isFalse();
            assertThat(Files.readAllBytes(tempDir.resolve("runtime/artwork-rebuild/67890-originals/0")))
                    .isEqualTo(jpeg.toByteArray());
        }
        verifyNoInteractions(fileTransactions);
        verify(artworkDownloadHistory, never()).record(any());

        var original = tempDir.resolve("67890/p0.jpg");
        var png = original.resolveSibling("p0.png");
        assertThat(artworkDownloadExecutor.downloadImagesBlocking(id, "title", urls, "https://www.pixiv.net/",
                options, null, null)).isTrue();
        assertThat(original).doesNotExist();
        assertThat(png).exists();
        assertThat(tempDir.resolve("runtime/artwork-rebuild/67890-originals")).doesNotExist();
        verify(pixivImageDownloader, times(3)).downloadImage(
                eq(URI.create(urls.getFirst())), any(), any(), nullable(String.class), any());
        verify(artworkDownloadHistory).record(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"original", "damaged", "source-changed"})
    void retryAfterStorageInterruptedReusesOnlyAnIntactOriginal(String scenario) throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        trackPartialArtwork(id);
        var urls = List.of("https://i.pximg.net/0.jpg");
        var options = new DownloadRequest.Other();
        options.setResolvedPageList(true);
        options.setFileNameTemplate("p{page}");
        options.setScheduleRunIdentity("storage-retry");
        stubSuccessfulImageDownload(urls.getFirst(), new byte[]{4, 2});

        var offline = new top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException(
                "s3", top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException.Reason.NETWORK, null, true);
        doThrow(offline).doCallRealMethod().when(fileTransactions)
                .changeFiles(anyMap(), anyCollection(), anySet(), any());
        assertThat(artworkDownloadExecutor.downloadImagesBlocking(id, "title", urls,
                "https://www.pixiv.net/", options, null, null)).isFalse();
        assertThat(artworkDownloadExecutor.getScheduleStatus(id, "storage-retry").isTransientNetworkFailure()).isTrue();
        Path original = tempDir.resolve("runtime/artwork-rebuild/67890-originals/0");
        assertThat(Files.readAllBytes(original)).containsExactly(4, 2);
        assertThat(tempDir.resolve("67890/p0.jpg")).doesNotExist();

        if (scenario.equals("damaged")) Files.write(original, new byte[]{3, 3});
        if (scenario.equals("source-changed")) options.setSourceUploadDate("2026-04-09T10:11:12+09:00");
        assertThat(download(id, urls, options)).isTrue();
        assertThat(Files.readAllBytes(tempDir.resolve("67890/p0.jpg"))).containsExactly(4, 2);
        verify(pixivImageDownloader, times(scenario.equals("original") ? 1 : 2))
                .downloadImage(eq(URI.create(urls.getFirst())), any(), any(), nullable(String.class), any());
        assertThat(original.getParent()).doesNotExist();
    }

    @Test
    void failedDirectConversionWithOriginalSelectedKeepsItsDestinationAvailableForRetry() throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        var urls = List.of("https://i.pximg.net/0.jpg");
        var options = new DownloadRequest.Other();
        options.setFileNameTemplate("p{page}");
        options.setMediaOutputEnabled(true);
        options.setImageFormats("original,png");
        var bytes = new java.io.ByteArrayOutputStream();
        var pixels = new java.awt.image.BufferedImage(7, 5, java.awt.image.BufferedImage.TYPE_INT_RGB);
        javax.imageio.ImageIO.write(pixels, "jpg", bytes);
        stubSuccessfulImageDownload(urls.getFirst(), bytes.toByteArray());
        var fail = new java.util.concurrent.atomic.AtomicBoolean(true);
        top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner encoder = (tool, args, cwd, out, limit, timeout, cancel, progress) -> {
            if (fail.getAndSet(false)) throw new IOException("encoding failed");
            javax.imageio.ImageIO.write(pixels, "png", out.toFile());
            return "";
        };
        ReflectionTestUtils.setField(artworkDownloadExecutor, "imageOutputService",
                new top.sywyar.pixivdownload.download.media.ImageOutputService(encoder, JsonMapper.builderWithJackson2Defaults().build(),
                        mediaStore, new TestMediaTransactions()));
        var original = tempDir.resolve("67890/p0.jpg");
        var recovery = tempDir.resolve("runtime/artwork-rebuild/67890-originals/0");
        assertThat(artworkDownloadExecutor.downloadImagesBlocking(id, "title", urls, "https://www.pixiv.net/", options, null, null)).isFalse();
        assertThat(original).doesNotExist();
        assertThat(Files.readAllBytes(recovery)).isEqualTo(bytes.toByteArray());
        Files.createDirectories(original.getParent());
        Files.write(original, new byte[]{9});
        assertThat(artworkDownloadExecutor.downloadImagesBlocking(id, "title", urls, "https://www.pixiv.net/", options, null, null)).isFalse();
        assertThat(Files.readAllBytes(original)).containsExactly(9);
        assertThat(original.resolveSibling("p0.png")).doesNotExist();
        verify(artworkDownloadHistory, never()).record(any());
        Files.delete(original);
        assertThat(artworkDownloadExecutor.downloadImagesBlocking(id, "title", urls, "https://www.pixiv.net/", options, null, null)).isTrue();
        assertThat(Files.readAllBytes(original)).isEqualTo(bytes.toByteArray());
        assertThat(javax.imageio.ImageIO.read(original.resolveSibling("p0.png").toFile()).getHeight()).isEqualTo(5);
        assertThat(recovery.getParent()).doesNotExist();
        verify(artworkDownloadHistory).record(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"verified", "modified", "legacy", "missing", "late", "changed-after-check", "identical"})
    void restoringMissingCopyPreservesVerifiedThumbnailOwnershipAndProtectsUserFiles(String scenario) throws Exception {
        Path folder = Files.createDirectory(tempDir.resolve("work"));
        Path stem = folder.resolve("p0");
        Path webp = Files.write(folder.resolve("p0.webp"), new byte[]{1});
        Path png = Files.write(folder.resolve("p0.png"), new byte[]{2});
        Path thumbnail = Files.write(folder.resolve("p0_thumb.jpg"), new byte[]{3});
        var manifest = new ArtworkMediaManifest("webp", List.of("webp", "png"), true, true);
        String stamps = PartialArtwork.fingerprint(stem, manifest);
        if (scenario.equals("legacy")) stamps = stamps.substring(0, stamps.lastIndexOf(','));
        var partial = new PartialArtwork(42L, folder.toString(), 2, "p{page}", 180, "test", "v1",
                List.of("p0", "p1"), Map.of(0, manifest), Map.of(0, stamps));
        Files.delete(png);
        if (Set.of("missing", "late", "identical").contains(scenario)) Files.delete(thumbnail);
        if (scenario.equals("identical")) Files.write(thumbnail, new byte[]{3});
        if (scenario.equals("modified")) Files.write(thumbnail, new byte[]{9});
        var observed = partial.observeRepair(0);
        Path stage = Files.createDirectory(tempDir.resolve("stage")).resolve("p0");
        Files.write(stage.resolveSibling("p0.webp"), new byte[]{1});
        Files.write(stage.resolveSibling("p0.png"), new byte[]{2});
        Files.write(stage.resolveSibling("p0_thumb.jpg"), new byte[]{3});
        if (Set.of("late", "changed-after-check").contains(scenario)) Files.write(thumbnail, new byte[]{8});
        var saved = new AtomicReference<ArtworkMediaManifest>();
        try (var rebuild = new ArtworkRebuild()) {
            var sink = rebuild.partialPage(new TestMediaTransactions(), downloadPathGuard, 42L, observed, folder, (page, path, media) -> {
                assertThat(path).isEqualTo(stage);
                assertThat(PartialArtwork.fingerprint(path, media)).isEqualTo(PartialArtwork.fingerprint(stem, media));
                saved.set(media);
            }, () -> false);
            if (Set.of("late", "changed-after-check").contains(scenario)) {
                assertThatThrownBy(() -> sink.save(0, stage, manifest)).isInstanceOf(top.sywyar.pixivdownload.download.web.LocalizedException.class);
                assertThat(saved.get()).isNull();
                assertThat(Files.readAllBytes(thumbnail)).containsExactly(8);
                assertThat(png).doesNotExist();
            } else {
                sink.save(0, stage, manifest);
                boolean owned = !Set.of("legacy", "modified").contains(scenario);
                assertThat(saved.get().thumbnailOwned()).isEqualTo(owned);
                assertThat(Files.readAllBytes(thumbnail)).containsExactly(scenario.equals("modified") ? 9 : 3);
                assertThat(Files.readAllBytes(png)).containsExactly(2);
                assertThat(Files.readAllBytes(webp)).containsExactly(1);
                var repaired = new PartialArtwork(42L, folder.toString(), 2, "p{page}", 180, "test", "v1",
                        partial.baseNames(), Map.of(0, saved.get()), Map.of(0, PartialArtwork.fingerprint(stage, saved.get())));
                assertThat(repaired.verifiedOutputs().containsKey(thumbnail)).isEqualTo(owned);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void completingPartialArtworkReplacesTruncatedOrSameSizeCorruption(boolean truncated) throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        trackPartialArtwork(id);
        var urls = List.of("https://i.pximg.net/0.jpg", "https://i.pximg.net/1.jpg");
        var selection = new DownloadRequest.Other();
        selection.setSelectedPages(Set.of(0));
        stubSuccessfulImageDownload(urls.getFirst(), new byte[]{1, 2, 3});
        stubSuccessfulImageDownload(urls.getLast(), new byte[]{4});
        assertThat(download(id, urls, selection)).isTrue();
        var layout = artworkDownloadHistory.partial(id);
        Path first = Path.of(layout.folder(), layout.baseNames().getFirst() + ".jpg");
        Files.write(first, truncated ? new byte[]{9} : new byte[]{9, 9, 9});
        assertThat(download(id, urls, new DownloadRequest.Other())).isTrue();
        assertThat(Files.readAllBytes(first)).containsExactly(1, 2, 3);
        verify(pixivImageDownloader, times(2)).downloadImage(eq(URI.create(urls.getFirst())), any(), any(), nullable(String.class), any());
        verify(artworkDownloadHistory).completePartial(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"urls", "uploadDate", "directory", "formats"})
    void changedLayoutPreservesOldPagesUntilTheWholeRetrySucceeds(String change) throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        when(paths.dataDirectory()).thenReturn(tempDir.resolve("runtime"));
        trackPartialArtwork(id);
        var original = List.of("https://i.pximg.net/0.jpg", "https://i.pximg.net/1.jpg");
        var updated = change.equals("urls")
                ? List.of("https://i.pximg.net/revised0.jpg", "https://i.pximg.net/revised1.jpg") : original;
        var options = new DownloadRequest.Other();
        options.setResolvedPageList(true);
        options.setSelectedPages(Set.of(0));
        options.setSourceUploadDate("v1");
        stubSuccessfulImageDownload(original.getFirst(), new byte[]{1});
        assertThat(download(id, original, options)).isTrue();
        var partial = artworkDownloadHistory.partial(id);
        Path oldFile = Path.of(partial.folder(), partial.baseNames().getFirst() + ".jpg");
        clearInvocations(fileTransactions);
        switch (change) {
            case "uploadDate" -> options.setSourceUploadDate("v2");
            case "directory" -> when(downloadSettings.directoryTemplate(nullable(String.class)))
                    .thenReturn(tempDir + "/new/{artwork_id}");
            case "formats" -> options.setImageFormats("jpg");
        }
        assertThat(download(id, updated, options)).isFalse();
        verify(downloadLifecycle).publish(argThat(event -> event != null
                && event.failureReason() == top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadEvent.FailureReason.OUTPUT_LAYOUT_CONFLICT));
        options.setSelectedPages(Set.of());
        stubSuccessfulImageDownload(updated.getFirst(), new byte[]{2});
        doThrow(new java.util.concurrent.CancellationException("cancelled on last page")).when(pixivImageDownloader)
                .downloadImage(eq(URI.create(updated.getLast())), any(), any(), nullable(String.class), any());
        assertThat(download(id, updated, options)).isFalse();
        verifyNoInteractions(fileTransactions);
        verify(artworkDownloadHistory, never()).record(any());
        assertThat(mediaStore.find(id, 0)).isEmpty();
        assertThat(Files.readAllBytes(oldFile)).containsExactly(1);
        assertThat(artworkDownloadHistory.partial(id).verifiedFiles()).containsOnlyKeys(0);
        doAnswer(call -> {
            Map<Path, Path> replacements = call.getArgument(0);
            java.util.Collection<Path> obsolete = call.getArgument(1);
            assertThat(Files.readAllBytes(oldFile)).containsExactly(1);
            for (var entry : replacements.entrySet()) {
                Files.createDirectories(entry.getKey().getParent());
                Files.copy(entry.getValue(), entry.getKey(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            for (Path file : obsolete) Files.deleteIfExists(file);
            assertThat(call.<Map<Path, String>>getArgument(3)).containsKey(oldFile);
            call.<Runnable>getArgument(4).run();
            return null;
        }).when(fileTransactions).changeFiles(anyMap(), anyCollection(), anySet(), anyMap(), any());
        stubSuccessfulImageDownload(updated.getLast(), new byte[]{3});
        assertThat(download(id, updated, options)).isTrue();
        var completed = capturedDownloadCompletion();
        assertThat(Files.readAllBytes(completed.folder().resolve(completed.fileNames().get(0) + ".jpg"))).containsExactly(2);
        assertThat(Files.readAllBytes(completed.folder().resolve(completed.fileNames().get(1) + ".jpg"))).containsExactly(3);
        assertThat(mediaStore.find(id, 0)).isPresent();
        assertThat(mediaStore.find(id, 1)).isPresent();
        if (change.equals("directory")) assertThat(oldFile).doesNotExist();
    }

    @Test
    void selectedPagesKeepOriginalNamesAndAnotherExecutorFillsOnlyTheGap() throws Exception {
        long id = 67890L;
        when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
        var savedLayout = trackPartialArtwork(id);
        var urls = List.of("https://i.pximg.net/0.jpg", "https://i.pximg.net/1.jpg", "https://i.pximg.net/2.jpg");
        for (int page = 0; page < urls.size(); page++) stubSuccessfulImageDownload(urls.get(page), new byte[]{(byte) page});
        var selection = new DownloadRequest.Other();
        selection.setSelectedPages(java.util.Set.of(2, 0));
        selection.setFileNameTemplate("{artwork_title}_{page}");
        assertThat(artworkDownloadExecutor.downloadImagesBlocking(id, "first", urls, "https://www.pixiv.net/",
                selection, null, null)).isTrue();
        verify(downloadLifecycle).reportProgress(any(), any(), eq(new DownloadTaskProgress(DownloadTaskProgress.Unit.PAGES, 0, 2)));
        verify(downloadLifecycle).reportProgress(any(), any(), eq(new DownloadTaskProgress(DownloadTaskProgress.Unit.PAGES, 1, 2)));
        verify(downloadLifecycle).reportProgress(any(), any(), eq(new DownloadTaskProgress(DownloadTaskProgress.Unit.PAGES, 2, 2)));
        var layout = savedLayout.get();
        assertThat(artworkDownloadHistory.partial(id).availableFiles()).containsOnlyKeys(0, 2);
        verify(artworkDownloadHistory, never()).record(any());
        assertThat(Files.readAllBytes(Path.of(layout.folder(), layout.baseNames().get(2) + ".jpg"))).containsExactly(2);
        var changedOutputs = new DownloadRequest.Other();
        changedOutputs.setSelectedPages(java.util.Set.of(2));
        changedOutputs.setImageFormats("webp");
        assertThat(newExecutor(Runnable::run).downloadImagesBlocking(id, "renamed", urls, "https://www.pixiv.net/",
                changedOutputs, null, null)).isFalse();
        verify(downloadLifecycle).publish(argThat(event -> event != null
                && event.failureReason() == top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadEvent.FailureReason.OUTPUT_LAYOUT_CONFLICT));
        assertThat(newExecutor(Runnable::run).downloadImagesBlocking(id, "renamed", urls, "https://www.pixiv.net/",
                new DownloadRequest.Other(), null, null)).isTrue();
        for (String url : urls) verify(pixivImageDownloader).downloadImage(eq(URI.create(url)),
                any(), any(), nullable(String.class), any());
        var capture = org.mockito.ArgumentCaptor.forClass(ArtworkDownloadCompletion.class);
        verify(artworkDownloadHistory).completePartial(capture.capture());
        var completed = capture.getValue();
        assertThat(completed.fileNames()).containsExactlyElementsOf(layout.baseNames());
        assertThat(completed.imageCount()).isEqualTo(3);
        assertThat(completed.extensions()).containsExactly("jpg");
    }

    @Nested
    @DisplayName("部分图片下载失败")
    class PartialFailureTests {

        private static final String OK_URL =
                "https://i.pximg.net/img-original/img/2024/01/01/00/00/00/67890_p0.jpg";
        private static final String FAIL_URL =
                "https://i.pximg.net/img-original/img/2024/01/01/00/00/00/67890_p1.jpg";

        @Test
        @DisplayName("有图片下载失败时不写下载历史且状态标记为失败")
        @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
        void shouldNotRecordHistoryWhenAnyImageFails(org.springframework.boot.test.system.CapturedOutput output) throws Exception {
            lenient().when(downloadSettings.directoryTemplate(nullable(String.class))).thenReturn(tempDir + "/{artwork_id}");
            lenient().when(downloadSettings.directoryTemplate("user")).thenReturn(tempDir + "/{username}/{R18}/{artwork_id}");
            lenient().when(artworkDownloadHistory.allocateRecordTime(0L)).thenReturn(1700000200L);
            byte[] payload = {1, 2, 3};
            stubSuccessfulImageDownload(OK_URL, payload);
            when(pixivImageDownloader.downloadImage(
                    eq(URI.create(FAIL_URL)), any(URI.class), any(Path.class), nullable(String.class), any()))
                     .thenThrow(new top.sywyar.pixivdownload.core.pixiv.PixivImageTransferException(
                             top.sywyar.pixivdownload.config.OutboundTransportFailure.TIMEOUT))
                     .thenReturn(null);

            boolean succeeded = artworkDownloadExecutor.downloadImagesBlocking(67890L, "title",
                    List.of(OK_URL, FAIL_URL), "https://www.pixiv.net/", new DownloadRequest.Other(), null, null);

            assertThat(succeeded).isFalse();
            DownloadStatus status = artworkDownloadExecutor.getDownloadStatus(67890L);
            assertThat(delays).containsExactly(2_000L, 4_000L);
            var retry = output.getAll().lines().filter(line -> line.contains("Artwork page retry:")).findFirst().orElseThrow();
            var attempt = java.util.UUID.fromString(retry.split("attempt=")[1].split(" ")[0]);
             assertThat(retry).contains("WARN", "page=2", "reason=TRANSFER_TIMEOUT");
             assertThat(output.getAll().lines().filter(line -> line.contains("Artwork page retries exhausted:")))
                     .anyMatch(line -> line.contains(attempt.toString()) && line.contains("reason=TRANSFER_INCOMPLETE"));
            assertThat(output.getAll()).contains("Artwork download incomplete: artwork=67890 attempt=" + attempt)
                    .doesNotContain(FAIL_URL, tempDir.toString());
            assertThat(status.isFailed()).isTrue();
            assertThat(status.isCompleted()).isTrue();
            assertThat(status.getSuccessCount()).isEqualTo(1);
            assertThat(status.getFailedCount()).isEqualTo(1);
            assertThat(status.getErrorMessage()).contains("1/2");
            verify(artworkDownloadHistory, never()).record(any());
            verify(artworkDownloadStatistics, never()).recordCompleted(anyInt());
            verify(artworkDownloadStatistics).recordFailed();
        }
    }
    private static final class ProbeVmError extends VirtualMachineError {
    }
}
