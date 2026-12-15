package top.sywyar.pixivdownload.download;

import top.sywyar.pixivdownload.core.download.ManualPacketExecution;
import top.sywyar.pixivdownload.download.state.BatchPacing;
import top.sywyar.pixivdownload.core.download.DownloadProgressBudget;

import top.sywyar.pixivdownload.core.download.DownloadStepProgress;

import top.sywyar.pixivdownload.core.download.DownloadCancellation;
import top.sywyar.pixivdownload.core.asset.storage.WorkUploadProgress;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import top.sywyar.pixivdownload.core.pixiv.PixivDescriptionHtml;
import top.sywyar.pixivdownload.config.DownloadSettings;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkAuthorLookup;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkDownloadCompletion;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkDownloadHistory;
import top.sywyar.pixivdownload.core.artwork.download.PartialArtwork;
import top.sywyar.pixivdownload.core.asset.FileTransactionService;
import top.sywyar.pixivdownload.download.media.ImageOutputService.MediaSink;
import top.sywyar.pixivdownload.plugin.api.storage.RuntimePathProvider;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkDownloadLookup;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkDownloadStatistics;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkDownloadStatistics.DailyOutcomes;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkSeriesObservation;
import top.sywyar.pixivdownload.core.artwork.download.ArtworkSeriesObserver;
import top.sywyar.pixivdownload.core.collection.CollectionDownloadRootResolver;
import top.sywyar.pixivdownload.core.collection.WorkCollectionMembership;
import top.sywyar.pixivdownload.core.download.InteractiveDownloadExecutionLane;
import top.sywyar.pixivdownload.core.pixiv.filename.PixivWorkFileNameFormatter;
import top.sywyar.pixivdownload.plugin.api.download.queue.QueueGenerationDrain;
import top.sywyar.pixivdownload.plugin.api.download.queue.QueueTaskTracker;
import top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadAttempt;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException;
import top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadEvent;
import top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadLifecycle;
import top.sywyar.pixivdownload.plugin.api.download.task.DownloadTaskProgress;
import top.sywyar.pixivdownload.core.database.DatabaseAvailability;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopControlCenterAvailability;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopDashboardCardContribution;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopDashboardSnapshot;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopDashboardSource;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopRunningTaskContribution;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiIcon;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiTone;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopUiText;
import top.sywyar.pixivdownload.plugin.runtime.download.queue.QueueStatusRetention;
import top.sywyar.pixivdownload.core.hash.ArtworkHashIndexMaintenance;
import top.sywyar.pixivdownload.core.pixiv.PixivBookmarkActions;
import top.sywyar.pixivdownload.core.pixiv.PixivImageDownloader;
import top.sywyar.pixivdownload.core.pixiv.PixivImageTransferException;
import top.sywyar.pixivdownload.core.pixiv.PixivImageTransferObserver;
import top.sywyar.pixivdownload.core.time.EpochMillisNormalizer;
import top.sywyar.pixivdownload.core.work.WorkActionResult;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.model.WorkTag;
import top.sywyar.pixivdownload.core.work.service.AuthorObservationService;
import top.sywyar.pixivdownload.core.work.service.DownloadPathGuard;
import top.sywyar.pixivdownload.core.work.service.DownloadPathAction;
import top.sywyar.pixivdownload.core.work.service.DownloadPathPlan;
import top.sywyar.pixivdownload.core.work.service.DownloadPathLimits;
import top.sywyar.pixivdownload.core.work.service.DownloadPathRejectedException;
import top.sywyar.pixivdownload.core.work.service.WorkMetadataCapture;
import top.sywyar.pixivdownload.download.request.DownloadRequest;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.download.web.LocalizedException;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import top.sywyar.pixivdownload.core.asset.storage.WorkStoragePath;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageAccess;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 单作品下载引擎：图片 / 动图落盘、下载状态机、取消 / 清空、文件名规划、入库与下载后置动作
 * （收藏 / 收藏夹 / Hash / 系列 / 作者 / 前端转发 meta 旁路捕获）。{@link ArtworkDownloader} 的实现。
 */
@Slf4j
@Service
public class ArtworkDownloadExecutor implements ArtworkDownloader, DesktopDashboardSource {

    private static final URI DEFAULT_PIXIV_REFERER = URI.create("https://www.pixiv.net/");
    private static final String DASHBOARD_NAMESPACE = "batch";
    private static final int MAX_DASHBOARD_TEXT_CODE_POINTS = 512;

    private final BatchPacing pacing;
    private final DownloadSettings downloadSettings;
    private final ApplicationEventPublisher eventPublisher;
    private final ArtworkDownloadHistory artworkDownloadHistory;
    private final ArtworkDownloadLookup artworkDownloadLookup;
    private final ArtworkDownloadStatistics artworkDownloadStatistics;
    private final PixivImageDownloader pixivImageDownloader;
    private final TaskScheduler taskScheduler;
    private final InteractiveDownloadExecutionLane interactiveDownloadExecutionLane;
    private final PixivBookmarkActions pixivBookmarkActions;
    private final UgoiraService ugoiraService;
    private final top.sywyar.pixivdownload.download.media.ImageOutputService imageOutputService;
    private final AuthorObservationService authorObservationService;
    private final ArtworkAuthorLookup artworkAuthorLookup;
    private final DownloadPathGuard downloadPathGuard;
    private final CollectionDownloadRootResolver collectionDownloadRootResolver;
    private final WorkCollectionMembership workCollectionMembership;
    private final ArtworkSeriesObserver artworkSeriesObserver;
    private final ArtworkHashIndexMaintenance artworkHashIndexMaintenance;
    private final WorkMetadataCapture workMetadataCapture;
    private final MessageResolver messages;
    private final DownloadLifecycle downloadLifecycle;
    private final DatabaseAvailability database;
    private final RuntimePathProvider paths;
    private final FileTransactionService fileTransactions;
    private final WorkStorageAccess storage;

    // 存储下载状态
    private final ConcurrentHashMap<String, DownloadStatus> downloadStatusMap = new ConcurrentHashMap<>();
    private final QueueTaskTracker taskTracker = new QueueTaskTracker("illust");

    public ArtworkDownloadExecutor(DownloadSettings downloadSettings,
                                   ApplicationEventPublisher eventPublisher,
                                   ArtworkDownloadHistory artworkDownloadHistory,
                                   ArtworkDownloadLookup artworkDownloadLookup,
                                   ArtworkDownloadStatistics artworkDownloadStatistics,
                                   PixivImageDownloader pixivImageDownloader,
                                   @Qualifier("downloadWorkbenchTaskScheduler")
                                   TaskScheduler taskScheduler,
                                   InteractiveDownloadExecutionLane interactiveDownloadExecutionLane,
                                   PixivBookmarkActions pixivBookmarkActions,
                                   UgoiraService ugoiraService,
                                   top.sywyar.pixivdownload.download.media.ImageOutputService imageOutputService,
                                   AuthorObservationService authorObservationService,
                                   ArtworkAuthorLookup artworkAuthorLookup,
                                   DownloadPathGuard downloadPathGuard,
                                   CollectionDownloadRootResolver collectionDownloadRootResolver,
                                   WorkCollectionMembership workCollectionMembership,
                                   ArtworkSeriesObserver artworkSeriesObserver,
                                   ArtworkHashIndexMaintenance artworkHashIndexMaintenance,
                                   WorkMetadataCapture workMetadataCapture,
                                   MessageResolver messages,
                                   DownloadLifecycle downloadLifecycle, DatabaseAvailability database,
                                   RuntimePathProvider paths, FileTransactionService fileTransactions, WorkStorageAccess storage, BatchPacing pacing) {
        this.pacing = pacing;
        this.downloadSettings = downloadSettings;
        this.eventPublisher = eventPublisher;
        this.artworkDownloadHistory = artworkDownloadHistory;
        this.artworkDownloadLookup = artworkDownloadLookup;
        this.artworkDownloadStatistics = artworkDownloadStatistics;
        this.pixivImageDownloader = pixivImageDownloader;
        this.taskScheduler = taskScheduler;
        this.interactiveDownloadExecutionLane = interactiveDownloadExecutionLane;
        this.pixivBookmarkActions = pixivBookmarkActions;
        this.ugoiraService = ugoiraService;
        this.imageOutputService = imageOutputService;
        this.authorObservationService = authorObservationService;
        this.artworkAuthorLookup = artworkAuthorLookup;
        this.downloadPathGuard = downloadPathGuard;
        this.collectionDownloadRootResolver = collectionDownloadRootResolver;
        this.workCollectionMembership = workCollectionMembership;
        this.artworkSeriesObserver = artworkSeriesObserver;
        this.artworkHashIndexMaintenance = artworkHashIndexMaintenance;
        this.workMetadataCapture = workMetadataCapture;
        this.messages = messages;
        this.downloadLifecycle = downloadLifecycle;
        this.database = database;
        this.paths = paths;
        this.fileTransactions = fileTransactions;
        this.storage = storage;
    }

    @Override
    public void downloadImages(Long artworkId, String title, List<String> imageUrls,
                               String referer, DownloadRequest.Other other, String cookie,
                               String userUuid) {
        submitImages(null, artworkId, title, imageUrls, referer, other, cookie, userUuid);
    }

