package top.sywyar.pixivdownload.download.schedule.work;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.sywyar.pixivdownload.config.DownloadSettings;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxException;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxFailure;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.service.WorkMetadataCapture;
import top.sywyar.pixivdownload.download.ArtworkDownloader;
import top.sywyar.pixivdownload.download.PixivFetchService;
import top.sywyar.pixivdownload.download.request.DownloadRequest;
import top.sywyar.pixivdownload.download.schedule.network.PixivScheduledRouteScope;
import top.sywyar.pixivdownload.download.schedule.source.executor.PixivScheduledLocalWorkLookup;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledFailure;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskDefinition;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWork;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkContext;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkExecutor;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkNotificationPresentation;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkResult;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkRunContext;
import top.sywyar.pixivdownload.download.schedule.persistence.PixivSchedulePersistenceCodec;
import top.sywyar.pixivdownload.download.schedule.snapshot.ScheduleTaskSnapshot;
import top.sywyar.pixivdownload.download.schedule.snapshot.ScheduleWorkFilter;

import top.sywyar.pixivdownload.core.artwork.download.ArtworkMetadataBackfill;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/** Pixiv 插画、漫画与动图的 ID 引用解析、筛选及同步下载执行器。 */
@PluginManagedBean
public final class PixivScheduledIllustWorkExecutor implements ScheduledWorkExecutor {

    private static final long TRANSIENT_RETRY_DELAY_MILLIS = 15_000L;
    private static final String PIXIV_REFERER = "https://www.pixiv.net/artworks/";
    private static final Logger log = LoggerFactory.getLogger(PixivScheduledIllustWorkExecutor.class);

    private final PixivFetchService fetchService;
    private final ArtworkDownloader artworkDownloader;
    private final ArtworkMetadataBackfill backfill;
    private final PixivScheduledLocalWorkLookup localWorkLookup;
    private final WorkMetadataCapture workMetadataCapture;
    private final PixivSchedulePersistenceCodec persistenceCodec;
    private final ObjectMapper objectMapper;
    private final DownloadSettings downloadSettings;
    private final Map<Long, SeriesRunCache> seriesCacheRuns =
            new ConcurrentHashMap<>();

    public PixivScheduledIllustWorkExecutor(
            PixivFetchService fetchService,
            ArtworkDownloader artworkDownloader,
            PixivScheduledLocalWorkLookup localWorkLookup,
            ArtworkMetadataBackfill backfill,
            WorkMetadataCapture workMetadataCapture,
            PixivSchedulePersistenceCodec persistenceCodec,
            ObjectMapper objectMapper,
            DownloadSettings downloadSettings) {
        this.fetchService = fetchService;
        this.artworkDownloader = artworkDownloader;
        this.backfill = backfill;
        this.localWorkLookup = localWorkLookup;
        this.workMetadataCapture = workMetadataCapture;
        this.persistenceCodec = persistenceCodec;
        this.objectMapper = objectMapper;
        this.downloadSettings = Objects.requireNonNull(downloadSettings, "downloadSettings");
    }

    @Override
    public String workType() {
        return PixivSchedulePersistenceCodec.WORK_TYPE_ILLUST;
    }

    @Override
    public int maxConcurrency() {
        return downloadSettings.getMaxConcurrent();
    }

    @Override
    public ScheduledWorkNotificationPresentation notificationPresentation(
            ScheduledWork work) {
        try {
            String id = persistenceCodec.decodeWorkId(work);
            return new ScheduledWorkNotificationPresentation(
                    "batch",
                    "batch.user.kind-illust",
                    "https://www.pixiv.net/artworks/" + id);
        } catch (IllegalArgumentException failure) {
            return ScheduledWorkNotificationPresentation.empty();
        }
    }

    @Override
    public ScheduledWorkResult execute(ScheduledWork work, ScheduledWorkContext context)
            throws ScheduledExecutionException {
        ScheduledTaskDefinition task = Objects.requireNonNull(context.task(), "task");
        try {
            return executeOnce(work, context);
        } catch (ScheduledExecutionException | RuntimeException | Error failure) {
            clearRunCache(task);
            throw failure;
        }
    }

