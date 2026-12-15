package top.sywyar.pixivdownload.schedule.execution;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.sywyar.pixivdownload.core.download.DownloadCancellation;
import top.sywyar.pixivdownload.core.download.ManualPacketExecution;
import tools.jackson.databind.ObjectMapper;
import org.springframework.core.task.TaskExecutor;
import tools.jackson.core.JacksonException;
import top.sywyar.pixivdownload.core.schedule.ScheduledPendingWork;
import top.sywyar.pixivdownload.core.schedule.ScheduledWorkStore;
import top.sywyar.pixivdownload.plugin.api.schedule.capability.ScheduleCapabilityOwner;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledCancellation;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledFailure;
import top.sywyar.pixivdownload.plugin.api.schedule.network.ScheduledNetworkRoute;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledPendingReplayPolicy;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskDefinition;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledWorkSink;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWork;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkContext;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkExecutor;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkNotificationPresentation;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkResult;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkRunStatistics;
import top.sywyar.pixivdownload.schedule.ScheduleRunQueue;
import top.sywyar.pixivdownload.schedule.persistence.ScheduleWorkPersistenceCodec;
import top.sywyar.pixivdownload.plugin.api.schedule.security.ScheduleCredentialRedactor;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 宿主拥有的有界作品协调器。内存只保留至多 {@code maxInFlight} 个 Future；每个已接受作品在 worker
 * 完成前必定已成为成功终态或已完整耐久进入 pending。
 */
final class ScheduleWorkCoordinator implements ScheduledWorkSink {
    private static final Logger LOG = LoggerFactory.getLogger(ScheduleWorkCoordinator.class);
    private static final long MAX_MANUAL_RETRY_DELAY_MS = 30_000L;

    @FunctionalInterface
    interface BatchBarrier {
        void afterAttempt(long attemptedWorkCount) throws Exception;
    }

    private final long taskId;
    private final ScheduledTaskDefinition task;
    private final ScheduledNetworkRoute route;
    private final ScheduledCancellation cancellation;
    private final ScheduledCancellation intake;
    private final ScheduleCredentialMaterial credential;
    private final ScheduledWorkStore store;
    private final ScheduleWorkPersistenceCodec persistenceCodec;
    private final ObjectMapper objectMapper;
    private final Map<String, ScheduledWorkExecutor> executors;
    private final Map<String, ScheduleCapabilityOwner> executorOwners;
    private final Map<String, Long> executorPublicationIds;
    private final ScheduleRunQueue.Run runQueue;
    private final TaskExecutor taskExecutor;
    private final ScheduleWorkAdmission concurrencyLimiter;
    private final BlockingQueue<Future<Completion>> completions = new LinkedBlockingQueue<>();
    private final int maxInFlight;
    private final Map<String, Integer> maxInFlightByType;
    private final Map<String, Integer> inFlightByType = new HashMap<>();
    private final Map<Future<Completion>, InFlightWork> inFlightWork = new HashMap<>();
    private final Map<String, Integer> consecutiveCredentialFailures = new HashMap<>();
    private final int pendingMaxAttempts;
    private final int credentialFailureLimit;
    private final long politeDelayMillis;
    private final BatchBarrier batchBarrier;
    private final Consumer<ScheduleExecutionResult.PendingExhausted> pendingExhaustedListener;
    private final Map<ScheduledWorkKey, ScheduledPendingWork> pending = new LinkedHashMap<>();
    private final Set<ScheduledWorkKey> automaticRetries = new LinkedHashSet<>();
    private long retryDelayMillis;
    private boolean replayingAutomaticRetries;
    private final Map<ScheduledWorkKey, Map<String, String>> userActions = new HashMap<>();
    private final Map<String, String> runUserActions = new HashMap<>();
    private final Set<ScheduledWorkKey> seen = new HashSet<>();
    private final Map<String, MutableStatistics> statistics = new LinkedHashMap<>();

    private int inFlight;
    private int completedWorkCount;
    private long attemptedWorkCount;
    private ScheduledExecutionException terminalFailure;
    private boolean accepting = true;
    private boolean interruptedWhileWaiting;

