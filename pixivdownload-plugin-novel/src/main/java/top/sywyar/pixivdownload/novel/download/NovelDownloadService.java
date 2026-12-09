package top.sywyar.pixivdownload.novel.download;

import top.sywyar.pixivdownload.core.download.DownloadProgressBudget;

import top.sywyar.pixivdownload.core.download.DownloadStepProgress;

import top.sywyar.pixivdownload.core.download.DownloadCancellation;
import top.sywyar.pixivdownload.core.asset.storage.WorkUploadProgress;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import top.sywyar.pixivdownload.core.collection.CollectionDownloadRootResolver;
import top.sywyar.pixivdownload.core.collection.WorkCollectionMembership;
import top.sywyar.pixivdownload.core.pixiv.PixivBookmarkActions;
import top.sywyar.pixivdownload.core.pixiv.PixivDescriptionHtml;
import top.sywyar.pixivdownload.core.pixiv.PixivImageDownloader;
import top.sywyar.pixivdownload.core.pixiv.PixivImageTransferObserver;
import top.sywyar.pixivdownload.plugin.api.download.queue.QueueGenerationDrain;
import top.sywyar.pixivdownload.plugin.api.download.queue.QueueTaskTracker;
import top.sywyar.pixivdownload.plugin.runtime.download.queue.QueueStatusRetention;
import top.sywyar.pixivdownload.core.time.EpochMillisNormalizer;
import top.sywyar.pixivdownload.core.work.WorkActionResult;
import top.sywyar.pixivdownload.core.pixiv.filename.PixivWorkFileNameFormatter;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.service.AuthorObservationService;
import top.sywyar.pixivdownload.core.work.service.DownloadPathGuard;
import top.sywyar.pixivdownload.core.work.service.DownloadPathPlan;
import top.sywyar.pixivdownload.core.work.service.DownloadPathLimits;
import top.sywyar.pixivdownload.core.work.service.DownloadPathAction;
import top.sywyar.pixivdownload.core.work.service.DownloadPathRejectedException;
import top.sywyar.pixivdownload.core.work.service.WorkFileNameCatalog;
import top.sywyar.pixivdownload.core.work.service.WorkMetadataCapture;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.novel.db.NovelDatabase;
import top.sywyar.pixivdownload.novel.request.NovelDownloadRequest;

import java.nio.file.Files;
import top.sywyar.pixivdownload.core.work.service.WorkAssetService;
import top.sywyar.pixivdownload.core.work.service.WorkFileLock;
import top.sywyar.pixivdownload.plugin.api.storage.RuntimePathProvider;
import top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadAttempt;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException;
import top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadEvent;
import top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadLifecycle;
import top.sywyar.pixivdownload.plugin.api.download.task.DownloadTaskProgress;
import top.sywyar.pixivdownload.core.database.DatabaseAvailability;
import java.nio.file.Path;
import top.sywyar.pixivdownload.core.asset.storage.WorkStoragePath;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import top.sywyar.pixivdownload.novel.NovelSeriesService;
import top.sywyar.pixivdownload.novel.translation.NovelAutoTranslateService;

@Slf4j
@Service
public class NovelDownloadService implements NovelDownloader {

    public enum NovelFormat {
        TXT("txt"), HTML("html"), EPUB("epub");

        private final String ext;

        NovelFormat(String ext) {
            this.ext = ext;
        }

        public String ext() { return ext; }

        public static NovelFormat parse(String value) {
            if (value == null || value.isBlank()) return TXT;
            return switch (value.trim().toLowerCase(Locale.ROOT)) {
                case "html" -> HTML;
                case "epub" -> EPUB;
                default -> TXT;
            };
        }
    }