    /** 使用宿主提交回执中的同一身份进入既有执行队列。 */
    public DownloadAttempt submitImages(DownloadAttempt suppliedAttempt, Long artworkId, String title, List<String> imageUrls,
                             String referer, DownloadRequest.Other other, String cookie, String userUuid) {
        DownloadAttempt attempt = admit(artworkId, suppliedAttempt);
        DownloadRequest.Other effectiveOther = applyOptions(attempt, other);
        FileNamePlan plan = buildFileNamePlan(artworkId, title, imageUrls.size(),
                effectiveOther);
        QueueTaskTracker.Task task = taskTracker.prepareQueued(userUuid);
        try {
            downloadLifecycle.track(attempt, task, userUuid, "illust", title, true, plan.directory());
            task.bind(() -> attempt.diagnosticScope().where(WorkStoragePath.CONFIGURED_ROOT, plan.root()).call(() -> downloadImagesTracked(task, artworkId, title, imageUrls,
                    referer, effectiveOther, cookie, userUuid, plan, attempt)));
            interactiveDownloadExecutionLane.execute(task);
        } catch (RuntimeException | Error failure) {
            Throwable combined = failure;
            try {
                if (!(failure instanceof VirtualMachineError) && !(failure instanceof ThreadDeath))
                    downloadLifecycle.publish(new DownloadEvent(attempt, DownloadEvent.Phase.FAILED));
            } catch (RuntimeException | Error publicationFailure) {
                combined = mergeFailure(combined, publicationFailure);
            }
            try {
                task.rejectSubmission();
            } catch (RuntimeException | Error terminationFailure) {
                combined = mergeFailure(combined, terminationFailure);
            }
            rethrow(combined);
        }
        return attempt;
    }

    @Override
    public boolean downloadImagesBlocking(Long artworkId, String title, List<String> imageUrls,
                                          String referer, DownloadRequest.Other other, String cookie,
                                          String userUuid) {
        DownloadAttempt attempt = admit(artworkId, null);
        DownloadRequest.Other effectiveOther = applyOptions(attempt, other);
        FileNamePlan plan = buildFileNamePlan(artworkId, title, imageUrls.size(),
                effectiveOther);
        QueueTaskTracker.Task task = taskTracker.beginRunning(userUuid);
        Throwable failure = null;
        try {
            downloadLifecycle.track(attempt, task, userUuid, "illust", title, false, plan.directory());
            return attempt.diagnosticScope().where(WorkStoragePath.CONFIGURED_ROOT, plan.root()).call(() -> downloadImagesTracked(task, artworkId, title, imageUrls, referer, effectiveOther, cookie, userUuid, plan, attempt));
        } catch (RuntimeException | Error original) {
            failure = original;
            throw original;
        } finally {
            try {
                task.completeRunning();
            } catch (RuntimeException | Error terminationFailure) {
                rethrow(mergeFailure(failure, terminationFailure));
            }
        }
    }