    private ScheduledWorkResult executeOnce(ScheduledWork work, ScheduledWorkContext context)
            throws ScheduledExecutionException {
        String id = decodeId(work);
        long artworkId;
        try {
            artworkId = Long.parseLong(id);
        } catch (NumberFormatException failure) {
            throw failure(ScheduledFailure.Category.PAYLOAD_UNSUPPORTED,
                    "pixiv.illust.id-invalid");
        }
        ScheduleTaskSnapshot snapshot = parseSnapshot(context);
        JsonNode item = snapshot.explicitItems().getOrDefault(id, snapshot.source());
        boolean complete = PixivScheduledLocalWorkLookup.checkHistory(localWorkLookup, work.key(), snapshot.download(), TRANSIENT_RETRY_DELAY_MILLIS);
        if (complete && !(snapshot.download().verifyFiles() && backfill.needsMetadata(artworkId))) {
            return ScheduledWorkResult.alreadyCompleted();
        }
        String cookie = copyCookie(context);
        try {
            return PixivScheduledRouteScope.call(context.route(), () ->
                    executeScoped(id, artworkId, cookie, snapshot, item, complete, context));
        } catch (ScheduledExecutionException failure) {
            throw failure;
        } catch (top.sywyar.pixivdownload.core.work.service.DownloadPathPlan.NeedsAction needed) {
            throw failure(ScheduledFailure.Category.USER_ACTION_REQUIRED, "DOWNLOAD_PATH_ACTION_REQUIRED");
        } catch (java.util.concurrent.CancellationException cancelled) {
            if ("DOWNLOAD_PATH_CANCELLED".equals(cancelled.getMessage())) {
                return new ScheduledWorkResult(ScheduledWorkResult.Outcome.SKIPPED, "DOWNLOAD_PATH_CANCELLED", Map.of());
            }
            throw ScheduledExecutionException.cancelled();
        } catch (top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException unavailable) {
            throw ScheduledExecutionException.credentialsUnavailable(unavailable.retryAfterMillis());
        } catch (PixivAjaxException failure) {
            log.warn("Scheduled Pixiv artwork request failed: artworkId={} runIdentity={} route={} reason={} httpStatus={} transportFailure={}",
                    artworkId, context.task().taskId(), context.route().mode(), failure.failure(), failure.statusCode(),
                    failure.transportFailure());
            if (failure.failure() == PixivAjaxFailure.HTTP_STATUS) {
                int status = failure.statusCode();
                if (status == 403 || status == 404) {
                    throw failure(ScheduledFailure.Category.NOT_FOUND, "pixiv.illust.gone");
                }
                String code = "pixiv.illust.http-" + status;
                if (status == 408 || status == 502 || status == 503 || status == 504) {
                    throw transientFailure(code, failure.retryAfterMillis());
                }
                throw failure(ScheduledFailure.Category.RETRYABLE_NETWORK, code);
            }
            if (failure.transportFailure().isTransient()) throw transientFailure("pixiv.illust.fetch-failed", 0);
            throw failure(ScheduledFailure.Category.RETRYABLE_NETWORK, "pixiv.illust.fetch-failed");
        } catch (PixivFetchService.PixivFetchException failure) {
            throw failure(ScheduledFailure.Category.CREDENTIAL_INVALID,
                    "pixiv.illust.access-unavailable");
        } catch (top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException unavailable) {
            if (unavailable.isTransientNetworkFailure()) throw transientFailure("pixiv.illust.download-failed", 0);
            throw failure(ScheduledFailure.Category.RETRYABLE_NETWORK, "pixiv.illust.download-failed");
        } catch (top.sywyar.pixivdownload.core.database.DatabaseUnavailableException unavailable) {
            throw unavailable;
        } catch (Exception failure) {
            log.warn("Scheduled Pixiv artwork failed: artworkId={} runIdentity={} route={} errorType={}",
                    artworkId, context.task().taskId(), context.route().mode(), failure.getClass().getSimpleName());
            throw failure(ScheduledFailure.Category.RETRYABLE_NETWORK,
                    "pixiv.illust.fetch-failed");
        }
    }

