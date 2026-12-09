package top.sywyar.pixivdownload.novel.schedule;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.core.JacksonException;
import top.sywyar.pixivdownload.config.OutboundProxyOverride;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException;
import top.sywyar.pixivdownload.novel.download.NovelDownloadStatus;
import top.sywyar.pixivdownload.core.download.ManualPacketExecution;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxClient;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxException;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxFailure;
import top.sywyar.pixivdownload.novel.download.NovelDownloadService;
import top.sywyar.pixivdownload.novel.download.NovelDownloadExecutionLane;
import top.sywyar.pixivdownload.novel.download.NovelDownloader;
import top.sywyar.pixivdownload.novel.export.NovelMergeService;
import top.sywyar.pixivdownload.novel.request.NovelDownloadRequest;
import top.sywyar.pixivdownload.novel.request.NovelDownloadRequestFactory;
import top.sywyar.pixivdownload.novel.translation.NovelAutoTranslateService;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialHandle;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionContext;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledFailure;
import top.sywyar.pixivdownload.plugin.api.schedule.network.ScheduledNetworkRoute;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskDefinition;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWork;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkContext;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkExecutor;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkNotificationPresentation;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkResult;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkRunContext;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.service.WorkMetadataCapture;
import top.sywyar.pixivdownload.core.work.service.WorkQueryService;

import java.net.URI;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;

/** 基于插件 API 的 Pixiv 小说计划作品执行器。 */
@PluginManagedBean
public final class PixivScheduledNovelWorkExecutor implements ScheduledWorkExecutor {

    static final String WORK_TYPE = "novel";
    static final String WORK_PAYLOAD_SCHEMA = "pixiv.schedule.work-reference";
    static final int WORK_PAYLOAD_VERSION = 1;
    static final String ENGLISH_TRANSLATION_KEY = "en";
    private static final String SERIES_SOURCE_TYPE = "series";
    private static final String MERGE_SERIES_ID = "mergeSeriesId";
    private static final String SERIES_MERGED = "pixiv.novel.series-merged";
    private static final String SERIES_MERGE_FAILED = "pixiv.novel.series-merge-failed";

    private static final Logger log = LoggerFactory.getLogger(PixivScheduledNovelWorkExecutor.class);

    private final ObjectMapper objectMapper;
    private final PixivAjaxClient pixivAjaxClient;
    private final WorkQueryService workQueryService;
    private final top.sywyar.pixivdownload.core.work.service.WorkAssetService workAssets;
    private final WorkMetadataCapture workMetadataCapture;
    private final NovelDownloader novelDownloader;
    private final NovelMergeService novelMergeService;
    private final NovelAutoTranslateService novelAutoTranslateService;
    private final NovelDownloadExecutionLane downloadExecutionLane;
    private final ConcurrentHashMap<Long, SeriesRunCache> seriesCacheRuns = new ConcurrentHashMap<>();

    public PixivScheduledNovelWorkExecutor(
            ObjectMapper objectMapper,
            PixivAjaxClient pixivAjaxClient,
            WorkQueryService workQueryService,
            WorkMetadataCapture workMetadataCapture,
            NovelDownloader novelDownloader,
            NovelMergeService novelMergeService,
            NovelAutoTranslateService novelAutoTranslateService,
            NovelDownloadExecutionLane downloadExecutionLane,
            top.sywyar.pixivdownload.core.work.service.WorkAssetService workAssets) {
        this.workAssets = workAssets;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.pixivAjaxClient = Objects.requireNonNull(pixivAjaxClient, "pixivAjaxClient");
        this.workQueryService = Objects.requireNonNull(workQueryService, "workQueryService");
        this.workMetadataCapture = Objects.requireNonNull(workMetadataCapture, "workMetadataCapture");
        this.novelDownloader = Objects.requireNonNull(novelDownloader, "novelDownloader");
        this.novelMergeService = Objects.requireNonNull(novelMergeService, "novelMergeService");
        this.novelAutoTranslateService = Objects.requireNonNull(
                novelAutoTranslateService, "novelAutoTranslateService");
        this.downloadExecutionLane = Objects.requireNonNull(
                downloadExecutionLane, "downloadExecutionLane");
    }

