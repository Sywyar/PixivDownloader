package top.sywyar.pixivdownload.schedule.execution;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.core.task.TaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import top.sywyar.pixivdownload.core.download.ManualPacketExecution;
import top.sywyar.pixivdownload.core.schedule.ScheduledPendingWork;
import top.sywyar.pixivdownload.core.schedule.ScheduledTaskStore;
import top.sywyar.pixivdownload.plugin.api.schedule.capability.ScheduleCapabilityOwner;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledFailure;
import top.sywyar.pixivdownload.plugin.api.schedule.network.ScheduledNetworkRoute;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskDefinition;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskPresentation;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWork;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkContext;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkExecutor;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkNotificationPresentation;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkPresentation;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkResult;
import top.sywyar.pixivdownload.schedule.ScheduleRunQueue;
import top.sywyar.pixivdownload.schedule.persistence.ScheduleWorkPersistenceCodec;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("计划任务作品协调器生命周期")
class ScheduleWorkCoordinatorTest {

    private static final String ILLUST = "illust";

    @Test
    @Timeout(10)
    @DisplayName("同一作品线程只在执行手动包时绑定手动标记")
    void manualPacketScopeFollowsDispatchAndEndsBeforeScheduledWork() throws Exception {
        List<Boolean> observed = new ArrayList<>();
        var executors = Map.of(ILLUST, executor(ILLUST, (work, context) -> {
            observed.add(ManualPacketExecution.active());
            return ScheduledWorkResult.completed();
        }));
        try (var pool = Executors.newSingleThreadExecutor()) {
            var manual = coordinator(store(), executors, pool::execute, 5);
            ManualPacketExecution.call(() -> {
                manual.submit(work(ILLUST, "1"));
                return null;
            });
            manual.drain();

            var scheduled = coordinator(store(), executors, pool::execute, 5);
            scheduled.submit(work(ILLUST, "2"));
            scheduled.drain();
        }
        assertThat(observed).containsExactly(true, false);
    }

    @Test @DisplayName("凭据候选耗尽时耐久保留作品并停止发现，不消耗作品重试次数")
    void credentialExhaustionStopsWithoutSpendingWorkRetry() throws Exception {
        ScheduledTaskStore store = store();
        ScheduleWorkCoordinator coordinator = coordinator(store,
                Map.of("illust", executor("illust", (work, context) -> {
                    throw ScheduledExecutionException.credentialsUnavailable(120_000);
                })), new SyncTaskExecutor(), 5);
        coordinator.submit(work("illust", "1"));
        assertThatThrownBy(coordinator::drain).isInstanceOfSatisfying(ScheduledExecutionException.class, failure -> {
            assertThat(failure.category()).isEqualTo(ScheduledFailure.Category.CREDENTIALS_EXHAUSTED);
            assertThat(failure.retryAfterMillis()).isEqualTo(120_000);
        });
        verify(store).upsertPendingWork(org.mockito.ArgumentMatchers.argThat(row ->
                row.attempts() == 0 && row.reasonCode().equals("ACQUISITION_CREDENTIALS_UNAVAILABLE")));
        verify(store, never()).deletePendingWork(org.mockito.ArgumentMatchers.anyLong(), any(), any());
    }