    private ScheduledWorkResult executeScoped(
            String id,
            long artworkId,
            String cookie,
            ScheduleTaskSnapshot snapshot,
            JsonNode item,
            boolean complete,
            ScheduledWorkContext context) throws Exception {
        context.cancellation().throwIfCancellationRequested();
        PixivFetchService.ArtworkMetaCapture capture =
                fetchService.fetchArtworkMetaCapture(id, cookie);
        PixivFetchService.ArtworkMeta meta = capture.meta();
        if (complete) {
            context.cancellation().throwIfCancellationRequested();
            backfill.fill(artworkId, meta.title(), meta.authorId(), meta.authorName(),
                    meta.xRestrict(), meta.ai(), meta.description(), meta.pageCount());
            return ScheduledWorkResult.alreadyCompleted();
        }
        Map<String, String> attributes = Map.of(
                "title", meta.title(),
                "xRestrict", Integer.toString(meta.xRestrict()),
                "ai", Boolean.toString(meta.ai()),
                "illustType", Integer.toString(meta.illustType()));
        if (!ScheduleWorkFilter.artworkMatches(meta, snapshot.filters())) {
            return new ScheduledWorkResult(
                    ScheduledWorkResult.Outcome.SKIPPED,
                    "pixiv.illust.filtered", attributes);
        }

        String seriesTitle = null;
        String seriesDescription = null;
        String seriesCoverUrl = null;
        if (meta.seriesId() != null && meta.seriesId() > 0) {
            seriesTitle = meta.seriesTitle();
            PixivFetchService.IllustSeriesMeta series = seriesMeta(
                    context.task(), meta.seriesId(), cookie);
            if (series != null) {
                seriesDescription = blankToNull(series.caption());
                seriesCoverUrl = blankToNull(series.coverUrl());
            }
        }

        boolean ugoira = false;
        String ugoiraZipUrl = null;
        List<Integer> ugoiraDelays = null;
        List<String> imageUrls;
        JsonNode pagesBody = null;
        if (meta.isUgoira()) {
            PixivFetchService.UgoiraInfo info = fetchService.resolveUgoira(id, cookie);
            if (info.zipUrl() == null || info.zipUrl().isBlank()) {
                throw failure(ScheduledFailure.Category.RETRYABLE_NETWORK,
                        "pixiv.illust.ugoira-empty");
            }
            ugoira = true;
            ugoiraZipUrl = info.zipUrl();
            ugoiraDelays = info.delays();
            imageUrls = List.of(info.zipUrl());
        } else {
            PixivFetchService.ArtworkPages pages = fetchService.resolveArtworkPages(id, cookie);
            imageUrls = pages.urls();
            pagesBody = pages.body();
            if (imageUrls.isEmpty() || meta.pageCount() > 0 && imageUrls.size() != meta.pageCount()) {
                throw failure(ScheduledFailure.Category.RETRYABLE_NETWORK,
                        "pixiv.illust.images-empty");
            }
        }

        ScheduleTaskSnapshot.Download download = snapshot.download();
        DownloadRequest.Other other = new DownloadRequest.Other();
        other.setResolvedPageList(true);
        other.setScheduleRunIdentity(Long.toString(context.task().taskId()));
        other.setSourceUploadDate(capture.uploadDate());
        var pages = new java.util.HashSet<Integer>();
        for (JsonNode page : item.path("pages")) {
            if (ugoira || page.intValue() >= imageUrls.size()) {
                throw failure(ScheduledFailure.Category.NOT_FOUND, "pixiv.illust.page-selection-invalid");
            }
            pages.add(page.intValue());
        }
        other.setSelectedPages(java.util.Set.copyOf(pages));
        other.setAcquisitionMode(item.path("acquisitionMode").asString(snapshot.source().path("acquisitionMode").asString(null)));
        other.setUsername(item.path("username").asString(snapshot.source().path("username").asString(null)));
        other.setAuthorId(meta.authorId());
        other.setAuthorName(meta.authorName());
        other.setXRestrict(meta.xRestrict());
        other.setAi(meta.ai());
        other.setDescription(meta.description());
        other.setTags(meta.tags());
        other.setSeriesId(meta.seriesId());
        other.setSeriesOrder(meta.seriesOrder());
        other.setIllustType(meta.illustType());
        other.setFileNameTemplate(download.fileNameTemplate());
        other.setVerifyAfterUpload(download.verifyAfterUpload());
        other.setImageFormats(download.imageFormats());
        other.setUgoiraFormats(download.ugoiraFormats());
        other.setMediaQuality(download.mediaQuality());
        other.setMediaWebpLossless(download.mediaWebpLossless());
        other.setMediaMaximumEdge(download.mediaMaximumEdge());
        other.setPathOverflowAction(context.userAction("DOWNLOAD_PATH_ACTION_REQUIRED")
                .orElse(download.pathOverflowAction().name()));
        other.setBookmark(download.bookmark());
        other.setCollectionId(download.collectionId());
        other.setDelayMs(download.imageDelayMs() == null
                ? top.sywyar.pixivdownload.download.schedule.snapshot.PixivScheduleDefaults.DOWNLOAD_IMAGE_DELAY_MS
                : Math.max(0, download.imageDelayMs()));
        if (seriesTitle != null) {
            other.setSeriesTitle(seriesTitle);
        }
        if (seriesDescription != null) {
            other.setSeriesDescription(seriesDescription);
        }
        if (seriesCoverUrl != null) {
            other.setSeriesCoverUrl(seriesCoverUrl);
        }
        if (ugoira) {
            other.setUgoira(true);
            other.setUgoiraZipUrl(ugoiraZipUrl);
            other.setUgoiraDelays(ugoiraDelays);
        }
        context.cancellation().throwIfCancellationRequested();
        boolean downloaded = artworkDownloader.downloadImagesBlocking(
                artworkId,
                meta.title(),
                imageUrls,
                PIXIV_REFERER + id,
                other,
                cookie,
                null);
        var status = artworkDownloader.getScheduleStatus(artworkId, other.getScheduleRunIdentity());
        if (!downloaded) {
            String code = status == null ? null : status.getErrorCode();
            if (status != null && status.isTransientNetworkFailure()) {
                throw transientFailure("pixiv.illust.download-failed", 0);
            }
            throw switch (code) {
                case "download.selection.layout-changed", "download.selection.library-registered",
                     "download.rebuild.target-exists", "download.rebuild.output-in-use" ->
                        failure(ScheduledFailure.Category.OUTPUT_CONFLICT, code);
                case null, default -> failure(ScheduledFailure.Category.RETRYABLE_NETWORK, "pixiv.illust.download-failed");
            };
        }
        var completedAttributes = new LinkedHashMap<>(attributes);
        if (status != null) {
            completedAttributes.put("downloadedCount", Integer.toString(status.getDownloadedCount()));
            completedAttributes.put("totalImages", Integer.toString(status.getTotalImages()));
            if (status.getBookmarkResult() != null) completedAttributes.put("bookmarkStatus", status.getBookmarkResult().getStatus());
            if (status.getCollectionResult() != null) completedAttributes.put("collectionStatus", status.getCollectionResult().getStatus());
        }
        captureMetadata(artworkId, capture.body(), pagesBody);
        return new ScheduledWorkResult(
                ScheduledWorkResult.Outcome.COMPLETED,
                "pixiv.illust.completed", completedAttributes);
    }