    ScheduleWorkCoordinator(
            long taskId,
            ScheduledTaskDefinition task,
            ScheduledNetworkRoute route,
            ScheduledCancellation cancellation,
            ScheduledCancellation intake,
            ScheduleCredentialMaterial credential,
            ScheduledWorkStore store,
            ScheduleWorkPersistenceCodec persistenceCodec,
            ObjectMapper objectMapper,
            Map<String, ScheduledWorkExecutor> executors,
            Map<String, ScheduleCapabilityOwner> executorOwners,
            Map<String, Long> executorPublicationIds,
            ScheduleRunQueue.Run runQueue,
            TaskExecutor taskExecutor,
            ScheduleWorkAdmission concurrencyLimiter,
            int maxInFlight,
            Map<String, Integer> maxInFlightByType,
            int pendingMaxAttempts,
            int credentialFailureLimit,
            long politeDelayMillis,
            BatchBarrier batchBarrier,
            Consumer<ScheduleExecutionResult.PendingExhausted> pendingExhaustedListener) {
        this.taskId = taskId;
        this.task = task;
        this.route = route;
        this.cancellation = cancellation;
        this.intake = intake;
        this.credential = credential;
        this.store = store;
        this.persistenceCodec = persistenceCodec;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
        this.executors = Map.copyOf(executors);
        this.executorOwners = Map.copyOf(executorOwners);
        this.executorPublicationIds = Map.copyOf(executorPublicationIds);
        if (!this.executors.keySet().equals(this.executorOwners.keySet())
                || !this.executors.keySet().equals(this.executorPublicationIds.keySet())
                || this.executorPublicationIds.values().stream()
                        .anyMatch(publicationId -> publicationId == null || publicationId <= 0L)) {
            throw new IllegalArgumentException(
                    "work executor identities must match executors");
        }
        this.runQueue = runQueue;
        this.taskExecutor = Objects.requireNonNull(taskExecutor, "taskExecutor");
        this.concurrencyLimiter = Objects.requireNonNull(
                concurrencyLimiter, "concurrencyLimiter");
        this.maxInFlight = Math.max(
                1, Math.min(maxInFlight, ScheduleExecutionEngine.MAX_WORK_IN_FLIGHT));
        if (maxInFlightByType == null
                || !maxInFlightByType.keySet().equals(executors.keySet())) {
            throw new IllegalArgumentException("work concurrency limits must match executors");
        }
        Map<String, Integer> limits = new LinkedHashMap<>();
        maxInFlightByType.forEach((workType, limit) -> {
            if (limit == null || limit <= 0) {
                throw new IllegalArgumentException("work concurrency limit must be positive");
            }
            limits.put(workType, Math.min(this.maxInFlight, limit));
            inFlightByType.put(workType, 0);
            consecutiveCredentialFailures.put(workType, 0);
        });
        this.maxInFlightByType = Map.copyOf(limits);
        this.pendingMaxAttempts = Math.max(1, pendingMaxAttempts);
        this.credentialFailureLimit = Math.max(1, credentialFailureLimit);
        this.politeDelayMillis = Math.max(0L, politeDelayMillis);
        this.batchBarrier = batchBarrier;
        this.pendingExhaustedListener = pendingExhaustedListener;
        for (String workType : executors.keySet()) {
            statistics.put(workType, new MutableStatistics());
        }
    }

    void loadPending(List<ScheduledPendingWork> rows) throws ScheduledExecutionException {
        for (ScheduledPendingWork row : rows) {
            ScheduledWork work;
            try {
                validatePendingRow(row);
                work = persistenceCodec.fromPendingWork(row);
                validateSubmittedWork(work);
            } catch (IllegalArgumentException failure) {
                throw new ScheduledExecutionException(
                        ScheduledFailure.Category.PAYLOAD_UNSUPPORTED,
                        "schedule.pending.payload-invalid");
            }
            if (!executors.containsKey(work.key().workType())) {
                throw new ScheduledExecutionException(
                        ScheduledFailure.Category.PAYLOAD_UNSUPPORTED,
                        "schedule.pending.work-type-unplanned");
            }
            try {
                var detail = objectMapper.readTree(row.reasonDetailJson() == null ? "{}" : row.reasonDetailJson());
                String action = detail == null ? "" : detail.path("userAction").asString("");
                if (!action.isEmpty()) {
                    if (row.acceptsUserAction(action)) {
                        userActions.put(work.key(), Map.of(row.reasonCode(), action));
                        if (detail.path("rememberForRun").asBoolean(false)) {
                            runUserActions.merge(row.reasonCode(), action, (old, next) -> old.equals(next) ? old : "");
                        }
                    }
                    // 先消费耐久授权，再执行作品；崩溃或下一轮重试不得沿用本轮批次选择。
                    row = new ScheduledPendingWork(row.taskId(), row.workType(), row.workId(), row.payloadSchema(),
                            row.payloadVersion(), row.payloadJson(), row.relationsJson(), row.presentationJson(),
                            row.reasonCode(), "{\"requiresUserAction\":true}", row.attempts(), row.firstSeenTime(), row.lastAttemptTime());
                    store.upsertPendingWork(row);
                }
            } catch (JacksonException invalid) {
                throw new ScheduledExecutionException(ScheduledFailure.Category.PAYLOAD_UNSUPPORTED,
                        "schedule.pending.payload-invalid");
            }
            pending.put(work.key(), row);
        }
    }

    /**
     * ALWAYS 来源在发现前重放全部 pending，使来源网络临时失败也不阻塞已知作品恢复；
     * REDISCOVERED_ONLY 来源只允许通过来源本轮重新提交的 key 触发重试。
     */
    void replayUnseenPending(ScheduledPendingReplayPolicy replayPolicy)
            throws ScheduledExecutionException {
        if (replayPolicy != ScheduledPendingReplayPolicy.ALWAYS) {
            return;
        }
        for (ScheduledPendingWork row : new ArrayList<>(pending.values())) {
            ensureAcceptingAndNotCancelled();
            ScheduledWork work = persistenceCodec.fromPendingWork(row);
            if (seen.contains(work.key())) {
                continue;
            }
            if (runQueue.workCancelled(work.key())) {
                store.deletePendingWork(taskId, work.key().workType(), work.key().id());
                pending.remove(work.key());
                continue;
            }
            if (!discover(work)) continue;
            if (row.attempts() >= pendingMaxAttempts && !hasUserAction(work.key(), row.reasonCode())) {
                seen.add(work.key());
                runQueue.mark(work.key(),
                        ScheduleRunQueue.STATUS_FAILED, row.reasonCode());
                continue;
            }
            submitAccepted(work, true);
        }
    }

    boolean isPending(ScheduledWorkKey key) {
        return pending.containsKey(key);
    }

    private boolean hasUserAction(ScheduledWorkKey key, String reason) {
        return userActions.getOrDefault(key, Map.of()).containsKey(reason)
                || !runUserActions.getOrDefault(reason, "").isEmpty();
    }

