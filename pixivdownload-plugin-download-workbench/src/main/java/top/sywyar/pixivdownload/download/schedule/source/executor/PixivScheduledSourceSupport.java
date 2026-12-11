package top.sywyar.pixivdownload.download.schedule.source.executor;

import top.sywyar.pixivdownload.core.download.ManualPacketExecution;
import top.sywyar.pixivdownload.download.state.BatchPacing;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.core.JacksonException;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxException;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxFailure;
import top.sywyar.pixivdownload.download.PixivFetchService;
import top.sywyar.pixivdownload.download.schedule.network.PixivScheduledRouteScope;
import top.sywyar.pixivdownload.download.schedule.source.definition.PixivScheduledDefinitionValidator;
import top.sywyar.pixivdownload.download.schedule.source.descriptor.PixivScheduledSourceDescriptors;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialRequirement;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionPlan;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledFailure;
import top.sywyar.pixivdownload.plugin.api.schedule.guard.ScheduledGuardBinding;
import top.sywyar.pixivdownload.plugin.api.schedule.guard.ScheduledGuardPoint;
import top.sywyar.pixivdownload.plugin.api.schedule.network.ScheduledNetworkRoute;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledCheckpoint;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledDiscoveryResult;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledSourceContext;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskDefinition;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskDraft;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWork;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkResult;
import top.sywyar.pixivdownload.download.schedule.persistence.PixivSchedulePersistenceCodec;
import top.sywyar.pixivdownload.download.schedule.snapshot.ScheduleTaskSnapshot;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import static top.sywyar.pixivdownload.download.schedule.snapshot.PixivScheduleDefaults.*;

/** Pixiv 来源适配器共享的纯计划解析与有背压发现驱动。 */
@PluginManagedBean
public final class PixivScheduledSourceSupport {

    private static final Logger log = LoggerFactory.getLogger(PixivScheduledSourceSupport.class);
    private static final String USER_NEW = "user-new";
    private static final String USER_REQUEST = "user-request";
    private static final String SEARCH = "search";
    private static final String SERIES = "series";
    private static final String MY_BOOKMARKS = "my-bookmarks";
    private static final String FOLLOW_LATEST = "follow-latest";
    private static final String COLLECTION = "collection";
    private final ObjectMapper objectMapper;
    private final PixivFetchService fetchService;
    private final PixivSchedulePersistenceCodec persistenceCodec;
    private final PixivScheduledLocalWorkLookup localWorkLookup;
    private final IntSupplier overuseWorkBatchSize;
    private final long searchPageDelayMillis;
    private final BatchPacing pacing;

    public PixivScheduledSourceSupport(
            ObjectMapper objectMapper,
            PixivFetchService fetchService,
            PixivSchedulePersistenceCodec persistenceCodec,
            PixivScheduledLocalWorkLookup localWorkLookup,
            IntSupplier overuseWorkBatchSize, BatchPacing pacing) {
        this(objectMapper, fetchService, persistenceCodec, localWorkLookup,
                overuseWorkBatchSize, SEARCH_INCREMENTAL_PAGE_DELAY_MS, pacing);
    }