    @Override
    public String workType() {
        return WORK_TYPE;
    }

    @Override
    public int maxConcurrency() {
        return downloadExecutionLane.capacity();
    }

    @Override
    public ScheduledWorkNotificationPresentation notificationPresentation(
            ScheduledWork work) {
        try {
            long novelId = decodeWorkId(work);
            return new ScheduledWorkNotificationPresentation(
                    "novel",
                    "batch.user.kind-novel",
                    "https://www.pixiv.net/novel/show.php?id=" + novelId);
        } catch (ScheduledExecutionException failure) {
            return ScheduledWorkNotificationPresentation.empty();
        }
    }

    @Override
    public ScheduledWorkResult execute(ScheduledWork work, ScheduledWorkContext context)
            throws ScheduledExecutionException {
        try {
            return downloadExecutionLane.executeAndWait(() -> executeInLane(work, context));
        } catch (ScheduledExecutionException | RuntimeException | Error e) {
            throw e;
        } catch (InterruptedException e) {
            throw ScheduledExecutionException.cancelled();
        } catch (Exception e) {
            throw failure(ScheduledFailure.Category.INTERNAL, "pixiv.novel.execution-lane-failed");
        }
    }

    private ScheduledWorkResult executeInLane(ScheduledWork work, ScheduledWorkContext context)
            throws ScheduledExecutionException {
        Objects.requireNonNull(context, "context");
        ScheduledTaskDefinition task = context.task();
        try {
            long novelId = decodeWorkId(work);
            Objects.requireNonNull(task, "task");
            return executePrepared(novelId, context);
        } catch (ScheduledExecutionException | RuntimeException | Error e) {
            if (task != null) {
                SeriesRunCache run = seriesCacheRuns.get(task.taskId());
                if (run != null && run.task() == task) run.series().clear();
            }
            throw e;
        }
    }

    private ScheduledWorkResult executePrepared(long novelId, ScheduledWorkContext context)
            throws ScheduledExecutionException {
        PixivScheduledNovelDefinition definition = parseDefinition(context);
        context.cancellation().throwIfCancellationRequested();
        if (definition.download().skipHistory()) {
            boolean active = workQueryService.hasActiveWork(WorkType.NOVEL, novelId);
            try {
                if (active ? workAssets.hasCompleteFiles(WorkType.NOVEL, novelId)
                        : !definition.download().redownloadDeleted() && workQueryService.hasWork(WorkType.NOVEL, novelId)) {
                    return ScheduledWorkResult.alreadyCompleted();
                }
            } catch (java.io.UncheckedIOException io) {
                if (io.getCause() instanceof WorkStorageUnavailableException unavailable) {
                    var storageFailure = NovelDownloadStatus.storageFailure(unavailable);
                    throw failure(storageFailure.category(), storageFailure.code());
                }
                throw io;
            }
        }

        ScheduledCredentialHandle credential = Objects.requireNonNull(context.credential(), "credential");
        char[] secret = credential.isPresent() ? credential.copySecret() : new char[0];
        try {
            String cookie = secret.length == 0 ? null : new String(secret);
            return executeWithRoute(novelId, cookie, definition, context);
        } finally {
            Arrays.fill(secret, '\0');
        }
    }

    private ScheduledWorkResult executeWithRoute(
            long novelId,
            String cookie,
            PixivScheduledNovelDefinition definition,
            ScheduledWorkContext context) throws ScheduledExecutionException {
        ScheduledNetworkRoute route = Objects.requireNonNull(context.route(), "route");
        if (!route.isResolved()) {
            throw failure(ScheduledFailure.Category.INVALID_DEFINITION, "pixiv.schedule.route-unresolved");
        }
        ScopedWorkExecution execution = new ScopedWorkExecution(
                () -> executeScoped(novelId, cookie, definition, context));
        if (route.mode() == ScheduledNetworkRoute.Mode.DIRECT) {
            OutboundProxyOverride.runDirectScoped(execution);
        } else {
            String proxy = route.proxyHost() + ":" + route.proxyPort();
            if (OutboundProxyOverride.parse(proxy) == null) {
                throw failure(ScheduledFailure.Category.INVALID_DEFINITION, "pixiv.schedule.proxy-unsupported");
            }
            OutboundProxyOverride.runScoped(proxy, execution);
        }
        return execution.result();
    }