    @Override
    public void submit(ScheduledWork submitted) throws ScheduledExecutionException {
        ensureAcceptingAndNotCancelled();
        validateSubmittedWork(submitted);
        if (seen.contains(submitted.key()) || runQueue.alreadyResolved(submitted.key())) return;
        ScheduledPendingWork pendingRow = pending.get(submitted.key());
        ScheduledWork work = pendingRow == null
                ? submitted
                : persistenceCodec.fromPendingWork(pendingRow);
        validateSubmittedWork(work);
        if (!discover(work) || runQueue.workCancelled(work.key())) return;
        if (pendingRow != null && pendingRow.attempts() >= pendingMaxAttempts
                && !hasUserAction(work.key(), pendingRow.reasonCode())) {
            seen.add(work.key());
            runQueue.mark(work.key(),
                    ScheduleRunQueue.STATUS_FAILED, pendingRow.reasonCode());
            return;
        }
        submitAccepted(work, pendingRow != null);
    }

    @Override
    public void completeLocally(ScheduledWork work, ScheduledWorkResult result)
            throws ScheduledExecutionException {
        ensureAcceptingAndNotCancelled();
        validateSubmittedWork(work);
        if (runQueue.alreadyResolved(work.key())) return;
        result = validateResult(result);
        if (!executors.containsKey(work.key().workType())) {
            throw new ScheduledExecutionException(
                    ScheduledFailure.Category.PAYLOAD_UNSUPPORTED,
                    "schedule.work.type-unplanned");
        }
        if (!seen.add(work.key())) return;
        if (result.outcome() == ScheduledWorkResult.Outcome.COMPLETED) {
            throw new ScheduledExecutionException(
                    ScheduledFailure.Category.INTERNAL,
                    "schedule.work.local-completed-forbidden");
        }
        if (!discover(work) || runQueue.workCancelled(work.key())) return;
        store.deletePendingWork(taskId, work.key().workType(), work.key().id());
        pending.remove(work.key());
        markResult(work, result);
    }

    private void submitAccepted(ScheduledWork work, boolean retry) throws ScheduledExecutionException {
        ensureAcceptingAndNotCancelled();
        dispatchAccepted(work, retry);
    }

    private void dispatchAccepted(ScheduledWork work, boolean retry) throws ScheduledExecutionException {
        throwTerminalFailure();
        ScheduledWorkExecutor executor = executors.get(work.key().workType());
        if (executor == null) {
            throw new ScheduledExecutionException(
                    ScheduledFailure.Category.PAYLOAD_UNSUPPORTED,
                    "schedule.work.executor-unavailable");
        }
        if (!seen.add(work.key())) {
            return;
        }
        String workType = work.key().workType();
        while ((inFlight > 0 && !completions.isEmpty()) || inFlight >= maxInFlight
                || inFlightByType.get(workType) >= maxInFlightByType.get(workType)) {
            awaitOne();
            throwTerminalFailure();
        }
        Map<String, String> actions = new HashMap<>(runUserActions);
        actions.putAll(userActions.getOrDefault(work.key(), Map.of()));
        Map<String, String> actionSnapshot = Map.copyOf(actions);
        Integer previousTypeCount = inFlightByType.get(workType);
        Integer nextTypeCount = previousTypeCount + 1;
        MutableStatistics typeStatistics = statistics.get(workType);
        ScheduleWorkAdmission.Permit concurrencyPermit;
        try {
            concurrencyPermit = concurrencyLimiter.acquire(taskId, workType, maxInFlightByType.get(workType),
                    () -> intake.isCancellationRequested() || runQueue.workCancelled(work.key()));
        } catch (ScheduledExecutionException failure) {
            if (failure.category() == ScheduledFailure.Category.CANCELLED && runQueue.workCancelled(work.key())
                    && !cancellation.isCancellationRequested()) return;
            throw failure;
        }
        TrackedWorkFuture future = null;
        boolean registered = false;
        typeStatistics.attempted++;
        attemptedWorkCount++;
        try {
            Callable<Completion> executeWork = () -> executeOne(work, executor, retry, actionSnapshot);
            future = new TrackedWorkFuture(
                    ManualPacketExecution.active() ? () -> ManualPacketExecution.call(executeWork::call) : executeWork,
                    completions,
                    concurrencyPermit::close);
            inFlightWork.put(future, new InFlightWork(work, retry));
            inFlightByType.put(workType, nextTypeCount);
            inFlight++;
            registered = true;
            taskExecutor.execute(future);
        } catch (Throwable failure) {
            Error fatalFailure = fatalError(failure);
            boolean discarded = true;
            try {
                if (future != null) {
                    discarded = future.cancelBeforeStart();
                }
            } catch (Throwable cleanupFailure) {
                fatalFailure = appendFatal(fatalFailure, cleanupFailure);
            }
            // 已开始的回调仍由 drain 结算，执行器抛错不代表作品已退出。
            if (discarded) {
                if (registered) {
                    inFlight--;
                }
                try {
                    inFlightByType.put(workType, previousTypeCount);
                    inFlightWork.remove(future);
                    completions.remove(future);
                } catch (Throwable cleanupFailure) {
                    fatalFailure = appendFatal(fatalFailure, cleanupFailure);
                }
                try {
                    concurrencyPermit.close();
                } catch (Throwable cleanupFailure) {
                    fatalFailure = appendFatal(fatalFailure, cleanupFailure);
                }
                try {
                    recordCompletion(Completion.failure(work, retry, new ScheduledFailure(
                            ScheduledFailure.Category.INTERNAL,
                            "schedule.work.dispatch-failed", 0L)));
                } catch (Throwable cleanupFailure) {
                    fatalFailure = appendFatal(fatalFailure, cleanupFailure);
                }
            }
            rethrowFatal(fatalFailure);
            if (failure instanceof Error error) {
                throw error;
            }
            throw new ScheduledExecutionException(
                    ScheduledFailure.Category.INTERNAL,
                    "schedule.work.dispatch-failed");
        }
        try {
            batchBarrier.afterAttempt(attemptedWorkCount);
        } catch (CoordinatorSignal signal) {
            throw signal;
        } catch (Exception failure) {
            throw new CoordinatorSignal(failure);
        }
        sleepPolitely();
    }