    private final WorkAssetService workAssets;
    private final RuntimePathProvider runtimePaths;
    private final top.sywyar.pixivdownload.novel.config.NovelDirectorySettings downloadConfig;
    private final WorkFileNameCatalog workFileNameCatalog;
    private final DownloadPathGuard downloadPathGuard;
    private final NovelDatabase novelDatabase;
    private final NovelSeriesService novelSeriesService;
    private final AuthorObservationService authorObservationService;
    private final WorkCollectionMembership workCollectionMembership;
    private final CollectionDownloadRootResolver collectionDownloadRootResolver;
    private final PixivBookmarkActions pixivBookmarkActions;
    private final TaskScheduler statusRetentionScheduler;
    private final NovelDownloadExecutionLane downloadExecutionLane;
    private final MessageResolver messages;
    private final NovelAutoTranslateService novelAutoTranslateService;
    private final WorkMetadataCapture workMetadataCapture;
    private final NovelDownloadDocumentWriter documentWriter;
    private final NovelDownloadMediaDownloader mediaDownloader;
    private final DownloadLifecycle downloadLifecycle;
    private final DatabaseAvailability database;

    private final ConcurrentHashMap<String, NovelDownloadStatus> statusMap = new ConcurrentHashMap<>();
    private final QueueTaskTracker taskTracker;

    public NovelDownloadService(top.sywyar.pixivdownload.novel.config.NovelDirectorySettings downloadConfig,
                                WorkFileNameCatalog workFileNameCatalog,
                                DownloadPathGuard downloadPathGuard,
                                NovelDatabase novelDatabase,
                                NovelSeriesService novelSeriesService,
                                AuthorObservationService authorObservationService,
                                WorkCollectionMembership workCollectionMembership,
                                CollectionDownloadRootResolver collectionDownloadRootResolver,
                                PixivBookmarkActions pixivBookmarkActions,
                                PixivImageDownloader pixivImageDownloader,
                                @Qualifier("novelStatusTaskScheduler")
                                TaskScheduler statusRetentionScheduler,
                                NovelDownloadExecutionLane downloadExecutionLane,
                                MessageResolver messages,
                                NovelAutoTranslateService novelAutoTranslateService,
                                WorkMetadataCapture workMetadataCapture,
                                @Qualifier("novelQueueTaskTracker") QueueTaskTracker taskTracker,
                                WorkAssetService workAssets, RuntimePathProvider runtimePaths,
                                DownloadLifecycle downloadLifecycle, DatabaseAvailability database) {
        this.downloadLifecycle = downloadLifecycle;
        this.database = database;
        this.workAssets = workAssets;
        this.runtimePaths = runtimePaths;
        this.downloadConfig = downloadConfig;
        this.workFileNameCatalog = workFileNameCatalog;
        this.downloadPathGuard = downloadPathGuard;
        this.novelDatabase = novelDatabase;
        this.novelSeriesService = novelSeriesService;
        this.authorObservationService = authorObservationService;
        this.workCollectionMembership = workCollectionMembership;
        this.collectionDownloadRootResolver = collectionDownloadRootResolver;
        this.pixivBookmarkActions = pixivBookmarkActions;
        this.statusRetentionScheduler = statusRetentionScheduler;
        this.downloadExecutionLane = downloadExecutionLane;
        this.messages = messages;
        this.novelAutoTranslateService = novelAutoTranslateService;
        this.workMetadataCapture = workMetadataCapture;
        this.taskTracker = taskTracker;
        this.documentWriter = new NovelDownloadDocumentWriter(messages);
        this.mediaDownloader = new NovelDownloadMediaDownloader(pixivImageDownloader, messages, database);
    }

    @Override
    public void download(NovelDownloadRequest request, String userUuid) {
        submit(null, request, userUuid);
    }