    private ScheduledWorkResult executeScoped(
            long novelId,
            String cookie,
            PixivScheduledNovelDefinition definition,
            ScheduledWorkContext context) throws ScheduledExecutionException {
        JsonNode body;
        try {
            context.cancellation().throwIfCancellationRequested();
            URI uri = UriComponentsBuilder
                    .fromUriString("https://www.pixiv.net/ajax/novel/{id}")
                    .queryParam("lang", "zh")
                    .buildAndExpand(Map.of("id", novelId))
                    .encode()
                    .toUri();
            body = requireAjaxBody(pixivAjaxClient.get(uri, cookie));
        } catch (ScheduledExecutionException e) {
            throw e;
        } catch (top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException unavailable) {
            throw ScheduledExecutionException.credentialsUnavailable(unavailable.retryAfterMillis());
        } catch (PixivAjaxException e) {
            throw classifyAjaxTransportFailure(e);
        } catch (RuntimeException e) {
            throw failure(ScheduledFailure.Category.RETRYABLE_NETWORK, "pixiv.novel.fetch-retryable");
        }

        PixivNovelMetadata metadata;
        try {
            metadata = PixivNovelMetadata.parse(novelId, body);
        } catch (RuntimeException e) {
            throw failure(ScheduledFailure.Category.RETRYABLE_NETWORK, "pixiv.novel.response-invalid");
        }
        if (!metadata.matches(definition.filters())) {
            return new ScheduledWorkResult(
                    ScheduledWorkResult.Outcome.SKIPPED,
                    "pixiv.novel.filtered",
                    resultAttributes(metadata),
                    false);
        }

        PixivNovelMetadata.SeriesMetadata series = fetchSeriesBestEffort(
                context.task(), metadata.seriesId(), cookie);
        NovelDownloadRequest request = createRequest(metadata, series, definition.download(), cookie);
        JsonNode item = definition.explicitItems().getOrDefault(Long.toString(novelId), definition.source());
        request.getOther().setScheduleRunIdentity(Long.toString(context.task().taskId()));
        request.getOther().setAcquisitionMode(item.path("acquisitionMode").asString(definition.source().path("acquisitionMode").asString(null)));
        request.getOther().setUsername(item.path("username").asString(definition.source().path("username").asString(null)));
        request.getOther().setPathOverflowAction(context.userAction("DOWNLOAD_PATH_ACTION_REQUIRED")
                .orElse(definition.download().pathOverflowAction().name()));
        context.cancellation().throwIfCancellationRequested();
        boolean downloaded;
        try {
            downloaded = novelDownloader.downloadBlocking(request, null);
        } catch (CancellationException e) {
            if ("DOWNLOAD_PATH_CANCELLED".equals(e.getMessage())) {
                return new ScheduledWorkResult(ScheduledWorkResult.Outcome.SKIPPED, "DOWNLOAD_PATH_CANCELLED", Map.of());
            }
            throw ScheduledExecutionException.cancelled();
        } catch (top.sywyar.pixivdownload.core.work.service.DownloadPathPlan.NeedsAction needed) {
            throw failure(ScheduledFailure.Category.USER_ACTION_REQUIRED, "DOWNLOAD_PATH_ACTION_REQUIRED");
        } catch (top.sywyar.pixivdownload.core.database.DatabaseUnavailableException unavailable) {
            throw unavailable;
        } catch (top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException unavailable) {
            throw ScheduledExecutionException.credentialsUnavailable(unavailable.retryAfterMillis());
        } catch (RuntimeException e) {
            throw failure(ScheduledFailure.Category.RETRYABLE_NETWORK, "pixiv.novel.download-retryable");
        }
        var status = novelDownloader.getScheduleStatus(novelId, request.getOther().getScheduleRunIdentity());
        if (!downloaded) {
            var storageFailure = status == null ? null : status.getStorageFailure();
            if (storageFailure != null) throw failure(storageFailure.category(), storageFailure.code());
            throw failure(ScheduledFailure.Category.RETRYABLE_NETWORK, "pixiv.novel.download-incomplete");
        }
        var attributes = new LinkedHashMap<>(resultAttributes(metadata));
        if (definition.download().novelMerge()) {
            if (metadata.seriesId() != null && (definition.download().novelMergeDiscoveredSeries()
                    || metadata.seriesId() == item.path("mergeAfterSeriesId").asLong(0))) {
                runCache(context.task()).mergeSeries().add(metadata.seriesId());
                attributes.put(MERGE_SERIES_ID, Long.toString(metadata.seriesId()));
            }
            if (SERIES_SOURCE_TYPE.equals(context.task().sourceType()) && definition.seriesId() > 0L) {
                attributes.put(MERGE_SERIES_ID, Long.toString(definition.seriesId()));
            }
        }
        attributes.put("downloadedCount", "1");
        if (status != null) {
            if (status.getBookmarkResult() != null) attributes.put("bookmarkStatus", status.getBookmarkResult().getStatus());
            if (status.getCollectionResult() != null) attributes.put("collectionStatus", status.getCollectionResult().getStatus());
        }
        boolean liveStatusAvailable = submitAutoTranslate(novelId, metadata, definition, attributes);
        try {
            workMetadataCapture.capture(WorkType.NOVEL, novelId, body.toString(), "schedule");
        } catch (top.sywyar.pixivdownload.core.database.DatabaseUnavailableException unavailable) {
            throw unavailable;
        } catch (RuntimeException e) {
            log.warn("Scheduled novel metadata capture failed: novelId={}, errorType={}",
                    novelId, e.getClass().getSimpleName());
        }
        return new ScheduledWorkResult(
                ScheduledWorkResult.Outcome.COMPLETED,
                "work.completed",
                attributes,
                liveStatusAvailable);
    }