    private Completion executeOne(
            ScheduledWork work,
            ScheduledWorkExecutor executor,
            boolean retry, Map<String, String> userActions) {
        ScheduledCancellation workCancellation = () -> cancellation.isCancellationRequested() || runQueue.workCancelled(work.key());
        try {
            workCancellation.throwIfCancellationRequested();
            try (var handle = credential.openHandle()) {
                ScheduledWorkContext context = new ScheduledWorkContext() {
                    @Override
                    public java.util.Optional<String> userAction(String reasonCode) {
                        return java.util.Optional.ofNullable(userActions.get(reasonCode)).filter(value -> !value.isEmpty());
                    }
                    @Override
                    public ScheduledTaskDefinition task() {
                        return task;
                    }

                    @Override
                    public ScheduledNetworkRoute route() {
                        return route;
                    }

                    @Override
                    public top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialHandle credential() {
                        return handle;
                    }

                    @Override
                    public ScheduledCancellation cancellation() {
                        return workCancellation;
                    }
                };
                try {
                    return DownloadCancellation.call(workCancellation::isCancellationRequested, () ->
                            credential.call(workCancellation::isCancellationRequested, () -> {
                        String workType = work.key().workType();
                        synchronized (runQueue) {
                            workCancellation.throwIfCancellationRequested();
                            // Checking intake here orders dispatch against a concurrent drain request.
                            if (intake.isCancellationRequested()) {
                                workCancellation.throwIfCancellationRequested();
                                return Completion.deferred(work, retry);
                            }
                            runQueue.dispatched(work.key(), executorOwners.get(workType), executorPublicationIds.get(workType));
                        }
                        workCancellation.throwIfCancellationRequested();
                        var result = concurrencyLimiter.execute(taskId, work, executorPublicationIds.get(workType), userActions,
                                workCancellation, () -> {
                                    var executed = executor.execute(work, context);
                                    return executed == null ? null : validateResult(executed);
                                });
                        return result == null
                                ? Completion.failure(work, retry, new ScheduledFailure(
                                        ScheduledFailure.Category.INTERNAL, "schedule.work.null-result", 0L))
                                : Completion.success(work, retry, validateResult(result));
                    }));
                } catch (ScheduledExecutionException failure) {
                    return Completion.failure(
                            work, retry, sanitizeFailure(failure.toFailure()));
                }
            }
        } catch (ScheduledExecutionException failure) {
            return Completion.failure(work, retry, sanitizeFailure(failure.toFailure()));
        } catch (CancellationException cancelled) {
            return Completion.failure(work, retry, ScheduledExecutionException.cancelled().toFailure());
        } catch (Throwable failure) {
            rethrowFatal(fatalError(failure));
            return Completion.failure(work, retry, new ScheduledFailure(
                    ScheduledFailure.Category.INTERNAL,
                    "schedule.work.plugin-failure", 0L));
        }
    }

    @Override
    public void drain() throws ScheduledExecutionException {
        RuntimeException drainFailure = null;
        Error fatalFailure = null;
        while (inFlight > 0) {
            try {
                awaitOne();
            } catch (VirtualMachineError | ThreadDeath failure) {
                fatalFailure = appendFatal(fatalFailure, failure);
            } catch (RuntimeException failure) {
                if (drainFailure == null) {
                    drainFailure = failure;
                }
            }
        }
        if (interruptedWhileWaiting) {
            interruptedWhileWaiting = false;
            Thread.currentThread().interrupt();
        }
        rethrowFatal(fatalFailure);
        if (drainFailure != null) {
            throw drainFailure;
        }
        throwTerminalFailure();
    }

    void replayTransientFailures() throws ScheduledExecutionException {
        if (automaticRetries.isEmpty() || intake.isCancellationRequested()) return;
        LOG.info("Manual packet automatic work retry scheduled runIdentity={} works={} delayMs={}",
                taskId, automaticRetries.size(), retryDelayMillis);
        sleepCancellable(retryDelayMillis);
        replayingAutomaticRetries = true;
        for (ScheduledWorkKey key : automaticRetries) {
            intake.throwIfCancellationRequested();
            ScheduledPendingWork row = pending.get(key);
            if (row == null || runQueue.alreadyResolved(key)) continue;
            seen.remove(key);
            dispatchAccepted(persistenceCodec.fromPendingWork(row), true);
        }
        automaticRetries.clear();
        drain();
    }

    void stopAccepting() {
        accepting = false;
    }

    long attemptedWorkCount() {
        return attemptedWorkCount;
    }

    int completedWorkCount() {
        return completedWorkCount;
    }

    Map<String, ScheduledWorkRunStatistics> statistics() {
        Map<String, ScheduledWorkRunStatistics> result = new LinkedHashMap<>();
        statistics.forEach((workType, value) -> result.put(workType, value.freeze()));
        return Map.copyOf(result);
    }