    /** 将公开提交身份交给小说自有队列，保留真实取消与 drain。 */
    public DownloadAttempt submit(DownloadAttempt suppliedAttempt, NovelDownloadRequest request, String userUuid) {
        DownloadAttempt attempt = prepareAttempt(suppliedAttempt, request);
        FilePlan plan = filePlan(request);
        QueueTaskTracker.Task task = taskTracker.prepareQueued(NovelQueueTaskOwners.download(userUuid));
        try {
            downloadLifecycle.track(attempt, task, userUuid, "novel", request.getTitle(), true, plan.directory());
            task.bind(() -> attempt.diagnosticScope().where(WorkStoragePath.CONFIGURED_ROOT, plan.root()).call(() -> downloadTracked(task, request, userUuid, plan, attempt)));
            downloadExecutionLane.execute(task);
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

    private DownloadAttempt prepareAttempt(DownloadAttempt supplied, NovelDownloadRequest request) {
        DownloadAttempt attempt = supplied == null
                ? new DownloadAttempt(java.util.UUID.randomUUID(), "novel", String.valueOf(request.getNovelId()))
                : supplied;
        if (!attempt.workType().equals("novel") || !attempt.workId().equals(String.valueOf(request.getNovelId())))
            throw new IllegalArgumentException("download attempt identity mismatch");
        downloadLifecycle.checkAdmission(attempt);
        if (request.getOther() == null) request.setOther(new NovelDownloadRequest.Other());
        var other = request.getOther();
        var options = Map.of(
                "fileNameTemplate", other.getFileNameTemplate() == null ? "" : other.getFileNameTemplate(),
                "format", NovelFormat.parse(other.getFormat()).ext());
        var result = downloadLifecycle.options(attempt, options);
        if (!options.keySet().containsAll(result.keySet()))
            throw new IllegalArgumentException("unsupported novel download option");
        if (result.containsKey("fileNameTemplate")) other.setFileNameTemplate(result.get("fileNameTemplate"));
        if (result.containsKey("format")) {
            String format = result.get("format");
            if (!java.util.Set.of("txt", "html", "epub").contains(format))
                throw new IllegalArgumentException("unsupported novel format");
            other.setFormat(format);
        }
        return attempt;
    }

    private FilePlan filePlan(NovelDownloadRequest request) {
        NovelDownloadRequest.Other other = request.getOther() == null
                ? new NovelDownloadRequest.Other() : request.getOther();
        var directoryTemplate = top.sywyar.pixivdownload.core.work.directory.WorkDirectoryTemplate.parse(
                downloadConfig.directoryTemplate(other.directoryMode()));
        var collection = other.getCollectionId() == null
                ? new CollectionDownloadRootResolver.Context(directoryTemplate.fixedPrefix(), null)
                : collectionDownloadRootResolver.resolve(other.getCollectionId(), directoryTemplate.fixedPrefix());
        Path root = collection.root().toAbsolutePath().normalize();
        String collectionName = collection.name();
        Long collectionId = collectionName == null ? null : other.getCollectionId();
        var naming = new PixivWorkFileNameFormatter.Context(collectionId, collectionName,
                other.getSeriesId(), other.getSeriesTitle(), other.getSeriesOrder(), other.getUsername());
        var values = new java.util.HashMap<String, String>();
        values.put("artworkId", String.valueOf(request.getNovelId()));
        values.put("artworkTitle", request.getTitle());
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
        downloadPathGuard.requireWithinRoot(root, directory);
        long preferred = other.getUploadTimestamp() != null ? EpochMillisNormalizer.normalize(other.getUploadTimestamp())
                : other.getFileNameTimestamp() == null ? System.currentTimeMillis()
                : EpochMillisNormalizer.normalize(other.getFileNameTimestamp());
        long timestamp = novelDatabase.getUniqueTime(preferred);
        String template = PixivWorkFileNameFormatter.normalizeTemplate(other.getFileNameTemplate());
        var supported = downloadPathGuard.pathSupport(directory);
        List<String> fixed = new java.util.ArrayList<>();
        fixed.add("0".repeat(WorkAssetService.PUBLICATION_TEMPORARY_NAME_LENGTH));
        if (other.getEmbeddedImages() != null) other.getEmbeddedImages().keySet().forEach(
                id -> fixed.add("embed_" + id + ".image-download.part"));
        List<String> suffixes = new java.util.ArrayList<>();
        suffixes.add("." + NovelFormat.parse(other.getFormat()).ext());
        if (other.getCoverUrl() != null && !other.getCoverUrl().isBlank()) {
            suffixes.add("_thumb.image-download.part");
        }
        DownloadPathPlan names = DownloadPathPlan.resolve(directory,
                supported == null ? DownloadPathLimits.UNKNOWN::accepts : supported,
                length -> PixivWorkFileNameFormatter.formatAll(template, request.getNovelId(), request.getTitle(),
                        other.getAuthorId(), other.getAuthorName(), timestamp, 1, other.isAi(), other.getXRestrict(), length,
                        naming),
                PixivWorkFileNameFormatter.formatAll(PixivWorkFileNameFormatter.DEFAULT_TEMPLATE, request.getNovelId(),
                        request.getTitle(), other.getAuthorId(), other.getAuthorName(), timestamp, 1, other.isAi(), other.getXRestrict()),
                suffixes, fixed, DownloadPathAction.parse(other.getPathOverflowAction()));
        return new FilePlan(collection.configuredRoot(), directory, timestamp,
                names.defaultName() ? PixivWorkFileNameFormatter.DEFAULT_TEMPLATE : template, names);
    }

    private record FilePlan(Path root, Path directory, long timestamp, String template, DownloadPathPlan names) {}

    @Override
    public boolean downloadBlocking(NovelDownloadRequest request, String userUuid) {
        try {
            return downloadExecutionLane.executeAndWait(() -> downloadBlockingInLane(request, userUuid));
        } catch (InterruptedException e) {
            throw new CancellationException("novel download interrupted");
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("novel download lane failed", e);
        }
    }

    private boolean downloadBlockingInLane(NovelDownloadRequest request, String userUuid) {
        DownloadAttempt attempt = prepareAttempt(null, request);
        FilePlan plan = filePlan(request);
        QueueTaskTracker.Task task = taskTracker.beginRunning(NovelQueueTaskOwners.download(userUuid));
        Throwable failure = null;
        try {
            downloadLifecycle.track(attempt, task, userUuid, "novel", request.getTitle(), false, plan.directory());
            return attempt.diagnosticScope().where(WorkStoragePath.CONFIGURED_ROOT, plan.root()).call(() -> downloadTracked(task, request, userUuid, plan, attempt));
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

    private boolean downloadTracked(QueueTaskTracker.Task task,
                                    NovelDownloadRequest request,
                                    String userUuid, FilePlan plan, DownloadAttempt attempt) {
        downloadLifecycle.checkAdmission(attempt);
        Long novelId = request.getNovelId();
        NovelDownloadRequest.Other other = request.getOther() == null
                ? new NovelDownloadRequest.Other() : request.getOther();
        NovelFormat format = NovelFormat.parse(other.getFormat());
        String title = request.getTitle() == null ? String.valueOf(novelId) : request.getTitle();
        NovelDownloadStatus status = new NovelDownloadStatus(novelId, title, format.ext(), userUuid);
        status.setScheduleRunIdentity(other.getScheduleRunIdentity());
        return ScopedValue.where(DownloadStepProgress.CURRENT, status::setProviderStep)
                .call(() -> executeDownload(task, request, userUuid, plan, attempt, other, format, status));
    }

    private boolean executeDownload(QueueTaskTracker.Task task, NovelDownloadRequest request, String userUuid,
                                    FilePlan plan, DownloadAttempt attempt, NovelDownloadRequest.Other other,
                                    NovelFormat format, NovelDownloadStatus status) {
        boolean succeeded = false;
        boolean recorded = false;
        Long novelId = status.getNovelId();
        String title = status.getTitle();
        java.util.function.Consumer<DownloadTaskProgress> reportProgress =
                progress -> downloadLifecycle.reportProgress(attempt, task, progress);
        String statusKey = other.getScheduleRunIdentity() == null ? statusKey(novelId, userUuid)
                : scheduleStatusKey(novelId, other.getScheduleRunIdentity());
        AtomicLong remainingImageBytes = new AtomicLong(PixivImageTransferObserver.MAX_TASK_BYTES);
        task.onCancellation(() -> cancelTrackedStatus(status));
        if (!task.publishIfActive(() -> statusMap.put(statusKey, status))) {
            downloadLifecycle.publish(new DownloadEvent(attempt, DownloadEvent.Phase.CANCELLED));
            return false;
        }

        Path stagedDirectory = null;
        try (var ignored = WorkFileLock.acquire(WorkType.NOVEL, novelId)) {
            String rawContent = request.getContent() == null ? "" : request.getContent();
            var embeddedIds = other.getEmbeddedImages() == null || other.getEmbeddedImages().isEmpty()
                    ? java.util.Set.<String>of() : NovelMarkupParser.findUploadedImageIds(rawContent);
            status.plan(!embeddedIds.isEmpty(),
                    other.getCoverUrl() != null && !other.getCoverUrl().isBlank(), other.isBookmark(), other.getCollectionId() != null);
            status.setStage("preparing");
            ensureNotCancelled(status);
            downloadLifecycle.publish(new DownloadEvent(attempt, DownloadEvent.Phase.STARTED));

            Path downloadRoot = plan.root().toAbsolutePath().normalize();
            Path downloadPath = plan.directory();
            downloadPathGuard.requireWithinRoot(downloadRoot, downloadPath);
            downloadPathGuard.claimDirectoryIf(WorkType.NOVEL, novelId, downloadPath, () -> true);
            status.setDownloadPath(downloadPath.toString());
            ensureNotCancelled(status);

            Path temp = Files.createDirectories(runtimePaths.dataDirectory().resolve("temp"));
            Path stagingRoot = Files.createDirectories(temp.resolve("download-staging"));
            stagedDirectory = Files.createTempDirectory(stagingRoot, "novel-");
            Path outputPath = stagedDirectory;

            // Resolve filename template
            long timestamp = plan.timestamp();
            String template = plan.template();
            long templateId = workFileNameCatalog.getOrCreateTemplateId(template);
            String safeAuthorName = PixivWorkFileNameFormatter.normalizeBaseName(
                    other.getAuthorName(), other.getAuthorId() == null ? "" : String.valueOf(other.getAuthorId()));
            Long fileAuthorNameId = safeAuthorName.isEmpty()
                    ? null : workFileNameCatalog.getOrCreateAuthorNameId(safeAuthorName);
            String baseName = plan.names().baseNames().get(0);

            // Best-effort 内嵌图片下载（与正文同目录、embed_{id}.{ext}）；
            // 写入 HTML/EPUB 之前完成，使写入时即可解析为本地图片链接。
            Map<String, String> embeddedExts = mediaDownloader.downloadEmbeddedImages(
                    novelId, embeddedIds, other.getEmbeddedImages(), outputPath, request.getCookie(), status,
                    remainingImageBytes, reportProgress);
            ensureNotCancelled(status);

            // Best-effort 封面下载（与正文同目录、_thumb.{ext}）。
            // 必须早于写文件：EPUB 需要把封面字节内嵌进电子书。
            if (other.getCoverUrl() != null && !other.getCoverUrl().isBlank()) {
                status.setStage("downloading-cover");
            }
            String coverExt = mediaDownloader.downloadCover(
                    novelId, other.getCoverUrl(), outputPath, baseName, request.getCookie(), status,
                    remainingImageBytes, reportProgress);
            ensureNotCancelled(status);

            // Write file
            status.setStage("writing");
            String ext = format.ext();
            documentWriter.write(
                    format,
                    novelId,
                    title,
                    other,
                    rawContent,
                    outputPath,
                    baseName,
                    coverExt,
                    embeddedExts
            );
            ensureNotCancelled(status);

            // Persist DB
            status.setStage("saving");
            String description = PixivDescriptionHtml.normalizeLinks(other.getDescription());
            long uniqueTime = timestamp;
            Map<Path, Path> publications = new java.util.LinkedHashMap<>();
            try (var files = Files.list(outputPath)) {
                files.forEach(file -> publications.put(downloadPath.resolve(file.getFileName()), file));
            }
            var uploads = new WorkUploadProgress.Tracker(status::setUploadProgress, other.isVerifyAfterUpload());
            ScopedValue.where(WorkUploadProgress.CURRENT, uploads).where(DownloadProgressBudget.CURRENT, status.publication()).call(() -> {
                workAssets.publishFiles(WorkType.NOVEL, novelId, publications, () -> {
                    ensureNotCancelled(status);
                    novelDatabase.insertNovel(novelId, title, downloadPath.toAbsolutePath().toString(), 1, ext, uniqueTime,
                            other.getXRestrict(), other.isAi(), other.getAuthorId(), description,
                            templateId, fileAuthorNameId, other.getSeriesId(), other.getSeriesOrder(),
                            other.getWordCount(), other.getTextLength(), other.getReadingTimeSeconds(),
                            other.getPageCount(), other.isOriginal(), other.getLanguage(), rawContent, coverExt,
                            plan.names().maxLength());

                    novelDatabase.saveFileBaseName(novelId, baseName);
                    if (other.getTags() != null) {
                        novelDatabase.clearNovelTags(novelId);
                        novelDatabase.saveNovelTags(novelId, other.getTags());
                    }
                    novelDatabase.clearNovelImages(novelId);
                    embeddedExts.forEach((id, imageExt) -> novelDatabase.saveNovelImage(novelId, id, imageExt));
                    ensureNotCancelled(status);
                });
                return null;
            });

            status.setStage("metadata");
            // Author + series
            ensureNotCancelled(status);
            if (other.getAuthorId() != null && other.getAuthorId() > 0) {
                authorObservationService.observe(other.getAuthorId(), other.getAuthorName());
            }
            if (other.getSeriesId() != null && other.getSeriesId() > 0) {
                ensureNotCancelled(status);
                // 前端/脚本若一并送来了系列简介/封面/tags，由 NovelSeriesService.observeWithMetadata 落库；
                // 否则退回到原来仅 upsert 标题/作者的 observeSeries()。
                boolean hasRichMeta = (other.getSeriesDescription() != null && !other.getSeriesDescription().isBlank())
                        || (other.getSeriesCoverUrl() != null && !other.getSeriesCoverUrl().isBlank())
                        || (other.getSeriesTags() != null && !other.getSeriesTags().isEmpty());
                if (hasRichMeta) {
                    novelSeriesService.observeWithMetadata(
                            other.getSeriesId(), other.getSeriesTitle(), other.getAuthorId(),
                            other.getSeriesDescription(), other.getSeriesCoverUrl(),
                            other.getSeriesTags(), request.getCookie(), remainingImageBytes.get());
                } else {
                    novelDatabase.observeSeries(other.getSeriesId(), other.getSeriesTitle(), other.getAuthorId());
                }
            }


            // Best-effort bookmark
            if (other.isBookmark()) {
                ensureNotCancelled(status);
                status.setStage("bookmarking");
                status.setBookmarkResult(pixivBookmarkActions.bookmarkNovel(novelId, request.getCookie()));
            }

            // Best-effort collection
            if (other.getCollectionId() != null) {
                ensureNotCancelled(status);
                status.setStage("collecting");
                try {
                    boolean added = workCollectionMembership.addWork(
                            WorkType.NOVEL, other.getCollectionId(), novelId);
                    status.setCollectionResult(added
                            ? WorkActionResult.success(messages.get("collection.result.added"))
                            : WorkActionResult.exists(messages.get("collection.result.exists")));
                } catch (Exception e) {
                    log.warn("novel collection add failed: novel={}, collection={}: {}",
                            novelId, other.getCollectionId(), e.getClass().getSimpleName());
                    status.setCollectionResult(WorkActionResult.failed(
                            messages.get("collection.result.failed")));
                }
            }

            ensureNotCancelled(status);
            recorded = true;
            downloadLifecycle.publish(new DownloadEvent(attempt, DownloadEvent.Phase.COMPLETED));

            // 前端转发的原始 meta（若有）：下载成功、小说行已落库后旁路归一化为 数据库快照 + 列投影。
            // 普通辅助失败不影响下载；数据库失效会停止本次流程。
            ensureNotCancelled(status);
            captureForwardedMeta(novelId, other);

            // Best-effort 下载即自动翻译：提交到服务端翻译队列（独立线程池、同系列串行），
            // 不阻塞本次下载收尾，失败绝不影响已完成的下载。
            if (other.isAutoTranslate()) {
                ensureNotCancelled(status);
                try {
                    novelAutoTranslateService.submit(novelId, other.getSeriesId(),
                            other.getAutoTranslateLanguage(),
                            other.getAutoTranslateSegmentSize() == null ? 0 : other.getAutoTranslateSegmentSize(),
                            other.isAutoTranslateMerge(), other.getAutoTranslateMergeFormat());
                } catch (Exception e) {
                    log.warn("Novel auto-translate submission failed: novelId={}, errorType={}", novelId, e.getClass().getSimpleName());
                }
            }
            status.complete();
            succeeded = true;
        } catch (CancellationException e) {
            cancelTrackedStatus(status);
            log.info("Novel download stopped novelId={} attempt={} reason=cancelled", novelId, attempt.attemptId());
        } catch (top.sywyar.pixivdownload.core.database.DatabaseUnavailableException unavailable) {
            log.error("Novel download failed novelId={} attempt={} reason=database-unavailable", novelId, attempt.attemptId());
            status.fail(messages.get("plugin.recovery.database-unavailable"));
            throw unavailable;
        } catch (top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException unavailable) {
            status.setErrorCode("ACQUISITION_CREDENTIALS_UNAVAILABLE");
            status.fail(messages.get("error.acquisition.credentials-unavailable"));
            log.warn("Novel download paused: id={}, reason=ACQUISITION_CREDENTIALS_UNAVAILABLE", novelId);
            throw unavailable;
        } catch (WorkStorageUnavailableException unavailable) {
            status.failStorage(unavailable);
            log.warn("Novel download storage failed: id={} attempt={} reason={}", novelId, attempt.attemptId(),
                    unavailable.reason().name());
        } catch (Exception e) {
            log.error("Novel download failed: id={} attempt={} reason={}", novelId, attempt.attemptId(),
                    e.getClass().getSimpleName());
            if (e instanceof top.sywyar.pixivdownload.core.work.directory.DirectoryTemplateException directory) {
                status.setErrorCode("directory-template." + directory.reason());
                status.setErrorMessageKey(status.getErrorCode());
                status.setErrorMessageArgs(new Object[]{directory.variable()});
                status.fail(null);
            } else status.fail(e instanceof DownloadPathRejectedException
                    ? messages.get("download.path.segment.invalid", other.getUsername())
                    : messages.get("error.unexpected"));
        } finally {
            if (!recorded) downloadLifecycle.publish(new DownloadEvent(attempt, status.isCancelled()
                    ? DownloadEvent.Phase.CANCELLED : DownloadEvent.Phase.FAILED,
                        !status.isCancelled() && "ACQUISITION_CREDENTIALS_UNAVAILABLE".equals(status.getErrorCode())
                                ? DownloadEvent.FailureReason.CREDENTIALS_UNAVAILABLE : null));
            if (stagedDirectory != null) {
                try {
                    try (var files = Files.list(stagedDirectory)) {
                        for (Path file : files.toList()) Files.delete(file);
                    }
                    Files.delete(stagedDirectory);
                } catch (java.io.IOException failure) {
                    log.warn("Novel staging cleanup failed: id={} attempt={} reason={}",
                            novelId, attempt.attemptId(), failure.getClass().getSimpleName());
                }
            }
            if (statusMap.get(statusKey) == status) {
                QueueStatusRetention.schedule(
                        taskTracker,
                        NovelQueueTaskOwners.download(userUuid),
                        statusRetentionScheduler,
                        Instant.now().plusSeconds(300),
                        () -> statusMap.remove(statusKey, status));
            }
        }
        if (succeeded) log.info("Novel download completed: novelId={}, format={}, attempt={}", novelId, format.ext(), attempt.attemptId());
        return succeeded;
    }

    /**
     * 前端转发的原始 meta（{@code other.rawMetaJson}）落地：交由 {@link WorkMetadataCapture} 解析 + 归一化。
     * 仅前端交互下载链路填充该字段（计划任务走后端自抓 body，不填）。捕获已是下载成功后的旁路动作，
     * 普通辅助故障只记日志；数据库失效必须停止后续动作。
     */
    private void captureForwardedMeta(Long novelId, NovelDownloadRequest.Other other) {
        if (other == null || !StringUtils.hasText(other.getRawMetaJson())) {
            return;
        }
        try {
            workMetadataCapture.captureForwarded(WorkType.NOVEL, novelId, other.getRawMetaJson());
        } catch (top.sywyar.pixivdownload.core.database.DatabaseUnavailableException unavailable) {
            throw unavailable;
        } catch (RuntimeException e) {
            log.warn("Forwarded novel metadata capture failed: novelId={}, errorType={}", novelId, e.getClass().getSimpleName());
        }
    }

    public boolean hasCompleteFiles(long novelId) {
        return workAssets.hasCompleteFiles(WorkType.NOVEL, novelId);
    }

    public NovelDownloadStatus getStatus(Long novelId) {
        return findAnyStatus(novelId);
    }

    @Override
    public NovelDownloadStatus getScheduleStatus(Long novelId, String runIdentity) {
        return statusMap.get(scheduleStatusKey(novelId, runIdentity));
    }

    private String scheduleStatusKey(Long novelId, String runIdentity) {
        return "scheduler:" + novelId + ":" + runIdentity;
    }

    public NovelDownloadStatus getStatus(Long novelId, String ownerUuid) {
        return statusMap.get(statusKey(novelId, ownerUuid));
    }

    public int forceClearDownloads() {
        return cancelAndClearDownloads(
                () -> taskTracker.cancelMatchingOwners(NovelQueueTaskOwners::isDownload), status -> true);
    }

    public int forceClearDownloadsForOwner(String ownerUuid) {
        return cancelAndClearDownloads(
                () -> taskTracker.cancelForOwner(NovelQueueTaskOwners.download(ownerUuid)),
                status -> java.util.Objects.equals(status.getOwnerUuid(), ownerUuid));
    }

    private int cancelAndClearDownloads(IntSupplier cancelTasks, Predicate<NovelDownloadStatus> matcher) {
        int cancelledTasks = 0;
        int clearedStatuses = 0;
        Throwable failure = null;
        try {
            cancelledTasks = cancelTasks.getAsInt();
        } catch (Throwable error) {
            failure = error;
        }
        try {
            clearedStatuses = forceClearDownloads(matcher);
        } catch (Throwable error) {
            failure = mergeFailure(failure, error);
        }
        rethrow(failure);
        return clearedStatuses > 0 ? clearedStatuses : cancelledTasks;
    }

    /** 先停止接收并取得唯一 drain；本方法不执行插件 callback。 */
    public QueueGenerationDrain prepareQuiesceRuntimeTasks() {
        return taskTracker.prepareQuiesce();
    }

    /** drain 已由生命周期保存后，再取消本代任务并清理状态。 */
    public void cancelQuiescedRuntimeTasks() {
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

    private int forceClearDownloads(Predicate<NovelDownloadStatus> matcher) {
        int cleared = 0;
        Throwable failure = null;
        for (var entry : List.copyOf(statusMap.entrySet())) {
            String key = entry.getKey();
            NovelDownloadStatus status = entry.getValue();
            try {
                if (status == null || !matcher.test(status)) {
                    continue;
                }
                cancelTrackedStatus(status);
                if (statusMap.remove(key, status)) {
                    cleared++;
                }
            } catch (Throwable error) {
                failure = mergeFailure(failure, error);
            }
        }
        rethrow(failure);
        return cleared;
    }

    private void cancelTrackedStatus(NovelDownloadStatus status) {
        status.cancel(messages.get("download.cancelled"));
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

    /**
     * 在所有 owner 中查找首个匹配 novelId 的下载状态。
     * 多个 owner 同时下载同一小说时可返回其中任意一个，不能据此判断特定 owner 的状态。
     */
    private NovelDownloadStatus findAnyStatus(Long novelId) {
        if (novelId == null) {
            return null;
        }
        for (NovelDownloadStatus status : statusMap.values()) {
            if (novelId.equals(status.getNovelId())) {
                return status;
            }
        }
        return null;
    }

    private String statusKey(Long novelId, String ownerUuid) {
        return (ownerUuid == null ? "admin" : ownerUuid) + ":" + novelId;
    }

    private void ensureNotCancelled(NovelDownloadStatus status) {
        database.requireAvailable();
        if (DownloadCancellation.requested() || status != null && status.isCancelled()) {
            throw new CancellationException(messages.get("download.cancelled"));
        }
    }

}