    private PixivNovelMetadata.SeriesMetadata fetchSeriesBestEffort(
            ScheduledTaskDefinition task,
            Long seriesId,
            String cookie) {
        if (seriesId == null || seriesId <= 0L) {
            return null;
        }
        SeriesRunCache run = runCache(task);
        return run.series().computeIfAbsent(
                seriesId,
                ignored -> Optional.ofNullable(fetchSeriesUncached(seriesId, cookie)))
                .orElse(null);
    }

    private PixivNovelMetadata.SeriesMetadata fetchSeriesUncached(long seriesId, String cookie) {
        try {
            URI uri = UriComponentsBuilder
                    .fromUriString("https://www.pixiv.net/ajax/novel/series/{id}")
                    .queryParam("lang", "zh")
                    .buildAndExpand(Map.of("id", seriesId))
                    .encode()
                    .toUri();
            return PixivNovelMetadata.parseSeries(
                    requireAjaxBody(pixivAjaxClient.get(uri, cookie)));
        } catch (Exception e) {
            log.debug("Scheduled novel series enrichment skipped: seriesId={}, errorType={}",
                    seriesId, e.getClass().getSimpleName());
            return null;
        }
    }

    private NovelDownloadRequest createRequest(
            PixivNovelMetadata metadata,
            PixivNovelMetadata.SeriesMetadata series,
            PixivScheduledNovelDefinition.Download download,
            String cookie) {
        NovelDownloadRequest request = NovelDownloadRequestFactory.fromPixiv(metadata, series, cookie, null);
        NovelDownloadRequest.Other other = request.getOther();
        other.setFileNameTemplate(download.fileNameTemplate());
        other.setVerifyAfterUpload(download.verifyAfterUpload());
        other.setBookmark(download.bookmark());
        other.setCollectionId(download.collectionId());
        other.setFormat(download.novelFormat());
        return request;
    }