    private void awaitOne() {
        Future<Completion> future = null;
        InFlightWork dispatched = null;
        while (dispatched == null) {
            try {
                future = completions.take();
                dispatched = inFlightWork.remove(future);
            } catch (InterruptedException failure) {
                interruptedWhileWaiting = true;
                setTerminalFailure(ScheduledExecutionException.cancelled());
            }
        }
        Error fatalFailure = null;
        try {
            consumeCompletedFuture(future, dispatched);
        } catch (VirtualMachineError | ThreadDeath failure) {
            fatalFailure = failure;
        } finally {
            try {
                inFlight--;
                inFlightByType.computeIfPresent(
                        dispatched.work().key().workType(), (ignored, count) -> count - 1);
            } catch (Throwable cleanupFailure) {
                Error accumulated = appendFatal(fatalFailure, cleanupFailure);
                if (accumulated != null) {
                    fatalFailure = accumulated;
                } else {
                    rethrowUnchecked(cleanupFailure);
                }
            }
        }
        rethrowFatal(fatalFailure);
    }

    private void consumeCompletedFuture(
            Future<Completion> future,
            InFlightWork dispatched) {
        try {
            Completion completion = null;
            while (completion == null) {
                try {
                    completion = future.get();
                } catch (InterruptedException failure) {
                    interruptedWhileWaiting = true;
                    setTerminalFailure(ScheduledExecutionException.cancelled());
                }
            }
            recordCompletion(completion);
        } catch (ExecutionException failure) {
            Error workerFatal = fatalError(failure.getCause());
            if (workerFatal != null) {
                try {
                    recordCompletion(Completion.failure(
                            dispatched.work(), dispatched.retry(), new ScheduledFailure(
                                    ScheduledFailure.Category.INTERNAL,
                                    "schedule.work.plugin-failure", 0L)));
                } catch (Throwable cleanupFailure) {
                    workerFatal = appendFatal(workerFatal, cleanupFailure);
                }
                throw workerFatal;
            }
            ScheduledExecutionException terminal = new ScheduledExecutionException(
                    ScheduledFailure.Category.INTERNAL,
                    "schedule.work.infrastructure-failure");
            try {
                recordCompletion(Completion.failure(
                        dispatched.work(), dispatched.retry(), terminal.toFailure()));
            } finally {
                setTerminalFailure(terminal);
            }
        } catch (CancellationException failure) {
            ScheduledExecutionException terminal = new ScheduledExecutionException(
                    ScheduledFailure.Category.INTERNAL,
                    "schedule.work.infrastructure-cancelled");
            try {
                recordCompletion(Completion.failure(
                        dispatched.work(), dispatched.retry(), terminal.toFailure()));
            } finally {
                setTerminalFailure(terminal);
            }
        }
    }

    private static Error appendFatal(Error first, Throwable failure) {
        Error fatal = fatalError(failure);
        if (fatal == null) {
            return first;
        }
        if (first == null) {
            return fatal;
        }
        if (first != fatal) {
            first.addSuppressed(fatal);
        }
        return first;
    }

    private static Error fatalError(Throwable failure) {
        if (failure instanceof VirtualMachineError fatal) {
            return fatal;
        }
        if (failure instanceof ThreadDeath fatal) {
            return fatal;
        }
        return null;
    }

    private static void rethrowFatal(Error fatal) {
        if (fatal != null) {
            throw fatal;
        }
    }

    private static void rethrowUnchecked(Throwable failure) {
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new IllegalStateException("schedule work completion cleanup failed");
    }

