package top.sywyar.pixivdownload.schedule.batch;

import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.common.InvalidPage;

import top.sywyar.pixivdownload.setup.ProgramAccess;
import top.sywyar.pixivdownload.setup.ProgramKeyService;
import top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary;
import top.sywyar.pixivdownload.core.web.AcquisitionCredentialsFilter;
import top.sywyar.pixivdownload.plugin.api.contract.InputFieldException;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.task.TaskExecutor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import top.sywyar.pixivdownload.core.database.DatabaseAvailability;
import top.sywyar.pixivdownload.core.schedule.*;
import top.sywyar.pixivdownload.core.schedule.state.ScheduleLastOutcome;
import top.sywyar.pixivdownload.core.schedule.state.ScheduleSuspendReason;
import top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials;
import top.sywyar.pixivdownload.plugin.api.schedule.capability.ScheduleCapabilityAccess;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialProbeResult;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.*;
import top.sywyar.pixivdownload.plugin.api.web.ManualBatchSubmission;
import top.sywyar.pixivdownload.plugin.api.schedule.guard.ScheduledGuardDecision;
import top.sywyar.pixivdownload.plugin.api.schedule.source.*;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWork;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkResult;
import top.sywyar.pixivdownload.schedule.*;
import top.sywyar.pixivdownload.schedule.definition.ScheduleTaskDefinitionValidator;
import top.sywyar.pixivdownload.schedule.definition.ScheduleExecutionPlanGate;
import top.sywyar.pixivdownload.schedule.execution.*;
import top.sywyar.pixivdownload.schedule.persistence.ScheduleWorkPersistenceCodec;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity;