    PixivScheduledSourceSupport(
            ObjectMapper objectMapper,
            PixivFetchService fetchService,
            PixivSchedulePersistenceCodec persistenceCodec,
            PixivScheduledLocalWorkLookup localWorkLookup,
            IntSupplier overuseWorkBatchSize,
            long searchPageDelayMillis, BatchPacing pacing) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.fetchService = Objects.requireNonNull(fetchService, "fetchService");
        this.persistenceCodec = Objects.requireNonNull(persistenceCodec, "persistenceCodec");
        this.localWorkLookup = Objects.requireNonNull(localWorkLookup, "localWorkLookup");
        this.overuseWorkBatchSize = Objects.requireNonNull(
                overuseWorkBatchSize, "overuseWorkBatchSize");
        requirePositiveBatchSize(this.overuseWorkBatchSize.getAsInt());
        if (searchPageDelayMillis < 0) {
            throw new IllegalArgumentException("search page delay must not be negative");
        }
        this.pacing = pacing;
        this.searchPageDelayMillis = searchPageDelayMillis;
    }

    /** 用正式 Pixiv codec 规范化浏览器提交的不透明定义并生成安全展示快照。 */
    public ScheduledTaskDefinition prepare(ScheduledTaskDraft draft)
            throws ScheduledExecutionException {
        Objects.requireNonNull(draft, "schedule task draft");
        ScheduledTaskDefinition definition = persistenceCodec.createDefinition(
                draft.taskId(),
                draft.presentation().title(),
                draft.sourceType(),
                draft.definitionJson());
        if (ManualPacketExecution.active()) {
            var root = (tools.jackson.databind.node.ObjectNode) objectMapper.readTree(definition.definitionJson());
            if (root.path("download") instanceof tools.jackson.databind.node.ObjectNode download) {
                download.remove(java.util.List.of("concurrent", "intervalMs", "imageDelayMs", "pageDelayMs"));
                definition = new ScheduledTaskDefinition(definition.taskId(), definition.sourceType(), definition.definitionSchema(),
                        definition.definitionVersion(), root.toString(), definition.presentation());
            }
        }
        parseDefinition(definition, draft.sourceType());
        return definition;
    }

    public ScheduledExecutionPlan planUserNew(ScheduledTaskDefinition task)
            throws ScheduledExecutionException {
        ParsedDefinition definition = parseSingleKind(task, USER_NEW, false);
        return plan(definition, false, true);
    }

    public ScheduledExecutionPlan planUserRequest(ScheduledTaskDefinition task)
            throws ScheduledExecutionException {
        ParsedDefinition definition = parseSingleKind(task, USER_REQUEST, true);
        return plan(definition, false, true);
    }

    public ScheduledExecutionPlan planSearch(ScheduledTaskDefinition task)
            throws ScheduledExecutionException {
        ParsedDefinition definition = parseSingleKind(task, SEARCH, false);
        return plan(definition, false, searchMode(definition) == SearchMode.WATERMARK);
    }

    public ScheduledExecutionPlan planSeries(ScheduledTaskDefinition task)
            throws ScheduledExecutionException {
        return plan(parseSingleKind(task, SERIES, false), false, false);
    }

    public ScheduledExecutionPlan planMyBookmarks(ScheduledTaskDefinition task)
            throws ScheduledExecutionException {
        return plan(parseSingleKind(task, MY_BOOKMARKS, false), true, false);
    }

    public ScheduledExecutionPlan planFollowLatest(ScheduledTaskDefinition task)
            throws ScheduledExecutionException {
        return plan(parseSingleKind(task, FOLLOW_LATEST, true), true, true);
    }

    public ScheduledExecutionPlan planCollection(ScheduledTaskDefinition task)
            throws ScheduledExecutionException {
        ParsedDefinition definition = parseDefinition(task, COLLECTION);
        return plan(definition, true, false, Set.of(
                PixivSchedulePersistenceCodec.WORK_TYPE_ILLUST,
                PixivSchedulePersistenceCodec.WORK_TYPE_NOVEL));
    }

    public ScheduledExecutionPlan planExplicitList(ScheduledTaskDefinition task) throws ScheduledExecutionException {
        ParsedDefinition definition = parseDefinition(task, "explicit-list");
        Set<String> types = new java.util.LinkedHashSet<>();
        for (JsonNode work : definition.source().path("works")) types.add(work.path("kind").stringValue());
        return plan(definition, false, false, types);
    }

    public ScheduledDiscoveryResult discoverExplicitList(ScheduledSourceContext context) throws ScheduledExecutionException {
        ParsedDefinition definition = parseDefinition(task(context), "explicit-list");
        for (JsonNode item : definition.source().path("works")) {
            context.cancellation().throwIfCancellationRequested();
            ScheduledWork work = persistenceCodec.createWorkEnvelope(item.path("kind").stringValue(), item.path("id").stringValue());
            if (alreadyCompleted(definition, work)) context.workSink().completeLocally(work, ScheduledWorkResult.alreadyCompleted());
            else context.workSink().submit(work);
        }
        return ScheduledDiscoveryResult.withoutCheckpoint();
    }

    public ScheduledDiscoveryResult discoverUserNew(ScheduledSourceContext context)
            throws ScheduledExecutionException {
        ParsedDefinition definition = parseSingleKind(task(context), USER_NEW, false);
        long watermark = decodeWatermark(context.checkpoint());
        return discoverScoped(context, cookie -> {
            List<String> ids = definition.snapshot().novel()
                    ? fetchService.discoverUserNovelIds(text(definition.source(), "userId"), cookie)
                    : fetchService.discoverUserArtworkIds(text(definition.source(), "userId"), cookie);
            return watermarkScan(context, definition, workType(definition), watermark,
                    page -> ids, () -> false, 0);
        });
    }

    public ScheduledDiscoveryResult discoverUserRequest(ScheduledSourceContext context)
            throws ScheduledExecutionException {
        ParsedDefinition definition = parseSingleKind(task(context), USER_REQUEST, true);
        long watermark = decodeWatermark(context.checkpoint());
        return discoverScoped(context, cookie -> {
            List<String> ids = fetchService.discoverUserRequestArtworkIds(
                    text(definition.source(), "userId"), cookie);
            return watermarkScan(context, definition,
                    PixivSchedulePersistenceCodec.WORK_TYPE_ILLUST, watermark,
                    page -> ids, () -> false, 0);
        });
    }

    public ScheduledDiscoveryResult discoverSearch(ScheduledSourceContext context)
            throws ScheduledExecutionException {
        ParsedDefinition definition = parseSingleKind(task(context), SEARCH, false);
        SearchMode discoveryMode = searchMode(definition);
        long watermark = discoveryMode == SearchMode.WATERMARK
                ? decodeWatermark(context.checkpoint())
                : 0L;
        return discoverScoped(context, cookie -> {
            JsonNode source = definition.source();
            String word = text(source, "word");
            String order = source.path("order").asString(SOURCE_ORDER);
            String mode = source.path("mode").asString(SOURCE_MODE);
            String searchMode = source.path("sMode").asString(SOURCE_S_MODE);
            int maxPages = source.path("maxPages").asInt(SOURCE_MAX_PAGES);
            String workType = workType(definition);
            int firstPage = source.path("startPage").asInt(1);
            SearchPageLoader pages = page -> fetchService.fetchSearchPage(definition.snapshot().novel(),
                    word, order, mode, searchMode, Math.addExact(firstPage, page - 1), cookie);
            long defaultInterval = discoveryMode == SearchMode.FULL ? SEARCH_FIXED_PAGE_DELAY_MS : searchPageDelayMillis;
            Integer configuredInterval = definition.snapshot().download().pageDelayMs();
            long interval = configuredInterval == null || ManualPacketExecution.active()
                    ? defaultInterval : configuredInterval;
            return switch (discoveryMode) {
                case WATERMARK -> watermarkScan(context, definition, workType, watermark,
                        page -> pages.load(page).ids(), () -> true, interval);
                case DOWNLOADED_BOUNDARY -> downloadedBoundaryScan(context, definition, workType,
                        page -> pages.load(page).ids(), interval);
                case FULL -> fixedPageSearch(context, definition, workType, maxPages, pages, interval);
            };
        });
    }

    public ScheduledDiscoveryResult discoverSeries(ScheduledSourceContext context)
            throws ScheduledExecutionException {
        ParsedDefinition definition = parseSingleKind(task(context), SERIES, false);
        return discoverScoped(context, cookie -> {
            PixivFetchService.PageTurn pageTurn = start -> awaitNextPage(context, start, 0);
            String seriesId = text(definition.source(), "seriesId");
            List<String> ids = definition.snapshot().novel()
                    ? fetchService.discoverNovelSeriesIds(seriesId, cookie, pageTurn)
                    : fetchService.discoverSeriesArtworkIds(seriesId, cookie, pageTurn);
            fullScan(context, definition, workType(definition), ids, 0);
            return ScheduledDiscoveryResult.withoutCheckpoint();
        });
    }

    public ScheduledDiscoveryResult discoverMyBookmarks(ScheduledSourceContext context)
            throws ScheduledExecutionException {
        ParsedDefinition definition = parseSingleKind(task(context), MY_BOOKMARKS, false);
        return discoverScoped(context, cookie -> {
            PixivFetchService.PageTurn pageTurn = start -> awaitNextPage(context, start, 0);
            String rest = definition.source().path("rest").asString(SOURCE_REST);
            List<String> ids = definition.snapshot().novel()
                    ? fetchService.discoverMyNovelBookmarkIds(rest, cookie, pageTurn)
                    : fetchService.discoverMyIllustBookmarkIds(rest, cookie, pageTurn);
            fullScan(context, definition, workType(definition), ids, definition.snapshot().fetchLimit());
            return ScheduledDiscoveryResult.withoutCheckpoint();
        });
    }

    public ScheduledDiscoveryResult discoverFollowLatest(ScheduledSourceContext context)
            throws ScheduledExecutionException {
        ParsedDefinition definition = parseSingleKind(task(context), FOLLOW_LATEST, true);
        long watermark = decodeWatermark(context.checkpoint());
        return discoverScoped(context, cookie -> {
            boolean[] reachedLastPage = {false};
            return watermarkScan(
                    context,
                    definition,
                    PixivSchedulePersistenceCodec.WORK_TYPE_ILLUST,
                    watermark,
                    page -> {
                        PixivFetchService.FollowLatestPage result =
                                fetchService.fetchFollowLatestPage(page, cookie);
                        reachedLastPage[0] = result.lastPage();
                        return result.ids();
                    }, () -> !reachedLastPage[0], 0);
        });
    }

    public ScheduledDiscoveryResult discoverCollection(ScheduledSourceContext context)
            throws ScheduledExecutionException {
        ParsedDefinition definition = parseDefinition(task(context), COLLECTION);
        return discoverScoped(context, cookie -> {
            PixivFetchService.CollectionWorkIds ids = fetchService.discoverCollectionWorkIds(
                    text(definition.source(), "collectionId"), cookie);
            int budget = definition.snapshot().fetchLimit() > 0
                    ? definition.snapshot().fetchLimit()
                    : -1;
            budget = collectionPass(context, definition,
                    PixivSchedulePersistenceCodec.WORK_TYPE_ILLUST, ids.illustIds(), budget);
            context.workSink().drain();
            collectionPass(context, definition,
                    PixivSchedulePersistenceCodec.WORK_TYPE_NOVEL, ids.novelIds(), budget);
            return ScheduledDiscoveryResult.withoutCheckpoint();
        });
    }

    private ScheduledExecutionPlan plan(
            ParsedDefinition definition,
            boolean accountScoped,
            boolean watermark) {
        return plan(definition, accountScoped, watermark, Set.of(workType(definition)));
    }

    private ScheduledExecutionPlan plan(
            ParsedDefinition definition,
            boolean accountScoped,
            boolean watermark,
            Set<String> workTypes) {
        ScheduledCredentialRequirement credentialRequirement = accountScoped
                ? ScheduledCredentialRequirement.REQUIRED
                : ScheduledCredentialRequirement.OPTIONAL;
        Long interval = definition.snapshot().download().intervalMs();
        long politeDelay = interval == null ? DOWNLOAD_INTERVAL_MS : Math.max(0L, interval);
        return new ScheduledExecutionPlan(
                workTypes,
                PixivSchedulePersistenceCodec.CREDENTIAL_POLICY_ID,
                credentialRequirement,
                !accountScoped && !definition.snapshot().cookieDependent(),
                List.of(new ScheduledGuardBinding(
                        PixivScheduledSourceDescriptors.OVERUSE_GUARD_ID,
                        Set.of(
                                ScheduledGuardPoint.RUN_START,
                                ScheduledGuardPoint.WORK_BATCH,
                                ScheduledGuardPoint.RUN_END,
                                ScheduledGuardPoint.RUN_FAILURE),
                        requirePositiveBatchSize(overuseWorkBatchSize.getAsInt()))),
                watermark ? PixivSchedulePersistenceCodec.CHECKPOINT_SCHEMA : null,
                watermark ? PixivSchedulePersistenceCodec.CHECKPOINT_VERSION : 0,
                definition.snapshot().download().concurrent(),
                politeDelay,
                ScheduledNetworkRoute.inherit());
    }

    private ScheduledDiscoveryResult watermarkScan(
            ScheduledSourceContext context,
            ParsedDefinition definition,
            String workType,
            long watermark,
            PageLoader pages, java.util.function.BooleanSupplier morePages,
            long pageDelayMillis) throws Exception {
        int queueLimit = watermark == 0L && definition.snapshot().fetchLimit() > 0
                ? definition.snapshot().fetchLimit()
                : 0;
        int queued = 0;
        long newestSeen = 0L;
        for (int page = 1; ; page++) {
            context.cancellation().throwIfCancellationRequested();
            long pageStarted = System.nanoTime();
            List<String> ids = pages.load(page);
            if (ids == null || ids.isEmpty()) {
                break;
            }
            boolean wholePageAlreadyCompleted = true;
            for (String id : ids) {
                context.cancellation().throwIfCancellationRequested();
                ScheduledWork work = createWork(workType, id);
                if (work == null) {
                    continue;
                }
                long numericId = Long.parseLong(work.key().id());
                newestSeen = Math.max(newestSeen, numericId);
                if (watermark > 0L && numericId <= watermark) {
                    return checkpoint(newestSeen);
                }
                queued++;
                boolean reachedQueueLimit = queueLimit > 0 && queued >= queueLimit;
                if (alreadyCompleted(definition, work)) {
                    context.workSink().completeLocally(work, ScheduledWorkResult.alreadyCompleted());
                } else {
                    wholePageAlreadyCompleted = false;
                    context.workSink().submit(work);
                }
                if (reachedQueueLimit) {
                    return checkpoint(newestSeen);
                }
            }
            if (wholePageAlreadyCompleted || !morePages.getAsBoolean()) {
                break;
            }
            awaitNextPage(context, pageStarted, pageDelayMillis);
        }
        return checkpoint(newestSeen);
    }

    private ScheduledDiscoveryResult downloadedBoundaryScan(
            ScheduledSourceContext context,
            ParsedDefinition definition,
            String workType,
            PageLoader pages, long pageDelayMillis) throws Exception {
        int queueLimit = definition.snapshot().fetchLimit();
        int queued = 0;
        for (int page = 1; ; page++) {
            context.cancellation().throwIfCancellationRequested();
            long pageStarted = System.nanoTime();
            List<String> ids = pages.load(page);
            if (ids == null || ids.isEmpty()) {
                break;
            }
            for (String id : ids) {
                context.cancellation().throwIfCancellationRequested();
                ScheduledWork work = createWork(workType, id);
                if (work == null) {
                    continue;
                }
                if (alreadyCompleted(definition, work)) {
                    context.workSink().completeLocally(work, ScheduledWorkResult.alreadyCompleted());
                    return ScheduledDiscoveryResult.withoutCheckpoint();
                }
                context.workSink().submit(work);
                queued++;
                if (queueLimit > 0 && queued >= queueLimit) {
                    return ScheduledDiscoveryResult.withoutCheckpoint();
                }
            }
            awaitNextPage(context, pageStarted, pageDelayMillis);
        }
        return ScheduledDiscoveryResult.withoutCheckpoint();
    }

    private ScheduledDiscoveryResult fixedPageSearch(
            ScheduledSourceContext context, ParsedDefinition definition, String workType,
            int maxPages, SearchPageLoader pages, long pageDelayMillis) throws Exception {
        int limit = definition.snapshot().fetchLimit();
        int submitted = 0;
        Set<String> seen = new HashSet<>();
        for (int page = 1; ; page++) {
            context.cancellation().throwIfCancellationRequested();
            long pageStarted = System.nanoTime();
            PixivFetchService.SearchPage result = pages.load(page);
            int previousSize = seen.size();
            List<ScheduledWorkKey> submittedOnPage = new ArrayList<>();
            for (String id : result.ids()) {
                context.cancellation().throwIfCancellationRequested();
                if (!seen.add(id)) continue;
                ScheduledWork work = createWork(workType, id);
                if (work == null) continue;
                if (alreadyCompleted(definition, work)) {
                    context.workSink().completeLocally(work, ScheduledWorkResult.alreadyCompleted());
                    continue;
                }
                context.workSink().submit(work);
                submittedOnPage.add(work.key());
                submitted++;
                if (limit > 0 && submitted >= limit) return ScheduledDiscoveryResult.withoutCheckpoint();
            }
            if (page >= maxPages || seen.size() == previousSize
                    || result.total() > 0 && seen.size() >= result.total()) break;
            context.workSink().drain();
            if (!ManualPacketExecution.active()
                    && submittedOnPage.stream().anyMatch(context::isPending)) {
                log.info("Stopping search discovery for task {} after page {} with pending work",
                        context.task().taskId(), page);
                break;
            }
            awaitNextPage(context, pageStarted, pageDelayMillis);
        }
        return ScheduledDiscoveryResult.withoutCheckpoint();
    }

    private void fullScan(
            ScheduledSourceContext context,
            ParsedDefinition definition,
            String workType,
            List<String> ids,
            int queueLimit) throws ScheduledExecutionException {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        int queued = 0;
        for (String id : ids) {
            context.cancellation().throwIfCancellationRequested();
            ScheduledWork work = createWork(workType, id);
            if (work == null) {
                continue;
            }
            if (alreadyCompleted(definition, work)) {
                context.workSink().completeLocally(work, ScheduledWorkResult.alreadyCompleted());
                continue;
            }
            context.workSink().submit(work);
            queued++;
            if (queueLimit > 0 && queued >= queueLimit) {
                break;
            }
        }
    }

    private int collectionPass(
            ScheduledSourceContext context,
            ParsedDefinition definition,
            String workType,
            List<String> ids,
            int budget) throws ScheduledExecutionException {
        if (ids == null || ids.isEmpty()) {
            return budget;
        }
        for (String id : ids) {
            context.cancellation().throwIfCancellationRequested();
            ScheduledWork work = createWork(workType, id);
            if (work == null) {
                continue;
            }
            if (alreadyCompleted(definition, work)) {
                context.workSink().completeLocally(work, ScheduledWorkResult.alreadyCompleted());
                continue;
            }
            boolean pending = context.isPending(work.key());
            if (!pending && budget == 0) {
                continue;
            }
            context.workSink().submit(work);
            if (!pending && budget > 0) {
                budget--;
            }
        }
        return budget;
    }

    private boolean alreadyCompleted(ParsedDefinition definition, ScheduledWork work) throws ScheduledExecutionException {
        return PixivScheduledLocalWorkLookup.checkHistory(localWorkLookup, work.key(), definition.snapshot().download(), 0L);
    }

    private ScheduledWork createWork(String workType, String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        try {
            long numericId = Long.parseLong(id);
            if (numericId <= 0L || !Long.toString(numericId).equals(id)) {
                return null;
            }
            return persistenceCodec.createWorkEnvelope(workType, id);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private long decodeWatermark(ScheduledCheckpoint checkpoint) throws ScheduledExecutionException {
        if (checkpoint == null) {
            return 0L;
        }
        try {
            return persistenceCodec.decodeCheckpoint(checkpoint);
        } catch (IllegalArgumentException ignored) {
            throw failure(ScheduledFailure.Category.INVALID_DEFINITION,
                    "schedule.pixiv.checkpoint-invalid");
        }
    }

    private ScheduledDiscoveryResult checkpoint(long newestSeen) {
        return newestSeen > 0L
                ? ScheduledDiscoveryResult.withCheckpoint(persistenceCodec.encodeCheckpoint(newestSeen))
                : ScheduledDiscoveryResult.withoutCheckpoint();
    }

    private void awaitNextPage(ScheduledSourceContext context, long pageStarted, long intervalMillis)
            throws ScheduledExecutionException {
        if (ManualPacketExecution.active()) {
            Integer configured = pacing.current().pageDelayMs();
            if (configured != null) intervalMillis = configured;
        }
        long interval = TimeUnit.MILLISECONDS.toNanos(intervalMillis);
        long remaining;
        while ((remaining = interval - (System.nanoTime() - pageStarted)) > 0) {
            context.cancellation().throwIfCancellationRequested();
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(250)));
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                throw ScheduledExecutionException.cancelled();
            }
        }
    }

    private ScheduledDiscoveryResult discoverScoped(
            ScheduledSourceContext context,
            DiscoveryOperation operation) throws ScheduledExecutionException {
        Objects.requireNonNull(context, "context");
        context.cancellation().throwIfCancellationRequested();
        if (context.route() == null || !context.route().isResolved()) {
            throw failure(ScheduledFailure.Category.INVALID_DEFINITION,
                    "schedule.pixiv.route-unresolved");
        }
        char[] secret = null;
        try {
            secret = context.credential().copySecret();
            String cookie = secret.length == 0 ? null : new String(secret);
            return PixivScheduledRouteScope.call(context.route(), () -> {
                ScheduledDiscoveryResult result = operation.discover(cookie);
                context.cancellation().throwIfCancellationRequested();
                return result;
            });
        } catch (ScheduledExecutionException failure) {
            throw failure;
        } catch (PixivFetchService.PixivFetchException ignored) {
            throw failure(ScheduledFailure.Category.CREDENTIAL_INVALID,
                    "schedule.pixiv.discovery-credential-invalid");
        } catch (top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException unavailable) {
            throw ScheduledExecutionException.credentialsUnavailable(unavailable.retryAfterMillis());
        } catch (PixivAjaxException upstream) {
            if (upstream.failure() == PixivAjaxFailure.HTTP_STATUS && upstream.statusCode() == 404) {
                throw failure(ScheduledFailure.Category.NOT_FOUND, "schedule.pixiv.discovery-not-found");
            }
            if (upstream.failure() == PixivAjaxFailure.INVALID_TARGET) {
                throw failure(ScheduledFailure.Category.INVALID_DEFINITION,
                        "schedule.pixiv.discovery-definition-invalid");
            }
            throw failure(ScheduledFailure.Category.RETRYABLE_NETWORK,
                    "schedule.pixiv.discovery-network-failed");
        } catch (IOException ignored) {
            throw failure(ScheduledFailure.Category.RETRYABLE_NETWORK,
                    "schedule.pixiv.discovery-network-failed");
        } catch (IllegalArgumentException ignored) {
            throw failure(ScheduledFailure.Category.INVALID_DEFINITION,
                    "schedule.pixiv.discovery-definition-invalid");
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception ignored) {
            throw failure(ScheduledFailure.Category.INTERNAL,
                    "schedule.pixiv.discovery-failed");
        } finally {
            if (secret != null) {
                Arrays.fill(secret, '\0');
            }
        }
    }

    private ParsedDefinition parseSingleKind(
            ScheduledTaskDefinition task,
            String expectedSourceType,
            boolean illustOnly) throws ScheduledExecutionException {
        ParsedDefinition definition = parseDefinition(task, expectedSourceType);
        String kind = definition.kind();
        if (!"illust".equals(kind) && !"novel".equals(kind)) {
            throw failure(ScheduledFailure.Category.INVALID_DEFINITION,
                    "schedule.pixiv.definition-kind-invalid");
        }
        if (definition.snapshot().novel() != "novel".equals(kind)) {
            throw failure(ScheduledFailure.Category.INVALID_DEFINITION,
                    "schedule.pixiv.definition-kind-invalid");
        }
        if (illustOnly && "novel".equals(kind)) {
            throw failure(ScheduledFailure.Category.INVALID_DEFINITION,
                    "schedule.pixiv.definition-kind-unsupported");
        }
        return definition;
    }

    private ParsedDefinition parseDefinition(
            ScheduledTaskDefinition task,
            String expectedSourceType) throws ScheduledExecutionException {
        if (task == null
                || !expectedSourceType.equals(task.sourceType())
                || !PixivSchedulePersistenceCodec.DEFINITION_SCHEMA.equals(task.definitionSchema())
                || PixivSchedulePersistenceCodec.DEFINITION_VERSION != task.definitionVersion()) {
            throw failure(ScheduledFailure.Category.INVALID_DEFINITION,
                    "schedule.pixiv.definition-envelope-invalid");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(task.definitionJson());
        } catch (JacksonException ignored) {
            throw failure(ScheduledFailure.Category.INVALID_DEFINITION,
                    "schedule.pixiv.definition-json-invalid");
        }
        if (root == null || !root.isObject()) {
            throw failure(ScheduledFailure.Category.INVALID_DEFINITION,
                    "schedule.pixiv.definition-json-invalid");
        }
        PixivScheduledDefinitionValidator.validate(root, expectedSourceType);
        ScheduleTaskSnapshot snapshot = ScheduleTaskSnapshot.from(root);
        String kind = root.path("kind").asString(KIND).toLowerCase(Locale.ROOT);
        if (kind.isEmpty()) {
            kind = KIND;
        }
        return new ParsedDefinition(snapshot, snapshot.source(), kind);
    }

    private SearchMode searchMode(ParsedDefinition definition) {
        int maxPages = definition.source().path("maxPages").asInt(SOURCE_MAX_PAGES);
        boolean dateDescending = "date_d".equals(
                definition.source().path("order").asString(SOURCE_ORDER));
        if (maxPages == -1 && dateDescending) {
            return SearchMode.WATERMARK;
        }
        if (maxPages == -1) {
            return SearchMode.DOWNLOADED_BOUNDARY;
        }
        return SearchMode.FULL;
    }

    private static String workType(ParsedDefinition definition) {
        return definition.snapshot().novel()
                ? PixivSchedulePersistenceCodec.WORK_TYPE_NOVEL
                : PixivSchedulePersistenceCodec.WORK_TYPE_ILLUST;
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asString("");
    }

    private static ScheduledTaskDefinition task(ScheduledSourceContext context)
            throws ScheduledExecutionException {
        if (context == null || context.task() == null) {
            throw failure(ScheduledFailure.Category.INVALID_DEFINITION,
                    "schedule.pixiv.definition-missing");
        }
        return context.task();
    }

    private static ScheduledExecutionException failure(
            ScheduledFailure.Category category,
            String code) {
        return new ScheduledExecutionException(category, code);
    }

    private static int requirePositiveBatchSize(int value) {
        if (value <= 0) {
            throw new IllegalArgumentException("overuse work batch size must be positive");
        }
        return value;
    }

    private enum SearchMode {
        WATERMARK,
        DOWNLOADED_BOUNDARY,
        FULL
    }

    private record ParsedDefinition(
            ScheduleTaskSnapshot snapshot,
            JsonNode source,
            String kind) {
    }

    @FunctionalInterface
    private interface PageLoader {
        List<String> load(int page) throws Exception;
    }

    @FunctionalInterface
    private interface SearchPageLoader {
        PixivFetchService.SearchPage load(int page) throws IOException;
    }

    @FunctionalInterface
    private interface DiscoveryOperation {
        ScheduledDiscoveryResult discover(String cookie) throws Exception;
    }
}