    private void recordCompletion(Completion completion) {
        ScheduledWork work = completion.work();
        String workType = work.key().workType();
        MutableStatistics typeStatistics = statistics.get(workType);
        if (completion.result() == null && completion.failure() == null) {
            typeStatistics.attempted--;
            attemptedWorkCount--;
            return;
        }
        if (completion.failure() != null && (completion.failure().category() == ScheduledFailure.Category.CANCELLED
                || completion.failure().category() == ScheduledFailure.Category.RETRYABLE_NETWORK)) {
            if (runQueue.workCancelled(work.key())) {
                store.deletePendingWork(taskId, workType, work.key().id());
                pending.remove(work.key());
                typeStatistics.skipped++;
                runQueue.mark(work.key(), ScheduleRunQueue.STATUS_CANCELLED, "batch.work.cancelled");
                return;
            }
            if (ManualPacketExecution.active() && cancellation.isCancellationRequested()) {
                // 下载包收尾会保存未完成作品；用户中断不消费该作品的重试次数。
                setTerminalFailure(ScheduledExecutionException.cancelled());
                return;
            }
        }
        if (completion.result() != null) {
            store.deletePendingWork(taskId, work.key().workType(), work.key().id());
            pending.remove(work.key());
            switch (completion.result().outcome()) {
                case COMPLETED -> {
                    typeStatistics.completed++;
                    completedWorkCount++;
                    consecutiveCredentialFailures.put(workType, 0);
                }
                case ALREADY_COMPLETED -> {
                    typeStatistics.alreadyCompleted++;
                    consecutiveCredentialFailures.put(workType, 0);
                }
                case SKIPPED -> typeStatistics.skipped++;
            }
            markResult(work, completion.result());
            return;
        }

        ScheduledFailure failure = completion.failure();
        boolean outputConflict = failure.category() == ScheduledFailure.Category.OUTPUT_CONFLICT;
        if (failure.category() == ScheduledFailure.Category.NOT_FOUND
                || outputConflict && ManualPacketExecution.active()) {
            store.deletePendingWork(taskId, work.key().workType(), work.key().id());
            pending.remove(work.key());
            typeStatistics.skipped++;
            runQueue.mark(work.key(),
                    ScheduleRunQueue.STATUS_FAILED, failure.code());
            return;
        }

        long now = System.currentTimeMillis();
        ScheduledPendingWork previous = pending.get(work.key());
        boolean requiresAction = failure.category() == ScheduledFailure.Category.USER_ACTION_REQUIRED;
        boolean credentialsExhausted = failure.category() == ScheduledFailure.Category.CREDENTIALS_EXHAUSTED;
        // 本地冲突可跨多轮保留，期间沿用已消耗的重试次数。
        boolean preserveAttempts = outputConflict || requiresAction || credentialsExhausted;
        boolean countRetry = !preserveAttempts && completion.retry() && previous != null;
        int attempts = 0;
        if (countRetry) attempts = previous.attempts() + 1;
        else if (preserveAttempts && previous != null) attempts = previous.attempts();
        Long firstSeen = previous == null ? now : previous.firstSeenTime();
        ScheduledPendingWork durable = persistenceCodec.toPendingWork(
                taskId, work, failure.code(), requiresAction ? "{\"requiresUserAction\":true}" : "{}", attempts, firstSeen,
                completion.retry() ? now : null);
        store.upsertPendingWork(durable);
        pending.put(work.key(), durable);
        typeStatistics.pending++;
        if (ManualPacketExecution.active() && !replayingAutomaticRetries && !intake.isCancellationRequested()
                && failure.category() == ScheduledFailure.Category.RETRYABLE_NETWORK
                && failure.retryAfterMillis() > 0 && failure.retryAfterMillis() <= MAX_MANUAL_RETRY_DELAY_MS
                && attempts < pendingMaxAttempts) {
            automaticRetries.add(work.key());
            retryDelayMillis = Math.max(retryDelayMillis, failure.retryAfterMillis());
            runQueue.mark(work.key(), ScheduleRunQueue.STATUS_PENDING, failure.code());
        } else {
            runQueue.mark(work.key(),
                    requiresAction || credentialsExhausted ? ScheduleRunQueue.STATUS_PAUSED : ScheduleRunQueue.STATUS_FAILED,
                    failure.code());
        }
        if (countRetry && attempts == pendingMaxAttempts) {
            ScheduledWorkNotificationPresentation presentation =
                    safeNotificationPresentation(work);
            ScheduleExecutionResult.PendingExhausted event =
                    new ScheduleExecutionResult.PendingExhausted(
                            work.key().workType(), work.key().id(), attempts, now,
                            failure.code(), presentation);
            try {
                pendingExhaustedListener.accept(event);
            } catch (RuntimeException ignored) {
                // 通知采集是 best-effort，不能改变作品耐久记账或本轮结果。
            }
        }
        switch (failure.category()) {
            case USER_ACTION_REQUIRED -> setTerminalFailure(new ScheduledExecutionException(
                    failure.category(), failure.code()));
            case CREDENTIAL_INVALID -> {
                int failureCount = consecutiveCredentialFailures.merge(
                        workType, 1, Integer::sum);
                if (failureCount >= credentialFailureLimit && terminalFailure == null) {
                    terminalFailure = new ScheduleCredentialCircuitOpenException(
                            failureCount, failure.code());
                }
            }
            case CREDENTIALS_EXHAUSTED, INVALID_DEFINITION, PAYLOAD_UNSUPPORTED, RATE_LIMITED, CHALLENGE -> setTerminalFailure(
                    new ScheduledExecutionException(
                            failure.category(), failure.code(), failure.retryAfterMillis()));
            case CANCELLED -> setTerminalFailure(ScheduledExecutionException.cancelled());
            default -> {
                // 可重试与稳定不可用失败已耐久进入 pending，允许轮末 checkpoint 门控继续。
            }
        }
    }

    private boolean discover(ScheduledWork work) {
        return concurrencyLimiter.discover(taskId, work.key(), () -> runQueue.discovered(
                work,
                executorOwners.get(work.key().workType()),
                executorPublicationIds.get(work.key().workType())));
    }

    private void markResult(ScheduledWork work, ScheduledWorkResult result) {
        String status = switch (result.outcome()) {
            case COMPLETED -> ScheduleRunQueue.STATUS_DOWNLOADED;
            case ALREADY_COMPLETED -> ScheduleRunQueue.STATUS_SKIPPED_DOWNLOADED;
            case SKIPPED -> ScheduleRunQueue.STATUS_SKIPPED_FILTER;
        };
        runQueue.markResult(work.key(), result, status, result.resultCode());
    }

    private void throwTerminalFailure() throws ScheduledExecutionException {
        if (terminalFailure != null) {
            throw terminalFailure;
        }
    }

    private void setTerminalFailure(ScheduledExecutionException failure) {
        if (terminalFailure == null) {
            terminalFailure = failure;
        }
    }

    private void sleepPolitely() throws ScheduledExecutionException {
        sleepCancellable(politeDelayMillis);
    }

    private void sleepCancellable(long remaining) throws ScheduledExecutionException {
        while (remaining > 0L) {
            intake.throwIfCancellationRequested();
            long slice = Math.min(remaining, 100L);
            try {
                Thread.sleep(slice);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw ScheduledExecutionException.cancelled();
            }
            remaining -= slice;
        }
    }

    private void ensureAcceptingAndNotCancelled() throws ScheduledExecutionException {
        if (!accepting) {
            throw ScheduledExecutionException.cancelled();
        }
        intake.throwIfCancellationRequested();
    }