/** 持久化手动下载队列。每个 Packet 通过同一计划执行引擎取得插件租约和执行作品。 */
public final class ManualBatchService implements SmartLifecycle, ManualBatchSubmission {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ManualBatchService.class);
    private final ScheduleCapabilityAccess capabilities;
    private final ScheduledTaskStore schedules;
    private final ScheduleRunState scheduledRuns;
    private final TransactionTemplate transactions;
    private final ScheduleConfig config;
    private final DownloadConfig downloadConfig;
    private final ScheduleWorkPersistenceCodec codec;
    private final ScheduleNetworkRouteResolver routes;
    private final TaskExecutor workers;
    private final PacketAdmission admission;
    private final PacketStore store;
    private final AcquisitionCredentialLibrary library;
    private final ProgramKeyService programKeys;
    private final PacketProgress progress = new PacketProgress();
    private final LinkedHashMap<UUID, Batch> packets = new LinkedHashMap<>();
    private record AutoGroup(UUID id, String sourceType, String selection) {}
    private final Map<UUID, AutoGroup> currentAutoGroups = new HashMap<>();
    private PacketStore.Settings settings = new PacketStore.Settings(3, 0);
    private boolean paused = true;
    private PauseReason pauseReason = PauseReason.STARTUP;
    private boolean loaded;
    private final ObjectMapper json;
    private final DatabaseAvailability database;
    private boolean running;
    private int creating;

    public ManualBatchService(ScheduleCapabilityAccess capabilities, ScheduledTaskStore schedules,
                              ScheduleRunState scheduledRuns, TransactionTemplate transactions, ScheduleConfig config,
                              ScheduleWorkPersistenceCodec codec, ScheduleNetworkRouteResolver routes, TaskExecutor workers,
                              ScheduleWorkConcurrencyLimiter concurrency, PacketStore store, AcquisitionCredentialLibrary library, ProgramKeyService programKeys,
                              ObjectMapper json, DatabaseAvailability database, DownloadConfig downloadConfig) {
        this.downloadConfig = downloadConfig;
        this.capabilities = capabilities; this.schedules = schedules; this.scheduledRuns = scheduledRuns;
        this.transactions = transactions; this.config = config; this.codec = codec; this.routes = routes;
        this.admission = new PacketAdmission(concurrency, this::discoverWork, this::executeWork);
        this.workers = workers; this.store = store; this.library = library; this.programKeys = programKeys;
        this.json = json; this.database = database;
    }

    public record Request(String name, String sourceType, String activationToken, String definitionJson, String proxy) {
        @Override public String toString() { return "BatchRequest[redacted]"; }
    }
    public enum State { CANDIDATE, QUEUED, RUNNING, PAUSING, CANCELLING, PAUSED, CANCELLED, COMPLETED, FAILED, SUSPENDED, RETRY_LATER }
    public record View(UUID id, String name, String sourceType, State state,
                       @Schema(types = {"string", "null"}, examples = {"batch.work-failed", "batch.work.capacity-exceeded",
                               "schedule.error.source-publication-changed"}) String code,
                       @Schema(types = {"integer", "null"}, format = "int64", minimum = "0") Long retryAfterMillis,
                       @Schema(types = {"string", "null"}) String programPermission,
                       @top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable String field,
                       @top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable String reason, int run,
                       @top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable String runIdentity,
                       long createdTime, int total, long completed, long skipped, long failed, long cancelled, long paused,
                       long active, long pending, Map<String, Long> completedByType, long candidateRevision, boolean canResume,
                       @Schema(types = {"string", "null"}, format = "uuid") UUID submissionGroup, boolean autoSubmitted) {}
    /** 队列暂停的来源：用户操作、应用启动或派发 / 保存失败。 */
    public enum PauseReason { USER, STARTUP, FAILURE }
    /** 调用方可见的全部已提交下载包中需要处理的事项，不受分页影响。 */
    public record Attention(long failedWorks, int failedPackets, long pausedWorks, int pausedPackets, int blockedPackets) {}
    public record Queue(boolean paused, @top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable PauseReason pauseReason,
                        PacketStore.Settings settings, int offset, int total, List<View> packets, List<View> candidates,
                        boolean downloading, @Schema(pattern = "^[0-9a-f]{64}$") String candidateSnapshot, Attention attention,
                        int waiting, @Schema(description = "Active works across all packets visible to the caller.") long activeWorks,
                        int maxCapacity, @top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable Integer capacityUsed) {}
    private List<Batch> candidates(ProgramIdentity program) {
        UUID owner = program == null ? null : program.id();
        return packets.values().stream().filter(b -> b.state == State.CANDIDATE && Objects.equals(b.programId, owner)).toList();
    }
    private String candidateSnapshot(List<Batch> candidates) {
        var stamps = json.createArrayNode();
        candidates.forEach(batch -> stamps.addArray().add(batch.id.toString()).add(batch.candidateRevision));
        return PacketSelection.hash(stamps);
    }
    public synchronized Queue queue(int offset, int limit, ProgramIdentity program) {
        return queue(offset, limit, program, false);
    }

    public synchronized Queue queue(int offset, int limit, ProgramIdentity program, boolean finishedLast) {
        load();
        InvalidPage.check(offset, limit, 200, null);
        var visible = packets.values().stream().filter(batch -> program == null || program.id().equals(batch.programId)).toList();
        var owner = program == null ? null : program.id();
        var listed = visible.stream().filter(b -> b.state != State.CANDIDATE || finishedLast && Objects.equals(b.programId, owner));
        if (finishedLast) listed = listed.sorted(Comparator.comparing(b -> b.state == State.COMPLETED));
        var ordered = listed.toList();
        return queuePage(visible, program, Math.min(offset, ordered.size()), ordered.size(),
                ordered.stream().skip(offset).limit(limit).map(ManualBatchService::view).toList());
    }

    private Queue queuePage(List<Batch> visible, ProgramIdentity program, int offset, int total, List<View> page) {
        var candidates = candidates(program);
        return new Queue(paused, paused ? pauseReason : null, settings, offset, total, page,
                candidates.stream().map(ManualBatchService::view).toList(), visible.stream().anyMatch(ManualBatchService::active),
                candidateSnapshot(candidates), attention(visible), (int) visible.stream().filter(ManualBatchService::waiting).count(),
                visible.stream().filter(ManualBatchService::active).mapToLong(batch -> batch.counts().active()).sum(),
                PacketStore.MAX_PACKETS, program == null ? packets.size() : null);
    }

    public synchronized PacketGroups.Page groups(int offset, int limit, boolean finishedLast, ProgramIdentity program) {
        load();
        InvalidPage.check(offset, limit, 200, null);
        var visible = packets.values().stream().filter(b -> program == null || program.id().equals(b.programId)).toList();
        var groups = new LinkedHashMap<UUID, List<Batch>>();
        for (var b : visible) {
            if (b.state == State.CANDIDATE) continue;
            groups.computeIfAbsent(b.autoSubmitted ? b.submissionGroup : b.id, unused -> new ArrayList<>()).add(b);
        }
        var rows = groups.values().stream();
        if (finishedLast) rows = rows.sorted(Comparator.comparing(list -> list.stream().noneMatch(b -> open(b.state))));
        var page = rows.skip(offset).limit(limit).map(list -> PacketGroups.row(list.stream().map(ManualBatchService::view).toList())).toList();
        var queue = queuePage(visible, program, 0, groups.size(), List.of());
        return new PacketGroups.Page(paused, queue.pauseReason(), settings, Math.min(offset, groups.size()), groups.size(),
                page, queue.candidates(), queue.downloading(), queue.candidateSnapshot(), queue.attention(), queue.waiting(),
                queue.activeWorks(), queue.maxCapacity(), queue.capacityUsed());
    }

    private List<Batch> members(UUID group, ProgramIdentity program) {
        load();
        var list = packets.values().stream().filter(b -> b.autoSubmitted && group.equals(b.submissionGroup)
                && (program == null || program.id().equals(b.programId))).toList();
        if (list.isEmpty()) throw new NoSuchElementException("batch.not-found");
        return list;
    }

    public synchronized PacketGroups.Members groupPackets(UUID group, int offset, int limit, ProgramIdentity program) {
        InvalidPage.check(offset, limit, 200, null);
        var list = members(group, program);
        return new PacketGroups.Members(Math.min(offset, list.size()), list.size(),
                list.stream().skip(offset).limit(limit).map(ManualBatchService::view).toList());
    }

    public synchronized PacketGroups.Works groupItems(UUID group, int offset, int limit, boolean finishedLast,
                                                     WorkCategory category, boolean exportOrder, ProgramIdentity program) {
        InvalidPage.check(offset, limit, 200, null);
        boolean export = exportOrder && !finishedLast && category == null;
        int total = 0;
        var result = new ArrayList<PacketGroups.Item>(limit);
        var referenced = new ArrayList<View>();
        PacketGroups.Item offPage = null;
        for (var b : members(group, program)) {
            synchronized (b.ledger == null ? this : b.ledger.get(b.taskId)) {
                var counts = b.counts();
                var initial = b.undiscovered();
                int size = export ? b.exportSlots() : category == null ? counts.total() + initial.total()
                        : Math.toIntExact(counts.count(category) + initial.count(category));
                int start = Math.max(0, offset - total);
                // 导出时已隐藏的位置也占用 offset 和 limit。
                int length = (int) Math.min(size - start, (long) offset + limit - Math.max(total, offset));
                Items page = null;
                if (length > 0) {
                    page = store.orderedItems(b.id, start, length, finishedLast, category, b.discoveryComplete, size, export);
                    PacketGroups.append(result, b.id, page);
                }
                boolean referencedHere = page != null && (!page.items().isEmpty() || !page.undiscoveredWorks().isEmpty());
                if (!export && offPage == null && counts.active() > 0) {
                    var visibleActive = page == null ? Set.<ScheduledWorkKey>of() : page.items().stream()
                            .filter(i -> WorkCategory.ACTIVE.statuses.contains(i.status())).map(ScheduleRunQueue.Item::key)
                            .collect(java.util.stream.Collectors.toSet());
                    if (counts.active() > visibleActive.size()) {
                        var first = visibleActive.isEmpty() ? store.firstActive(b.id, true)
                                : store.orderedItems(b.id, 0, visibleActive.size() + 1, false, WorkCategory.ACTIVE,
                                        b.discoveryComplete, Math.toIntExact(counts.active())).items().stream()
                                        .filter(i -> !visibleActive.contains(i.key())).findFirst().orElse(null);
                        if (first != null) {
                            offPage = PacketGroups.item(b.id, first);
                            referencedHere = true;
                        }
                    }
                }
                if (referencedHere) referenced.add(view(b));
                total += size;
            }
        }
        return new PacketGroups.Works(Math.min(offset, total), total, result, offPage, referenced);
    }

    synchronized PacketGroups.Applied groupCredentials(UUID id, String credential, ProgramIdentity program) {
        var group = members(id, program);
        int applied = 0;
        for (var b : group) {
            if (b.state != State.SUSPENDED || !"batch.credentials-required".equals(b.code) || active(b)) continue;
            credentials(b.id, b.run, credential);
            applied++;
        }
        LOG.info("Manual packet group operation group={} action=CREDENTIALS applied={} skipped={}", id, applied, group.size() - applied);
        return new PacketGroups.Applied(applied, group.size() - applied);
    }

    synchronized PacketGroups.Applied groupAction(UUID group, PacketGroups.Action action, ProgramIdentity program) {
        var list = members(group, program);
        int applied = 0;
        if (action == PacketGroups.Action.DELETE) {
            if (list.stream().anyMatch(ManualBatchService::active)) {
                LOG.info("Manual packet group operation group={} action=DELETE applied=0 skipped={} reason=active", group, list.size());
                throw new IllegalStateException("batch.clear-active");
            }
            var ids = list.stream().map(b -> b.id).toList();
            closeAutoGroups(list.getFirst().programId, ids);
            forgetReplaced(new LinkedHashSet<>(ids));
            applied = list.size();
        } else if (action == PacketGroups.Action.RETRY) {
            var failed = list.stream().filter(ManualBatchService::retryable).toList();
            retryFailed(program, failed);
            applied = failed.size();
        } else {
            for (var b : list) {
                switch (action) {
                    case PAUSE -> {
                        if (b.state != State.RUNNING && b.state != State.QUEUED && b.state != State.RETRY_LATER) continue;
                        stop(b, true, false);
                    }
                    case CANCEL -> {
                        if (!open(b.state) || b.state == State.CANCELLING) continue;
                        stop(b, false, false);
                    }
                    case RESUME -> {
                        if (!view(b).canResume() || active(b)) continue;
                        queueReplay(b, program, prepareReplay(b, false, program));
                    }
                    default -> throw new AssertionError(action);
                }
                applied++;
            }
            if (action == PacketGroups.Action.RESUME) dispatch();
        }
        if (action == PacketGroups.Action.CANCEL) closeAutoGroups(list.getFirst().programId, List.of());
        LOG.info("Manual packet group operation group={} action={} applied={} skipped={}", group, action, applied, list.size() - applied);
        return new PacketGroups.Applied(applied, list.size() - applied);
    }

    /** 队列开始后会执行的下载包：排队中，或暂停收尾后回到队列。 */
    private static boolean waiting(Batch batch) {
        return batch.state == State.QUEUED || batch.state == State.PAUSING && batch.queuedAfterDrain;
    }

    private static Attention attention(List<Batch> visible) {
        long failedWorks = 0, pausedWorks = 0;
        int failedPackets = 0, pausedPackets = 0, blockedPackets = 0;
        for (Batch batch : visible) {
            if (batch.state == State.CANDIDATE || batch.state == State.CANCELLED) continue;
            if (retryable(batch)) { failedWorks += batch.counts().failed(); failedPackets++; }
            pausedWorks += batch.counts().paused() + batch.undiscovered().held();
            if (batch.state == State.PAUSED) pausedPackets++;
            if (batch.state == State.SUSPENDED || batch.state == State.RETRY_LATER) blockedPackets++;
        }
        return new Attention(failedWorks, failedPackets, pausedWorks, pausedPackets, blockedPackets);
    }

    public synchronized void settings(PacketStore.Settings changed) {
        load();
        store.settings(changed);
        settings = changed;
        admission.settings(changed);
        dispatch();
        progress.changed(null, null, null, "settings");
    }

    public synchronized void queuePaused(boolean value) {
        load();
        paused = value;
        pauseReason = PauseReason.USER;
        if (value) {
            for (Batch batch : packets.values()) {
                if (batch.state != State.RUNNING) continue;
                stop(batch, true, true);
            }
        } else dispatch();
        progress.changed(null, null, null, value ? "paused" : "started");
    }

    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter events(String cursor, ProgramIdentity program) {
        return progress.stream(cursor, program == null ? null : program.id());
    }

    public record UndiscoveredWork(ScheduledWorkKey key, @Schema(allowableValues = {"pending", "held", "cancelled"}) String status) {}
    public record Items(int offset, int total, List<ScheduleRunQueue.Item> items, List<ScheduledWorkKey> candidateWorks,
                        List<UndiscoveredWork> undiscoveredWorks,
                        @Schema(description = "Visible work keys in page order when the page contains both items and undiscovered works")
                        List<ScheduledWorkKey> workOrder,
                        @Schema(description = "The first active work in the packet when it is outside this page")
                        @top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable ScheduleRunQueue.Item offPageActiveWork) {
        public Items(int offset, int total, List<ScheduleRunQueue.Item> items) {
            this(offset, total, items, List.of(), List.of(), List.of(), null);
        }
    }
    public record Resolve(
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "1") int expectedRun,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String workType,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String workId,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String reasonCode,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, pattern = "[A-Z][A-Z0-9_]{0,63}") String userAction,
            boolean rememberForRun) {}

    public View credentials(UUID id, int expectedRun, String credential) {
        Batch batch;
        Batch candidate;
        long revision;
        long candidateRevision;
        synchronized (this) {
            batch = require(id);
            requireIdleForBinding(batch, expectedRun);
            var request = new Request(batch.request.name(), batch.request.sourceType(), batch.request.activationToken(),
                    store.definition(id), batch.request.proxy());
            candidate = new Batch(UUID.randomUUID(), batch.created, request, batch.originalProgram);
            candidate.libraryIds = AcquisitionCredentialsFilter.selectedIds();
            if (candidate.libraryIds.isEmpty()) candidate.secrets.addAll(credentialCandidates(credential));
            candidate.policyId = batch.policyId;
            candidate.owner = batch.owner;
            candidate.packageId = batch.packageId;
            candidate.schema = batch.schema;
            candidate.version = batch.version;
            candidate.restored = batch.restored;
            revision = batch.credentialRevision;
            candidateRevision = batch.candidateRevision;
            creating++;
        }
        try {
            candidate.checkForEcho(candidate.request);
            if (!candidate.secrets.isEmpty() && candidate.owner != null) {
                try {
                    candidate.program = candidate.originalProgram == null ? null : programKeys.backgroundIdentity(candidate.originalProgram);
                    requirePermission(candidate.program, "core", "batches.create");
                    if (candidate.program == null || candidate.program.permits("core", "credentials.use")) {
                        candidate.taskId = store.nextRunId();
                        prepareDefinition(candidate);
                        top.sywyar.pixivdownload.core.download.ManualPacketExecution.run(() -> matchLibrary(candidate));
                    }
                } catch (java.io.IOException | ScheduleSourcePublicationChangedException | ScheduleSourceUnavailableException
                         | ScheduledExecutionException unavailable) {
                    LOG.debug("Packet credential reference unavailable id={} type={}", id, unavailable.getClass().getSimpleName());
                }
            }
            synchronized (this) {
                if (require(id) != batch || revision != batch.credentialRevision || candidateRevision != batch.candidateRevision)
                    throw new IllegalStateException("batch.action-changed");
                requireIdleForBinding(batch, expectedRun);
                boolean needsCredentials = batch.memoryMissing || "batch.credentials-required".equals(batch.code)
                        || "batch.account-changed".equals(batch.code);
                boolean temporary = candidate.libraryIds.isEmpty() && !candidate.secrets.isEmpty();
                var binding = batch.header().withCredentials(candidate.libraryIds, temporary, needsCredentials);
                Runnable change = () -> {
                    store.save(binding);
                    batch.clearCredentials();
                    batch.libraryIds = binding.libraryIds();
                    batch.secrets.addAll(candidate.secrets);
                    candidate.secrets.clear();
                    batch.memoryMissing = false;
                    batch.privateCredential = binding.privateCredential();
                    batch.policyId = binding.policyId();
                    batch.policyOwner = binding.policyOwner();
                    batch.state = binding.state();
                    batch.code = binding.code();
                    batch.credentialRevision++;
                    batch.candidateRevision = binding.candidateRevision();
                    batch.changed(null, batch.state.name());
                };
                if (batch.policyId != null && !needsCredentials) {
                    ScheduleCredentialService.withMutableBinding(capabilities, batch.policyId, batch.policyOwner,
                            batch.request.sourceType(), candidate.request.definitionJson(), change);
                } else change.run();
                LOG.info("Manual batch credentials replaced id={} run={}", id, batch.run);
                return view(batch);
            }
        } finally {
            candidate.clearCredentials();
            synchronized (this) { creating--; notifyAll(); }
        }
    }

    private void requireIdleForBinding(Batch batch, int expectedRun) {
        if (!running || active(batch) || expectedRun != batch.run || batch.state == State.COMPLETED)
            throw new IllegalStateException("batch.not-idle");
        if (batch.state == State.CANCELLED) throw new IllegalStateException("batch.cancelled");
    }

    private static List<char[]> credentialCandidates(String credential) {
        List<String> candidates = credential == null ? List.of() : AcquisitionCredentials.candidates(credential);
        return candidates.isEmpty() ? List.of() : new AcquisitionCredentials(candidates).copySecrets();
    }

    public synchronized View resolve(UUID id, Resolve request) {
        Batch batch = require(id);
        if (active(batch) || request.expectedRun() != batch.run) throw new IllegalStateException("batch.not-idle");
        if (batch.state == State.CANCELLED) throw new IllegalStateException("batch.cancelled");
        var key = new ScheduledWorkKey(request.workType(), request.workId());
        synchronized (batch) {
            batch.hydrate();
            try {
                var row = batch.pending.get(key);
                if (row == null || !Objects.equals(request.reasonCode(), row.reasonCode())
                        || !json.readTree(row.reasonDetailJson()).path("requiresUserAction").asBoolean(false))
                    throw new IllegalStateException("batch.action-changed");
                if (!row.acceptsUserAction(request.userAction())) throw new InputFieldException("/userAction", "invalid_value");
                store.resolve(id, batch.ledger.item(key), new ScheduledPendingWork(row.taskId(), row.workType(), row.workId(), row.payloadSchema(),
                        row.payloadVersion(), row.payloadJson(), row.relationsJson(), row.presentationJson(), row.reasonCode(),
                        json.writeValueAsString(Map.of("requiresUserAction", false, "userAction", request.userAction(), "rememberForRun", request.rememberForRun())),
                        row.attempts(), row.firstSeenTime(), row.lastAttemptTime()));
                batch.changed(key, batch.ledger.item(key).status());
            } finally { batch.releaseLedger(); }
        }
        return view(batch);
    }

    public View create(Request request, String credential) {
        return create(request, credential, null);
    }

    @Override
    public UUID submit(String sourceOwner, String sourceType, String name, String definitionJson,
                                    String credential, ProgramIdentity program) {
        requirePermission(program, "core", "batches.create");
        try (var planning = capabilities.prepareSource(sourceType).orElseThrow(
                () -> new NoSuchElementException("batch.not-found"))) {
            if (!planning.owner().featurePluginId().equals(sourceOwner)) throw new NoSuchElementException("batch.not-found");
            var command = new Request(name, sourceType, planning.activationToken(), definitionJson, null);
            return create(command, credential, program).id();
        } catch (NoSuchElementException missing) {
            throw new top.sywyar.pixivdownload.i18n.LocalizedException(org.springframework.http.HttpStatus.NOT_FOUND,
                    "batch.not-found", "Batch source not found");
        } catch (IllegalStateException busy) {
            if (!"batch.capacity-exceeded".equals(busy.getMessage()) && !"batch.stopping".equals(busy.getMessage())
                    && !"batch.work-in-candidate".equals(busy.getMessage())) throw busy;
            throw new top.sywyar.pixivdownload.i18n.LocalizedException(org.springframework.http.HttpStatus.CONFLICT,
                    busy.getMessage(), "Batch unavailable");
        }
    }

    public record EnqueuePolicy(boolean whenIdle, boolean whileDownloading, UUID submissionId, String replaceCandidateSnapshot,
                                boolean explicitAnonymous) {
        public EnqueuePolicy(boolean whenIdle, boolean whileDownloading, UUID submissionId, String replaceCandidateSnapshot) {
            this(whenIdle, whileDownloading, submissionId, replaceCandidateSnapshot, false);
        }

        public EnqueuePolicy(boolean whenIdle, boolean whileDownloading, UUID submissionId) {
            this(whenIdle, whileDownloading, submissionId, null, false);
        }
    }
    public record Receipt(View packet, int added) {}

    public View create(Request request, String credential, ProgramIdentity program) {
        return enqueue(request, credential, program, null).packet();
    }

    public Receipt enqueue(Request request, String credential, ProgramIdentity program, EnqueuePolicy policy) {
        database.requireAvailable();
        boolean replace = policy != null && policy.replaceCandidateSnapshot() != null;
        if (replace) {
            requirePermission(program, "core", "batches.delete");
            if (policy.submissionId() == null) throw new top.sywyar.pixivdownload.core.web.HttpParameterException("query", "/submissionId", "required");
            if (!policy.replaceCandidateSnapshot().matches("[0-9a-f]{64}"))
                throw new top.sywyar.pixivdownload.core.web.HttpParameterException("query", "/replaceCandidateSnapshot", "invalid_value");
        }
        if (request == null) throw new IllegalArgumentException();
        if (request.name() == null || request.name().isBlank() || request.name().length() > 200
                || request.name().chars().anyMatch(Character::isISOControl))
            throw new InputFieldException("/name", "invalid_value");
        if (request.sourceType() == null || !request.sourceType().matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}"))
            throw new InputFieldException("/sourceType", "invalid_value");
        if (request.activationToken() == null || request.activationToken().isBlank() || request.activationToken().length() > 128)
            throw new InputFieldException("/activationToken", "invalid_value");
        if (request.definitionJson() == null) throw new InputFieldException("/definition", "required");
        if (request.definitionJson().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > ScheduledTaskDefinition.MAX_DEFINITION_BYTES)
            throw new InputFieldException("/definition", "too_large");
        if (request.proxy() != null && (request.proxy().length() > 512
                || !request.proxy().isBlank() && top.sywyar.pixivdownload.config.OutboundProxyOverride.parse(request.proxy()) == null))
            throw new InputFieldException("/proxy", "invalid_value");
        synchronized (this) {
            if (!running) throw new IllegalStateException("batch.stopping");
            load();
            var retention = downloadConfig.getPacketRetention();
            if (creating >= retention.capacity()) throw new CapacityExceeded(retention);
            creating++;
        }
        Batch batch = null;
        try {
            requireSource(request.sourceType(), program);
            try { new ScheduleTaskDefinitionValidator(json).validateDefinitionJson(request.definitionJson()); }
            catch (IllegalArgumentException invalid) { throw new InputFieldException("/definition", "invalid_value"); }
            var ids = AcquisitionCredentialsFilter.selectedIds();
            batch = new Batch(UUID.randomUUID(), System.currentTimeMillis(), request, program);
            batch.taskId = store.nextRunId();
            batch.libraryIds = ids;
            if (ids.isEmpty()) batch.secrets.addAll(credentialCandidates(credential));
            batch.checkForEcho(request);
            if (top.sywyar.pixivdownload.plugin.api.schedule.security.ScheduledCredentialText.containsCredentialMaterial(request.name())
                    || top.sywyar.pixivdownload.plugin.api.schedule.security.ScheduledCredentialText.containsCredentialMaterial(request.activationToken()))
                throw new InputFieldException("/name", "invalid_value");
            PacketStore.Submission submission = submission(request, credential, program, policy, ids);
            if (submission != null) {
                synchronized (this) {
                    if (!running) throw new IllegalStateException("batch.stopping");
                    var receipt = store.receipt(submission);
                    if (receipt != null) return new Receipt(view(require(receipt.packet())), receipt.added());
                }
            }
            try {
                prepareDefinition(batch);
                batch.checkText(json.writeValueAsString(batch.definition.presentation()));
                batch.checkForEcho(new Request(request.name(), request.sourceType(), request.activationToken(),
                        batch.definition.definitionJson(), request.proxy()));
                Batch prepared = batch;
                top.sywyar.pixivdownload.core.download.ManualPacketExecution.run(() -> matchLibrary(prepared));
            } catch (ScheduleSourceUnavailableException | ScheduleSourcePublicationChangedException | ScheduledExecutionException deferred) {
                if (replace) throw new IllegalStateException("batch.action-changed", deferred);
                // Execution-time capability failures keep their existing asynchronous batch outcome.
            }
            synchronized (this) {
                if (!running) throw new IllegalStateException("batch.stopping");
                if (submission != null) {
                    var receipt = store.receipt(submission);
                    if (receipt != null) return new Receipt(view(require(receipt.packet())), receipt.added());
                }
                Set<UUID> replaced = Set.of();
                if (replace) {
                    var previous = candidates(program);
                    if (!policy.replaceCandidateSnapshot().equals(candidateSnapshot(previous)))
                        throw new IllegalStateException("batch.action-changed");
                    replaced = previous.stream().map(b -> b.id).collect(java.util.stream.Collectors.toSet());
                }
                String definition = batch.owner == null ? request.definitionJson() : batch.definition.definitionJson();
                var selection = batch.layout == null ? null : new PacketSelection(json, batch.layout, definition);
                var allowedTypes = batch.allowedTypes;
                if (selection != null && selection.items.keySet().stream().map(ScheduledWorkKey::workType)
                        .anyMatch(type -> !allowedTypes.contains(type))) throw new InputFieldException("/definition", "invalid_value");
                batch.selectionGroup = selection == null ? PacketSelection.hash(json.readTree(definition)) : selection.group;
                batch.privateCredential = batch.libraryIds.isEmpty() && !batch.secrets.isEmpty();
                boolean auto = policy != null && (packets.values().stream().anyMatch(b -> active(b) && (program == null || program.id().equals(b.programId)))
                        ? policy.whileDownloading() : policy.whenIdle());
                if (auto && paused) requirePermission(program, "core", "batches.queue");
                if (selection == null && policy != null) {
                    for (Batch other : packets.values()) {
                        if (!replaced.contains(other.id) && open(other.state) && other.state != State.FAILED
                                && other.request.name().equals(request.name()) && compatibleForAdmission(other, batch))
                            return duplicateReceipt(submission, other, replaced);
                    }
                }
                if (selection != null) {
                    Batch existing = excludeDuplicates(batch, selection, policy == null, replaced);
                    if (selection.items.isEmpty() && existing != null) {
                        return duplicateReceipt(submission, existing, replaced);
                    }
                    if (policy != null && !auto && !replace) {
                        for (Batch draft : packets.values()) {
                            if (draft.state != State.CANDIDATE || !compatibleForAdmission(draft, batch)) continue;
                            var merged = new PacketSelection(json, draft.layout, store.definition(draft.id));
                            if (!Collections.disjoint(merged.items.keySet(), selection.items.keySet())) continue;
                            merged.items.putAll(selection.items);
                            String combined = merged.definition();
                            try {
                                validateSize(combined, merged.items.size());
                                validateCombined(batch, combined);
                            } catch (InputFieldException invalid) {
                                if ("too_large".equals(invalid.reason()) || "maxItems".equals(invalid.reason())) continue;
                                throw invalid;
                            }
                            int previous = draft.selectionCount;
                            draft.candidateRevision++;
                            draft.selectionCount = merged.items.size();
                            try { store.append(draft.header(), combined, selection, submission); }
                            catch (RuntimeException failure) { draft.selectionCount = previous; draft.candidateRevision--; throw failure; }
                            LOG.info("Candidate updated packetId={} revision={} added={} total={}", draft.id, draft.candidateRevision, selection.items.size(), draft.selectionCount);
                            draft.changed(null, "candidate");
                            return new Receipt(view(draft), selection.items.size());
                        }
                    }
                    definition = selection.definition();
                    validateCombined(batch, definition);
                }
                var retention = downloadConfig.getPacketRetention();
                var reclaimed = reclaimForAdmission(batch.programId, replaced.size(), retention);
                if (!reclaimed.isEmpty()) {
                    replaced = new HashSet<>(replaced);
                    replaced.addAll(reclaimed);
                }
                batch.selectionCount = selection == null ? 0 : selection.items.size();
                batch.candidateRevision = 1;
                validateSize(definition, batch.selectionCount);
                batch.state = policy == null || auto ? State.QUEUED : State.CANDIDATE;
                if (batch.state == State.QUEUED) batch.submissionGroup = batch.id;
                batch.autoSubmitted = auto && selection != null;
                if (batch.autoSubmitted) {
                    var current = currentAutoGroups.get(batch.programId);
                    if (current != null && current.sourceType().equals(batch.request.sourceType())
                            && current.selection().equals(batch.selectionGroup) && busy(batch.programId))
                        batch.submissionGroup = current.id();
                }
                batch.position = store.create(batch.header(), definition,
                        batch.owner == null ? ScheduledTaskPresentation.empty() : batch.definition.presentation(), selection, submission, replaced);
                forgetReplaced(replaced);
                if (replaced.size() > reclaimed.size()) LOG.info("Replaced candidate packets count={}", replaced.size() - reclaimed.size());
                packets.put(batch.id, batch);
                rememberAutoGroup(batch);
                if (!reclaimed.isEmpty()) LOG.info("Reclaimed completed packets count={} capacity={}", reclaimed.size(), retention.capacity());
                LOG.info("Manual packet admitted packetId={} submissionGroup={} state={} explicitWorks={}", batch.id, batch.submissionGroup, batch.state, batch.selectionCount);
                batch.changed(null, batch.state.name());
                batch.releaseDefinition();
                if (auto) paused = false;
                dispatch();
                return new Receipt(view(batch), selection == null ? 1 : selection.items.size());
            }
        } finally {
            synchronized (this) {
                if (batch != null && !packets.containsKey(batch.id)) batch.clearCredentials();
                creating--;
                notifyAll();
            }
        }
    }

    private void rememberAutoGroup(Batch batch) {
        if (batch.autoSubmitted && !batch.autoGroupClosed) currentAutoGroups.put(batch.programId,
                new AutoGroup(batch.submissionGroup, batch.request.sourceType(), batch.selectionGroup));
    }

    private void closeAutoGroups(UUID owner, List<UUID> deleted) {
        var removing = Set.copyOf(deleted);
        var open = packets.values().stream().filter(b -> b.autoSubmitted && !b.autoGroupClosed
                && Objects.equals(owner, b.programId) && !removing.contains(b.id)).toList();
        open.forEach(b -> b.autoGroupClosed = true);
        try { store.closeGroups(deleted, open.stream().map(Batch::header).toList()); }
        catch (RuntimeException failure) { open.forEach(b -> b.autoGroupClosed = false); throw failure; }
        currentAutoGroups.remove(owner);
    }

    private boolean busy(UUID programId) {
        return packets.values().stream().anyMatch(b -> Objects.equals(programId, b.programId) && switch (b.state) {
            case RUNNING, PAUSING, CANCELLING, QUEUED, RETRY_LATER -> true;
            default -> false;
        });
    }

    static final class CapacityExceeded extends IllegalStateException {
        final DownloadConfig.PacketRetention settings;
        CapacityExceeded(DownloadConfig.PacketRetention settings) {
            super("batch.capacity-exceeded");
            this.settings = settings;
        }
    }

    private Set<UUID> reclaimForAdmission(UUID owner, int replacing, DownloadConfig.PacketRetention settings) {
        int needed = packets.size() - replacing - settings.capacity() + 1;
        if (needed <= 0) return Set.of();
        if (!settings.autoReclaim()) throw new CapacityExceeded(settings);
        var reclaimed = new LinkedHashSet<UUID>();
        int protectedCount = 0;
        var completed = packets.values().stream().filter(b -> b.state == State.COMPLETED && b.discoveryComplete
                && !active(b) && Objects.equals(owner, b.programId))
                .sorted(Comparator.comparing((Batch b) -> b.finishedTime, Comparator.nullsFirst(Comparator.naturalOrder()))
                        .thenComparingLong(b -> b.position)).toList();
        for (Batch b : completed) {
            var v = view(b);
            if (v.total() != v.completed() + v.skipped()) continue;
            if (protectsSuccess(b)) { protectedCount++; continue; }
            reclaimed.add(b.id);
            if (reclaimed.size() == needed) break;
        }
        LOG.info("Checked packet reclamation eligible={} protected={} required={} capacity={}",
                reclaimed.size(), protectedCount, needed, settings.capacity());
        if (reclaimed.size() < needed) throw new CapacityExceeded(settings);
        return reclaimed;
    }

    private boolean protectsSuccess(Batch source) {
        var possible = packets.values().stream().filter(b -> open(b.state) && compatible(b, source)).map(b -> b.id).toList();
        if (possible.isEmpty()) return false;
        for (int offset = 0; ; offset += 100) {
            var times = store.successTimes(source.id, offset, 100);
            if (store.membership(times.keySet(), possible, row -> packets.get(row.packet()).created <= times.get(row.key())))
                return true;
            if (times.size() < 100) return false;
        }
    }

    private PacketStore.Submission submission(Request request, String credential, ProgramIdentity program,
                                              EnqueuePolicy policy, List<String> suppliedIds) {
        if (policy == null || policy.submissionId() == null) return null;
        var fingerprint = json.createArrayNode().add(request.name()).add(request.sourceType()).add(request.proxy())
                .add(policy.whenIdle()).add(policy.whileDownloading()).add(policy.replaceCandidateSnapshot());
        fingerprint.add(json.readTree(request.definitionJson()));
        fingerprint.add(policy.explicitAnonymous());
        boolean usesDefault = AcquisitionCredentialsFilter.usesDefault();
        var explicitIds = usesDefault ? List.<String>of() : suppliedIds;
        fingerprint.add(json.valueToTree(explicitIds));
        if (explicitIds.isEmpty()) fingerprint.add(usesDefault ? null : credential);
        return new PacketStore.Submission(policy.submissionId(), program == null ? "" : program.id().toString(),
                PacketSelection.hash(fingerprint));
    }

    private static void validateSize(String definition, int count) {
        if (count > BatchWorkLedger.MAX_ITEMS || definition.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                > ScheduledTaskDefinition.MAX_DEFINITION_BYTES) throw new InputFieldException("/definition", "too_large");
    }

    private void validateCombined(Batch batch, String combined) {
        var probe = new Batch(batch.id, batch.created, new Request(batch.request.name(), batch.request.sourceType(),
                batch.request.activationToken(), combined, batch.request.proxy()), batch.program);
        probe.taskId = batch.taskId == 0 ? store.nextRunId() : batch.taskId;
        if (batch.restored) {
            probe.restored = true;
            probe.owner = batch.owner;
            probe.packageId = batch.packageId;
            probe.schema = batch.schema;
            probe.version = batch.version;
        }
        try { prepareDefinition(probe); }
        catch (ScheduleSourceUnavailableException | ScheduleSourcePublicationChangedException | ScheduledExecutionException unavailable) {
            throw new IllegalStateException("batch.action-changed", unavailable);
        }
    }

    private static boolean compatibleForAdmission(Batch a, Batch b) {
        return Objects.equals(a.request.activationToken(), b.request.activationToken()) && compatible(a, b);
    }

    private static boolean compatible(Batch a, Batch b) {
        return Objects.equals(a.programId, b.programId) && Objects.equals(a.originalProgram, b.originalProgram)
                && a.libraryIds.equals(b.libraryIds) && !a.memoryMissing && !b.memoryMissing
                && a.privateCredential == b.privateCredential && (!a.privateCredential
                || !a.secrets.isEmpty() && a.secrets.size() == b.secrets.size()
                && java.util.stream.IntStream.range(0, a.secrets.size()).allMatch(i -> Arrays.equals(a.secrets.get(i), b.secrets.get(i))))
                && Objects.equals(a.request.proxy(), b.request.proxy()) && Objects.equals(a.owner, b.owner)
                && Objects.equals(a.packageId, b.packageId) && Objects.equals(a.schema, b.schema) && a.version == b.version
                && Objects.equals(a.request.sourceType(), b.request.sourceType()) && Objects.equals(a.selectionGroup, b.selectionGroup);
    }

    private synchronized boolean discoverWork(long taskId, ScheduledWorkKey key, Runnable record) {
        var batch = packets.values().stream().filter(b -> b.taskId == taskId).findFirst().orElseThrow();
        if (batch.selectedOnly && !batch.selected.contains(key)) return false;
        if (batch.layout == null && batch.ledger.item(key) == null && packets.size() > 1) {
            for (var match : membership(List.of(key), batch.program)) {
                if (!match.packet().equals(batch.id) && Objects.equals(packets.get(match.packet()).programId, batch.programId)) {
                    LOG.debug("Skipped duplicate discovered work packetId={} existingPacketId={} workType={}",
                            batch.id, match.packet(), key.workType());
                    return false;
                }
            }
        }
        record.run();
        batch.undiscoveredCounts = null;
        return true;
    }

    private Receipt duplicateReceipt(PacketStore.Submission submission, Batch existing, Set<UUID> replaced) {
        store.duplicateReceipt(submission, existing.id, replaced);
        forgetReplaced(replaced);
        if (!replaced.isEmpty()) LOG.info("Replaced candidate packets count={}", replaced.size());
        return new Receipt(view(existing), 0);
    }

    private void forgetEmptyOwner(UUID owner) {
        if (currentAutoGroups.containsKey(owner) && packets.values().stream().noneMatch(b -> Objects.equals(owner, b.programId)))
            currentAutoGroups.remove(owner);
    }

    private void forgetReplaced(Set<UUID> replaced) {
        if (replaced.isEmpty()) return;
        UUID owner = packets.get(replaced.iterator().next()).programId;
        for (var id : replaced) {
            var old = packets.remove(id);
            old.clearCredentials();
            old.changed(null, "deleted");
        }
        forgetEmptyOwner(owner);
    }

    private Batch excludeDuplicates(Batch incoming, PacketSelection selection, boolean directSubmission, Set<UUID> replaced) {
        Batch existing = null;
        var keys = List.copyOf(selection.items.keySet());
        for (int offset = 0; offset < keys.size(); offset += 100) {
            for (var match : membership(keys.subList(offset, Math.min(offset + 100, keys.size())), incoming.program)) {
                var other = packets.get(match.packet());
                if (replaced.contains(other.id) || !Objects.equals(incoming.programId, other.programId)) continue;
                // 直接提交一个作品不能顺带启动同一候选包里的其他作品。
                if (directSubmission && match.candidate()) throw new IllegalStateException("batch.work-in-candidate");
                selection.items.remove(match.key());
                existing = other;
            }
        }
        return existing;
    }

    /** 有失败作品且可以重试的下载包；包内重试与队列“全部重试”共用此口径。 */
    private static boolean retryable(Batch batch) {
        return batch.state != State.CANDIDATE && batch.state != State.CANCELLED && !active(batch) && batch.counts().failed() > 0;
    }

    private static boolean open(State state) {
        return state != State.COMPLETED && state != State.CANCELLED;
    }
    private static boolean inQueue(String status) {
        return Set.of("running", "pending", "held", "paused", "pausing").contains(status);
    }

    public record Match(ScheduledWorkKey key, UUID packet, boolean candidate) {}
    public synchronized List<Match> membership(List<ScheduledWorkKey> requested, ProgramIdentity program) {
        load();
        if (requested == null || requested.size() > 200 || requested.stream().anyMatch(Objects::isNull)) throw new InputFieldException("/keys", "invalid_value");
        var entries = new LinkedHashSet<Match>();
        var openPackets = packets.values().stream().filter(b -> open(b.state) && (program == null || program.id().equals(b.programId)))
                .map(b -> b.id).toList();
        store.membership(new LinkedHashSet<>(requested), openPackets, row -> {
            var batch = packets.get(row.packet());
            var match = new Match(row.key(), row.packet(), batch.state == State.CANDIDATE);
            boolean included = row.signature() == null
                    ? inQueue(row.status()) || "failed".equals(row.status()) && !batch.selectedOnly
                        && (batch.state == State.QUEUED || batch.state == State.RUNNING)
                    : batch.state != State.FAILED && !batch.discoveryComplete
                        && (!batch.limitUndiscoveredClaims || batch.selectedForDiscovery.contains(row.key()))
                        && (row.status() == null || inQueue(row.status()));
            if (included) entries.add(match);
            else entries.remove(match);
            return false;
        });
        return List.copyOf(entries);
    }

    public record CandidateStamp(UUID id, long revision) {}

    public synchronized void submitCandidates(ProgramIdentity program, List<CandidateStamp> expected) {
        load();
        var drafts = packets.values().stream().filter(b -> b.state == State.CANDIDATE && Objects.equals(b.programId,
                program == null ? null : program.id())).toList();
        if (expected != null) {
            if (expected.size() > PacketStore.MAX_PACKETS) throw new InputFieldException("/candidates", "too_large");
            var stamps = new HashMap<UUID, Long>();
            for (var stamp : expected) {
                if (stamp == null || stamp.id() == null || stamp.revision() < 0 || stamps.putIfAbsent(stamp.id(), stamp.revision()) != null)
                    throw new InputFieldException("/candidates", "invalid_value");
                authorize(stamp.id(), program);
            }
            drafts = drafts.stream().filter(b -> stamps.containsKey(b.id)).toList();
            if (drafts.size() != stamps.size() || drafts.stream().anyMatch(b -> stamps.get(b.id) != b.candidateRevision))
                throw new IllegalStateException("batch.action-changed");
        }
        for (var b : drafts) {
            requireSource(b.request.sourceType(), program);
            if (b.memoryMissing) throw new IllegalStateException("batch.credentials-required");
        }
        UUID group = drafts.size() == 1 ? drafts.getFirst().id : UUID.randomUUID();
        drafts.forEach(b -> { b.state = State.QUEUED; b.submissionGroup = group; });
        try { store.saveAll(drafts.stream().map(Batch::header).toList()); }
        catch (RuntimeException failure) { drafts.forEach(b -> { b.state = State.CANDIDATE; b.submissionGroup = null; }); throw failure; }
        LOG.info("Manual download candidates submitted submissionGroup={} count={}", drafts.isEmpty() ? null : group, drafts.size());
        queuePaused(false);
    }

    public synchronized void retryFailed(ProgramIdentity program) {
        load();
        var failed = packets.values().stream().filter(b -> retryable(b) && (program == null || program.id().equals(b.programId))).toList();
        retryFailed(program, failed);
    }

    private void retryFailed(ProgramIdentity program, List<Batch> failed) {
        if (failed.isEmpty()) return;
        record QueuedReplay(Batch batch, PacketStore.Header header, int workCount) {}
        var queued = new ArrayList<QueuedReplay>(failed.size());
        // 后续包的查重能看到同一事务里已入选的行，冲突时整轮回滚。
        store.inTransaction(() -> {
            for (var batch : failed) {
                var replay = prepareReplay(batch, true, program);
                store.queueReplay(replay);
                queued.add(new QueuedReplay(batch, replay.header(), replay.works().size()));
            }
        });
        for (var replay : queued) {
            var batch = replay.batch();
            batch.storedCounts = batch.storedCounts.retriesQueued(replay.workCount());
            publishReplay(batch, program, replay.header());
        }
        LOG.info("Manual queue retry requested failedPackets={}", failed.size());
        dispatch();
    }

    public synchronized int clearCandidates(ProgramIdentity program) {
        UUID owner = program == null ? null : program.id();
        return clearPackets(program, "Candidate", b -> b.state == State.CANDIDATE && Objects.equals(b.programId, owner));
    }

    public synchronized int clearSubmitted(ProgramIdentity program) {
        int count = clearPackets(program, "Submitted packet", b -> b.state != State.CANDIDATE && (program == null || program.id().equals(b.programId)));
        if (program == null) currentAutoGroups.clear();
        else currentAutoGroups.remove(program.id());
        return count;
    }

    private int clearPackets(ProgramIdentity program, String kind, java.util.function.Predicate<Batch> matches) {
        String scope = program == null ? "administrator" : "program";
        try {
            load();
            var selected = packets.values().stream().filter(matches).toList();
            if (selected.stream().noneMatch(ManualBatchService::active)) {
                if (!selected.isEmpty()) store.deleteAll(selected.stream().map(b -> b.id).toList());
                for (var batch : selected) {
                    packets.remove(batch.id);
                    batch.clearCredentials();
                    batch.changed(null, "deleted");
                }
                LOG.info("{} clear finished scope={} cleared={}", kind, scope, selected.size());
                return selected.size();
            }
        } catch (RuntimeException failure) {
            LOG.error("{} clear failed scope={} errorType={}", kind, scope, failure.getClass().getSimpleName());
            throw failure;
        }
        LOG.warn("{} clear rejected scope={} reason=active", kind, scope);
        throw new IllegalStateException("batch.clear-active");
    }

    private final Set<ScheduledWorkKey> executingWorks = new HashSet<>();

    private ScheduledWorkResult executeWork(long taskId, ScheduledWork work, long publication, Map<String,String> actions,
            ScheduledCancellation cancellation, ScheduleWorkAdmission.Attempt attempt) throws ScheduledExecutionException {
        Batch batch;
        synchronized (this) {
            batch = packets.values().stream().filter(b -> b.taskId == taskId).findFirst().orElseThrow(ScheduledExecutionException::cancelled);
            while (executingWorks.contains(work.key())) {
                cancellation.throwIfCancellationRequested();
                try { wait(100); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); throw ScheduledExecutionException.cancelled();
                }
            }
            executingWorks.add(work.key());
        }
        try {
            String signature = null;
            if (batch.selectionGroup != null && !batch.privateCredential) {
                var seed = json.createArrayNode().add(work.payloadSchema()).add(work.payloadVersion()).add(publication);
                seed.add(json.readTree(work.payloadJson()));
                seed.add(json.valueToTree(actions));
                seed.add(json.valueToTree(batch.libraryIds));
                seed.add(batch.fixedAccount);
                seed.add(json.valueToTree(work.relations()));
                seed.add(store.selectionSignature(batch.id, work.key()));
                signature = PacketSelection.hash(seed);
                synchronized (this) {
                    for (var hit : store.successes(work.key(), batch.created)) {
                        var other = packets.get(hit.packet());
                        if (other != null && other != batch && compatible(other, batch) && signature.equals(hit.signature())) {
                            var previous = store.successResult(other.id, work.key());
                            if (previous == null) continue;
                            cancellation.throwIfCancellationRequested();
                            if (previous.attributes().isEmpty()) return ScheduledWorkResult.alreadyCompleted();
                            return new ScheduledWorkResult(ScheduledWorkResult.Outcome.ALREADY_COMPLETED,
                                    previous.resultCode(), previous.attributes());
                        }
                    }
                }
            }
            cancellation.throwIfCancellationRequested();
            var result = attempt.run();
            if (signature != null && result != null && (result.outcome() == ScheduledWorkResult.Outcome.COMPLETED
                    || result.outcome() == ScheduledWorkResult.Outcome.ALREADY_COMPLETED))
                store.succeeded(batch.id, work.key(), signature, result);
            return result;
        } finally {
            synchronized (this) { executingWorks.remove(work.key()); notifyAll(); }
        }
    }

    private void matchLibrary(Batch batch) {
        if (batch.secrets.size() != 1 || batch.program != null && !batch.program.permits("core", "credentials.use")) return;
        try {
            var choices = library.enabledSelections();
            if (choices.isEmpty()) return;
            batch.hydrate();
            try (var submitted = batch.engine.prepareCredentialBinding(batch.task(null, null, null, null), batch.request.activationToken())) {
                String account = verifiedAccount(submitted.probe(new String(batch.secrets.getFirst())));
                if (account == null) return;
                // Task-local fallback keys cannot compare equal across the two distinct identities.
                long comparisonId = store.nextRunId();
                try (var reference = batch.engine.prepareCredentialBinding(batch.task(comparisonId, null, null, null, null),
                        batch.request.activationToken())) {
                    var results = reference.probeCandidates(choices.stream().map(choice -> choice.credentials().primary()).toList());
                    for (int i = 0; i < results.size(); i++) {
                        if (!account.equals(verifiedAccount(results.get(i)))) continue;
                        batch.libraryIds = List.of(choices.get(i).id());
                        batch.clearCredentials();
                        return;
                    }
                }
            }
        } catch (java.io.IOException | ScheduleDefinitionException | ScheduleExecutorUnavailableException
                 | ScheduleSourcePublicationChangedException | ScheduleSourceUnavailableException | ScheduledExecutionException unavailable) {
            LOG.debug("Packet credential comparison unavailable id={} type={}", batch.id, unavailable.getClass().getSimpleName());
        } finally {
            batch.releaseLedger();
        }
    }

    private static String verifiedAccount(top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialBindResult result) {
        return result.probeResult().status() == ScheduledCredentialProbeResult.Status.VALID
                && result.postBindResult().decision().action() == ScheduledGuardDecision.Action.CONTINUE
                ? result.probeResult().accountKey() : null;
    }

    private void requireSource(String sourceType, ProgramIdentity program) {
        if (program == null) return;
        try (var planning = capabilities.prepareSource(sourceType).orElseThrow(
                () -> new NoSuchElementException("batch.not-found"))) {
            requirePermission(program, planning.owner().featurePluginId(), "batches.execute");
        }
    }

    private static void requirePermission(ProgramIdentity program, String owner, String permission) {
        if (program != null && !program.permits(owner, permission))
            throw new ProgramAccess.MissingPermission(owner, permission);
    }

    public synchronized void authorize(UUID id, ProgramIdentity program) {
        if (program != null && !program.id().equals(require(id).programId))
            throw new NoSuchElementException("batch.not-found");
    }

    public synchronized View current(ProgramIdentity program) {
        load();
        return packets.reversed().values().stream().filter(batch -> program == null || program.id().equals(batch.programId))
                .findFirst().map(ManualBatchService::view).orElse(null);
    }

    public synchronized View current() { return current(null); }
    public synchronized View get(UUID id) { return view(require(id)); }
    public synchronized Items items(UUID id, int offset, int limit) {
        return items(id, offset, limit, false);
    }
    public synchronized Items items(UUID id, int offset, int limit, boolean finishedLast) {
        return items(id, offset, limit, finishedLast, null);
    }
    /** category 为 null 时返回全部作品；否则只返回该计数类别的作品，未发现的已选作品排在已发现作品之后。 */
    public synchronized Items items(UUID id, int offset, int limit, boolean finishedLast, WorkCategory category) {
        return items(id, offset, limit, finishedLast, category, false);
    }

    public synchronized Items items(UUID id, int offset, int limit, boolean finishedLast, WorkCategory category, boolean exportOrder) {
        InvalidPage.check(offset, limit, 200, null);
        var batch = require(id);
        boolean export = exportOrder && !finishedLast && category == null;
        if (batch.state == State.CANDIDATE && batch.layout != null) {
            if (category != null && category != WorkCategory.PENDING)
                return new Items(0, 0, List.of());
            var keys = store.undiscoveredWorks(id, offset, limit).stream().map(UndiscoveredWork::key).toList();
            return new Items(Math.min(offset, batch.selectionCount), batch.selectionCount, List.of(), keys, List.of(), List.of(), null);
        }
        // Workers publish status changes under the run lock. The page boundary and its rows need the same view.
        synchronized (batch.ledger == null ? this : batch.ledger.get(batch.taskId)) {
            if (export)
                return store.orderedItems(id, offset, limit, false, null, batch.discoveryComplete, null);
            return itemPage(batch, offset, limit, finishedLast, category);
        }
    }

    private Items itemPage(Batch batch, int offset, int limit, boolean finishedLast, WorkCategory category) {
        UUID id = batch.id;
        var counts = batch.counts();
        var selections = batch.undiscovered();
        int discovered = category == null ? counts.total() : Math.toIntExact(counts.count(category));
        int undiscovered = category == null ? selections.total() : Math.toIntExact(selections.count(category));
        int total = discovered + undiscovered;
        int start = Math.min(offset, total);
        boolean explicit = batch.layout != null;
        var page = explicit ? store.orderedItems(id, start, limit, finishedLast, category, batch.discoveryComplete, total)
                : new Items(start, total, start < total ? store.items(id, start, limit, finishedLast, category) : List.of());
        if (counts.active() == 0 || start == 0 && page.items().stream().anyMatch(item -> WorkCategory.ACTIVE.statuses.contains(item.status())))
            return page;
        var first = store.firstActive(id, explicit);
        if (first == null || page.items().stream().anyMatch(item -> item.key().equals(first.key()))) return page;
        return new Items(start, total, page.items(), page.candidateWorks(), page.undiscoveredWorks(), page.workOrder(), first);
    }

    public synchronized boolean cancelWork(UUID id, ScheduledWorkKey key) {
        Batch batch = require(id);
        synchronized (batch) {
            batch.hydrate();
            if (!batch.ledger.cancelWork(key)) { if (!active(batch)) batch.releaseLedger(); return false; }
            batch.deletePendingWork(batch.taskId, key.workType(), key.id());
            if (!active(batch)) batch.releaseLedger();
            return true;
        }
    }

    public enum ItemAction { PAUSE, CANCEL, RESUME, RETRY, DELETE }

    /** 作品计数类别：每个作品状态只属于一类，与包视图的七项计数一一对应。 */
    public enum WorkCategory {
        COMPLETED(ScheduleRunQueue.STATUS_DOWNLOADED),
        SKIPPED(ScheduleRunQueue.STATUS_SKIPPED_DOWNLOADED, ScheduleRunQueue.STATUS_SKIPPED_FILTER),
        FAILED(ScheduleRunQueue.STATUS_FAILED),
        CANCELLED(ScheduleRunQueue.STATUS_CANCELLED),
        PAUSED(ScheduleRunQueue.STATUS_PAUSED, BatchWorkLedger.STATUS_HELD),
        ACTIVE("running", "pausing", "cancelling"),
        PENDING(ScheduleRunQueue.STATUS_PENDING);

        final Set<String> statuses;
        WorkCategory(String... statuses) {
            this.statuses = Set.of(statuses);
        }
    }

    /** An empty result means that deleting the last candidate work also deleted the packet. */
    public synchronized Optional<View> item(UUID id, ScheduledWorkKey key, ItemAction action, ProgramIdentity program) {
        authorize(id, program);
        Batch batch = require(id);
        if (batch.state == State.CANDIDATE) {
            if (action != ItemAction.DELETE || batch.layout == null) throw new IllegalStateException("batch.action-changed");
            var selection = new PacketSelection(json, batch.layout, store.definition(id));
            if (selection.items.remove(key) == null) throw new NoSuchElementException("batch.not-found");
            if (selection.items.isEmpty()) {
                delete(id);
                return Optional.empty();
            }
            String definition = selection.definition();
            validateCombined(batch, definition);
            int previous = batch.selectionCount;
            batch.candidateRevision++;
            batch.selectionCount = selection.items.size();
            try { store.removeCandidateWork(batch.header(), key, definition); }
            catch (RuntimeException failure) { batch.selectionCount = previous; batch.candidateRevision--; throw failure; }
            batch.changed(null, "candidate");
            return Optional.of(view(batch));
        }
        if (batch.state == State.CANCELLED && action != ItemAction.DELETE) throw new IllegalStateException("batch.cancelled");
        boolean resume = action == ItemAction.RESUME || action == ItemAction.RETRY;
        if (((resume || action == ItemAction.DELETE) && active(batch)) || (resume && !running))
            throw new IllegalStateException("batch.not-idle");
        synchronized (batch) {
            batch.hydrate();
            try {
                var entry = batch.ledger.item(key);
                String initial = entry == null && batch.layout != null ? store.initialStatus(batch.id, key) : null;
                if (batch.discoveryComplete && !ScheduleRunQueue.STATUS_CANCELLED.equals(initial)) initial = null;
                if (!resume && initial != null) {
                    var completed = completesDiscoveryAfterControl(batch, initial, action) ? batch.header().afterItemControl(true) : null;
                    if (batch.ledger.controlBeforeDiscovery(key, action, completed)) {
                        batch.undiscoveredCounts = null;
                        applyItemControlHeader(batch, completed);
                        batch.changed(null, "items");
                        return Optional.of(view(batch));
                    }
                }
                var status = entry != null ? entry.status() : initial;
                if (status == null || "removed".equals(status)) throw new NoSuchElementException("batch.not-found");
                switch (action) {
                    case PAUSE, CANCEL -> {
                        boolean changed = action == ItemAction.PAUSE ? batch.ledger.pauseWork(key) : batch.ledger.cancelWork(key);
                        if (!changed) throw new IllegalStateException("batch.action-changed");
                        if (action == ItemAction.CANCEL) batch.deletePendingWork(batch.taskId, key.workType(), key.id());
                    }
                    case DELETE -> {
                        if (entry == null) throw new NoSuchElementException("batch.not-found");
                        var counts = batch.counts();
                        var header = batch.state == State.FAILED && "batch.work-failed".equals(batch.code)
                                && ScheduleRunQueue.STATUS_FAILED.equals(status) && counts.failed() == 1
                                ? batch.header().afterItemControl(batch.discoveryComplete && !counts.remaining()) : null;
                        batch.ledger.removeWork(entry, header);
                        batch.pending.remove(key);
                        applyItemControlHeader(batch, header);
                    }
                    case RETRY, RESUME -> {
                        requireAvailableWorks(batch, List.of(key));
                        if (batch.memoryMissing) throw new IllegalStateException("batch.credentials-required");
                        requireSource(batch.request.sourceType(), program);
                        if (!Set.of("failed", "paused", "held", "cancelled", "pending").contains(status))
                            throw new IllegalStateException("batch.action-changed");
                        if (batch.state == State.COMPLETED && batch.privateCredential && batch.secrets.isEmpty()) {
                            // 已完成的包已释放临时凭据。重新执行取消项前要求重新绑定。
                            String previousCode = batch.code;
                            batch.memoryMissing = true;
                            batch.state = State.SUSPENDED;
                            batch.code = "batch.credentials-required";
                            try { persist(batch); }
                            catch (RuntimeException failure) {
                                batch.memoryMissing = false;
                                batch.state = State.COMPLETED;
                                batch.code = previousCode;
                                throw failure;
                            }
                            throw new IllegalStateException(batch.code);
                        }
                        boolean clearSelection = !batch.selectedOnly || batch.state != State.QUEUED;
                        if (entry == null) {
                            queueReplay(batch, program, replay(batch, program, true, List.of(), clearSelection, key));
                        } else {
                            var previous = batch.pending.get(key);
                            var row = codec.toPendingWork(batch.taskId, batch.ledger.work(key),
                                    previous == null ? BatchWorkLedger.DISCOVERY_INCOMPLETE : previous.reasonCode(),
                                    previous == null ? "{}" : previous.reasonDetailJson(), 0,
                                    previous == null ? batch.created : previous.firstSeenTime(), null);
                            var queued = new ScheduleRunQueue.Item(key, entry.presentation(), entry.workExecutorOwner(),
                                    entry.workExecutorPublicationId(), null, ScheduleRunQueue.STATUS_PENDING, null);
                            queueReplay(batch, program, replay(batch, program, true,
                                    List.of(new PacketStore.ReplayWork(row, queued)), clearSelection, null));
                        }
                    }
                }
            } finally { if (!active(batch)) batch.releaseLedger(); }
        }
        dispatch();
        return Optional.of(view(batch));
    }

    private static boolean completesDiscoveryAfterControl(Batch batch, String status, ItemAction action) {
        if (batch.state != State.PAUSED || !BatchWorkLedger.DISCOVERY_INCOMPLETE.equals(batch.code)
                || (action != ItemAction.CANCEL && action != ItemAction.DELETE)) return false;
        var counts = batch.counts();
        if (counts.remaining() || counts.failed() > 0) return false;
        var undiscovered = batch.undiscovered();
        long selected = inQueue(status) ? 1 : 0;
        return undiscovered.pending() + undiscovered.held() == selected;
    }

    private static void applyItemControlHeader(Batch batch, PacketStore.Header header) {
        if (header == null) return;
        batch.discoveryComplete = header.discoveryComplete();
        batch.state = header.state();
        batch.code = header.code();
        batch.failureCategory = header.failureCategory();
        batch.finishedTime = header.finishedTime();
        if (batch.state == State.COMPLETED) batch.clearCredentials();
        LOG.info("Manual batch state updated after work control packetId={} run={} state={} code={}",
                batch.id, batch.run, batch.state, batch.code);
    }

    public synchronized View stop(UUID id, boolean pause) {
        Batch batch = require(id);
        if (batch.state == State.CANDIDATE) throw new IllegalStateException("batch.action-changed");
        return stop(batch, pause, false);
    }

    private View stop(Batch batch, boolean pause, boolean requeue) {
        State oldState = batch.state;
        if (oldState == State.COMPLETED || oldState == State.CANCELLED || pause && oldState == State.CANCELLING) return view(batch);
        boolean draining = active(batch);
        boolean oldRequeue = batch.queuedAfterDrain;
        Long oldDelay = batch.retryAfterMillis;
        batch.queuedAfterDrain = requeue;
        batch.state = pause ? (draining ? State.PAUSING : State.PAUSED) : (draining ? State.CANCELLING : State.CANCELLED);
        batch.retryAfterMillis = null;
        try { persist(batch); }
        catch (RuntimeException failure) {
            batch.state = oldState;
            batch.queuedAfterDrain = oldRequeue;
            batch.retryAfterMillis = oldDelay;
            throw failure;
        }
        // 暂停让已开始的作品下完；取消立即中断。
        if (draining && pause) batch.runs.requestDrain(batch.taskId);
        else if (draining) batch.runs.requestCancel(batch.taskId);
        else if (!pause) {
            batch.storedCounts = BatchWorkLedger.storedCounts(store.counts(batch.id), store.completedByType(batch.id));
            batch.undiscoveredCounts = null;
        }
        return view(batch);
    }

    public synchronized View resume(UUID id, boolean failedOnly) {
        return resume(id, failedOnly, null);
    }

    public synchronized View resume(UUID id, boolean failedOnly, ProgramIdentity program) {
        authorize(id, program);
        Batch batch = require(id);
        var replay = prepareReplay(batch, failedOnly, program);
        queueReplay(batch, program, replay);
        dispatch();
        return view(batch);
    }

    private PacketStore.Replay prepareReplay(Batch batch, boolean failedOnly, ProgramIdentity program) {
        if (!running || active(batch) || batch.state == State.CANDIDATE || batch.state == State.COMPLETED) throw new IllegalStateException("batch.not-idle");
        if (batch.state == State.CANCELLED) throw new IllegalStateException("batch.cancelled");
        requireSource(batch.request.sourceType(), program);
        if (batch.memoryMissing) throw new IllegalStateException("batch.credentials-required");
        var counts = batch.counts();
        if (!failedOnly && "schedule.work.finalizer-failed".equals(batch.code)
                && batch.discoveryComplete && counts.failed() == 0 && !counts.remaining()) {
            return replay(batch, program, true, List.of(), true, null);
        }
        List<PacketStore.ReplayWork> retry = List.of();
        if (failedOnly) {
            batch.hydrate();
            try {
                retry = batch.ledger.retryRows(batch.taskId, codec, batch.pending);
                if (retry.isEmpty()) throw new IllegalStateException("batch.no-failed-work");
            } finally { batch.releaseLedger(); }
        }
        if (packets.values().stream().anyMatch(other -> other != batch && open(other.state) && Objects.equals(other.programId, batch.programId))) {
            if (failedOnly) requireAvailableWorks(batch, retry.stream().map(work -> work.item().key()).toList());
            else {
                for (int offset = 0; ; offset += 100) {
                    var keys = store.replayKeys(batch.id, offset, 100);
                    requireAvailableWorks(batch, keys);
                    if (keys.size() < 100) break;
                }
                if (batch.layout != null && !batch.discoveryComplete) {
                    for (int offset = 0; ; offset += 100) {
                        var page = store.undiscoveredWorks(batch.id, offset, 100);
                        requireAvailableWorks(batch, page.stream().filter(row -> inQueue(row.status())).map(UndiscoveredWork::key).toList());
                        if (page.size() < 100) break;
                    }
                }
            }
        }
        return replay(batch, program, failedOnly, retry, !batch.selectedOnly || batch.state != State.QUEUED, null);
    }

    private void requireAvailableWorks(Batch batch, List<ScheduledWorkKey> keys) {
        for (int start = 0; start < keys.size(); start += 100) {
            var matches = membership(keys.subList(start, Math.min(start + 100, keys.size())), batch.program);
            if (matches.stream().anyMatch(match -> !match.packet().equals(batch.id)
                    && Objects.equals(packets.get(match.packet()).programId, batch.programId)))
                throw new IllegalStateException("batch.work-already-queued");
        }
    }

    private static PacketStore.Replay replay(Batch batch, ProgramIdentity program, boolean pendingOnly,
                                             List<PacketStore.ReplayWork> works, boolean clearSelection,
                                             ScheduledWorkKey resumeBeforeDiscovery) {
        var identity = program == null ? batch.originalProgram : program;
        var discovery = new LinkedHashSet<ScheduledWorkKey>();
        if (pendingOnly && !clearSelection) discovery.addAll(batch.selectedForDiscovery);
        if (resumeBeforeDiscovery != null) discovery.add(resumeBeforeDiscovery);
        boolean limitUndiscovered = pendingOnly && (batch.state == State.FAILED || batch.limitUndiscoveredClaims);
        return new PacketStore.Replay(batch.header(State.QUEUED, pendingOnly, pendingOnly, identity, List.copyOf(discovery),
                batch.discoveryComplete && resumeBeforeDiscovery == null, limitUndiscovered), works, clearSelection, resumeBeforeDiscovery);
    }

    private void queueReplay(Batch batch, ProgramIdentity program, PacketStore.Replay replay) {
        store.queueReplay(replay);
        if (batch.ledger == null) batch.storedCounts = batch.storedCounts.retriesQueued(replay.works().size());
        else replay.works().forEach(work -> batch.ledger.replayQueued(work.item()));
        if (replay.resumeBeforeDiscovery() != null) batch.undiscoveredCounts = null;
        publishReplay(batch, program, replay.header());
    }

    private void publishReplay(Batch batch, ProgramIdentity program, PacketStore.Header header) {
        if (program != null) batch.originalProgram = program;
        batch.retryOnly = header.retryOnly();
        batch.selectedOnly = header.selectedOnly();
        batch.selectedForDiscovery = header.selectedForDiscovery();
        batch.limitUndiscoveredClaims = header.limitUndiscoveredClaims();
        batch.discoveryComplete = header.discoveryComplete();
        batch.state = State.QUEUED;
        batch.changed(null, batch.state.name());
    }

    public synchronized void delete(UUID id) {
        Batch batch = require(id);
        if (active(batch)) throw new IllegalStateException("batch.not-idle");
        store.delete(id);
        batch.clearCredentials();
        packets.remove(id);
        forgetEmptyOwner(batch.programId);
        batch.changed(null, "deleted");
    }

    private void dispatch() {
        if (paused || !running) return;
        int slots = settings.concurrency() - (int) packets.values().stream().filter(ManualBatchService::active).count();
        for (Batch batch : packets.values()) {
            if (slots <= 0) break;
            if (batch.state != State.QUEUED) continue;
            launch(batch, batch.retryOnly);
            slots--;
        }
    }

    private void persist(Batch batch) {
        store.save(batch.header());
        batch.changed(null, batch.state.name());
    }

    private void launch(Batch batch, boolean pendingOnly) {
        batch.exportSlotCount = null;
        batch.hydrate();
        if (batch.run > 0 || batch.taskId == 0) batch.taskId = store.nextRunId();
        var previousRunIdentity = batch.lastRunIdentity;
        batch.state = State.RUNNING;
        batch.code = null;
        batch.retryAfterMillis = null;
        batch.programPermission = null;
        batch.field = null;
        batch.reason = null;
        batch.readyDecision = null;
        batch.ledger.resetCapacityFailure();
        batch.run++;
        batch.lastRunIdentity = batch.taskId;
        var claim = batch.runs.tryMarkRunning(batch.taskId);
        if (claim == null) throw new IllegalStateException("batch.not-idle");
        admission.register(batch.position, batch.taskId);
        var thread = Thread.ofVirtual().name("manual-batch-" + batch.id).unstarted(() ->
                top.sywyar.pixivdownload.core.download.ManualPacketExecution.run(() -> execute(batch, claim, pendingOnly)));
        try {
            persist(batch);
            thread.start();
        } catch (RuntimeException failure) {
            batch.run--;
            batch.lastRunIdentity = previousRunIdentity;
            admission.finish(batch.position, batch.taskId);
            batch.runs.clear(claim); batch.state = State.FAILED; batch.code = "batch.dispatch-failed";
            batch.releaseLedger();
            paused = true;
            pauseReason = PauseReason.FAILURE;
            LOG.error("Manual batch dispatch failed packetId={} submissionGroup={} run={} errorType={}", batch.id, batch.submissionGroup,
                    batch.run, failure.getClass().getSimpleName());
            throw failure;
        }
    }

    private void execute(Batch batch, ScheduleRunState.Claim claim, boolean pendingOnly) {
        String code = null;
        Long retryAfterMillis = null;
        String missingPermission = null;
        InputFieldException invalidInput = null;
        State result = State.COMPLETED;
        ScheduledFailure.Category failureCategory = null;
        boolean scopedDiscovery = pendingOnly && !batch.selectedForDiscovery.isEmpty();
        var discoveryDrained = new AtomicBoolean();
        long started = System.nanoTime();
        try {
            LOG.info("Manual batch started packetId={} submissionGroup={} run={} runIdentity={} retryOnly={}",
                    batch.id, batch.submissionGroup, batch.run, batch.taskId, pendingOnly);
            if (batch.runs.isStopRequested(batch.taskId)) throw ScheduledExecutionException.cancelled();
            batch.program = batch.originalProgram == null ? null : programKeys.backgroundIdentity(batch.originalProgram);
            requirePermission(batch.program, "core", "batches.create");
            requireSource(batch.request.sourceType(), batch.program);
            if (!batch.libraryIds.isEmpty()) requirePermission(batch.program, "core", "credentials.use");
            prepare(batch);
            if (batch.runs.isStopRequested(batch.taskId)) throw ScheduledExecutionException.cancelled();
            if (!pendingOnly) batch.discoveryComplete = false;
            var execution = batch.engine.executeBatch(batch.task, batch.request.activationToken(), pendingOnly && !scopedDiscovery,
                    decision -> suspendAccount(batch, decision), () -> discoveryDrained.set(true));
            if (execution.credentialRevoked()) batch.clearCredentials();

        } catch (ScheduleExecutionControlException failure) {
            result = switch (failure.action()) {
                case SUSPEND_CREDENTIAL, SUSPEND_POLICY_TASK, SUSPEND_POLICY_ACCOUNT -> State.SUSPENDED;
                case RETRY_LATER -> State.RETRY_LATER;
                case FAIL, CONTINUE, REVOKE_CREDENTIAL_AND_CONTINUE -> State.FAILED;
            };
            code = failure.reasonCode();
            if (result == State.RETRY_LATER) retryAfterMillis = failure.retryAfterMillis();
        } catch (ScheduledExecutionException failure) {
            result = failure.category() == ScheduledFailure.Category.CANCELLED ? State.CANCELLED : State.FAILED;
            failureCategory = failure.category();
            code = failure.code();
            if (failure instanceof ScheduleExecutionEngine.OwnerDenied denied) missingPermission = denied.owner() + ":batches.execute";
        } catch (ScheduleSourcePublicationChangedException failure) {
            result = State.SUSPENDED; code = "schedule.error.source-publication-changed";
        } catch (ScheduleSourceUnavailableException | ScheduleExecutorUnavailableException failure) {
            result = State.SUSPENDED; code = "schedule.error.execution-capability-unavailable";
        } catch (ProgramAccess.MissingPermission failure) {
            missingPermission = failure.permission();
            result = State.FAILED; code = "auth.program.forbidden";
        } catch (InputFieldException failure) {
            invalidInput = failure;
            result = State.FAILED; code = "schedule.error.definition-invalid";
        } catch (ScheduleDefinitionException | IllegalArgumentException failure) {
            result = State.FAILED; code = "schedule.error.definition-invalid";
        } catch (Throwable failure) {
            result = State.FAILED; code = "batch.execution-failed";
            if (failure instanceof VirtualMachineError fatal) throw fatal;
            if (failure instanceof ThreadDeath fatal) throw fatal;
            LOG.warn("Manual batch failed id={} run={} type={}", batch.id, batch.run, failure.getClass().getSimpleName());
        } finally {
            synchronized (this) {
                View finished = null;
                try {
                    boolean pausing = batch.state == State.PAUSING, cancelling = batch.state == State.CANCELLING;
                    synchronized (batch) { batch.ledger.pauseUndispatched(batch.taskId, codec, batch.pending); }
                    if (discoveryDrained.get() && !scopedDiscovery) batch.discoveryComplete = true;
                    else if (batch.layout != null && (discoveryDrained.get() || pendingOnly && result == State.COMPLETED)
                            && !batch.undiscovered().remaining()) batch.discoveryComplete = true;
                    if (result == State.COMPLETED) {
                        var counts = batch.ledger.counts();
                        if (counts.failed() > 0) {
                            result = State.FAILED; code = "batch.work-failed";
                        } else if (counts.remaining() || !batch.discoveryComplete) {
                            result = State.PAUSED; code = BatchWorkLedger.DISCOVERY_INCOMPLETE;
                        }
                    }
                    // 只有用户取消才进入已取消终态；暂停、停机和其它中断都保留剩余作品供继续。
                    if (cancelling) {
                        if (result != State.COMPLETED) result = State.CANCELLED;
                    } else if (pausing && result != State.COMPLETED || result == State.CANCELLED) {
                        result = batch.queuedAfterDrain ? State.QUEUED : State.PAUSED;
                    }
                    batch.queuedAfterDrain = false;
                    if (result == State.CANCELLED) {
                        synchronized (batch) { batch.ledger.cancelRemaining(); }
                        batch.undiscoveredCounts = null;
                    }
                    if ((pausing || cancelling) && ("schedule.cancelled".equals(code) || BatchWorkLedger.DISCOVERY_INCOMPLETE.equals(code))) code = null;
                    if (batch.ledger.capacityExceeded()) code = "batch.work.capacity-exceeded";
                    batch.state = result; batch.code = code;
                    batch.failureCategory = result == State.FAILED ? failureCategory : null;
                    batch.retryAfterMillis = result == State.RETRY_LATER ? retryAfterMillis : null;
                    if (invalidInput != null && "schedule.error.definition-invalid".equals(code)) {
                        batch.field = invalidInput.field();
                        batch.reason = invalidInput.reason();
                    }
                    batch.programPermission = "auth.program.forbidden".equals(code) ? missingPermission : null;
                    batch.finishedTime = result == State.COMPLETED ? System.currentTimeMillis() : null;
                    if (result == State.COMPLETED) batch.clearCredentials();
                    persist(batch);
                    finished = view(batch);
                } catch (RuntimeException persistenceFailure) {
                    paused = true;
                    pauseReason = PauseReason.FAILURE;
                    batch.state = State.FAILED;
                    batch.code = "batch.operation-failed";
                    batch.failureCategory = null;
                    LOG.error("Could not persist Packet result id={} run={} type={}", batch.id, batch.run,
                            persistenceFailure.getClass().getSimpleName());
                } finally {
                    batch.releaseLedger();
                    batch.releaseDefinition();
                    admission.finish(batch.position, batch.taskId);
                    batch.runs.clear(claim);
                    notifyAll();
                }
                if (finished != null) {
                    var level = switch (finished.state()) {
                        case FAILED -> finished.completed() + finished.skipped() > 0 ? org.slf4j.event.Level.WARN : org.slf4j.event.Level.ERROR;
                        case RETRY_LATER, SUSPENDED -> org.slf4j.event.Level.WARN;
                        default -> org.slf4j.event.Level.INFO;
                    };
                    LOG.atLevel(level).log("Manual batch finished packetId={} submissionGroup={} run={} runIdentity={} state={} code={} total={} completed={} skipped={} failed={} cancelled={} paused={} pending={} elapsedMs={}",
                            batch.id, batch.submissionGroup, finished.run(), finished.runIdentity(), finished.state(), finished.code(),
                            finished.total(), finished.completed(), finished.skipped(), finished.failed(), finished.cancelled(),
                            finished.paused(), finished.pending(), (System.nanoTime() - started) / 1_000_000);
                }
                dispatch();
            }
        }
    }

    private void prepareDefinition(Batch batch) throws ScheduleSourceUnavailableException,
            ScheduleSourcePublicationChangedException, ScheduledExecutionException {
        database.requireAvailable();
        try (var planning = capabilities.prepareSource(batch.request.sourceType()).orElseThrow(
                () -> new ScheduleSourceUnavailableException(batch.request.sourceType()))) {
            requirePermission(batch.program, planning.owner().featurePluginId(), "batches.execute");
            if (!batch.restored && !batch.request.activationToken().equals(planning.activationToken()))
                throw new ScheduleSourcePublicationChangedException(batch.request.sourceType());
            if (!capabilities.activate(planning)) throw new ScheduleSourceUnavailableException(batch.request.sourceType());
            var descriptor = planning.descriptor().orElseThrow(() -> new ScheduleSourceUnavailableException(batch.request.sourceType()));
            if (batch.position == 0 && descriptor.inputSchemaJson() != null) {
                batch.allowedTypes = descriptor.possibleWorkTypes();
                var layout = json.readTree(descriptor.inputSchemaJson()).get("x-packet-items");
                if (layout != null && json.readTree(batch.request.definitionJson()).at(layout.path("array").asString()).isArray())
                    batch.layout = json.treeToValue(layout, PacketSelection.Layout.class);
            }
            var source = planning.sourceExecutor().orElseThrow(() -> new ScheduleSourceUnavailableException(batch.request.sourceType()));
            if (batch.restored) {
                if (!Objects.equals(batch.owner, planning.owner().featurePluginId())
                        || !Objects.equals(batch.packageId, planning.owner().packageId())
                        || !Objects.equals(batch.schema, descriptor.definitionSchema()) || batch.version != descriptor.definitionVersion())
                    throw new ScheduleSourcePublicationChangedException(batch.request.sourceType());
                batch.request = new Request(batch.request.name(), batch.request.sourceType(), planning.activationToken(),
                        batch.request.definitionJson(), batch.request.proxy());
                batch.restored = false;
            }
            var draft = new ScheduledTaskDraft(batch.taskId, planning.sourceType(), descriptor.definitionSchema(), descriptor.definitionVersion(),
                    batch.request.definitionJson(), new ScheduledTaskPresentation(batch.request.name(), null, Map.of()));
            var validator = new ScheduleTaskDefinitionValidator(json);
            validator.validatePrepared(draft.toDefinition(), batch.taskId, planning.sourceType(), descriptor.definitionSchema(), descriptor.definitionVersion());
            if (batch.owner != null && batch.position > 0) {
                batch.definition = new ScheduledTaskDefinition(batch.taskId, batch.request.sourceType(), batch.schema, batch.version,
                        batch.request.definitionJson(), store.presentation(batch.id));
                return;
            }
            if (descriptor.inputSchemaJson() != null)
                BatchDefinitionSchema.validate(json, descriptor.inputSchemaJson(), draft.definitionJson());
            planning.cancellation().throwIfCancellationRequested();
            batch.definition = validator.validatePrepared(top.sywyar.pixivdownload.core.download.ManualPacketExecution.call(() -> source.prepare(draft)), batch.taskId, planning.sourceType(), descriptor.definitionSchema(), descriptor.definitionVersion());
            var plan = source.plan(batch.definition);
            ScheduleExecutionPlanGate.validate(descriptor, plan);
            planning.cancellation().throwIfCancellationRequested();
            batch.owner = planning.owner().featurePluginId();
            batch.packageId = planning.owner().packageId();
            batch.schema = descriptor.definitionSchema();
            batch.version = descriptor.definitionVersion();
        } catch (ScheduledExecutionException failure) {
            if (failure.category() != ScheduledFailure.Category.INVALID_DEFINITION
                    && failure.category() != ScheduledFailure.Category.PAYLOAD_UNSUPPORTED) throw failure;
            throw new InputFieldException("/definition", "invalid_value");
        } catch (InputFieldException | top.sywyar.pixivdownload.i18n.LocalizedException failure) {
            throw failure;
        } catch (IllegalArgumentException failure) {
            throw new InputFieldException("/definition", "invalid_value");
        }
    }

    private void prepare(Batch batch) throws Exception {
        if (batch.request.definitionJson() == null) batch.loadDefinition();
        if (batch.definition == null || batch.definition.taskId() != batch.taskId) prepareDefinition(batch);
        if (!batch.libraryIds.isEmpty()) {
            batch.clearCredentials();
            try { batch.secrets.addAll(library.resolve(batch.libraryIds).copySecrets()); }
            catch (java.io.IOException | top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException unavailable) {
                throw new ScheduleExecutionControlException(ScheduledGuardDecision.Action.SUSPEND_CREDENTIAL,
                        "batch.credentials-required", 0, null);
            }
        }
        var unbound = batch.task(null, null, null, null);
        if (batch.secrets.isEmpty()) {
            if (batch.fixedAccount != null) throw new ScheduleExecutionControlException(ScheduledGuardDecision.Action.SUSPEND_CREDENTIAL,
                    "batch.account-changed", 0, null);
            batch.task = unbound;
        } else {
            try (var binding = batch.engine.prepareCredentialBinding(unbound, batch.request.activationToken())) {
                if (batch.runs.isStopRequested(batch.taskId)) throw ScheduledExecutionException.cancelled();
                List<String> candidates = batch.secrets.stream().map(String::new).toList();
                var results = binding.probeCandidates(candidates);
                for (var bound : results) {
                    var probe = bound.probeResult();
                    if (probe.status() == ScheduledCredentialProbeResult.Status.RETRY_LATER)
                        throw new ScheduleExecutionControlException(ScheduledGuardDecision.Action.RETRY_LATER,
                                probe.code(), probe.retryAfterMillis(), null);
                    if (probe.status() != ScheduledCredentialProbeResult.Status.VALID)
                        throw new ScheduledExecutionException(ScheduledFailure.Category.CREDENTIAL_INVALID, probe.code());
                }
                batch.accounts = results.stream().map(value -> value.probeResult().accountKey()).toList();
                var first = results.getFirst();
                var account = first.probeResult().accountKey();
                if (batch.fixedAccount != null && (!batch.fixedAccount.equals(account)
                        || !binding.policyId().equals(batch.policyId) || !binding.policyOwnerPluginId().equals(batch.policyOwner)))
                    throw new ScheduleExecutionControlException(ScheduledGuardDecision.Action.SUSPEND_CREDENTIAL, "batch.account-changed", 0, null);
                if (binding.isBindingFixed() && batch.fixedAccount == null) {
                    synchronized (this) {
                        String previousOwner = batch.policyOwner;
                        String previousPolicy = batch.policyId;
                        batch.policyOwner = binding.policyOwnerPluginId();
                        batch.policyId = binding.policyId();
                        batch.fixedAccount = account;
                        try {
                            store.save(batch.header());
                        } catch (RuntimeException failure) {
                            batch.policyOwner = previousOwner;
                            batch.policyId = previousPolicy;
                            batch.fixedAccount = null;
                            throw failure;
                        }
                    }
                } else {
                    batch.policyOwner = binding.policyOwnerPluginId();
                    batch.policyId = binding.policyId();
                }
                batch.task = batch.task(binding.policyOwnerPluginId(), binding.policyId(), first.probeResult().accountKey(), first.initialPolicyStateJson());
                // 探活已确认账号，即使绑定后的策略立即挂起，仍须保护这次绑定。
                for (var bound : results) {
                    var decision = bound.postBindResult().decision();
                    if (decision.action() != ScheduledGuardDecision.Action.CONTINUE)
                        throw new ScheduleExecutionControlException(decision.action(), decision.reasonCode(),
                                decision.retryAfterMillis(), bound.postBindResult().evidence());
                }
            }
        }
    }

    private void suspendAccount(Batch batch, ScheduleExecutionControlException decision) {
        var task = batch.task;
        if (task.credentialAccountKey() == null) throw new IllegalStateException("batch.account-unbound");
        List<Long> affected = transactions.execute(status -> {
            List<Long> ids = new ArrayList<>();
            for (var candidate : schedules.findByCredentialAccount(task.credentialPolicyOwnerPluginId(), task.credentialPolicyId(), task.credentialAccountKey())) {
                if (candidate.suspendReason() != null) continue;
                if (schedules.suspend(candidate.id(), candidate.stateVersion(), ScheduleSuspendReason.POLICY,
                        decision.reasonCode(), json.writeValueAsString(decision.evidence().attributes())).isEmpty())
                    throw new IllegalStateException("batch.account-changed");
                ids.add(candidate.id());
            }
            return ids;
        });
        Objects.requireNonNull(affected).forEach(scheduledRuns::requestCancel);
    }

    private Batch require(UUID id) {
        load();
        Batch batch = packets.get(id);
        if (batch == null) throw new NoSuchElementException("batch.not-found");
        return batch;
    }
    private static boolean active(Batch batch) { return batch.runs.get(batch.taskId) != null; }
    private static View view(Batch batch) {
        var counts = batch.counts();
        var undiscovered = batch.undiscovered();
        long pending = batch.state == State.CANDIDATE && batch.layout != null ? batch.selectionCount
                : counts.pending() + undiscovered.pending();
        return new View(batch.id, batch.request.name(), batch.request.sourceType(), batch.state, batch.code, batch.retryAfterMillis, batch.programPermission, batch.field, batch.reason, batch.run,
                batch.lastRunIdentity == null ? null : batch.lastRunIdentity.toString(), batch.created,
                batch.state == State.CANDIDATE ? Math.max(1, batch.selectionCount) : counts.total() + undiscovered.total(), counts.completed(),
                counts.skipped(), counts.failed(), counts.cancelled() + undiscovered.cancelled(), counts.paused() + undiscovered.held(),
                counts.active(), pending, counts.completedByType(), batch.candidateRevision, canResume(batch, counts, pending), batch.submissionGroup, batch.autoSubmitted);
    }

    private static boolean canResume(Batch batch, BatchWorkLedger.Counts counts, long pending) {
        if (batch.memoryMissing || "batch.credentials-required".equals(batch.code)
                || "schedule.error.source-publication-changed".equals(batch.code)
                || "schedule.error.definition-invalid".equals(batch.code)
                || "batch.work.capacity-exceeded".equals(batch.code)
                || batch.failureCategory == ScheduledFailure.Category.INVALID_DEFINITION
                || batch.failureCategory == ScheduledFailure.Category.PAYLOAD_UNSUPPORTED) return false;
        return switch (batch.state) {
            case PAUSED, RETRY_LATER, SUSPENDED -> true;
            case FAILED -> batch.failureCategory == ScheduledFailure.Category.RETRYABLE_NETWORK
                    || pending > 0 || "schedule.work.finalizer-failed".equals(batch.code)
                    || (counts.paused() > 0 && batch.hasReadyDecision());
            default -> false;
        };
    }

    private void load() {
        if (loaded) return;
        database.requireAvailable();
        try {
            store.inTransaction(this::restorePackets);
            loaded = true;
        } catch (RuntimeException failure) {
            packets.clear();
            currentAutoGroups.clear();
            throw failure;
        }
    }

    private void restorePackets() {
        settings = store.settings();
        admission.settings(settings);
        store.recover();
        int restoredOrder = 0;
        for (var entry : store.headers()) {
            var h = entry.header();
            restoredOrder += store.restoreSelectionOrder(h);
            var request = new Request(h.name(), h.sourceType(), h.activationToken(), null, h.proxy());
            Batch b = new Batch(h.id(), h.created(), request,
                    h.programId() == null ? null : new ProgramIdentity(h.programId(), h.grants()));
            b.position = entry.position();
            b.policyOwner = h.policyOwner(); b.policyId = h.policyId(); b.fixedAccount = h.fixedAccount();
            b.candidateRevision = h.candidateRevision(); b.submissionGroup = h.submissionGroup();
            b.autoSubmitted = h.autoSubmitted(); b.autoGroupClosed = h.autoGroupClosed(); b.finishedTime = h.finishedTime();
            b.layout = h.layout(); b.selectionGroup = h.selectionGroup(); b.selectionCount = h.selectionCount(); b.privateCredential = h.privateCredential();
            b.retryOnly = h.retryOnly(); b.selectedOnly = h.selectedOnly();
            b.lastRunIdentity = h.lastRunIdentity(); b.failureCategory = h.failureCategory();
            b.selectedForDiscovery = h.selectedForDiscovery();
            b.limitUndiscoveredClaims = h.limitUndiscoveredClaims();
            b.run = h.run(); b.owner = h.owner(); b.packageId = h.packageId(); b.schema = h.schema(); b.version = h.version();
            b.libraryIds = h.libraryIds(); b.discoveryComplete = h.discoveryComplete();
            b.state = switch (h.state()) {
                case RUNNING -> State.QUEUED;
                case PAUSING -> h.queuedAfterDrain() ? State.QUEUED : State.PAUSED;
                case CANCELLING -> State.CANCELLED;
                default -> h.state();
            };
            b.code = h.code(); b.retryAfterMillis = h.retryAfterMillis(); b.programPermission = h.permission();
            b.field = h.field(); b.reason = h.reason(); b.restored = true;
            b.memoryMissing = h.memoryCredential() && b.state != State.COMPLETED;
            if (b.memoryMissing && b.state != State.CANCELLED) { if (b.state != State.CANDIDATE) b.state = State.SUSPENDED; b.code = "batch.credentials-required"; }
            var recovered = b.header();
            if (b.state == State.CANCELLED || !recovered.equals(h)) store.save(recovered);
            b.storedCounts = BatchWorkLedger.storedCounts(store.counts(b.id), store.completedByType(b.id));
            b.undiscovered();
            packets.put(b.id, b);
            rememberAutoGroup(b);
        }
        if (restoredOrder > 0) LOG.info("Restored submitted order for {} manual packet works", restoredOrder);
    }

    @Override public synchronized void start() {
        running = true;
        paused = true;
        pauseReason = PauseReason.STARTUP;
        progress.start();
        if (database.available()) load();
    }
    @Override public synchronized boolean isRunning() { return running; }
    @Override public int getPhase() { return Integer.MAX_VALUE; }
    @Override public void stop(Runnable callback) { stop(); callback.run(); }
    @Override public void stop() {
        boolean interrupted = false;
        synchronized (this) {
            running = false;
            paused = true;
            for (Batch batch : packets.values()) {
                if (batch.state == State.RUNNING) stop(batch, true, true);
                // 停机不等待在途作品下完；被中断的作品保存为等待，重启后继续。
                if (active(batch)) batch.runs.requestCancel(batch.taskId);
            }
            while (creating > 0 || packets.values().stream().anyMatch(ManualBatchService::active)) {
                try { wait(); } catch (InterruptedException failure) { interrupted = true; }
            }
            progress.stop();
            packets.values().forEach(Batch::clearCredentials);
            packets.clear();
            currentAutoGroups.clear();
            loaded = false;
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private final class Batch implements ScheduledWorkStore {
        final UUID id;
        final long created;
        ProgramIdentity originalProgram;
        Request request;
        final UUID programId;
        ProgramIdentity program;
        final ScheduleRunState runs = new ScheduleRunState();
        BatchWorkLedger ledger;
        BatchWorkLedger.Counts storedCounts = BatchWorkLedger.storedCounts(Map.of(), Map.of());
        PacketStore.UndiscoveredCounts undiscoveredCounts;
        Boolean readyDecision;
        Integer exportSlotCount;
        long position, taskId, credentialRevision;
        String schema, packageId, policyOwner, policyId, fixedAccount;
        int version, selectionCount;
        String selectionGroup;
        PacketSelection.Layout layout;
        Set<String> allowedTypes = Set.of();
        boolean privateCredential;
        long candidateRevision;
        UUID submissionGroup;
        boolean autoSubmitted, autoGroupClosed;
        Long finishedTime;
        boolean restored, queuedAfterDrain, retryOnly, memoryMissing, selectedOnly;
        ScheduledFailure.Category failureCategory;
        Long lastRunIdentity;
        List<ScheduledWorkKey> selectedForDiscovery = List.of();
        boolean limitUndiscoveredClaims;
        final Set<ScheduledWorkKey> selected = new HashSet<>();
        List<String> libraryIds = List.of();
        final Map<ScheduledWorkKey, ScheduledPendingWork> pending = new LinkedHashMap<>();
        final List<char[]> secrets;
        ScheduleExecutionEngine engine;
        List<String> accounts = List.of();
        ScheduledTaskDefinition definition;
        ScheduledTask task;
        boolean discoveryComplete;
        String owner;
        State state;
        String code;
        Long retryAfterMillis;
        String programPermission;
        String field;
        String reason;
        int run;

        Batch(UUID id, long created, Request request, ProgramIdentity program) {
            this.id = id; this.created = created; this.originalProgram = program;
            this.request = request;
            this.program = program;
            this.programId = program == null ? null : program.id();
            this.secrets = new ArrayList<>();
        }

        void changed(ScheduledWorkKey key, String event) {
            progress.changed(id, programId, key, event, autoSubmitted ? submissionGroup : null);
        }

        void hydrate() {
            if (ledger != null) return;
            // 恢复作品信封需要正标识，实际派发才更新 lastRunIdentity。
            long ledgerTaskId = taskId != 0 ? taskId : lastRunIdentity != null ? lastRunIdentity : store.nextRunId();
            var loadedLedger = new BatchWorkLedger(json, id, store,
                    item -> changed(item.key(), item.status()));
            var loadedPending = new LinkedHashMap<ScheduledWorkKey, ScheduledPendingWork>();
            var loadedSelection = new HashSet<>(selectedForDiscovery);
            for (int offset = 0; position > 0; offset += 100) {
                var rows = store.works(id, offset, 100);
                if (rows.isEmpty()) break;
                for (var row : rows) {
                    var key = row.work().key();
                    if (row.selected()) loadedSelection.add(key);
                    loadedLedger.restore(row);
                    if (row.pending() != null && ("held".equals(row.item().status()) || !loadedLedger.get(ledgerTaskId).alreadyResolved(key)))
                        loadedPending.put(key, row.pending());
                    else if (ScheduleRunQueue.STATUS_PENDING.equals(row.item().status()))
                        loadedPending.put(key, codec.toPendingWork(ledgerTaskId, row.work(), BatchWorkLedger.DISCOVERY_INCOMPLETE,
                                "{}", 0, created, null));
                }
            }
            engine = new ScheduleExecutionEngine(this, capabilities, runs, loadedLedger, config, codec, routes, workers, admission, json, database,
                    owner -> this.program == null || this.program.permits(owner, "batches.execute"));
            pending.putAll(loadedPending);
            selected.addAll(loadedSelection);
            taskId = ledgerTaskId;
            ledger = loadedLedger;
        }

        BatchWorkLedger.Counts counts() { return ledger == null ? storedCounts : ledger.counts(); }

        PacketStore.UndiscoveredCounts undiscovered() {
            if (layout == null || state == State.CANDIDATE) return PacketStore.UndiscoveredCounts.EMPTY;
            if (undiscoveredCounts == null) undiscoveredCounts = store.undiscoveredCounts(id);
            return discoveryComplete ? undiscoveredCounts.cancelledOnly() : undiscoveredCounts;
        }

        int exportSlots() {
            if (active(this)) return store.slotCount(id);
            if (exportSlotCount == null) exportSlotCount = store.slotCount(id);
            return exportSlotCount;
        }

        boolean hasReadyDecision() {
            if (readyDecision == null) readyDecision = store.hasReadyDecision(id);
            return readyDecision;
        }

        void releaseLedger() {
            if (ledger == null) return;
            storedCounts = ledger.counts();
            readyDecision = null;
            ledger = null; engine = null;
            pending.clear();
            selected.clear();
        }

        void loadDefinition() {
            String stored = store.definition(id);
            if (retryOnly && !selectedForDiscovery.isEmpty()) {
                var selection = new PacketSelection(json, layout, stored);
                selection.items.keySet().retainAll(selected);
                stored = selection.definition();
            }
            request = new Request(request.name(), request.sourceType(), request.activationToken(), stored, request.proxy());
        }

        void releaseDefinition() {
            definition = null;
            task = null;
            request = new Request(request.name(), request.sourceType(), request.activationToken(), null, request.proxy());
            if (!libraryIds.isEmpty()) clearCredentials();
        }

        void checkText(String text) {
            if (top.sywyar.pixivdownload.plugin.api.schedule.security.ScheduledCredentialText.containsCredentialMaterial(text)
                    || ScheduleCredentialMaterial.echoesInPacket(json, secrets, text))
                throw new InputFieldException("/definition", "invalid_value");
        }

        void checkForEcho(Request input) {
            if (secrets.stream().anyMatch(secret -> input.definitionJson().contains(new String(secret)))
                    || ScheduleCredentialMaterial.echoesInPacket(json, secrets, input.definitionJson(), input.activationToken(),
                    input.sourceType(), input.name(), input.proxy()))
                throw new InputFieldException("/definition", "invalid_value");
        }

        PacketStore.Header header() {
            return header(state, retryOnly, selectedOnly, originalProgram, selectedForDiscovery, discoveryComplete, limitUndiscoveredClaims);
        }

        PacketStore.Header header(State state, boolean retryOnly, boolean selectedOnly, ProgramIdentity originalProgram,
                                  List<ScheduledWorkKey> selectedForDiscovery, boolean discoveryComplete, boolean limitUndiscoveredClaims) {
            return new PacketStore.Header(id, request.name(), request.sourceType(), request.activationToken(), request.proxy(),
                    programId, originalProgram == null ? Set.of() : originalProgram.permissions(), created, run, owner, packageId,
                    schema, version, state, code, retryAfterMillis, programPermission, field, reason, libraryIds,
                    memoryMissing || libraryIds.isEmpty() && !secrets.isEmpty(), discoveryComplete, policyOwner, policyId, fixedAccount, retryOnly, selectedOnly, queuedAfterDrain, layout, selectionGroup, selectionCount, privateCredential, candidateRevision, submissionGroup,
                    lastRunIdentity, failureCategory, selectedForDiscovery, limitUndiscoveredClaims, autoSubmitted, finishedTime, autoGroupClosed);
        }
        ScheduledTask task(String policyOwner, String policy, String account, String policyState) {
            return task(taskId, policyOwner, policy, account, policyState);
        }
        ScheduledTask task(long identity, String policyOwner, String policy, String account, String policyState) {
            return new ScheduledTask(identity, request.name(), false, definition.sourceType(), owner, definition.definitionSchema(), definition.definitionVersion(),
                    definition.definitionJson(), json.writeValueAsString(definition.presentation()), null, null, null, request.proxy(), null, null,
                    null, null, null, ScheduledTask.CURRENT_STORAGE_VERSION, null, null, ScheduleLastOutcome.NEVER, null, null,
                    null, null, null, 0, policyOwner, policy, account, policyState, policy == null ? null : id.toString(), created);
        }
        synchronized void clearCredentials() { secrets.forEach(value -> Arrays.fill(value, '\0')); secrets.clear(); accounts = List.of(); }
        @Override public synchronized int upsertPendingWork(ScheduledPendingWork row) { var key = new ScheduledWorkKey(row.workType(), row.workId());
            ledger.storePending(key, row); pending.put(key, row); return 1; }
        @Override public synchronized List<ScheduledPendingWork> listPendingWork(long id) { return pending.values().stream()
                .filter(row -> !ledger.get(taskId).workCancelled(new ScheduledWorkKey(row.workType(), row.workId())))
                .filter(row -> !selectedOnly || selected.contains(new ScheduledWorkKey(row.workType(), row.workId()))).map(row ->
                new ScheduledPendingWork(taskId, row.workType(), row.workId(), row.payloadSchema(), row.payloadVersion(),
                        row.payloadJson(), row.relationsJson(), row.presentationJson(), row.reasonCode(), row.reasonDetailJson(),
                        row.attempts(), row.firstSeenTime(), row.lastAttemptTime())).toList(); }
        @Override public synchronized int deletePendingWork(long id, String type, String key) { var work = new ScheduledWorkKey(type, key);
            if (!pending.containsKey(work)) return 0;
            store.pending(this.id, work, null); pending.remove(work); return 1; }
        @Override public synchronized List<ScheduledCredentialValue> findCredentialCandidates(long id, String owner, String policy) {
            if (task == null || !Objects.equals(owner, task.credentialPolicyOwnerPluginId()) || !Objects.equals(policy, task.credentialPolicyId())) return List.of();
            List<ScheduledCredentialValue> values = new ArrayList<>();
            for (int i = 0; i < secrets.size(); i++) values.add(new ScheduledCredentialValue(accounts.get(i), new String(secrets.get(i))));
            return values;
        }
        @Override public List<ScheduledTask> findByCredentialAccount(String owner, String policy, String account) {
            return schedules.findByCredentialAccount(owner, policy, account);
        }
    }
}