    private boolean downloadImagesTracked(QueueTaskTracker.Task task,
                                          Long artworkId, String title, List<String> imageUrls,
                                          String referer, DownloadRequest.Other other, String cookie,
                                          String userUuid, FileNamePlan requestedPlan, DownloadAttempt attempt) {
        downloadLifecycle.checkAdmission(attempt);
        DownloadRequest.Other options = other == null ? new DownloadRequest.Other() : other;
        int requestedCount = options.getSelectedPages().isEmpty() ? imageUrls.size() : options.getSelectedPages().size();
        DownloadStatus status = new DownloadStatus(artworkId, title, requestedCount, userUuid);
        status.setScheduleRunIdentity(options.getScheduleRunIdentity());
        Consumer<DownloadStepProgress> steps = step -> {
            status.setProviderStep(step);
            eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));
        };
        var uploads = new WorkUploadProgress.Tracker(progress -> {
            status.setUploadProgress(progress);
            eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));
        });
        var progressScope = ScopedValue.where(DownloadStepProgress.CURRENT, steps).where(WorkUploadProgress.CURRENT, uploads);
        return progressScope.call(() -> executeImages(task, artworkId, title, imageUrls, referer, options, cookie,
                userUuid, requestedPlan, attempt, status));
    }

    private boolean executeImages(QueueTaskTracker.Task task, Long artworkId, String title, List<String> imageUrls,
                                  String referer, DownloadRequest.Other other, String cookie, String userUuid,
                                  FileNamePlan requestedPlan, DownloadAttempt attempt, DownloadStatus status) {
        boolean succeeded = false;
        boolean completedAttempt = false;
        Set<Integer> selected = other.getSelectedPages();
        int requestedCount = status.getTotalImages();
        java.util.function.IntConsumer recordPages = completed -> {
            status.setDownloadedCount(completed);
            if (requestedCount > 0) downloadLifecycle.reportProgress(attempt, task,
                    new DownloadTaskProgress(DownloadTaskProgress.Unit.PAGES, completed, requestedCount));
        };
        Map<String, String> presentationAttributes = new java.util.HashMap<>();
        presentationAttributes.put("xRestrict", Integer.toString(other.getXRestrict()));
        presentationAttributes.put("ai", Boolean.toString(other.isAi()));
        if (other.getIllustType() != null) {
            presentationAttributes.put("illustType", Integer.toString(other.getIllustType()));
        }
        status.setPresentationAttributes(Map.copyOf(presentationAttributes));
        String statusKey = other.getScheduleRunIdentity() == null ? statusKey(artworkId, userUuid)
                : scheduleStatusKey(artworkId, other.getScheduleRunIdentity());
        task.onCancellation(() -> cancelTrackedStatus(status));
        if (!task.publishIfActive(() -> downloadStatusMap.put(statusKey, status))) {
            downloadLifecycle.publish(new DownloadEvent(attempt, DownloadEvent.Phase.CANCELLED));
            return false;
        }

        // 发送初始状态更新
        eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));

        try (var workFileLease = top.sywyar.pixivdownload.core.work.service.WorkFileLock.acquire(WorkType.ARTWORK, artworkId);
             var rebuild = new ArtworkRebuild()) {
            ensureNotCancelled(status);
            downloadLifecycle.publish(new DownloadEvent(attempt, DownloadEvent.Phase.STARTED));
            PartialArtwork partial = artworkDownloadHistory.partial(artworkId);
            String revision = partial != null ? PartialArtwork.sourceRevision(imageUrls, other.getSourceUploadDate()) : null;
            var mediaSettings = other.resolveMediaOutputSettings();
            var imageFormats = new TreeSet<>(List.of(mediaSettings.getImageFormats().split(",")));
            String outputSettings = imageFormats + "/"
                    + mediaSettings.getQuality() + "/" + mediaSettings.isWebpLossless() + "/" + mediaSettings.getMaximumEdge();
            boolean animation = other.isUgoira() && other.getUgoiraZipUrl() != null;
            boolean restart = partial != null && (animation || !Objects.equals(partial.sourceRevision(), revision)
                    || !partial.outputSettings().equals(outputSettings)
                    || (other.getFileNameTemplate() != null && !other.getFileNameTemplate().isBlank()
                        && !partial.template().equals(requestedPlan.template()))
                    || partial.totalPages() != imageUrls.size()
                    || !Path.of(partial.folder()).equals(requestedPlan.directory()));
            if (restart && (!selected.isEmpty() || !other.isResolvedPageList()))
                throw LocalizedException.badRequest("download.selection.layout-changed",
                        "Submit the entire artwork to rebuild the changed page layout");
            FileNamePlan fileNamePlan = partial == null || restart ? requestedPlan : new FileNamePlan(
                    partial.template(), requestedPlan.recordTime(), requestedPlan.normalizedAuthorName(),
                    partial.baseNames(), requestedPlan.root(), requestedPlan.directory(), partial.maxLength());
            other.setFileNames(fileNamePlan.baseNames());
            Path downloadRoot = fileNamePlan.root().toAbsolutePath().normalize();
            Path downloadPath = fileNamePlan.directory();
            requireWithinDownloadRoot(downloadRoot, downloadPath);
            status.setFolderName(displayFolderName(downloadRoot, downloadPath));
            var registeredOutputs = partial == null && selected.isEmpty()
                    ? artworkDownloadLookup.registeredOutputs(artworkId) : Optional.<Set<Path>>empty();
            boolean verifiedPageList = other.isResolvedPageList() && !animation;
            // 未经上游核全的 URL 列表不能成为跨请求可续用的页布局。
            boolean unresolvedFirstDownload = partial == null && selected.isEmpty() && registeredOutputs.isEmpty()
                    && !verifiedPageList && !animation;
            boolean stageReplacement = restart || registeredOutputs.isPresent() || unresolvedFirstDownload || animation;
            status.plan(selected, animation ? 1 : imageUrls.size(), stageReplacement, other.isBookmark() || other.getCollectionId() != null);
            if (partial == null && registeredOutputs.isEmpty() && (!selected.isEmpty() || verifiedPageList)) {
                var layout = new PartialArtwork(artworkId, downloadPath.toString(), imageUrls.size(), fileNamePlan.template(),
                        fileNamePlan.maxLength(), outputSettings, PartialArtwork.sourceRevision(imageUrls, other.getSourceUploadDate()),
                        fileNamePlan.baseNames(), Map.of(), Map.of());
                if (!downloadPathGuard.claimDirectoryIf(WorkType.ARTWORK, artworkId, downloadPath,
                        () -> artworkDownloadHistory.startPartial(layout))) {
                    throw LocalizedException.badRequest("download.selection.library-registered",
                            "The artwork is already registered; read its saved pages or submit the whole work to replace its outputs");
                }
                partial = layout;
            } else {
                downloadPathGuard.claimDirectoryIf(WorkType.ARTWORK, artworkId, downloadPath, () -> true);
            }
            status.setDownloadPath(downloadPath.toString());
            PartialArtwork resume = stageReplacement ? null : partial;
            Path existingOutput = resume == null ? null : resume.existingOutput(storage).orElse(null);
            MediaSink sink = stageReplacement ? rebuild.wholeArtwork() : imageOutputService.downloadedMedia(artworkId, resume != null);
            boolean mayComplete = resume != null && (selected.isEmpty() || resume.media().size()
                    + selected.stream().filter(i -> !resume.media().containsKey(i)).count() == imageUrls.size());
            var checkedRemote = mayComplete ? resume.checkRemoteVersions(storage) : null;
            var existingFiles = resume == null ? Map.<Integer, List<String>>of()
                    : resume.publishedFiles(selected.isEmpty() ? resume.media().keySet() : selected, Set.of(), checkedRemote, storage);
            boolean stagePages = resume != null && existingFiles.size() < requestedCount;
            Path outputDirectory = stageReplacement || stagePages
                    ? rebuild.start(paths, artworkId, verifiedPageList && resume != null ? resume.sourceRevision() : null)
                    : downloadPath;
            AtomicInteger successCount = new AtomicInteger(existingFiles.size());
            AtomicInteger transientPageFailures = new AtomicInteger();
            existingFiles.keySet().forEach(i -> status.finishPage(i + 1));
            recordPages.accept(existingFiles.size());

            Set<String> fileExtensions = ConcurrentHashMap.newKeySet();

            if (animation) {
                // === 动图 (ugoira) 处理：委托给 UgoiraService ===
                fileExtensions.addAll(ugoiraService.outputFormats(other));
                status.setCurrentImageIndex(0);
                eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));

                Consumer<UgoiraProgress> progressListener = progress -> {
                    ensureNotCancelled(status);
                    status.page(1).transfer().measure(progress.overallFraction(), 1);
                    status.page(1).output().measure(progress.overallFraction(), 1);
                    status.setUgoiraProgress(progress);
                    eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));
                };
                BooleanSupplier cancelled = () -> !database.available() || status.isCancelled() || DownloadCancellation.requested();
                MediaSink animationSink = !restart && registeredOutputs.isEmpty()
                        ? rebuild.initialPage(downloadPath, fileNamePlan.baseName(0)) : sink;
                successCount.set(ugoiraService.stageUgoira(artworkId, other, outputDirectory, referer, cookie,
                        progressListener, cancelled, animationSink, rebuild::stageFrameArchive));

                rebuild.downloadedPage(0, outputDirectory.resolve(fileNamePlan.baseName(0)));
                status.finishPage(1);
                recordPages.accept(successCount.get());
                eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));

            } else {
                // === 普通图片下载 ===
                AtomicLong remainingImageBytes = new AtomicLong(PixivImageTransferObserver.MAX_TASK_BYTES);
                for (String url : imageUrls) validatePixivUrl(url);
                try (var pipeline = new ImageOutputPipeline(!"original".equals(mediaSettings.getImageFormats()), () -> !database.available() || status.isCancelled() || DownloadCancellation.requested())) {
                    int requestIndex = -1;
                    boolean manual = ManualPacketExecution.active();
                    boolean previousImage = false;
                    for (int i = 0; i < imageUrls.size(); i++) {
                        if (!selected.isEmpty() && !selected.contains(i)) continue;
                        requestIndex++;
                        if (existingFiles.containsKey(i)) continue;
                        pipeline.awaitCapacity();
                        if (remainingImageBytes.get() <= 0) {
                            break;
                        }

                        String imageUrl = imageUrls.get(i);

                        status.setCurrentImageIndex(requestIndex);
                        status.setImageProgress(null);
                        eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));

                        try {
                            BooleanSupplier cancelled = () -> !database.available() || status.isCancelled() || DownloadCancellation.requested();
                            if (manual && previousImage) sleepCancellable(pacing.current().imageDelayMs(), cancelled);
                            previousImage = true;
                            MediaSink pageSink;
                            if (unresolvedFirstDownload) pageSink = rebuild.initialPage(downloadPath, fileNamePlan.baseName(i));
                            else if (resume != null) pageSink = rebuild.partialPage(fileTransactions, downloadPathGuard,
                                    artworkId, resume.observeRepair(i, storage), downloadPath, sink, cancelled);
                            else pageSink = sink;
                            Path fileStem = resume == null ? outputDirectory.resolve(fileNamePlan.baseName(i))
                                    : rebuild.pageStem(i, fileNamePlan.baseName(i));
                            int imageNumber = i + 1;
                            Consumer<ImageDownloadProgress> imageProgressListener = progress -> {
                                ensureNotCancelled(status);
                                status.setImageProgress(progress);
                                eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));
                            };
                            String extension = rebuild.reuseOriginal(i, fileStem, cancelled);
                            if (extension == null) {
                                extension = downloadImage(artworkId, imageUrl, fileStem, referer, cookie,
                                        imageNumber, imageUrls.size(), imageProgressListener, cancelled,
                                        remainingImageBytes, transientPageFailures);
                            } else {
                                status.page(imageNumber).transfer().finish();
                            }
                            if (extension != null) {
                                if (resume == null) rebuild.downloadedPage(i, fileStem);
                                if (unresolvedFirstDownload || resume != null) rebuild.downloadedSource(i, fileStem, extension);
                                var pageScope = attempt.diagnosticScope()
                                        .where(WorkUploadProgress.CURRENT, WorkUploadProgress.CURRENT.get())
                                        .where(DownloadStepProgress.CURRENT, step -> {
                                            status.updatePageStep(imageNumber, step);
                                            eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));
                                        })
                                        .where(DownloadProgressBudget.CURRENT, status.page(imageNumber).store())
                                        .where(WorkStoragePath.CONFIGURED_ROOT, fileNamePlan.root())
                                        .where(WorkStoragePath.EXISTING_OUTPUT, existingOutput);
                                String sourceExtension = extension;
                                pipeline.submit(() -> pageScope.run(() -> {
                                    try {
                                        processDownloadedImage(status, fileStem, sourceExtension, mediaSettings,
                                                imageNumber, imageUrls.size(), fileExtensions, successCount, transientPageFailures, pageSink, recordPages);
                                    } finally {
                                        status.updatePageStep(imageNumber, null);
                                        if (resume != null) rebuild.finishPage(imageNumber - 1, fileStem.getParent());
                                    }
                                }));
                                status.setImageProgress(null);
                                eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));
                            }
                            if (!manual && other.getDelayMs() > 0) sleepCancellable(other.getDelayMs(), cancelled);
                        } catch (Exception e) {
                            if (e instanceof CancellationException || e instanceof LocalizedException
                                    || e instanceof top.sywyar.pixivdownload.core.database.DatabaseBusyException
                                    || e instanceof top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException) {
                                throw e;
                            }
                            if (status.getImageProgress() != null) {
                                status.setImageProgress(status.getImageProgress().toBuilder()
                                        .status(ImageDownloadProgress.STATUS_FAILED).build());
                                eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));
                            }
                            if (isTransientNetworkFailure(e)) transientPageFailures.incrementAndGet();
                            log.error("Artwork page failed: artwork={} attempt={} page={} reason={}",
                                    artworkId, attempt.attemptId(), i + 1, failureReason(e));
                        }
                    }
                    pipeline.finish();
                }
            }

            ensureNotCancelled(status);


            int expectedCount = animation ? 1 : requestedCount;
            if (successCount.get() < expectedCount) {
                if (resume != null && !rebuild.downloadedPages().isEmpty())
                    indexDownloaded(status, artworkId, attempt, rebuild);
                // 有图片未下载成功时绝不写下载历史：一旦入库就会被「跳过已下载」判重挡住，缺页再也补不齐
                status.setSuccessCount(successCount.get());
                int missing = expectedCount - successCount.get();
                status.setFailedCount(missing);
                status.setTransientNetworkFailure(missing > 0 && missing == transientPageFailures.get());
                status.setCurrentImageIndex(-1);
                status.setFailed(true);
                status.setCompleted(true);
                status.setErrorMessage(messages.get("download.incomplete",
                        text(successCount.get()), text(expectedCount)));
                log.warn("Artwork download incomplete: artwork={} attempt={} completed={} expected={}",
                        artworkId, attempt.attemptId(), successCount.get(), expectedCount);
                eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));
                return false;
            }

            int covered = successCount.get();
            if (partial != null && !restart) {
                if (!selected.isEmpty()) {
                    var savedPages = partial.media().keySet();
                    covered = savedPages.size() + (int) selected.stream().filter(page -> !savedPages.contains(page)).count();
                }
                if (covered == imageUrls.size()) {
                    // 发布前从持久清单重新验证整部作品，包括本次写入及未请求的旧页。
                    var latest = artworkDownloadHistory.partial(artworkId);
                    var verified = ScopedValue.where(DownloadProgressBudget.CURRENT, status.verification()).call(() ->
                            latest.publishedFiles(latest.media().keySet(), rebuild.downloadedPages().keySet(), checkedRemote, storage));
                    covered = verified.size();
                    if (covered != imageUrls.size() && (selected.isEmpty() || !verified.keySet().containsAll(selected)))
                        throw new IOException("Artwork output changed before publication");
                    fileExtensions.clear();
                    for (int page : verified.keySet()) fileExtensions.addAll(latest.media().get(page).extensions());
                }
            }
            status.verification().finish();
            if (covered < imageUrls.size() && !animation) {
                indexDownloaded(status, artworkId, attempt, rebuild);
                applyCollectionActions(status, artworkId, other, cookie);
                finishSelection(status, attempt, requestedCount, covered, userUuid);
                succeeded = completedAttempt = true;
                return true;
            }

            // 记录下载信息
            var completion = completion(artworkId, title, status.getDownloadPath(), fileExtensions,
                    covered, other.getXRestrict(), other.isAi(), other.getAuthorId(), other.getDescription(), other.getTags(),
                    fileNamePlan.template(), fileNamePlan.recordTime(), fileNamePlan.normalizedAuthorName(),
                    other.getSeriesId(), other.getSeriesOrder(), fileNamePlan.maxLength(), fileNamePlan.baseNames());
            if (stageReplacement) {
                var expectedHashes = restart ? partial.verifiedOutputs(storage) : Map.<Path, String>of();
                var previousFiles = restart ? expectedHashes.keySet() : registeredOutputs.orElse(Set.of());
                ScopedValue.where(DownloadProgressBudget.CURRENT, status.publication()).call(() -> {
                    rebuild.publish(fileTransactions, downloadPathGuard, previousFiles, expectedHashes, completion,
                        imageOutputService.downloadedMedia(artworkId, false), () -> {
                            ensureNotCancelled(status);
                            reportStep("queue.step.record");
                            artworkDownloadHistory.record(completion);
                            status.beginReplacementCommit();
                        });
                    return null;
                });
            } else if (partial != null) {
                reportStep("queue.step.record");
                artworkDownloadHistory.completePartial(completion);
            } else {
                reportStep("queue.step.record");
                artworkDownloadHistory.record(completion);
            }
            status.publication().finish();
            status.metadata().measure(1, 3);
            completedAttempt = true;
            try {
                ensureNotCancelled(status);
                indexDownloaded(status, artworkId, attempt, rebuild);
            } finally {
                rebuild.completedArtwork();
                downloadLifecycle.publish(new DownloadEvent(attempt, DownloadEvent.Phase.COMPLETED));
            }

            ensureNotCancelled(status);
            recordAuthorInfo(artworkId, other, cookie);
            ensureNotCancelled(status);
            status.metadata().measure(2, 3);
            recordSeriesInfo(artworkId, other, cookie);
            status.metadata().finish();

            status.setSuccessCount(successCount.get());
            status.setFailedCount(0);
            status.setCurrentImageIndex(-1); // 完成后重置索引

            applyCollectionActions(status, artworkId, other, cookie);
            status.actions().finish();

            ensureNotCancelled(status);
            recordDownloadStatistics(covered);

            // 前端转发的原始 meta（若有）：下载成功、作品行已落库后旁路归一化为 数据库快照 + 列投影。
            // 普通辅助失败不影响下载；数据库失效会停止本次流程。
            ensureNotCancelled(status);
            captureForwardedMeta(artworkId, other);
            // 更新下载状态为完成。放在后置动作之后，确保最终事件包含收藏/收藏夹结果。
            status.setCompleted(true);
            status.setProviderStep(null);

            // 发送最终完成状态更新
            eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));
            succeeded = true;

        } catch (CancellationException e) {
            boolean unavailable = !database.available();
            log.atLevel(unavailable ? org.slf4j.event.Level.ERROR : org.slf4j.event.Level.INFO)
                    .log("Artwork download stopped artworkId={} attempt={} reason={}", artworkId, attempt.attemptId(), unavailable ? "database-unavailable" : "cancelled");
            status.setCancelled(!unavailable);
            status.setCompleted(true);
            status.setFailed(unavailable);
            status.setErrorMessage(messages.get(unavailable ? "plugin.recovery.database-unavailable" : "download.cancelled"));
            eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));
        } catch (top.sywyar.pixivdownload.core.database.DatabaseUnavailableException unavailable) {
            log.error("Artwork download failed artworkId={} attempt={} reason=database-unavailable", artworkId, attempt.attemptId());
            status.setFailed(true);
            status.setCompleted(true);
            status.setErrorMessage(messages.get("plugin.recovery.database-unavailable"));
            eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));
            throw unavailable;
        } catch (top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException unavailable) {
            status.setFailed(true);
            status.setCompleted(true);
            status.setErrorCode("ACQUISITION_CREDENTIALS_UNAVAILABLE");
            status.setErrorMessage(messages.get("error.acquisition.credentials-unavailable"));
            eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));
            log.warn("Artwork download paused: id={}, reason=ACQUISITION_CREDENTIALS_UNAVAILABLE", artworkId);
            throw unavailable;
        } catch (Exception e) {
            log.error("Artwork download failed: artwork={} attempt={} reason={}", artworkId, attempt.attemptId(), failureReason(e));
            status.setTransientNetworkFailure(isTransientNetworkFailure(e));
            status.setFailed(true);
            status.setCompleted(true);
            if (e instanceof top.sywyar.pixivdownload.core.database.DatabaseBusyException) {
                status.setErrorCode(top.sywyar.pixivdownload.core.database.DatabaseBusyException.CODE);
                status.setErrorMessageKey("download.error.database-busy");
                status.setErrorMessage(messages.get("download.error.database-busy"));
            } else if (e instanceof top.sywyar.pixivdownload.core.work.directory.DirectoryTemplateException directory) {
                status.setErrorCode("directory-template." + directory.reason());
                status.setErrorMessageKey(status.getErrorCode());
                status.setErrorMessageArgs(new Object[]{directory.variable()});
            } else {
                if (e instanceof LocalizedException localized) {
                    status.setErrorCode(localized.messageCode());
                    status.setErrorMessageKey(localized.messageCode());
                    status.setErrorMessageArgs(localized.messageArgs());
                }
                status.setErrorMessage(resolveStatusErrorMessage(e));
            }
            eventPublisher.publishEvent(new DownloadProgressEvent(this, artworkId, status, userUuid));
        } finally {
            if (!completedAttempt) {
                var reason = switch (status.getErrorCode()) {
                    case "ACQUISITION_CREDENTIALS_UNAVAILABLE" -> DownloadEvent.FailureReason.CREDENTIALS_UNAVAILABLE;
                    case top.sywyar.pixivdownload.core.database.DatabaseBusyException.CODE -> DownloadEvent.FailureReason.DATABASE_BUSY;
                    case "download.selection.layout-changed" -> DownloadEvent.FailureReason.OUTPUT_LAYOUT_CONFLICT;
                    case "download.selection.library-registered" -> DownloadEvent.FailureReason.OUTPUT_ALREADY_REGISTERED;
                    case "download.rebuild.target-exists", "download.rebuild.output-in-use" -> DownloadEvent.FailureReason.OUTPUT_FILE_CONFLICT;
                    case null, default -> null;
                };
                downloadLifecycle.publish(new DownloadEvent(attempt, status.isCancelled()
                        ? DownloadEvent.Phase.CANCELLED : DownloadEvent.Phase.FAILED, status.isCancelled() ? null : reason));
            }
            if (database.available() && !succeeded && status.isCompleted() && status.isFailed() && !status.isCancelled()) {
                recordDownloadFailureStatistics();
            }
            // 下载完成后保留状态 5 分钟；清理句柄也属于本 queue generation，热停时会被取消并移除。
            if (downloadStatusMap.get(statusKey) == status) {
                QueueStatusRetention.schedule(taskTracker, userUuid, taskScheduler,
                        Instant.now().plusSeconds(300),
                        () -> downloadStatusMap.remove(statusKey, status));
            }
        }
        if (succeeded) log.info("{}: attempt={}", logMessage("download.log.completed",
                id(artworkId), text(status.getSuccessCount()), text(imageUrls.size())), attempt.attemptId());
        return succeeded;
    }

    private void indexDownloaded(DownloadStatus status, long artworkId, DownloadAttempt attempt, ArtworkRebuild rebuild) {
        try {
            ScopedValue.where(ArtworkHashIndexMaintenance.DOWNLOADED_PAGES, rebuild.downloadedPages())
                    .where(DownloadProgressBudget.CURRENT, status.indexing())
                    .call(() -> artworkHashIndexMaintenance.rebuildArtwork(artworkId));
        } catch (Exception e) {
            log.warn("Artwork hash indexing failed: artwork={} attempt={} reason={}", artworkId, attempt.attemptId(), failureReason(e));
        }

        status.indexing().finish();
    }

    private static void reportStep(String key) {
        DownloadStepProgress.stage("batch-alt", key).report();
    }

    private void applyCollectionActions(DownloadStatus status, long artworkId, DownloadRequest.Other other, String cookie) {
        // 下载后收藏（可选，best-effort）
        if (other.isBookmark()) {
            ensureNotCancelled(status);
            reportStep("queue.step.bookmark");
            status.setBookmarkResult(pixivBookmarkActions.bookmarkArtwork(artworkId, cookie));
        }

        // 下载后加入收藏夹（可选，best-effort）
        if (other.getCollectionId() != null) {
            ensureNotCancelled(status);
            try {
                reportStep("queue.step.collection");
                boolean added = workCollectionMembership.addWork(
                        WorkType.ARTWORK, other.getCollectionId(), artworkId);
                status.setCollectionResult(added
                        ? WorkActionResult.success(messages.get("collection.result.added"))
                        : WorkActionResult.exists(messages.get("collection.result.exists")));
            } catch (Exception e) {
                log.warn(logMessage("download.log.collection.add.failed", artworkId, other.getCollectionId(), e.getClass().getSimpleName()));
                status.setCollectionResult(WorkActionResult.failed(messages.get("collection.result.failed")));
            }
        }
    }

    private void finishSelection(DownloadStatus status, DownloadAttempt attempt, int count, int covered, String userUuid) {
        status.setProviderStep(null);
        status.setDownloadedCount(count);
        status.setSuccessCount(count);
        status.setCurrentImageIndex(-1);
        status.setCompleted(true);
        downloadLifecycle.publish(new DownloadEvent(attempt, DownloadEvent.Phase.COMPLETED));
        eventPublisher.publishEvent(new DownloadProgressEvent(this, status.getArtworkId(), status, userUuid));
        log.info("Artwork page selection completed: artwork={} attempt={} selected={} covered={}",
                status.getArtworkId(), attempt.attemptId(), count, covered);
    }

    private void processDownloadedImage(DownloadStatus status, Path stem, String extension, top.sywyar.pixivdownload.download.media.MediaOutputSettings settings,
                                        int number, int total, Set<String> extensions, AtomicInteger successes,
                                        AtomicInteger transientPageFailures, MediaSink sink,
                                        java.util.function.IntConsumer recordPages) {
        try {
            ensureNotCancelled(status);
            extensions.addAll(imageOutputService.process(number - 1, stem, extension, settings, () -> !database.available() || status.isCancelled() || DownloadCancellation.requested(), progress -> {
                synchronized (status) {
                    ensureNotCancelled(status);
                    status.updateProcessingImage(number, ImageDownloadProgress.builder()
                            .status(ImageDownloadProgress.STATUS_RUNNING).phase(progress.phase()).processingStep(progress.step())
                            .imageNumber(number).totalImages(total).outputFormat(progress.outputFormat())
                            .outputIndex(progress.outputIndex()).outputCount(progress.outputCount()).build());
                    eventPublisher.publishEvent(new DownloadProgressEvent(this, status.getArtworkId(), status, status.getOwnerUuid()));
                }
            }, sink));
            synchronized (status) {
                ensureNotCancelled(status);
                status.finishPage(number);
                recordPages.accept(successes.incrementAndGet());
            }
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (IOException failure) {
            if (isTransientNetworkFailure(failure)) transientPageFailures.incrementAndGet();
            log.error("Artwork page output failed: artwork={} attempt={} page={} reason={}",
                    status.getArtworkId(), DownloadAttempt.CURRENT_ID.get(), number, failureReason(failure));
        } finally {
            synchronized (status) {
                status.updateProcessingImage(number, null);
                if (!status.isCancelled()) {
                    eventPublisher.publishEvent(new DownloadProgressEvent(this, status.getArtworkId(), status, status.getOwnerUuid()));
                }
            }
        }
    }

    private DownloadAttempt admit(long artworkId, DownloadAttempt supplied) {
        DownloadAttempt attempt = supplied == null
                ? new DownloadAttempt(UUID.randomUUID(), "artwork", Long.toString(artworkId)) : supplied;
        if (!attempt.workType().equals("artwork") || !attempt.workId().equals(Long.toString(artworkId)))
            throw new IllegalArgumentException("download attempt identity mismatch");
        try {
            downloadLifecycle.checkAdmission(attempt);
        } catch (top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadAdmissionRejectedException rejected) {
            throw LocalizedException.badRequest("download.admission.rejected", "Download admission rejected");
        }
        return attempt;
    }

    private DownloadRequest.Other applyOptions(DownloadAttempt attempt, DownloadRequest.Other supplied) {
        DownloadRequest.Other other = supplied == null ? new DownloadRequest.Other() : supplied;
        var options = new java.util.LinkedHashMap<String, String>();
        options.put("fileNameTemplate", other.getFileNameTemplate() == null ? "" : other.getFileNameTemplate());
        if (other.isMediaOutputEnabled()) {
            var media = other.resolveMediaOutputSettings();
            options.put("imageFormats", media.getImageFormats());
            options.put("ugoiraFormats", media.getUgoiraFormats());
        }
        var result = downloadLifecycle.options(attempt, options);
        if (!options.keySet().containsAll(result.keySet()))
            throw new IllegalArgumentException("unsupported download option");
        if (result.containsKey("fileNameTemplate")) other.setFileNameTemplate(result.get("fileNameTemplate"));
        if (result.containsKey("imageFormats")) other.setImageFormats(result.get("imageFormats"));
        if (result.containsKey("ugoiraFormats")) other.setUgoiraFormats(result.get("ugoiraFormats"));
        other.resolveMediaOutputSettings();
        return other;
    }

    private void requireWithinDownloadRoot(Path downloadRoot, Path downloadPath) {
        try {
            downloadPathGuard.requireWithinRoot(downloadRoot, downloadPath);
        } catch (DownloadPathRejectedException rejected) {
            throw LocalizedException.badRequest(
                    "download.path.segment.invalid",
                    "Unsafe download subdirectory: {0}",
                    downloadPath
            );
        }
    }

    private String displayFolderName(Path root, Path downloadPath) {
        try {
            return root.toAbsolutePath().normalize()
                    .relativize(downloadPath.toAbsolutePath().normalize())
                    .toString();
        } catch (IllegalArgumentException e) {
            return downloadPath.toString();
        }
    }

    private String downloadImage(long artworkId, String imageUrl, Path fileStem, String referer, String cookie,
                                 int imageNumber, int totalImages,
                                 Consumer<ImageDownloadProgress> progressListener,
                                 BooleanSupplier cancellationRequested,
                                 AtomicLong remainingImageBytes, AtomicInteger transientPageFailures) {
        int maxRetries = 3;
        int retryCount = 0;
        while (retryCount < maxRetries) {
            ensureNotCancelled(cancellationRequested);
            long maximumBytes = Math.min(
                    PixivImageTransferObserver.MAX_IMAGE_BYTES, remainingImageBytes.get());
            if (maximumBytes <= 0) {
                break;
            }
            long[] downloadedBytes = {0L};
            try {
                long[] totalBytes = {0L};
                int[] lastProgress = {-1};
                long[] lastBytes = {0L};
                long[] lastAt = {0L};
                URI refererUri = StringUtils.hasText(referer)
                        ? URI.create(referer)
                        : DEFAULT_PIXIV_REFERER;
                String extension = pixivImageDownloader.downloadImage(
                        URI.create(imageUrl), refererUri, fileStem, cookie,
                            new PixivImageTransferObserver() {
                                @Override
                                public long maximumBytes() {
                                    return maximumBytes;
                                }

                                @Override
                                public void checkCancelled() {
                                    ensureNotCancelled(cancellationRequested);
                                }

                                @Override
                                public void onContentLength(long contentLength) {
                                    totalBytes[0] = contentLength;
                                    lastProgress[0] = contentLength > 0 ? 0 : -1;
                                    lastAt[0] = System.currentTimeMillis();
                                    publishImageProgress(progressListener, ImageDownloadProgress.builder()
                                            .status(ImageDownloadProgress.STATUS_RUNNING)
                                            .imageNumber(imageNumber)
                                            .totalImages(totalImages)
                                            .downloadedBytes(0L)
                                            .totalBytes(contentLength > 0 ? contentLength : null)
                                            .progress(contentLength > 0 ? 0 : null)
                                            .build());
                                }

                                @Override
                                public void onBytesTransferred(long transferredBytes) {
                                    downloadedBytes[0] = transferredBytes;
                                    Integer progress = totalBytes[0] > 0
                                            ? Math.min(99, (int) (transferredBytes * 100 / totalBytes[0]))
                                            : null;
                                    if (shouldEmitImageByteProgress(
                                            progress, transferredBytes, lastProgress, lastBytes, lastAt)) {
                                        publishImageProgress(progressListener, ImageDownloadProgress.builder()
                                                .status(ImageDownloadProgress.STATUS_RUNNING)
                                                .imageNumber(imageNumber)
                                                .totalImages(totalImages)
                                                .downloadedBytes(transferredBytes)
                                                .totalBytes(totalBytes[0] > 0 ? totalBytes[0] : null)
                                                .progress(progress)
                                                .build());
                                    }
                                }
                        });
                if (extension != null) {
                    if (imageNumber < totalImages) {
                        publishImageProgress(progressListener, ImageDownloadProgress.builder()
                                .status(ImageDownloadProgress.STATUS_RUNNING)
                                .imageNumber(imageNumber + 1)
                                .totalImages(totalImages)
                                .downloadedBytes(0L)
                                .progress(0)
                                .build());
                    } else {
                        publishImageProgress(progressListener, ImageDownloadProgress.builder()
                                .status(ImageDownloadProgress.STATUS_COMPLETED)
                                .imageNumber(imageNumber)
                                .totalImages(totalImages)
                                .downloadedBytes(downloadedBytes[0])
                                .totalBytes(totalBytes[0] > 0 ? totalBytes[0] : null)
                                .progress(100)
                                .build());
                    }
                    return extension;
                }
                retryCount++;
                logAndBackoffBeforeRetry(
                        pageLabel(artworkId, imageNumber),
                        "TRANSFER_INCOMPLETE",
                        retryCount,
                        maxRetries,
                        cancellationRequested);
            } catch (CancellationException | top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException e) {
                throw e;
            } catch (Exception e) {
                retryCount++;
                if (retryCount == maxRetries && isTransientNetworkFailure(e)) transientPageFailures.incrementAndGet();
                logAndBackoffBeforeRetry(
                        pageLabel(artworkId, imageNumber), failureReason(e), retryCount, maxRetries, cancellationRequested);
            } finally {
                remainingImageBytes.updateAndGet(
                        remaining -> Math.max(0L, remaining - downloadedBytes[0]));
            }
        }
        publishImageProgress(progressListener, ImageDownloadProgress.builder()
                .status(ImageDownloadProgress.STATUS_FAILED)
                .imageNumber(imageNumber)
                .totalImages(totalImages)
                .build());
        return null;
    }

    private static String pageLabel(long artworkId, int imageNumber) {
        return "artworkId=" + artworkId + " page=" + imageNumber;
    }

    private void logAndBackoffBeforeRetry(
            String page,
            String reason,
            int retryCount,
            int maxRetries,
            BooleanSupplier cancellationRequested) {
        if (retryCount < maxRetries) {
            log.warn("Artwork page retry: attempt={} {} failedAttempts={} maxAttempts={} reason={}",
                    DownloadAttempt.CURRENT_ID.get(), page, retryCount, maxRetries, reason);
            sleepCancellable(2000L * retryCount, cancellationRequested);
        } else {
            log.error("Artwork page retries exhausted: attempt={} {} failedAttempts={} reason={}",
                    DownloadAttempt.CURRENT_ID.get(), page, retryCount, reason);
        }
    }

    private static boolean isTransientNetworkFailure(Exception failure) {
        return switch (failure) {
            case PixivImageTransferException transfer -> transfer.transportFailure().isTransient();
            case WorkStorageUnavailableException unavailable -> unavailable.isTransientNetworkFailure();
            default -> false;
        };
    }

    private static String failureReason(Exception failure) {
        return switch (failure) {
            case WorkStorageUnavailableException unavailable -> unavailable.reason().name();
            case PixivImageTransferException transfer -> "TRANSFER_" + transfer.transportFailure().name();
            default -> failure.getClass().getSimpleName();
        };
    }

    private void publishImageProgress(Consumer<ImageDownloadProgress> progressListener, ImageDownloadProgress progress) {
        if (progressListener != null) {
            progressListener.accept(progress);
        }
    }

    private void ensureNotCancelled(DownloadStatus status) {
        database.requireAvailable();
        if (DownloadCancellation.requested() || Thread.currentThread().isInterrupted() || status != null && status.isCancelled()) {
            throw new CancellationException(messages.get("download.cancelled"));
        }
    }

    private void ensureNotCancelled(BooleanSupplier cancellationRequested) {
        database.requireAvailable();
        if (cancellationRequested != null && cancellationRequested.getAsBoolean()) {
            throw new CancellationException(messages.get("download.cancelled"));
        }
    }

    private void sleepCancellable(long millis, BooleanSupplier cancellationRequested) {
        long deadline = System.currentTimeMillis() + Math.max(0L, millis);
        while (true) {
            ensureNotCancelled(cancellationRequested);
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                return;
            }
            try {
                Thread.sleep(Math.min(remaining, 200L));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException(messages.get("download.cancelled"));
            }
        }
    }

    private boolean shouldEmitImageByteProgress(Integer progress, long bytes,
                                                int[] lastProgress, long[] lastBytes, long[] lastAt) {
        long now = System.currentTimeMillis();
        int currentProgress = progress == null ? -1 : progress;
        if (currentProgress != lastProgress[0]
                || bytes - lastBytes[0] >= 512 * 1024
                || now - lastAt[0] >= 1000) {
            lastProgress[0] = currentProgress;
            lastBytes[0] = bytes;
            lastAt[0] = now;
            return true;
        }
        return false;
    }

    // 获取下载状态
    public DownloadStatus getDownloadStatus(Long artworkId) {
        return findAnyStatus(artworkId);
    }

    @Override
    public DownloadStatus getScheduleStatus(Long artworkId, String runIdentity) {
        return downloadStatusMap.get(scheduleStatusKey(artworkId, runIdentity));
    }

    private String scheduleStatusKey(Long artworkId, String runIdentity) {
        return "scheduler:" + artworkId + ":" + runIdentity;
    }

    public DownloadStatus getDownloadStatus(Long artworkId, String ownerUuid, boolean admin) {
        if (admin) {
            return findAnyStatus(artworkId);
        }
        DownloadStatus status = downloadStatusMap.get(statusKey(artworkId, ownerUuid));
        return canAccessStatus(status, ownerUuid, false) ? status : null;
    }

    public List<Long> getDownloadStatus() {
        return getDownloadStatus(null, true);
    }

    /** SSE 重连及心跳只补发当前身份可见的未终结任务，不重放历史结果。 */
    public List<DownloadStatus> activeStatuses(String ownerUuid, boolean admin) {
        return downloadStatusMap.values().stream()
                .filter(status -> !status.isCompleted() && !status.isFailed() && !status.isCancelled())
                .filter(status -> canAccessStatus(status, ownerUuid, admin)).toList();
    }

    public List<Long> getDownloadStatus(String ownerUuid, boolean admin) {
        Set<Long> downloadStatus = new LinkedHashSet<>();
        for (DownloadStatus status : downloadStatusMap.values()) {
            if (canAccessStatus(status, ownerUuid, admin)) {
                downloadStatus.add(status.getArtworkId());
            }
        }
        return new ArrayList<>(downloadStatus);
    }

    /**
     * 返回下载工作台当前可证明的队列卡片与运行任务纯值，不暴露 owner、路径或可执行句柄。
     * 已结束状态仍按既有保留窗口留在查询 map 中，但不再列为运行任务。
     *
     * @return 当前桌面首页只读快照
     */
    @Override
    public DesktopDashboardSnapshot snapshot() {
        Instant observedAt = Instant.now();
        QueueTaskTracker.Snapshot queue = taskTracker.snapshot();
        DailyOutcomes today = null;
        try {
            today = artworkDownloadStatistics.today();
        } catch (RuntimeException failure) {
            log.warn(logMessage("download.log.statistics.failed", failure.getClass().getSimpleName()));
        }
        List<DesktopDashboardCardContribution> cards = List.of(
                today == null
                        ? unavailableCard("today-downloads", 10,
                        text("desktop.control-center.card.today-downloads", "Today's downloads"),
                        DesktopUiIcon.DOWNLOAD, observedAt)
                        : todayDownloadsCard(today, observedAt),
                new DesktopDashboardCardContribution(
                        "waiting-queue",
                        20,
                        text("desktop.control-center.card.waiting-queue", "Waiting queue"),
                        DesktopUiText.raw(Integer.toString(queue.queued())),
                        queue.accepting()
                                ? text("desktop.control-center.card.queue.accepting",
                                "{0} queued, {1} running",
                                Integer.toString(queue.queued()), Integer.toString(queue.running()))
                                : text("desktop.control-center.card.queue.quiesced",
                                "{0} queued, {1} running; intake stopped",
                                Integer.toString(queue.queued()), Integer.toString(queue.running())),
                        DesktopUiTone.INFO,
                        DesktopUiIcon.QUEUE,
                        DesktopControlCenterAvailability.AVAILABLE,
                        observedAt),
                today == null
                        ? unavailableCard("success-rate", 30,
                        text("desktop.control-center.card.success-rate", "Success rate"),
                        DesktopUiIcon.SUCCESS, observedAt)
                        : successRateCard(today, observedAt));

        List<DesktopRunningTaskContribution> runningTasks = new ArrayList<>();
        for (Map.Entry<String, DownloadStatus> entry : List.copyOf(downloadStatusMap.entrySet())) {
            DesktopRunningTaskContribution task = runningTask(entry.getKey(), entry.getValue(), observedAt);
            if (task != null) {
                runningTasks.add(task);
            }
        }
        return new DesktopDashboardSnapshot(cards, runningTasks, observedAt);
    }

    private static DesktopDashboardCardContribution todayDownloadsCard(
            DailyOutcomes today,
            Instant observedAt) {
        return new DesktopDashboardCardContribution(
                "today-downloads",
                10,
                text("desktop.control-center.card.today-downloads", "Today's downloads"),
                DesktopUiText.raw(Integer.toString(today.completed())),
                outcomeSummary(today),
                DesktopUiTone.INFO,
                DesktopUiIcon.DOWNLOAD,
                DesktopControlCenterAvailability.AVAILABLE,
                observedAt);
    }

    private static DesktopDashboardCardContribution successRateCard(
            DailyOutcomes today,
            Instant observedAt) {
        long attempted = (long) today.completed() + today.failed();
        String percentage = attempted == 0
                ? "—"
                : Math.round(today.completed() * 100.0d / attempted) + "%";
        return new DesktopDashboardCardContribution(
                "success-rate",
                30,
                text("desktop.control-center.card.success-rate", "Success rate"),
                DesktopUiText.raw(percentage),
                outcomeSummary(today),
                DesktopUiTone.SUCCESS,
                DesktopUiIcon.SUCCESS,
                DesktopControlCenterAvailability.AVAILABLE,
                observedAt);
    }

    private static DesktopUiText outcomeSummary(DailyOutcomes today) {
        return text(
                "desktop.control-center.card.today-summary",
                "{0} completed, {1} failed today",
                Integer.toString(today.completed()),
                Integer.toString(today.failed()));
    }

    private static DesktopDashboardCardContribution unavailableCard(
            String cardId,
            int order,
            DesktopUiText title,
            DesktopUiIcon icon,
            Instant observedAt) {
        return new DesktopDashboardCardContribution(
                cardId,
                order,
                title,
                DesktopUiText.raw("—"),
                text("desktop.control-center.card.unavailable", "Reliable statistics unavailable"),
                DesktopUiTone.DEFAULT,
                icon,
                DesktopControlCenterAvailability.UNAVAILABLE,
                observedAt);
    }

    private static DesktopRunningTaskContribution runningTask(
            String statusKey,
            DownloadStatus status,
            Instant observedAt) {
        if (status == null || status.isCompleted() || status.isFailed() || status.isCancelled()) {
            return null;
        }
        int total = Math.max(0, status.getTotalImages());
        int downloaded = Math.max(0, Math.min(status.getDownloadedCount(), total));
        boolean started = status.getCurrentImageIndex() >= 0;
        DesktopRunningTaskContribution.Status taskStatus = !started
                ? DesktopRunningTaskContribution.Status.PREPARING
                : total > 0 && downloaded >= total
                ? DesktopRunningTaskContribution.Status.FINALIZING
                : DesktopRunningTaskContribution.Status.RUNNING;
        DesktopUiText supportingText = !started
                ? text("desktop.control-center.task.preparing", "Preparing download")
                : total > 0
                ? text("desktop.control-center.task.progress", "{0} of {1} images downloaded",
                Integer.toString(downloaded), Integer.toString(total))
                : text("desktop.control-center.task.downloading", "Downloading");
        var step = status.measuredStep();
        Double progress = total > 0 ? (double) downloaded / total : null;
        if (step != null) {
            supportingText = DesktopUiText.plugin(step.namespace(), step.labelKey(), step.labelKey());
            progress = step.total() == 0 ? null : (double) step.completed() / step.total();
            var image = status.getImageProgress();
            if (image != null && image.getProcessing() != null && !image.getProcessing().isEmpty())
                image = image.getProcessing().getFirst();
            String phase = image != null ? image.getPhase()
                    : status.getUgoiraProgress() != null ? status.getUgoiraProgress().getPhase() : null;
            if ("ffmpeg-waiting".equals(phase)) taskStatus = DesktopRunningTaskContribution.Status.QUEUED;
            else if ("finalizing".equals(phase)) taskStatus = DesktopRunningTaskContribution.Status.FINALIZING;
        }
        String title = boundedDashboardText(status.getTitle());
        DesktopUiText titleToken = title.isBlank()
                ? text("desktop.control-center.task.artwork", "Artwork {0}",
                String.valueOf(status.getArtworkId()))
                : DesktopUiText.raw(title);
        return new DesktopRunningTaskContribution(
                "illust:" + UUID.nameUUIDFromBytes(statusKey.getBytes(StandardCharsets.UTF_8)),
                0,
                titleToken,
                supportingText,
                taskStatus,
                progress,
                DesktopControlCenterAvailability.AVAILABLE,
                observedAt);
    }

    private static DesktopUiText text(String key, String fallback, String... arguments) {
        return new DesktopUiText(DASHBOARD_NAMESPACE, key, fallback, List.of(arguments));
    }

    private static String boundedDashboardText(String value) {
        if (value == null) {
            return "";
        }
        int codePoints = value.codePointCount(0, value.length());
        int end = value.offsetByCodePoints(0, Math.min(codePoints, MAX_DASHBOARD_TEXT_CODE_POINTS));
        return value.substring(0, end);
    }

    /**
     * 取消所有 owner 对该作品的下载；限定单个 owner 时使用带 ownerUuid 的重载。
     */
    public void cancelDownload(Long artworkId) {
        downloadStatusMap.forEach(10, (key, status) -> {
            if (Objects.equals(status.getArtworkId(), artworkId)) {
                status.requestCancellation();
            }
        });
    }

    public void cancelDownload(Long artworkId, String ownerUuid, boolean admin) {
        if (admin) {
            cancelDownload(artworkId);
            return;
        }
        DownloadStatus status = getDownloadStatus(artworkId, ownerUuid, admin);
        if (status != null) {
            status.requestCancellation();
        }
    }

    public int forceClearDownloads() {
        int cancelledTasks = 0;
        int clearedStatuses = 0;
        Throwable failure = null;
        try {
            cancelledTasks = taskTracker.cancelActive();
        } catch (Throwable error) {
            failure = error;
        }
        try {
            clearedStatuses = forceClearDownloads(status -> true);
        } catch (Throwable error) {
            failure = mergeFailure(failure, error);
        }
        rethrow(failure);
        return clearedStatuses > 0 ? clearedStatuses : cancelledTasks;
    }

    public int forceClearDownloadsForOwner(@Nullable String ownerUuid) {
        int cancelledTasks = 0;
        int clearedStatuses = 0;
        Throwable failure = null;
        try {
            cancelledTasks = taskTracker.cancelForOwner(ownerUuid);
        } catch (Throwable error) {
            failure = error;
        }
        try {
            clearedStatuses = forceClearDownloads(
                    status -> Objects.equals(status.getOwnerUuid(), ownerUuid));
        } catch (Throwable error) {
            failure = mergeFailure(failure, error);
        }
        rethrow(failure);
        return clearedStatuses > 0 ? clearedStatuses : cancelledTasks;
    }

    /** 先停止接收并取得唯一 drain；本方法不执行插件 callback。 */
    public QueueGenerationDrain prepareQuiesceDownloads() {
        return taskTracker.prepareQuiesce();
    }

    /** drain 已由生命周期保存后，再取消本代任务并清理状态。 */
    public void cancelQuiescedDownloads() {
        Throwable failure = null;
        try {
            taskTracker.cancelQuiescedTasks();
        } catch (Throwable error) {
            failure = error;
        }
        try {
            forceClearDownloads(status -> true);
        } catch (Throwable error) {
            failure = mergeFailure(failure, error);
        }
        rethrow(failure);
    }

    private int forceClearDownloads(java.util.function.Predicate<DownloadStatus> matcher) {
        int cleared = 0;
        Throwable failure = null;
        for (var entry : List.copyOf(downloadStatusMap.entrySet())) {
            String key = entry.getKey();
            DownloadStatus status = entry.getValue();
            try {
                if (status == null || !matcher.test(status)) {
                    continue;
                }
                cancelTrackedStatus(status);
                if (downloadStatusMap.remove(key, status)) {
                    cleared++;
                }
                eventPublisher.publishEvent(new DownloadProgressEvent(this, status.getArtworkId(), status, status.getOwnerUuid()));
            } catch (Throwable error) {
                failure = mergeFailure(failure, error);
            }
        }
        rethrow(failure);
        return cleared;
    }

    private void cancelTrackedStatus(DownloadStatus status) {
        if (!status.requestCancellation()) return;
        status.setCompleted(true);
        status.setFailed(false);
        status.setErrorMessage(messages.get("download.cancelled"));
    }

    private static void rethrow(Throwable failure) {
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (failure instanceof Error error) {
            throw error;
        }
    }

    private static Throwable mergeFailure(Throwable current, Throwable failure) {
        if (current == null) {
            return failure;
        }
        if (failureRank(failure) > failureRank(current)) {
            addSuppressedSafely(failure, current);
            return failure;
        }
        addSuppressedSafely(current, failure);
        return current;
    }

    private static int failureRank(Throwable failure) {
        if (failure instanceof VirtualMachineError || failure instanceof ThreadDeath) {
            return 2;
        }
        return failure instanceof Error ? 1 : 0;
    }

    private static void addSuppressedSafely(Throwable target, Throwable failure) {
        if (target == failure) {
            return;
        }
        try {
            target.addSuppressed(failure);
        } catch (Throwable ignored) {
            // 诊断附加失败不得覆盖主失败对象。
        }
    }

    private boolean canAccessStatus(DownloadStatus status, String ownerUuid, boolean admin) {
        if (status == null) {
            return false;
        }
        if (admin) {
            return true;
        }
        return status.getOwnerUuid() != null && status.getOwnerUuid().equals(ownerUuid);
    }

    /**
     * 在所有 owner 中查找首个匹配 artworkId 的下载状态。
     * 多个 owner 同时下载同一作品时可返回其中任意一个，不能据此判断特定 owner 的状态。
     */
    private DownloadStatus findAnyStatus(Long artworkId) {
        if (artworkId == null) {
            return null;
        }
        for (DownloadStatus status : downloadStatusMap.values()) {
            if (Objects.equals(status.getArtworkId(), artworkId)) {
                return status;
            }
        }
        return null;
    }

    private String statusKey(Long artworkId, String ownerUuid) {
        return (ownerUuid == null ? "admin" : ownerUuid) + ":" + artworkId;
    }

    private FileNamePlan buildFileNamePlan(Long artworkId, String title, int count, DownloadRequest.Other other) {
        var directoryTemplate = top.sywyar.pixivdownload.core.work.directory.WorkDirectoryTemplate.parse(
                downloadSettings.directoryTemplate(other.directoryMode()));
        var collection = other.getCollectionId() == null
                ? new CollectionDownloadRootResolver.Context(directoryTemplate.fixedPrefix(), null)
                : collectionDownloadRootResolver.resolve(other.getCollectionId(), directoryTemplate.fixedPrefix());
        Path root = collection.root().toAbsolutePath().normalize();
        String collectionName = collection.name();
        Long collectionId = collectionName == null ? null : other.getCollectionId();
        var naming = new PixivWorkFileNameFormatter.Context(collectionId, collectionName,
                other.getSeriesId(), other.getSeriesTitle(), other.getSeriesOrder(), other.getUsername());
        var values = new java.util.HashMap<String, String>();
        values.put("artworkId", String.valueOf(artworkId));
        values.put("artworkTitle", title);
        values.put("authorId", other.getAuthorId() == null ? null : other.getAuthorId().toString());
        values.put("authorName", other.getAuthorName());
        values.put("username", naming.username());
        values.put("collectionId", collectionId == null ? null : collectionId.toString());
        values.put("collectionName", collectionName);
        values.put("seriesId", naming.seriesId() == null ? null : naming.seriesId().toString());
        values.put("seriesName", naming.seriesTitle());
        values.put("seriesTitle", naming.seriesTitle());
        values.put("seriesOrder", naming.seriesOrder() == null ? null : naming.seriesOrder().toString());
        values.put("R18", other.getXRestrict() == 2 ? "R18G" : other.getXRestrict() == 1 ? "R18" : "");
        Path directory = directoryTemplate.resolve(root, values);
        requireWithinDownloadRoot(root, directory);
        String template = PixivWorkFileNameFormatter.normalizeTemplate(other.getFileNameTemplate());
        long preferredTime = EpochMillisNormalizer.normalize(other.getFileNameTimestamp());
        long recordTime = artworkDownloadHistory.allocateRecordTime(preferredTime);
        String sanitizedAuthorName = PixivWorkFileNameFormatter.sanitize(other.getAuthorName());
        var supported = downloadPathGuard.pathSupport(directory);
        DownloadPathPlan resolved = DownloadPathPlan.resolve(directory,
                supported == null ? DownloadPathLimits.UNKNOWN::accepts : supported,
                length -> PixivWorkFileNameFormatter.formatAll(template, artworkId, title, other.getAuthorId(),
                        other.getAuthorName(), recordTime, count, other.isAi(), other.getXRestrict(), length,
                        naming),
                PixivWorkFileNameFormatter.formatAll(PixivWorkFileNameFormatter.DEFAULT_TEMPLATE, artworkId,
                        title, other.getAuthorId(), other.getAuthorName(), recordTime, count, other.isAi(), other.getXRestrict()),
                other.isUgoira() ? List.of(".webp", ".webp.part", "_thumb.jpg", ".frames.properties")
                        : List.of(".jpg", ".image-download.part", "_thumb.jpg"),
                other.isUgoira() ? List.of("_ugoira_frames.zip.part", "_frames_tmp/ffmpeg-progress.log")
                        : List.of(".image-download-00000000000000000000.part.part"),
                DownloadPathAction.parse(other.getPathOverflowAction()));
        List<String> computed = resolved.baseNames();
        List<String> provided = PixivWorkFileNameFormatter.normalizeProvidedBaseNames(other.getFileNames(), count, artworkId);
        if (!provided.isEmpty() && !provided.equals(computed)) {
            log.debug(logMessage("download.log.filename-mismatch", artworkId));
        }
        return new FileNamePlan(
                resolved.defaultName() ? PixivWorkFileNameFormatter.DEFAULT_TEMPLATE : template,
                recordTime,
                sanitizedAuthorName.isEmpty() ? null : sanitizedAuthorName,
                provided.equals(computed) ? provided : computed, collection.configuredRoot(), directory, resolved.maxLength());
    }

    private static ArtworkDownloadCompletion completion(Long artworkId, String title, String folderPath, Set<String> fileExtensions,
                                int count, int xRestrict, boolean isAi, Long authorId, String description, List<WorkTag> tags,
                                String fileNameTemplate, long recordTime, String normalizedAuthorName,
                                Long seriesId, Long seriesOrder, int maxLength, List<String> fileNames) {
        return new ArtworkDownloadCompletion(
                artworkId,
                title,
                Path.of(folderPath).toAbsolutePath(),
                count,
                fileExtensions,
                recordTime,
                xRestrict,
                isAi,
                authorId,
                PixivDescriptionHtml.normalizeLinks(description),
                fileNameTemplate,
                normalizedAuthorName,
                seriesId,
                seriesOrder,
                tags,
                maxLength,
                fileNames
        );
    }

    private void recordDownloadStatistics(int imageCount) {
        try {
            artworkDownloadStatistics.recordCompleted(imageCount);
        } catch (Exception e) {
            log.warn(logMessage("download.log.statistics.failed", e.getClass().getSimpleName()));
        }
    }

    private void recordDownloadFailureStatistics() {
        try {
            artworkDownloadStatistics.recordFailed();
        } catch (Exception e) {
            log.warn(logMessage("download.log.statistics.failed", e.getClass().getSimpleName()));
        }
    }

    private record FileNamePlan(
            String template,
            long recordTime,
            String normalizedAuthorName,
            List<String> baseNames, Path root, Path directory, int maxLength) {
        String baseName(int page) {
            if (page >= 0 && page < baseNames.size()) {
                return baseNames.get(page);
            }
            return "page_" + Math.max(page, 0);
        }
    }

    /**
     * 前端转发的原始 meta（{@code other.rawMetaJson}）落地：交由 {@link WorkMetadataCapture} 解析 + 归一化。
     * 仅前端交互下载链路填充该字段（计划任务走后端自抓 body，不填）。捕获已是下载成功后的旁路动作，
     * 普通辅助故障只记日志；数据库失效必须停止后续动作。
     */
    private void captureForwardedMeta(Long artworkId, DownloadRequest.Other other) {
        if (other == null || !StringUtils.hasText(other.getRawMetaJson())) {
            return;
        }
        try {
            workMetadataCapture.captureForwarded(WorkType.ARTWORK, artworkId, other.getRawMetaJson());
        } catch (top.sywyar.pixivdownload.core.database.DatabaseUnavailableException unavailable) {
            throw unavailable;
        } catch (RuntimeException e) {
            log.warn("Failed to capture forwarded meta: artworkId={}, errorType={}", artworkId, e.getClass().getSimpleName());
        }
    }

    private void recordAuthorInfo(Long artworkId, DownloadRequest.Other other, String cookie) {
        try {
            if (other != null && other.getAuthorId() != null) {
                reportStep("queue.step.author.save");
                authorObservationService.observe(other.getAuthorId(), other.getAuthorName());
                return;
            }
            reportStep("queue.step.author.fetch");
            artworkAuthorLookup.resolveMissing(artworkId, cookie);
        } catch (Exception e) {
            log.warn("{}: errorType={}", logMessage("download.log.record-author.failed", id(artworkId)), e.getClass().getSimpleName());
        }
    }

    private void recordSeriesInfo(Long artworkId, DownloadRequest.Other other, String cookie) {
        try {
            // Pixiv 系列几乎只挂在漫画 (illustType == 1) 上。当前端已经知道作品类型时，
            // 避免对插画/动图也发一次 /ajax/illust/{id} —— 批量下载时 N 张作品 = N 次额外请求很容易被限流。
            // illustType 为空（旧前端 / 未传）才回退到代理查询。
            Integer illustType = other == null ? null : other.getIllustType();
            reportStep("queue.step.series");
            artworkSeriesObserver.observe(new ArtworkSeriesObservation(
                    artworkId,
                    illustType == null || illustType == 1,
                    other == null ? null : other.getSeriesId(),
                    other == null ? null : other.getSeriesTitle(),
                    other == null ? null : other.getAuthorId(),
                    other == null ? null : other.getSeriesDescription(),
                    other == null ? null : other.getSeriesCoverUrl()
            ), cookie);
        } catch (Exception e) {
            log.warn("{}: errorType={}", logMessage("download.log.record-series.failed", id(artworkId)), e.getClass().getSimpleName());
        }
    }

    @Override
    public boolean isArtworkDownloaded(long artworkId, boolean verifyFiles) {
        return artworkDownloadLookup.isDownloaded(artworkId, verifyFiles);
    }

    /**
     * SSRF 防护：仅允许向 Pixiv 图床（*.pximg.net）发起 HTTPS 请求。
     * 防止攻击者利用下载接口探测内网或访问任意 URL。
     * public static 供 Controller 在同步阶段提前校验，Service 内保留为纵深防御。
     */
    public static void validatePixivUrl(String url) {
        if (url == null || url.isBlank()) return;
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(scheme)) {
                throw LocalizedException.badRequest(
                        "download.url.https-only",
                        "只允许 HTTPS 协议的下载 URL: {0}",
                        url
                );
            }
            if (host == null || !host.endsWith(".pximg.net")) {
                throw LocalizedException.badRequest(
                        "download.url.host.not-allowed",
                        "下载 URL 的域名不在白名单内: {0}",
                        host
                );
            }
        } catch (URISyntaxException e) {
            throw LocalizedException.badRequest(
                    "download.url.invalid",
                    "无效的下载 URL: {0}",
                    url
            );
        }
    }

    private String logMessage(String code, Object... args) {
        return messages.getForLog(code, args);
    }

    private String id(Long value) {
        return value == null ? "null" : String.valueOf(value);
    }

    private String text(int value) {
        return String.valueOf(value);
    }

    private String resolveStatusErrorMessage(Exception error) {
        if (error instanceof LocalizedException localized) {
            return messages.getOrDefault(
                    Locale.getDefault(),
                    localized.messageCode(),
                    localized.defaultMessage(),
                    localized.messageArgs()
            );
        }
        return messages.get(Locale.getDefault(), "error.unexpected");
    }
}