    private void validateSubmittedWork(ScheduledWork work) throws ScheduledExecutionException {
        try {
            persistenceCodec.validateWork(work);
            if (containsCredentialEcho(work)) {
                throw new IllegalArgumentException("work contains active credential material");
            }
        } catch (IllegalArgumentException failure) {
            throw new ScheduledExecutionException(
                    ScheduledFailure.Category.PAYLOAD_UNSUPPORTED,
                    "schedule.work.payload-invalid");
        }
    }

    /**
     * 在精确作品执行器 publication 租约仍有效时，把插件展示投影复制为宿主纯值。
     * 普通插件失败只降级为空投影，不得反向破坏已经完成的 pending 耐久记账。
     */
    private ScheduledWorkNotificationPresentation safeNotificationPresentation(
            ScheduledWork work) {
        if (cancellation.isCancellationRequested()) {
            return ScheduledWorkNotificationPresentation.empty();
        }
        ScheduledWorkExecutor executor = executors.get(work.key().workType());
        if (executor == null) {
            return ScheduledWorkNotificationPresentation.empty();
        }
        try {
            ScheduledWorkNotificationPresentation candidate =
                    executor.notificationPresentation(work);
            if (candidate == null) {
                return ScheduledWorkNotificationPresentation.empty();
            }
            ScheduledWorkNotificationPresentation copy =
                    new ScheduledWorkNotificationPresentation(
                            candidate.displayNamespace(),
                            candidate.displayNameKey(),
                            candidate.referenceUrl());
            if (credential.containsEcho(copy.displayNamespace())
                    || credential.containsEcho(copy.displayNameKey())
                    || credential.containsEchoInPercentEncodedText(
                    copy.referenceUrl())) {
                return ScheduledWorkNotificationPresentation.empty();
            }
            return copy;
        } catch (VirtualMachineError | ThreadDeath fatal) {
            throw fatal;
        } catch (Throwable ignored) {
            return ScheduledWorkNotificationPresentation.empty();
        }
    }

    private void validatePendingRow(ScheduledPendingWork row) {
        if (credential.containsEcho(row.workType())
                || credential.containsEcho(row.workId())
                || credential.containsEcho(row.payloadSchema())
                || credential.containsEchoInJson(objectMapper, row.payloadJson())
                || credential.containsEchoInJson(objectMapper, row.relationsJson())
                || credential.containsEchoInJson(objectMapper, row.presentationJson())
                || credential.containsEcho(row.reasonCode())
                || credential.containsEchoInJson(objectMapper, row.reasonDetailJson())) {
            throw new IllegalArgumentException("pending work contains active credential material");
        }
        if (row.reasonCode() != null && !isSafeMachineCode(row.reasonCode())) {
            throw new IllegalArgumentException("pending work reason code is invalid");
        }
    }

    private boolean containsCredentialEcho(ScheduledWork work) {
        if (credential.containsEcho(work.key().workType())
                || credential.containsEcho(work.key().id())
                || credential.containsEcho(work.payloadSchema())
                || credential.containsEchoInJson(objectMapper, work.payloadJson())
                || containsCredentialEcho(work.presentation())) {
            return true;
        }
        for (var relation : work.relations()) {
            if (credential.containsEcho(relation.relationType())
                    || credential.containsEcho(relation.relationId())
                    || credential.containsEcho(relation.payloadSchema())
                    || credential.containsEchoInJson(
                            objectMapper, relation.payloadJson())) {
                return true;
            }
        }
        return false;
    }

    private boolean containsCredentialEcho(
            top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkPresentation
                    presentation) {
        if (credential.containsEcho(presentation.title())
                || credential.containsEcho(presentation.author())
                || credential.containsEcho(presentation.thumbnailReference())) {
            return true;
        }
        for (Map.Entry<String, String> entry : presentation.attributes().entrySet()) {
            if (credential.containsEcho(entry.getKey())
                    || credential.containsEcho(entry.getValue())) {
                return true;
            }
        }
        return false;
    }

    Map<ScheduledWorkKey, ScheduledWorkResult> completedWorks(String workType) {
        var owner = executorOwners.get(workType);
        var completed = new LinkedHashMap<ScheduledWorkKey, ScheduledWorkResult>();
        for (var item : runQueue.snapshot()) {
            var itemOwner = item.workExecutorOwner();
            if (item.key().workType().equals(workType) && itemOwner != null
                    && itemOwner.featurePluginId().equals(owner.featurePluginId())
                    && itemOwner.packageId().equals(owner.packageId())
                    && item.result() != null && (ScheduleRunQueue.STATUS_DOWNLOADED.equals(item.status())
                    || (ScheduleRunQueue.STATUS_SKIPPED_DOWNLOADED.equals(item.status()) && !item.result().attributes().isEmpty()))) {
                completed.put(item.key(), item.result());
            }
        }
        return Map.copyOf(completed);
    }

    void reportFinalizedWork(ScheduledWorkKey key, ScheduledWorkResult result, String resultCode)
            throws ScheduledExecutionException {
        if (result == null) throw invalidWorkResult();
        ScheduledWorkResult proposed;
        try {
            proposed = new ScheduledWorkResult(result.outcome(), resultCode, result.attributes(), result.liveStatusAvailable());
        } catch (IllegalArgumentException invalid) {
            throw invalidWorkResult();
        }
        var updated = validateResult(proposed);
        String status = updated.outcome() == ScheduledWorkResult.Outcome.ALREADY_COMPLETED
                ? ScheduleRunQueue.STATUS_SKIPPED_DOWNLOADED : ScheduleRunQueue.STATUS_DOWNLOADED;
        runQueue.markResult(key, updated, status, updated.resultCode());
    }