    @Test
    @DisplayName("路径待处理不消耗重试次数，整轮停止且作品保持耐久记录")
    void userActionSuspendsWithoutSpendingRetryBudget() throws Exception {
        ScheduledTaskStore store = store();
        ScheduleWorkCoordinator coordinator = coordinator(store,
                Map.of("illust", executor("illust", (work, context) -> {
                    throw new ScheduledExecutionException(ScheduledFailure.Category.USER_ACTION_REQUIRED,
                            "DOWNLOAD_PATH_ACTION_REQUIRED");
                })), new SyncTaskExecutor(), 5);
        coordinator.submit(work("illust", "1"));
        assertThatThrownBy(coordinator::drain).isInstanceOfSatisfying(ScheduledExecutionException.class,
                failure -> assertThat(failure.category()).isEqualTo(ScheduledFailure.Category.USER_ACTION_REQUIRED));
        verify(store).upsertPendingWork(org.mockito.ArgumentMatchers.argThat(row ->
                row.attempts() == 0 && row.reasonDetailJson().equals("{\"requiresUserAction\":true}")));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"DOWNLOAD_PATH_ACTION_REQUIRED,TRUNCATE,TRUNCATE",
            "DOWNLOAD_PATH_ACTION_REQUIRED,TRUNCAT,ASK", "DOWNLOAD_PATH_ACTION_REQUIRED,ASK,ASK",
            "provider.needs-choice,ARCHIVE,ARCHIVE"})
    @DisplayName("记住的选择只作用于当前运行，先消费耐久授权再执行")
    void rememberedChoiceIsConsumedAndDoesNotLeakToNextRun(String reason, String action, String expected) throws Exception {
        ScheduledTaskStore store = store();
        List<String> actions = new ArrayList<>();
        var executors = Map.of("illust", executor("illust", (work, context) -> {
            actions.add(context.userAction(reason).orElse("ASK"));
            return ScheduledWorkResult.completed();
        }));
        var row = new ScheduleWorkPersistenceCodec(JsonMapper.builderWithJackson2Defaults().build()).toPendingWork(1L, work("illust", "1"),
                reason, "{\"requiresUserAction\":false,\"userAction\":\"" + action + "\",\"rememberForRun\":true}",
                0, 1L, null);
        ScheduleWorkCoordinator first = coordinator(store, executors, new SyncTaskExecutor(), 5);
        first.loadPending(List.of(row));
        verify(store).upsertPendingWork(org.mockito.ArgumentMatchers.argThat(consumed ->
                consumed.reasonDetailJson().equals("{\"requiresUserAction\":true}")));
        first.submit(work("illust", "1"));
        first.submit(work("illust", "2"));
        first.drain();
        ScheduleWorkCoordinator next = coordinator(store, executors, new SyncTaskExecutor(), 5);
        next.submit(work("illust", "3"));
        next.drain();
        assertThat(actions).containsExactly(expected, expected, "ASK");
    }
    private static final String NOVEL = "novel";
    private static final ScheduleCapabilityOwner WORK_OWNER =
            new ScheduleCapabilityOwner("fixture", "fixture", 1L);

    @Test
    @Timeout(5)
    @DisplayName("排队 Future 被取消后立即进入 completion、耐久 pending 且 drain 不挂起")
    void queuedCancellationCompletesAndPersistsPending() throws Exception {
        ScheduledTaskStore store = store();
        AtomicInteger executions = new AtomicInteger();
        AtomicReference<Runnable> queued = new AtomicReference<>();
        ScheduleWorkCoordinator coordinator = coordinator(
                store,
                Map.of(ILLUST, executor(ILLUST, (work, context) -> {
                    executions.incrementAndGet();
                    return ScheduledWorkResult.completed();
                })),
                queued::set,
                5);

        coordinator.submit(work(ILLUST, "1"));

        assertThat(queued.get()).isInstanceOf(Future.class);
        assertThat(((Future<?>) queued.get()).cancel(true)).isTrue();
        assertThatThrownBy(coordinator::drain)
                .isInstanceOfSatisfying(
                        ScheduledExecutionException.class,
                        failure -> assertThat(failure.code())
                                .isEqualTo("schedule.work.infrastructure-cancelled"));
        assertThat(executions).hasValue(0);
        verify(store).upsertPendingWork(argThatPending(
                ILLUST, "1", "schedule.work.infrastructure-cancelled"));
    }

    @Test
    @Timeout(10)
    @DisplayName("运行中 Future 被取消后等待插件 callable 真正退出才发布 completion")
    void runningCancellationWaitsForCallableExit() throws Exception {
        ScheduledTaskStore store = store();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch pluginExited = new CountDownLatch(1);
        CountDownLatch drainFinished = new CountDownLatch(1);
        AtomicReference<Runnable> submitted = new AtomicReference<>();
        AtomicReference<Throwable> drainFailure = new AtomicReference<>();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        ExecutorService drainer = Executors.newSingleThreadExecutor();
        TaskExecutor taskExecutor = task -> {
            submitted.set(task);
            worker.execute(task);
        };
        ScheduleWorkCoordinator coordinator = coordinator(
                store,
                Map.of(ILLUST, executor(ILLUST, (work, context) -> {
                    entered.countDown();
                    try {
                        boolean released = false;
                        while (!released) {
                            try {
                                released = release.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException failure) {
                                interrupted.countDown();
                            }
                        }
                        return ScheduledWorkResult.completed();
                    } finally {
                        pluginExited.countDown();
                    }
                })),
                taskExecutor,
                5);
        try {
            coordinator.submit(work(ILLUST, "2"));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(((Future<?>) submitted.get()).cancel(true)).isTrue();
            assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();

            drainer.execute(() -> {
                try {
                    coordinator.drain();
                } catch (Throwable failure) {
                    drainFailure.set(failure);
                } finally {
                    drainFinished.countDown();
                }
            });
            assertThat(drainFinished.await(150, TimeUnit.MILLISECONDS)).isFalse();

            release.countDown();
            assertThat(pluginExited.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(drainFinished.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(drainFailure.get())
                    .isInstanceOfSatisfying(
                            ScheduledExecutionException.class,
                            failure -> assertThat(failure.code())
                                    .isEqualTo("schedule.work.infrastructure-cancelled"));
            verify(store).upsertPendingWork(argThatPending(
                    ILLUST, "2", "schedule.work.infrastructure-cancelled"));
        } finally {
            release.countDown();
            worker.shutdownNow();
            drainer.shutdownNow();
            worker.awaitTermination(5, TimeUnit.SECONDS);
            drainer.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    @Timeout(5)
    @DisplayName("基础设施 Future 异常先按 dispatch 元数据耐久 pending 再归零在途计数")
    @SuppressWarnings({"rawtypes", "unchecked"})
    void exceptionalFuturePersistsPendingBeforeReleasingCapacity() {
        ScheduledTaskStore store = store();
        ScheduleWorkCoordinator coordinator = coordinator(
                store,
                Map.of(ILLUST, executor(
                        ILLUST, (work, context) -> ScheduledWorkResult.completed())),
                new SyncTaskExecutor(),
                5);
        ScheduledWork work = work(ILLUST, "3");
        FutureTask<Object> failed = new FutureTask<>(() -> {
            throw new IllegalStateException("executor infrastructure failed");
        });
        failed.run();

        BlockingQueue completions = (BlockingQueue) ReflectionTestUtils.getField(
                coordinator, "completions");
        Map inFlightWork = (Map) ReflectionTestUtils.getField(coordinator, "inFlightWork");
        Map<String, Integer> inFlightByType = (Map<String, Integer>) ReflectionTestUtils.getField(
                coordinator, "inFlightByType");
        assertThat(completions).isNotNull();
        assertThat(inFlightWork).isNotNull();
        assertThat(inFlightByType).isNotNull();
        inFlightWork.put(failed, new ScheduleWorkCoordinator.InFlightWork(work, false));
        inFlightByType.put(ILLUST, 1);
        ReflectionTestUtils.setField(coordinator, "inFlight", 1);
        completions.add(failed);

        assertThatThrownBy(coordinator::drain)
                .isInstanceOfSatisfying(
                        ScheduledExecutionException.class,
                        failure -> assertThat(failure.code())
                                .isEqualTo("schedule.work.infrastructure-failure"));
        verify(store).upsertPendingWork(argThatPending(
                ILLUST, "3", "schedule.work.infrastructure-failure"));
        assertThat(ReflectionTestUtils.getField(coordinator, "inFlight")).isEqualTo(0);
        assertThat(inFlightByType).containsEntry(ILLUST, 0);
    }

    @Test
    @DisplayName("作品 worker 的 VMError 与 ThreadDeath 在排空后原样传播并归零容量")
    void workerFatalsPropagateAfterDrainAndReleaseCapacity() throws Exception {
        List<Error> fatals = List.of(
                new TestVirtualMachineError("fixture worker vm error"),
                new ThreadDeath());
        int sequence = 0;
        for (Error fatal : fatals) {
            String workId = "fatal-" + sequence++;
            ScheduledTaskStore store = store();
            ScheduleWorkConcurrencyLimiter limiter = new ScheduleWorkConcurrencyLimiter();
            ScheduleWorkCoordinator coordinator = coordinator(
                    store,
                    Map.of(ILLUST, executor(ILLUST, (work, context) -> {
                        throw fatal;
                    })),
                    new SyncTaskExecutor(),
                    5,
                    limiter,
                    1);

            coordinator.submit(work(ILLUST, workId));
            Throwable observed = catchThrowable(coordinator::drain);

            assertThat(observed).isSameAs(fatal);
            verify(store).upsertPendingWork(argThatPending(
                    ILLUST, workId, "schedule.work.plugin-failure"));
            assertCoordinatorAccountingCleared(coordinator, limiter);
            ScheduleRunQueue.Run queue = (ScheduleRunQueue.Run) ReflectionTestUtils.getField(
                    coordinator, "runQueue");
            assertThat(queue).isNotNull();
            assertThat(queue.snapshot()).singleElement().satisfies(item -> {
                assertThat(item.key().id()).isEqualTo(workId);
                assertThat(item.status()).isEqualTo(ScheduleRunQueue.STATUS_FAILED);
                assertThat(item.message()).isEqualTo("schedule.work.plugin-failure");
            });
        }
    }

    @Test
    @DisplayName("多个 worker fatal 按完成顺序保留首错与 suppressed 并排空全部作品")
    void multipleWorkerFatalsPreserveCompletionOrderAfterFullDrain() throws Exception {
        TestVirtualMachineError firstFatal = new TestVirtualMachineError("fixture first worker fatal");
        ThreadDeath secondFatal = new ThreadDeath();
        List<Runnable> queued = new ArrayList<>();
        ScheduledTaskStore store = store();
        ScheduleWorkConcurrencyLimiter limiter = new ScheduleWorkConcurrencyLimiter();
        ScheduleWorkCoordinator coordinator = coordinator(
                store,
                Map.of(ILLUST, executor(ILLUST, (work, context) -> {
                    if ("first".equals(work.key().id())) {
                        throw firstFatal;
                    }
                    throw secondFatal;
                })),
                queued::add,
                5,
                limiter,
                2);

        coordinator.submit(work(ILLUST, "first"));
        coordinator.submit(work(ILLUST, "second"));
        assertThat(queued).hasSize(2);
        queued.get(0).run();
        queued.get(1).run();

        Throwable observed = catchThrowable(coordinator::drain);

        assertThat(observed).isSameAs(firstFatal);
        assertThat(observed.getSuppressed()).containsExactly(secondFatal);
        verify(store, times(2)).upsertPendingWork(any());
        assertCoordinatorAccountingCleared(coordinator, limiter);
        ScheduleRunQueue.Run queue = (ScheduleRunQueue.Run) ReflectionTestUtils.getField(
                coordinator, "runQueue");
        assertThat(queue).isNotNull();
        assertThat(queue.snapshot())
                .extracting(ScheduleRunQueue.Item::status)
                .containsExactly(
                        ScheduleRunQueue.STATUS_FAILED,
                        ScheduleRunQueue.STATUS_FAILED);
    }

    @Test
    @DisplayName("fatal 作品记账失败不替换 worker 首错且仅追加后续 fatal")
    void fatalCompletionRecordingCannotReplaceWorkerFatal() throws Exception {
        TestVirtualMachineError ordinaryWorkerFatal =
                new TestVirtualMachineError("fixture worker fatal with ordinary cleanup failure");
        ScheduledTaskStore ordinaryStore = store();
        when(ordinaryStore.upsertPendingWork(any()))
                .thenThrow(new IllegalStateException("fixture ordinary persistence failure"));
        ScheduleWorkConcurrencyLimiter ordinaryLimiter = new ScheduleWorkConcurrencyLimiter();
        ScheduleWorkCoordinator ordinaryCoordinator = coordinator(
                ordinaryStore,
                Map.of(ILLUST, executor(ILLUST, (work, context) -> {
                    throw ordinaryWorkerFatal;
                })),
                new SyncTaskExecutor(),
                5,
                ordinaryLimiter,
                1);

        ordinaryCoordinator.submit(work(ILLUST, "ordinary-cleanup"));
        Throwable ordinaryObserved = catchThrowable(ordinaryCoordinator::drain);

        assertThat(ordinaryObserved).isSameAs(ordinaryWorkerFatal);
        assertThat(ordinaryObserved.getSuppressed()).isEmpty();
        assertCoordinatorAccountingCleared(ordinaryCoordinator, ordinaryLimiter);

        TestVirtualMachineError fatalWorker =
                new TestVirtualMachineError("fixture worker fatal with fatal cleanup failure");
        ThreadDeath fatalCleanup = new ThreadDeath();
        ScheduledTaskStore fatalStore = store();
        when(fatalStore.upsertPendingWork(any())).thenThrow(fatalCleanup);
        ScheduleWorkConcurrencyLimiter fatalLimiter = new ScheduleWorkConcurrencyLimiter();
        ScheduleWorkCoordinator fatalCoordinator = coordinator(
                fatalStore,
                Map.of(ILLUST, executor(ILLUST, (work, context) -> {
                    throw fatalWorker;
                })),
                new SyncTaskExecutor(),
                5,
                fatalLimiter,
                1);

        fatalCoordinator.submit(work(ILLUST, "fatal-cleanup"));
        Throwable fatalObserved = catchThrowable(fatalCoordinator::drain);

        assertThat(fatalObserved).isSameAs(fatalWorker);
        assertThat(fatalObserved.getSuppressed()).containsExactly(fatalCleanup);
        assertCoordinatorAccountingCleared(fatalCoordinator, fatalLimiter);
    }

    @Test
    @DisplayName("TaskExecutor 接纳前抛 fatal 时归还 permit 且不遗留 completion")
    void taskExecutorFatalBeforeAcceptanceReleasesDispatchResources() throws Exception {
        TestVirtualMachineError fatal = new TestVirtualMachineError("fixture dispatch fatal");
        ScheduledTaskStore store = store();
        ScheduleWorkConcurrencyLimiter limiter = new ScheduleWorkConcurrencyLimiter();
        ScheduleWorkCoordinator coordinator = coordinator(
                store,
                Map.of(ILLUST, executor(
                        ILLUST, (work, context) -> ScheduledWorkResult.completed())),
                ignored -> {
                    throw fatal;
                },
                5,
                limiter,
                1);

        Throwable observed = catchThrowable(() -> coordinator.submit(work(ILLUST, "dispatch")));

        assertThat(observed).isSameAs(fatal);
        verify(store).upsertPendingWork(argThatPending(
                ILLUST, "dispatch", "schedule.work.dispatch-failed"));
        assertCoordinatorAccountingCleared(coordinator, limiter);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(5)
    @DisplayName("在途登记失败不派发作品，撤回部分登记并允许后续作品使用容量")
    void accountingFailurePreventsDispatchAndReleasesCapacity(boolean insertedBeforeFailure) throws Exception {
        TestVirtualMachineError fatal = new TestVirtualMachineError("fixture accounting fatal");
        ScheduledTaskStore store = store();
        ScheduleWorkConcurrencyLimiter limiter = new ScheduleWorkConcurrencyLimiter();
        AtomicInteger executions = new AtomicInteger();
        ScheduleWorkCoordinator coordinator = coordinator(
                store,
                Map.of(ILLUST, executor(ILLUST, (work, context) -> {
                    executions.incrementAndGet();
                    return ScheduledWorkResult.completed();
                })),
                new SyncTaskExecutor(), 5, limiter, 1);
        Map<Future<?>, ScheduleWorkCoordinator.InFlightWork> failingRegistration = new HashMap<>() {
            private boolean failed;

            @Override
            public ScheduleWorkCoordinator.InFlightWork put(
                    Future<?> future, ScheduleWorkCoordinator.InFlightWork work) {
                if (!failed) {
                    failed = true;
                    if (insertedBeforeFailure) {
                        super.put(future, work);
                    }
                    throw fatal;
                }
                return super.put(future, work);
            }
        };
        ReflectionTestUtils.setField(coordinator, "inFlightWork", failingRegistration);

        assertThat(catchThrowable(() -> coordinator.submit(work(ILLUST, "rejected")))).isSameAs(fatal);
        assertThat(executions).hasValue(0);
        assertCoordinatorAccountingCleared(coordinator, limiter);
        coordinator.drain();
        verify(store).upsertPendingWork(argThatPending(ILLUST, "rejected", "schedule.work.dispatch-failed"));

        coordinator.submit(work(ILLUST, "next"));
        coordinator.drain();
        assertThat(executions).hasValue(1);
        assertThat(coordinator.completedWorkCount()).isEqualTo(1);
        assertCoordinatorAccountingCleared(coordinator, limiter);
    }

    @Test
    @DisplayName("执行器入队后报错会撤销尚未开始的作品，迟到执行不产生副作用")
    void executorFailureAfterQueueingCancelsUnstartedWork() {
        AtomicReference<Runnable> queued = new AtomicReference<>();
        AtomicInteger executions = new AtomicInteger();
        ScheduledTaskStore store = store();
        ScheduleWorkConcurrencyLimiter limiter = new ScheduleWorkConcurrencyLimiter();
        ScheduleWorkCoordinator coordinator = coordinator(
                store,
                Map.of(ILLUST, executor(ILLUST, (work, context) -> {
                    executions.incrementAndGet();
                    return ScheduledWorkResult.completed();
                })),
                task -> {
                    queued.set(task);
                    throw new IllegalStateException("fixture executor failure after queueing");
                },
                5, limiter, 1);

        assertThatThrownBy(() -> coordinator.submit(work(ILLUST, "queued")))
                .isInstanceOfSatisfying(ScheduledExecutionException.class,
                        failure -> assertThat(failure.code()).isEqualTo("schedule.work.dispatch-failed"));
        queued.get().run();
        assertThat(executions).hasValue(0);
        verify(store).upsertPendingWork(argThatPending(ILLUST, "queued", "schedule.work.dispatch-failed"));
        assertCoordinatorAccountingCleared(coordinator, limiter);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(10)
    @DisplayName("执行器在作品开始后报错仍等待实际退出，并按作品结果结算")
    void executorFailureAfterStartRetainsWorkUntilCompletion(boolean workerFails) throws Exception {
        TestVirtualMachineError dispatchFatal = new TestVirtualMachineError("fixture executor failure after start");
        TestVirtualMachineError workerFatal = new TestVirtualMachineError("fixture worker failure");
        ScheduledTaskStore store = store();
        ScheduleWorkConcurrencyLimiter limiter = new ScheduleWorkConcurrencyLimiter();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        ExecutorService drainer = Executors.newSingleThreadExecutor();
        ScheduleWorkCoordinator coordinator = coordinator(
                store,
                Map.of(ILLUST, executor(ILLUST, (work, context) -> {
                    entered.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) {
                            throw new AssertionError("fixture worker was not released");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw ScheduledExecutionException.cancelled();
                    }
                    if (workerFails) {
                        throw workerFatal;
                    }
                    return ScheduledWorkResult.completed();
                })),
                task -> {
                    worker.execute(task);
                    try {
                        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                    throw dispatchFatal;
                },
                5, limiter, 1);
        try {
            assertThat(catchThrowable(() -> coordinator.submit(work(ILLUST, "running")))).isSameAs(dispatchFatal);
            verify(store, never()).upsertPendingWork(any());
            Future<Throwable> drained = drainer.submit(() -> catchThrowable(coordinator::drain));
            assertThatThrownBy(() -> drained.get(150, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            assertThat((Map<?, ?>) ReflectionTestUtils.getField(limiter, "states")).isNotEmpty();

            release.countDown();
            assertThat(drained.get(5, TimeUnit.SECONDS)).isSameAs(workerFails ? workerFatal : null);
            assertThat(coordinator.completedWorkCount()).isEqualTo(workerFails ? 0 : 1);
            if (workerFails) {
                verify(store).upsertPendingWork(argThatPending(ILLUST, "running", "schedule.work.plugin-failure"));
            } else {
                verify(store, never()).upsertPendingWork(any());
                verify(store).deletePendingWork(1L, ILLUST, "running");
            }
            assertCoordinatorAccountingCleared(coordinator, limiter);
        } finally {
            release.countDown();
            worker.shutdownNow();
            drainer.shutdownNow();
            worker.awaitTermination(5, TimeUnit.SECONDS);
            drainer.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("同步执行完成后的派发异常保留真实结果，不重复写入待重试作品")
    void executorFailureAfterInlineCompletionPreservesResult() throws Exception {
        ScheduledTaskStore store = store();
        ScheduleWorkConcurrencyLimiter limiter = new ScheduleWorkConcurrencyLimiter();
        ScheduleWorkCoordinator coordinator = coordinator(
                store,
                Map.of(ILLUST, executor(ILLUST, (work, context) -> ScheduledWorkResult.completed())),
                task -> {
                    task.run();
                    throw new IllegalStateException("fixture executor failure after completion");
                },
                5, limiter, 1);

        assertThatThrownBy(() -> coordinator.submit(work(ILLUST, "completed")))
                .isInstanceOfSatisfying(ScheduledExecutionException.class,
                        failure -> assertThat(failure.code()).isEqualTo("schedule.work.dispatch-failed"));
        coordinator.drain();

        assertThat(coordinator.completedWorkCount()).isEqualTo(1);
        verify(store, never()).upsertPendingWork(any());
        verify(store).deletePendingWork(1L, ILLUST, "completed");
        assertCoordinatorAccountingCleared(coordinator, limiter);
    }

    @Test
    @DisplayName("协调器原样保存第三方作品展示与已校验结果而不解释插件属性")
    void coordinatorStoresNeutralPresentationAndValidatedResult() throws Exception {
        String workType = "third-party.text";
        ScheduledWorkResult result = new ScheduledWorkResult(
                ScheduledWorkResult.Outcome.COMPLETED,
                "third-party.completed",
                Map.of(
                        "title", "执行结果标题",
                        "xRestrict", "2",
                        "autoTranslateSubmitted", "true",
                        "privatePhase", "indexing"),
                true);
        ScheduleWorkCoordinator coordinator = coordinator(
                store(),
                Map.of(workType, executor(workType, (work, context) -> result)),
                new SyncTaskExecutor(),
                5);
        ScheduledWork submitted = new ScheduledWork(
                new ScheduledWorkKey(workType, "opaque/id"),
                "third-party.work",
                1,
                "{}",
                new ScheduledWorkPresentation(
                        "来源标题",
                        "来源作者",
                        "thumbnail-ref",
                        Map.of("sourceHint", "text")),
                List.of());

        coordinator.submit(submitted);
        coordinator.drain();

        ScheduleRunQueue.Run run = (ScheduleRunQueue.Run) ReflectionTestUtils.getField(
                coordinator, "runQueue");
        assertThat(run).isNotNull();
        assertThat(run.snapshot()).singleElement().satisfies(item -> {
            assertThat(item.key()).isEqualTo(submitted.key());
            assertThat(item.presentation()).isEqualTo(submitted.presentation());
            assertThat(item.result()).isEqualTo(result);
            assertThat(item.result().attributes())
                    .containsEntry("title", "执行结果标题")
                    .containsEntry("autoTranslateSubmitted", "true")
                    .containsEntry("privatePhase", "indexing");
            assertThat(item.result().liveStatusAvailable()).isTrue();
            assertThat(item.status()).isEqualTo(ScheduleRunQueue.STATUS_DOWNLOADED);
            assertThat(item.message()).isEqualTo("third-party.completed");
        });
    }

    @Test
    @DisplayName("作品结果与失败码中的原始凭证回显只留下固定安全机器码")
    void workCallbackExactCredentialEchoIsNormalized() throws Exception {
        ScheduledTaskStore resultStore = store();
        ScheduleWorkCoordinator resultCoordinator = coordinator(
                resultStore,
                Map.of(ILLUST, executor(
                        ILLUST,
                        (work, context) -> new ScheduledWorkResult(
                                ScheduledWorkResult.Outcome.COMPLETED,
                                "fixture-secret",
                                Map.of()))),
                new SyncTaskExecutor(),
                5);

        resultCoordinator.submit(work(ILLUST, "result-echo"));
        assertThatThrownBy(resultCoordinator::drain)
                .isInstanceOfSatisfying(
                        ScheduledExecutionException.class,
                        failure -> assertThat(failure.code())
                                .isEqualTo("schedule.work.invalid-result"));
        verify(resultStore).upsertPendingWork(argThatPending(
                ILLUST, "result-echo", "schedule.work.invalid-result"));

        ScheduledTaskStore failureStore = store();
        ScheduleWorkCoordinator failureCoordinator = coordinator(
                failureStore,
                Map.of(ILLUST, executor(ILLUST, (work, context) -> {
                    throw new ScheduledExecutionException(
                            ScheduledFailure.Category.RETRYABLE_NETWORK,
                            "fixture-secret");
                })),
                new SyncTaskExecutor(),
                5);

        failureCoordinator.submit(work(ILLUST, "failure-echo"));
        assertThatCode(failureCoordinator::drain).doesNotThrowAnyException();
        verify(failureStore).upsertPendingWork(argThatPending(
                ILLUST, "failure-echo", "schedule.work.invalid-failure-code"));
    }

    @Test
    @DisplayName("旧 pending 中的原始凭证回显在重放前被拒绝")
    void legacyPendingCredentialEchoIsRejectedBeforeReplay() {
        ScheduleWorkCoordinator coordinator = coordinator(
                store(),
                Map.of(ILLUST, executor(
                        ILLUST, (work, context) -> ScheduledWorkResult.completed())),
                new SyncTaskExecutor(),
                5,
                new ScheduleWorkConcurrencyLimiter(),
                8,
                "sid=12345");
        ScheduledPendingWork polluted = new ScheduledPendingWork(
                1L,
                ILLUST,
                "legacy-echo",
                "fixture.work",
                1,
                "{\"wrapper\":\"{\\\"cursor\\\":12345}\"}",
                "[]",
                "{}",
                "fixture.retry",
                "{}",
                0,
                1L,
                null);

        assertThatThrownBy(() -> coordinator.loadPending(List.of(polluted)))
                .isInstanceOfSatisfying(
                        ScheduledExecutionException.class,
                        failure -> assertThat(failure.code())
                                .isEqualTo("schedule.pending.payload-invalid"));
    }

    @Test
    @DisplayName("不同作品类型的凭证失败不会合并触发熔断")
    void credentialFailuresDoNotAccumulateAcrossWorkTypes() throws Exception {
        ScheduledTaskStore store = store();
        ScheduleWorkCoordinator coordinator = coordinator(
                store,
                Map.of(
                        ILLUST, credentialFailureExecutor(ILLUST, "fixture.illust-credential"),
                        NOVEL, credentialFailureExecutor(NOVEL, "fixture.novel-credential")),
                new SyncTaskExecutor(),
                3);

        coordinator.submit(work(ILLUST, "10"));
        coordinator.submit(work(ILLUST, "11"));
        coordinator.drain();
        coordinator.submit(work(NOVEL, "20"));
        coordinator.submit(work(NOVEL, "21"));

        assertThatCode(coordinator::drain).doesNotThrowAnyException();
        verify(store, times(4)).upsertPendingWork(any());
    }

    @Test
    @DisplayName("一种作品成功只重置自身凭证失败计数而不清除另一类型累计")
    void successResetsOnlyItsOwnCredentialFailureCount() throws Exception {
        ScheduledTaskStore store = store();
        ScheduleWorkCoordinator coordinator = coordinator(
                store,
                Map.of(
                        ILLUST, credentialFailureExecutor(ILLUST, "fixture.illust-credential"),
                        NOVEL, executor(
                                NOVEL, (work, context) -> ScheduledWorkResult.completed())),
                new SyncTaskExecutor(),
                3);

        coordinator.submit(work(ILLUST, "30"));
        coordinator.submit(work(ILLUST, "31"));
        coordinator.drain();
        coordinator.submit(work(NOVEL, "40"));
        coordinator.drain();
        coordinator.submit(work(ILLUST, "32"));

        assertThatThrownBy(coordinator::drain)
                .isInstanceOfSatisfying(
                        ScheduleCredentialCircuitOpenException.class,
                        failure -> {
                            assertThat(failure.consecutiveFailures()).isEqualTo(3);
                            assertThat(failure.lastFailureCode())
                                    .isEqualTo("fixture.illust-credential");
                        });
    }

    @Test
    @Timeout(10)
    @DisplayName("多个任务共享同一作品类型限制器时进程峰值不超过执行器上限")
    void sharedLimiterCapsConcurrencyAcrossTasks() throws Exception {
        ScheduledTaskStore store = store();
        ScheduleWorkConcurrencyLimiter limiter = new ScheduleWorkConcurrencyLimiter();
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        CountDownLatch firstWave = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        ScheduledWorkExecutor executor = executor(ILLUST, (work, context) -> {
            int current = active.incrementAndGet();
            peak.accumulateAndGet(current, Math::max);
            firstWave.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new ScheduledExecutionException(
                            ScheduledFailure.Category.INTERNAL, "fixture.release-timeout");
                }
                return ScheduledWorkResult.completed();
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw ScheduledExecutionException.cancelled();
            } finally {
                active.decrementAndGet();
            }
        });
        ExecutorService workers = Executors.newFixedThreadPool(4);
        ExecutorService callers = Executors.newFixedThreadPool(2);
        TaskExecutor taskExecutor = workers::execute;
        ScheduleWorkCoordinator first = coordinator(
                store, Map.of(ILLUST, executor), taskExecutor, 5, limiter, 2);
        ScheduleWorkCoordinator second = coordinator(
                store, Map.of(ILLUST, executor), taskExecutor, 5, limiter, 2);
        try {
            Future<?> firstTask = callers.submit(() -> {
                first.submit(work(ILLUST, "task-a-1"));
                first.submit(work(ILLUST, "task-a-2"));
                first.drain();
                return null;
            });
            Future<?> secondTask = callers.submit(() -> {
                second.submit(work(ILLUST, "task-b-1"));
                second.submit(work(ILLUST, "task-b-2"));
                second.drain();
                return null;
            });

            assertThat(firstWave.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(active).hasValue(2);
            assertThat(peak).hasValue(2);

            release.countDown();
            firstTask.get(5, TimeUnit.SECONDS);
            secondTask.get(5, TimeUnit.SECONDS);
            assertThat(peak).hasValue(2);
        } finally {
            release.countDown();
            callers.shutdownNow();
            workers.shutdownNow();
            callers.awaitTermination(5, TimeUnit.SECONDS);
            workers.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static ScheduleWorkCoordinator coordinator(
            ScheduledTaskStore store,
            Map<String, ScheduledWorkExecutor> executors,
            TaskExecutor taskExecutor,
            int credentialFailureLimit) {
        return coordinator(
                store, executors, taskExecutor, credentialFailureLimit,
                new ScheduleWorkConcurrencyLimiter(), 8);
    }

    private static ScheduleWorkCoordinator coordinator(
            ScheduledTaskStore store,
            Map<String, ScheduledWorkExecutor> executors,
            TaskExecutor taskExecutor,
            int credentialFailureLimit,
            ScheduleWorkConcurrencyLimiter concurrencyLimiter,
            int workConcurrencyLimit) {
        return coordinator(
                store, executors, taskExecutor, credentialFailureLimit,
                concurrencyLimiter, workConcurrencyLimit, "fixture-secret");
    }

    @Test
    @DisplayName("pending 耐久后才在作品租约内复制安全通知展示且隔离插件失败与凭证回显")
    void pendingPresentationIsProjectedAfterPersistenceAndSanitized() throws Exception {
        ScheduledTaskStore store = store();
        Set<String> persistedIds = new HashSet<>();
        List<String> projectedBeforePersistence = new ArrayList<>();
        when(store.upsertPendingWork(any())).thenAnswer(invocation -> {
            ScheduledPendingWork row = invocation.getArgument(0);
            persistedIds.add(row.workId());
            return 1;
        });
        ScheduledWorkNotificationPresentation safePresentation =
                new ScheduledWorkNotificationPresentation(
                        "fixture", "fixture.kind", "https://example.test/works/safe");
        Map<String, ScheduledWorkExecutor> executors = Map.of(
                ILLUST, retryingExecutorWithPresentation(
                        ILLUST, safePresentation, persistedIds, projectedBeforePersistence),
                NOVEL, retryingExecutorWithPresentation(
                        NOVEL,
                        new ScheduledWorkNotificationPresentation(
                                "fixture", "fixture.kind",
                                "https://example.test/works/fixture%252Dsecret"),
                        persistedIds, projectedBeforePersistence),
                "audio", new ScheduledWorkExecutor() {
                    @Override
                    public String workType() {
                        return "audio";
                    }

                    @Override
                    public ScheduledWorkResult execute(
                            ScheduledWork work,
                            ScheduledWorkContext context) throws ScheduledExecutionException {
                        throw new ScheduledExecutionException(
                                ScheduledFailure.Category.RETRYABLE_NETWORK,
                                "fixture.retry");
                    }

                    @Override
                    public ScheduledWorkNotificationPresentation notificationPresentation(
                            ScheduledWork work) {
                        if (!persistedIds.contains(work.key().id())) {
                            projectedBeforePersistence.add(work.key().id());
                        }
                        throw new IllegalStateException("fixture projection failed");
                    }
                });
        ObjectMapper objectMapper = JsonMapper.builderWithJackson2Defaults().build();
        ScheduleWorkPersistenceCodec codec = new ScheduleWorkPersistenceCodec(objectMapper);
        List<ScheduledWork> works = List.of(
                work(ILLUST, "safe"), work(NOVEL, "secret"), work("audio", "broken"));
        List<ScheduledPendingWork> pendingRows = works.stream()
                .map(work -> codec.toPendingWork(
                        1L, work, "fixture.retry", "{}", 4, 1L, 2L))
                .toList();
        List<ScheduleExecutionResult.PendingExhausted> events = new ArrayList<>();
        ScheduleWorkCoordinator coordinator = coordinator(
                store, executors, new SyncTaskExecutor(), 5,
                new ScheduleWorkConcurrencyLimiter(), 8, "fixture-secret", events::add);

        coordinator.loadPending(pendingRows);
        for (ScheduledWork work : works) {
            coordinator.submit(work);
        }
        coordinator.drain();

        assertThat(projectedBeforePersistence).isEmpty();
        assertThat(events).hasSize(3);
        assertThat(events.stream()
                .filter(event -> ILLUST.equals(event.workType()))
                .findFirst().orElseThrow().presentation())
                .isEqualTo(safePresentation);
        assertThat(events.stream()
                .filter(event -> NOVEL.equals(event.workType()))
                .findFirst().orElseThrow().presentation())
                .isEqualTo(ScheduledWorkNotificationPresentation.empty());
        assertThat(events.stream()
                .filter(event -> "audio".equals(event.workType()))
                .findFirst().orElseThrow().presentation())
                .isEqualTo(ScheduledWorkNotificationPresentation.empty());
        verify(store, times(3)).upsertPendingWork(any());
    }

    private static ScheduleWorkCoordinator coordinator(
            ScheduledTaskStore store,
            Map<String, ScheduledWorkExecutor> executors,
            TaskExecutor taskExecutor,
            int credentialFailureLimit,
            ScheduleWorkConcurrencyLimiter concurrencyLimiter,
            int workConcurrencyLimit,
            String credentialSecret) {
        return coordinator(
                store, executors, taskExecutor, credentialFailureLimit,
                concurrencyLimiter, workConcurrencyLimit, credentialSecret,
                ignored -> {
                });
    }

    private static ScheduleWorkCoordinator coordinator(
            ScheduledTaskStore store,
            Map<String, ScheduledWorkExecutor> executors,
            TaskExecutor taskExecutor,
            int credentialFailureLimit,
            ScheduleWorkConcurrencyLimiter concurrencyLimiter,
            int workConcurrencyLimit,
            String credentialSecret,
            java.util.function.Consumer<ScheduleExecutionResult.PendingExhausted>
                    pendingExhaustedListener) {
        Map<String, Integer> limits = new LinkedHashMap<>();
        executors.keySet().forEach(workType -> limits.put(workType, workConcurrencyLimit));
        Map<String, ScheduleCapabilityOwner> owners = new LinkedHashMap<>();
        Map<String, Long> publicationIds = new LinkedHashMap<>();
        executors.keySet().forEach(workType -> {
            owners.put(workType, WORK_OWNER);
            publicationIds.put(workType, 7L);
        });
        ScheduledTaskDefinition task = new ScheduledTaskDefinition(
                1L, "fixture-source", "fixture.definition", 1, "{}",
                ScheduledTaskPresentation.empty());
        ObjectMapper objectMapper = JsonMapper.builderWithJackson2Defaults().build();
        return new ScheduleWorkCoordinator(
                1L,
                task,
                ScheduledNetworkRoute.direct(),
                () -> false,
                () -> false,
                new ScheduleCredentialMaterial(
                        credentialSecret, "fixture-reference", "account-1"),
                store,
                new ScheduleWorkPersistenceCodec(objectMapper),
                objectMapper,
                executors,
                owners,
                publicationIds,
                new ScheduleRunQueue().begin(1L),
                taskExecutor,
                concurrencyLimiter,
                8,
                limits,
                5,
                credentialFailureLimit,
                0L,
                ignored -> {
                },
                pendingExhaustedListener);
    }

    private static ScheduledTaskStore store() {
        ScheduledTaskStore store = mock(ScheduledTaskStore.class);
        when(store.upsertPendingWork(any())).thenReturn(1);
        return store;
    }

    private static ScheduledWorkExecutor credentialFailureExecutor(
            String workType,
            String failureCode) {
        return executor(workType, (work, context) -> {
            throw new ScheduledExecutionException(
                    ScheduledFailure.Category.CREDENTIAL_INVALID, failureCode);
        });
    }

    private static ScheduledWorkExecutor retryingExecutorWithPresentation(
            String workType,
            ScheduledWorkNotificationPresentation presentation,
            Set<String> persistedIds,
            List<String> projectedBeforePersistence) {
        return new ScheduledWorkExecutor() {
            @Override
            public String workType() {
                return workType;
            }

            @Override
            public ScheduledWorkResult execute(
                    ScheduledWork work,
                    ScheduledWorkContext context) throws ScheduledExecutionException {
                throw new ScheduledExecutionException(
                        ScheduledFailure.Category.RETRYABLE_NETWORK,
                        "fixture.retry");
            }

            @Override
            public ScheduledWorkNotificationPresentation notificationPresentation(
                    ScheduledWork work) {
                if (!persistedIds.contains(work.key().id())) {
                    projectedBeforePersistence.add(work.key().id());
                }
                return presentation;
            }
        };
    }

    private static ScheduledWorkExecutor executor(String workType, WorkExecution execution) {
        return new ScheduledWorkExecutor() {
            @Override
            public String workType() {
                return workType;
            }

            @Override
            public ScheduledWorkResult execute(
                    ScheduledWork work,
                    ScheduledWorkContext context) throws ScheduledExecutionException {
                return execution.execute(work, context);
            }
        };
    }

    private static ScheduledWork work(String workType, String id) {
        return new ScheduledWork(
                new ScheduledWorkKey(workType, id),
                "fixture.work", 1, "{}",
                ScheduledWorkPresentation.empty(), List.of());
    }

    private static ScheduledPendingWork argThatPending(
            String workType,
            String workId,
            String reasonCode) {
        return org.mockito.ArgumentMatchers.argThat(pending ->
                pending != null
                        && workType.equals(pending.workType())
                        && workId.equals(pending.workId())
                        && reasonCode.equals(pending.reasonCode()));
    }

    @SuppressWarnings("unchecked")
    private static void assertCoordinatorAccountingCleared(
            ScheduleWorkCoordinator coordinator,
            ScheduleWorkConcurrencyLimiter limiter) {
        assertThat(ReflectionTestUtils.getField(coordinator, "inFlight")).isEqualTo(0);
        Map<String, Integer> inFlightByType = (Map<String, Integer>) ReflectionTestUtils.getField(
                coordinator, "inFlightByType");
        Map<?, ?> inFlightWork = (Map<?, ?>) ReflectionTestUtils.getField(
                coordinator, "inFlightWork");
        BlockingQueue<?> completions = (BlockingQueue<?>) ReflectionTestUtils.getField(
                coordinator, "completions");
        Map<?, ?> limiterStates = (Map<?, ?>) ReflectionTestUtils.getField(limiter, "states");
        assertThat(inFlightByType).containsEntry(ILLUST, 0);
        assertThat(inFlightWork).isEmpty();
        assertThat(completions).isEmpty();
        assertThat(limiterStates).isEmpty();
    }

    @FunctionalInterface
    private interface WorkExecution {
        ScheduledWorkResult execute(ScheduledWork work, ScheduledWorkContext context)
                throws ScheduledExecutionException;
    }

    private static final class TestVirtualMachineError extends VirtualMachineError {
        private TestVirtualMachineError(String message) {
            super(message);
        }
    }
}