    private static ScheduledExecutionException transientFailure(String code, long retryAfterMillis) {
        return new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, code,
                Math.max(TRANSIENT_RETRY_DELAY_MILLIS, retryAfterMillis));
    }

    @Override
    public void finishRun(ScheduledWorkRunContext context) {
        ScheduledTaskDefinition task = Objects.requireNonNull(context.task(), "task");
        clearRunCache(task);
    }

    @Override
    public void abortRun(ScheduledTaskDefinition task) {
        clearRunCache(Objects.requireNonNull(task, "task"));
    }

    private void clearRunCache(ScheduledTaskDefinition task) {
        seriesCacheRuns.computeIfPresent(task.taskId(), (taskId, current) ->
                current.task() == task ? null : current);
    }

    private PixivFetchService.IllustSeriesMeta seriesMeta(
            ScheduledTaskDefinition task,
            long seriesId,
            String cookie) {
        SeriesRunCache run = runCache(task);
        return run.series().computeIfAbsent(seriesId, ignored -> {
            try {
                return fetchService.fetchIllustSeriesMeta(seriesId, cookie);
            } catch (Exception failure) {
                return new PixivFetchService.IllustSeriesMeta("", "");
            }
        });
    }

    private SeriesRunCache runCache(ScheduledTaskDefinition task) {
        return seriesCacheRuns.compute(task.taskId(), (id, current) -> current != null && current.task() == task
                ? current : new SeriesRunCache(task, ScheduleTaskSnapshot.parse(objectMapper, task.definitionJson()), new ConcurrentHashMap<>()));
    }

    private ScheduleTaskSnapshot parseSnapshot(ScheduledWorkContext context)
            throws ScheduledExecutionException {
        try {
            return runCache(context.task()).snapshot();
        } catch (Exception failure) {
            throw failure(ScheduledFailure.Category.INVALID_DEFINITION,
                    "pixiv.schedule.definition-invalid");
        }
    }

    private String decodeId(ScheduledWork work) throws ScheduledExecutionException {
        try {
            return persistenceCodec.decodeWorkId(work);
        } catch (IllegalArgumentException failure) {
            throw failure(ScheduledFailure.Category.PAYLOAD_UNSUPPORTED,
                    "pixiv.illust.payload-invalid");
        }
    }

    private static String copyCookie(ScheduledWorkContext context) {
        char[] secret = context.credential().copySecret();
        try {
            return new String(secret);
        } finally {
            Arrays.fill(secret, '\0');
        }
    }

    private static ScheduledExecutionException failure(
            ScheduledFailure.Category category, String code) {
        return new ScheduledExecutionException(category, code);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private void captureMetadata(long artworkId, JsonNode artworkBody, JsonNode pagesBody) {
        try {
            workMetadataCapture.capture(
                    WorkType.ARTWORK,
                    artworkId,
                    rawJson(artworkBody),
                    rawJson(pagesBody),
                    "schedule");
        } catch (top.sywyar.pixivdownload.core.database.DatabaseUnavailableException unavailable) {
            throw unavailable;
        } catch (RuntimeException failure) {
            log.warn("Scheduled artwork metadata capture failed: artworkId={}, errorType={}",
                    artworkId, failure.getClass().getSimpleName());
        }
    }

    private static String rawJson(JsonNode node) {
        return node == null ? null : node.toString();
    }

    private record SeriesRunCache(
            ScheduledTaskDefinition task,
            ScheduleTaskSnapshot snapshot,
            ConcurrentHashMap<Long, PixivFetchService.IllustSeriesMeta> series) {
    }
}