    private ScheduledWorkResult validateResult(ScheduledWorkResult result)
            throws ScheduledExecutionException {
        if (result == null || !isSafeMachineCode(result.resultCode())
                || credential.containsEcho(result.resultCode())
                || result.attributes().size() > 16) {
            throw invalidWorkResult();
        }
        int totalBytes = 0;
        for (Map.Entry<String, String> entry : result.attributes().entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || value == null
                    || !key.matches("[A-Za-z][A-Za-z0-9._-]{0,63}")
                    || credential.containsEcho(key)
                    || credential.containsEcho(value)
                    || ScheduleCredentialRedactor.isSensitiveFieldName(key)
                    || (ScheduleCredentialRedactor.isSensitiveMetadataFieldName(key)
                    && !ScheduleCredentialRedactor.isSafeMetadataValue(key, value))
                    || ScheduleCredentialRedactor.containsCredentialMaterial(value)) {
                throw invalidWorkResult();
            }
            int keyBytes = key.getBytes(StandardCharsets.UTF_8).length;
            int valueBytes = value.getBytes(StandardCharsets.UTF_8).length;
            totalBytes += keyBytes + valueBytes;
            if (valueBytes > 4_096 || totalBytes > 16_384) {
                throw invalidWorkResult();
            }
        }
        return new ScheduledWorkResult(
                result.outcome(), result.resultCode(), result.attributes(),
                result.liveStatusAvailable());
    }

    private static ScheduledExecutionException invalidWorkResult() {
        return new ScheduledExecutionException(
                ScheduledFailure.Category.PAYLOAD_UNSUPPORTED,
                "schedule.work.invalid-result");
    }

    private ScheduledFailure sanitizeFailure(ScheduledFailure failure) {
        String code = failure.code();
        if (isSafeMachineCode(code) && !credential.containsEcho(code)) {
            return new ScheduledFailure(
                    failure.category(), code, failure.retryAfterMillis());
        }
        return new ScheduledFailure(
                ScheduledFailure.Category.INTERNAL,
                "schedule.work.invalid-failure-code",
                0L);
    }

    private static boolean isSafeMachineCode(String code) {
        return code != null
                && code.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                && !ScheduleCredentialRedactor.containsCredentialMaterial(code);
    }

    static final class CoordinatorSignal extends RuntimeException {
        private final Exception failure;

        CoordinatorSignal(Exception failure) {
            super(failure.getMessage(), null, false, false);
            this.failure = failure;
        }

        Exception failure() {
            return failure;
        }
    }

    record InFlightWork(ScheduledWork work, boolean retry) {
    }

    /**
     * 直接交给宿主 {@link TaskExecutor} 的 Future。排队期取消立即发布；运行期取消则等 callable 真正退出后发布，
     * 防止协调器在插件行为仍运行时提前释放执行租约。
     */
    private static final class TrackedWorkFuture extends FutureTask<Completion> {
        private final BlockingQueue<Future<Completion>> completionQueue;
        private final Runnable completionAction;
        private final AtomicBoolean completionPublished = new AtomicBoolean();
        private final Object lifecycleMonitor = new Object();
        private boolean runStarted;
        private boolean runFinished;

        private TrackedWorkFuture(
                Callable<Completion> callable,
                BlockingQueue<Future<Completion>> completionQueue,
                Runnable completionAction) {
            super(callable);
            this.completionQueue = completionQueue;
            this.completionAction = completionAction;
        }

        private boolean cancelBeforeStart() {
            synchronized (lifecycleMonitor) {
                if (runStarted) {
                    return false;
                }
                cancel(false);
                return true;
            }
        }

        @Override
        public void run() {
            synchronized (lifecycleMonitor) {
                if (runStarted || isCancelled()) {
                    return;
                }
                runStarted = true;
            }
            try {
                super.run();
            } finally {
                boolean publishCancelled;
                synchronized (lifecycleMonitor) {
                    runFinished = true;
                    publishCancelled = isCancelled();
                }
                if (publishCancelled) {
                    publishCompletion();
                }
            }
        }

        @Override
        protected void done() {
            boolean publishNow;
            synchronized (lifecycleMonitor) {
                publishNow = !isCancelled() || !runStarted || runFinished;
            }
            if (publishNow) {
                publishCompletion();
            }
        }

        private void publishCompletion() {
            if (completionPublished.compareAndSet(false, true)) {
                try {
                    completionAction.run();
                } finally {
                    completionQueue.add(this);
                }
            }
        }
    }

    private record Completion(
            ScheduledWork work,
            boolean retry,
            ScheduledWorkResult result,
            ScheduledFailure failure
    ) {
        static Completion deferred(ScheduledWork work, boolean retry) {
            return new Completion(work, retry, null, null);
        }

        static Completion success(ScheduledWork work, boolean retry, ScheduledWorkResult result) {
            return new Completion(work, retry, result, null);
        }

        static Completion failure(ScheduledWork work, boolean retry, ScheduledFailure failure) {
            return new Completion(work, retry, null, failure);
        }
    }

    private static final class MutableStatistics {
        private long attempted;
        private long completed;
        private long alreadyCompleted;
        private long skipped;
        private long pending;

        ScheduledWorkRunStatistics freeze() {
            return new ScheduledWorkRunStatistics(
                    attempted, completed, alreadyCompleted, skipped, pending);
        }
    }
}