    /**
     * 计划下载在落盘成功后自行提交翻译，使结果只在本轮确实建立了新状态时开放实时投影。
     * 下载服务的交互式 best-effort 提交流程保持不变；计划请求关闭其自动提交位，避免重复任务。
     */
    private boolean submitAutoTranslate(
            long novelId,
            PixivNovelMetadata metadata,
            PixivScheduledNovelDefinition definition,
            Map<String, String> result) {
        PixivScheduledNovelDefinition.Download download = definition.download();
        if (!download.novelAutoTranslate()) {
            return false;
        }
        try {
            var jobId = novelAutoTranslateService.submitTracked(
                    novelId,
                    metadata.seriesId(),
                    download.novelTranslateLanguage(),
                    download.novelTranslateSegmentSize() == null
                            ? PixivScheduleDefaults.DOWNLOAD_NOVEL_TRANSLATE_SEGMENT_SIZE
                            : download.novelTranslateSegmentSize(),
                    download.novelTranslateMerge(),
                    download.novelTranslateMergeFormat());
            if (jobId != null) result.put("translationJobId", jobId.toString());
            return true;
        } catch (RuntimeException failure) {
            log.warn(
                    "Scheduled novel auto-translate submission failed: novelId={}, errorType={}",
                    novelId,
                    failure.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public void finishRun(ScheduledWorkRunContext context) throws ScheduledExecutionException {
        Objects.requireNonNull(context, "context");
        ScheduledTaskDefinition task = Objects.requireNonNull(context.task(), "task");
        SeriesRunCache run = seriesCacheRuns.get(task.taskId());
        clearRunCache(task);
        if (!WORK_TYPE.equals(context.workType())) return;
        boolean packet = ManualPacketExecution.active();
        if (!packet && context.statistics().completedWorkCount() <= 0L) return;
        PixivScheduledNovelDefinition definition = run != null && run.task() == task
                ? run.definition() : readDefinition(task);
        if (!definition.download().novelMerge()) return;
        var format = NovelDownloadService.NovelFormat.parse(definition.download().novelMergeFormat());
        if (packet) {
            mergePacketSeries(context, format);
            return;
        }
        var seriesIds = new java.util.TreeSet<Long>();
        if (SERIES_SOURCE_TYPE.equals(task.sourceType()) && definition.seriesId() > 0L) seriesIds.add(definition.seriesId());
        if (run != null && run.task() == task) seriesIds.addAll(run.mergeSeries());
        for (long seriesId : seriesIds) {
            if (context.cancellation().isCancellationRequested()) return;
            try {
                novelMergeService.merge(seriesId, format);
            } catch (Exception failure) {
                log.warn("Scheduled novel series merge failed: taskId={}, seriesId={}, errorType={}",
                        task.taskId(), seriesId, failure.getClass().getSimpleName());
            }
        }
    }

    private void mergePacketSeries(ScheduledWorkRunContext context,
                                   NovelDownloadService.NovelFormat format) throws ScheduledExecutionException {
        var bySeries = new java.util.TreeMap<Long, java.util.List<Map.Entry<ScheduledWorkKey, ScheduledWorkResult>>>();
        for (var work : context.completedPacketWorks().entrySet()) {
            String seriesId = work.getValue().attributes().get(MERGE_SERIES_ID);
            if (seriesId == null) continue;
            bySeries.computeIfAbsent(canonicalPositiveLong(seriesId), ignored -> new java.util.ArrayList<>()).add(work);
        }
        boolean failed = false;
        for (var series : bySeries.entrySet()) {
            if (series.getValue().stream().allMatch(work -> SERIES_MERGED.equals(work.getValue().resultCode()))) continue;
            context.cancellation().throwIfCancellationRequested();
            String failureType = null;
            try {
                if (!novelMergeService.merge(series.getKey(), format).success()) failureType = "UnsuccessfulResult";
            } catch (Exception failure) {
                context.cancellation().throwIfCancellationRequested();
                failureType = failure.getClass().getSimpleName();
            }
            if (failureType != null) {
                failed = true;
                log.warn("Manual packet novel series merge failed: taskId={}, seriesId={}, errorType={}",
                        context.task().taskId(), series.getKey(), failureType);
            }
            String code = failureType == null ? SERIES_MERGED : SERIES_MERGE_FAILED;
            for (var work : series.getValue()) context.reportPacketWorkResult(work.getKey(), code);
        }
        if (failed) throw failure(ScheduledFailure.Category.INTERNAL, "schedule.work.finalizer-failed");
    }

    @Override
    public void abortRun(ScheduledTaskDefinition task) {
        clearRunCache(Objects.requireNonNull(task, "task"));
    }

    @Override
    public Map<String, String> status(ScheduledWorkKey key) {
        if (key == null || !WORK_TYPE.equals(key.workType())) {
            return Map.of();
        }
        long novelId;
        try {
            novelId = canonicalPositiveLong(key.id());
        } catch (IllegalArgumentException e) {
            return Map.of();
        }
        NovelAutoTranslateService.StatusView status;
        try {
            status = novelAutoTranslateService.getStatus(novelId);
        } catch (RuntimeException e) {
            return Map.of();
        }
        if (status == null || status.phase() == null || status.phase().isBlank()) {
            return Map.of();
        }
        return Map.of(
                "phase", status.phase(),
                "elapsedSeconds", Long.toString(status.elapsedSeconds()),
                "seriesPending", Integer.toString(status.seriesPending()));
    }

    private PixivScheduledNovelDefinition parseDefinition(ScheduledExecutionContext context)
            throws ScheduledExecutionException {
        try {
            return runCache(context.task()).definition();
        } catch (IllegalArgumentException invalid) {
            throw failure(ScheduledFailure.Category.INVALID_DEFINITION, "pixiv.schedule.definition-invalid");
        }
    }

    private SeriesRunCache runCache(ScheduledTaskDefinition task) {
        return seriesCacheRuns.compute(task.taskId(), (id, current) -> current != null && current.task() == task
                ? current : new SeriesRunCache(task, PixivScheduledNovelDefinition.parse(objectMapper, task),
                        new ConcurrentHashMap<>(), ConcurrentHashMap.newKeySet()));
    }

    private PixivScheduledNovelDefinition readDefinition(ScheduledTaskDefinition task) throws ScheduledExecutionException {
        try {
            return PixivScheduledNovelDefinition.parse(objectMapper, task);
        } catch (IllegalArgumentException e) {
            throw failure(ScheduledFailure.Category.INVALID_DEFINITION, "pixiv.schedule.definition-invalid");
        }
    }

    private long decodeWorkId(ScheduledWork work) throws ScheduledExecutionException {
        if (work == null
                || !WORK_TYPE.equals(work.key().workType())
                || !WORK_PAYLOAD_SCHEMA.equals(work.payloadSchema())
                || work.payloadVersion() != WORK_PAYLOAD_VERSION) {
            throw payloadUnsupported();
        }
        JsonNode payload;
        try {
            payload = objectMapper.readTree(work.payloadJson());
        } catch (JacksonException e) {
            throw payloadUnsupported();
        }
        if (payload == null
                || !payload.isObject()
                || payload.size() != 1
                || !payload.has("workId")
                || !payload.path("workId").isString()) {
            throw payloadUnsupported();
        }
        String id = payload.path("workId").stringValue();
        if (!work.key().id().equals(id)) {
            throw payloadUnsupported();
        }
        try {
            return canonicalPositiveLong(id);
        } catch (IllegalArgumentException e) {
            throw payloadUnsupported();
        }
    }

    private JsonNode requireAjaxBody(String response) throws ScheduledExecutionException {
        JsonNode root;
        try {
            root = objectMapper.readTree(response);
        } catch (JacksonException | IllegalArgumentException e) {
            throw failure(ScheduledFailure.Category.RETRYABLE_NETWORK, "pixiv.novel.response-invalid");
        }
        if (root == null || !root.isObject()) {
            throw failure(ScheduledFailure.Category.RETRYABLE_NETWORK, "pixiv.novel.response-invalid");
        }
        if (root.path("error").asBoolean(false)) {
            throw classifyAjaxError(root.path("message").asString(""));
        }
        JsonNode body = root.path("body");
        if (!body.isObject()) {
            throw failure(ScheduledFailure.Category.RETRYABLE_NETWORK, "pixiv.novel.response-invalid");
        }
        return body;
    }

    private static ScheduledExecutionException classifyAjaxError(String message) {
        String normalized = message == null ? "" : message.toLowerCase(Locale.ROOT);
        if (containsAny(normalized,
                "not found", "does not exist", "deleted", "削除", "存在しません", "不存在")) {
            return failure(ScheduledFailure.Category.NOT_FOUND, "pixiv.novel.not-found");
        }
        if (containsAny(normalized,
                "login", "log in", "cookie", "auth", "ログイン", "登录", "登入")) {
            return failure(ScheduledFailure.Category.CREDENTIAL_INVALID, "pixiv.credential.invalid");
        }
        return failure(ScheduledFailure.Category.RETRYABLE_NETWORK, "pixiv.novel.fetch-retryable");
    }

    private static ScheduledExecutionException classifyAjaxTransportFailure(PixivAjaxException error) {
        if (error.failure() == PixivAjaxFailure.HTTP_STATUS
                && (error.statusCode() == 404 || error.statusCode() == 403)) {
            return failure(ScheduledFailure.Category.NOT_FOUND, "pixiv.novel.not-found");
        }
        return failure(ScheduledFailure.Category.RETRYABLE_NETWORK, "pixiv.novel.fetch-retryable");
    }

    private static boolean containsAny(String value, String... candidates) {
        for (String candidate : candidates) {
            if (value.contains(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static long canonicalPositiveLong(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("missing id");
        }
        try {
            long parsed = Long.parseLong(value);
            if (parsed <= 0L || !Long.toString(parsed).equals(value)) {
                throw new IllegalArgumentException("non-canonical id");
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid id", e);
        }
    }

    private static ScheduledExecutionException payloadUnsupported() {
        return failure(ScheduledFailure.Category.PAYLOAD_UNSUPPORTED, "pixiv.schedule.work-payload-unsupported");
    }

    private static ScheduledExecutionException failure(ScheduledFailure.Category category, String code) {
        return new ScheduledExecutionException(category, code);
    }

    private void clearRunCache(ScheduledTaskDefinition task) {
        seriesCacheRuns.computeIfPresent(task.taskId(), (taskId, current) ->
                current.task() == task ? null : current);
    }

    private static Map<String, String> resultAttributes(PixivNovelMetadata metadata) {
        return Map.of(
                "title", metadata.title(),
                "xRestrict", Integer.toString(metadata.xRestrict()),
                "ai", Boolean.toString(metadata.ai()));
    }

    @FunctionalInterface
    private interface ScheduledWorkCall {

        ScheduledWorkResult call() throws ScheduledExecutionException;
    }

    private static final class ScopedWorkExecution implements Runnable {

        private final ScheduledWorkCall call;
        private ScheduledWorkResult result;
        private ScheduledExecutionException failure;

        private ScopedWorkExecution(ScheduledWorkCall call) {
            this.call = call;
        }

        @Override
        public void run() {
            try {
                result = Objects.requireNonNull(call.call(), "scheduled work result");
            } catch (ScheduledExecutionException e) {
                failure = e;
            }
        }

        private ScheduledWorkResult result() throws ScheduledExecutionException {
            if (failure != null) {
                throw failure;
            }
            return Objects.requireNonNull(result, "scheduled work result");
        }
    }

    private record SeriesRunCache(
            ScheduledTaskDefinition task,
            PixivScheduledNovelDefinition definition,
            ConcurrentHashMap<Long, Optional<PixivNovelMetadata.SeriesMetadata>> series,
            java.util.Set<Long> mergeSeries) {
    }
}
