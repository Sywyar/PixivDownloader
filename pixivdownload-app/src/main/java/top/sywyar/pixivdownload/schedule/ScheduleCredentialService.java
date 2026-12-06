package top.sywyar.pixivdownload.schedule;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.core.JacksonException;
import top.sywyar.pixivdownload.core.schedule.ScheduledTask;
import top.sywyar.pixivdownload.core.schedule.ScheduledCredentialValue;
import top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials;
import top.sywyar.pixivdownload.core.schedule.ScheduledTaskStore;
import top.sywyar.pixivdownload.core.schedule.state.ScheduleSuspendReason;
import top.sywyar.pixivdownload.plugin.api.schedule.management.ScheduleManagementException;
import top.sywyar.pixivdownload.plugin.api.schedule.capability.ScheduleCapabilityAccess;
import top.sywyar.pixivdownload.plugin.api.schedule.capability.ScheduleCapabilityLease;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialAccountActionPlan;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialAccountActionRequest;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialBindResult;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialPolicy;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialProbeResult;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialTaskPresentation;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialTaskSnapshot;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialTaskStateUpdate;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;
import top.sywyar.pixivdownload.plugin.api.schedule.guard.ScheduledGuardDecision;
import top.sywyar.pixivdownload.plugin.api.schedule.management.ScheduleCredentialPolicyView;
import top.sywyar.pixivdownload.schedule.execution.ScheduleCredentialBindingLease;
import top.sywyar.pixivdownload.schedule.execution.ScheduleExecutionEngine;

import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 宿主拥有的凭证聚合编排：secret 绑定、精确删除、策略纯值投影与账号动作 CAS。具体格式、状态和风险动作
 * 只由当前 {@link ScheduledCredentialPolicy} publication 解释。
 */
public final class ScheduleCredentialService {

    private final ScheduledTaskStore store;
    private final ScheduleRunState runState;
    private final ScheduleExecutionEngine executionEngine;
    private final ScheduleCapabilityAccess capabilities;
    private final TransactionTemplate transactions;
    private final ObjectMapper objectMapper;

    public ScheduleCredentialService(
            ScheduledTaskStore store,
            ScheduleRunState runState,
            ScheduleExecutionEngine executionEngine,
            ScheduleCapabilityAccess capabilities,
            TransactionTemplate transactions,
            ObjectMapper objectMapper) {
        this.store = Objects.requireNonNull(store, "store");
        this.runState = Objects.requireNonNull(runState, "runState");
        this.executionEngine = Objects.requireNonNull(executionEngine, "executionEngine");
        this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
        this.transactions = Objects.requireNonNull(transactions, "transactions");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    public void bind(long taskId, String secret, String expectedSourceActivationToken) {
        ScheduledTask task = requireExisting(taskId);
        requireIdle(task);
        if (secret == null || secret.isBlank()) {
            throw badRequest("schedule.error.credential-empty", "凭证无效或为空");
        }
        String normalizedSecret = secret.trim();
        List<String> candidates = AcquisitionCredentials.candidates(normalizedSecret);
        try (ScheduleCredentialBindingLease binding =
                     executionEngine.prepareCredentialBinding(
                             task, expectedSourceActivationToken)) {
            String policyOwnerPluginId = binding.policyOwnerPluginId();
            String policyId = binding.policyId();
            if (task.credentialSecretReference() != null && binding.isBindingFixed()) {
                throw fixedBinding();
            }
            rejectUnchangedSecret(taskId, policyOwnerPluginId, policyId, candidates);
            List<ScheduledCredentialBindResult> results = candidates.size() == 1
                    ? List.of(binding.probe(normalizedSecret)) : binding.probeCandidates(candidates);
            ScheduledCredentialBindResult bindResult = results.getFirst();
            var values = new ArrayList<ScheduledCredentialValue>();
            for (int index = 0; index < candidates.size(); index++) {
                var checked = results.get(index);
                if (index > 0 && (checked.probeResult().status() != ScheduledCredentialProbeResult.Status.VALID
                        || checked.postBindResult().decision().action() != ScheduledGuardDecision.Action.CONTINUE))
                    throw badRequest("schedule.error.credential-invalid", "凭证无效或暂不可用");
                values.add(new ScheduledCredentialValue(checked.probeResult().accountKey(), candidates.get(index)));
            }
            ScheduledCredentialProbeResult probe = bindResult.probeResult();
            if (probe.status() == ScheduledCredentialProbeResult.Status.INVALID) {
                throw badRequest("schedule.error.credential-invalid", "凭证无效或已失效");
            }
            if (probe.status() == ScheduledCredentialProbeResult.Status.RETRY_LATER) {
                throw badRequest(
                        "schedule.error.credential-probe-failed",
                        "暂时无法验证凭证，请检查网络后重试");
            }
            transactions.executeWithoutResult(status -> bindInTransaction(
                    task, binding, bindResult, values));
        } catch (ScheduleSourcePublicationChangedException failure) {
            throw conflict(
                    "schedule.error.source-publication-changed",
                    "计划任务来源已更新，请刷新后重试");
        } catch (ScheduleSourceUnavailableException
                 | ScheduleExecutorUnavailableException
                 | ScheduleDefinitionException failure) {
            throw badRequest(
                    "schedule.error.execution-capability-unavailable",
                    "计划任务来源或执行能力当前不可用");
        } catch (ScheduledExecutionException failure) {
            throw badRequest(
                    "schedule.error.credential-probe-failed",
                    "暂时无法验证凭证，请检查网络后重试");
        }
    }

    public void revoke(long taskId) {
        ScheduledTask task = requireExisting(taskId);
        requireIdle(task);
        if (task.credentialPolicyOwnerPluginId() == null) return;
        withMutableBinding(capabilities, task, () -> transactions.executeWithoutResult(status ->
                requireChanged(store.removeCredential(taskId, task.stateVersion(),
                        task.credentialPolicyOwnerPluginId(), task.credentialPolicyId()))));
    }

    /** 只在已绑定策略仍有效且允许更换时修改凭据。 */
    public static void withMutableBinding(ScheduleCapabilityAccess capabilities, ScheduledTask task, Runnable change) {
        withMutableBinding(capabilities, task.credentialPolicyId(), task.credentialPolicyOwnerPluginId(),
                task.sourceType(), task.definitionJson(), change);
    }

    public static void withMutableBinding(ScheduleCapabilityAccess capabilities, String policyId, String policyOwner,
                                          String sourceType, String definitionJson, Runnable change) {
        try (var lease = preparePolicyLease(capabilities, policyId)) {
            if (lease == null || !policyOwner.equals(lease.owner().featurePluginId())
                    || !capabilities.activate(lease)) {
                throw badRequest(
                        "schedule.error.credential-policy-unavailable",
                        "计划任务凭证策略当前不可用");
            }
            boolean fixed;
            try {
                fixed = lease.capability().isBindingFixed(sourceType, definitionJson);
            } catch (RuntimeException failure) {
                throw badRequest("schedule.error.credential-policy-unavailable", "计划任务凭证策略当前不可用");
            }
            if (fixed) throw fixedBinding();
            if (!capabilities.whileCurrentPublication(lease, () -> {
                change.run();
                return true;
            }).orElse(false)) {
                throw conflict("schedule.error.credential-policy-publication-changed", "凭证策略已更新，请刷新后重试");
            }
        }
    }

    private static ScheduleManagementException fixedBinding() {
        return badRequest("schedule.error.credential-fixed", "此计划的凭证已固定，不能更换或清除；使用其他凭证请新建计划。");
    }

    public ScheduleCredentialPolicyView project(ScheduledTask task) {
        String ownerPluginId = task.credentialPolicyOwnerPluginId();
        String policyId = task.credentialPolicyId();
        boolean bound = ownerPluginId != null && task.credentialSecretReference() != null;
        if (ownerPluginId == null || policyId == null) {
            return ScheduleCredentialPolicyView.unavailable(
                    ownerPluginId, policyId, task.credentialAccountKey(), bound);
        }
        ScheduleCapabilityLease<ScheduledCredentialPolicy> lease =
                preparePolicyLease(capabilities, policyId);
        try (lease) {
            if (lease == null
                    || !ownerPluginId.equals(lease.owner().featurePluginId())
                    || !capabilities.activate(lease)) {
                return ScheduleCredentialPolicyView.unavailable(
                        ownerPluginId, policyId, task.credentialAccountKey(), bound);
            }
            ScheduledCredentialTaskPresentation presentation;
            try {
                presentation = lease.capability().taskPresentation(snapshot(task));
            } catch (RuntimeException failure) {
                presentation = ScheduledCredentialTaskPresentation.empty();
            }
            return ScheduleCredentialPolicyView.available(
                    ownerPluginId, policyId, task.credentialAccountKey(), bound,
                    lease.publicationId(), presentation);
        }
    }

    public void applyAccountAction(
            String expectedOwnerPluginId,
            String policyId,
            long expectedPublicationId,
            String accountKey,
            String actionId,
            Map<String, String> parameters) {
        ScheduleCapabilityLease<ScheduledCredentialPolicy> lease = preparePolicyLease(capabilities, policyId);
        try (lease) {
            if (lease == null
                    || !Objects.equals(expectedOwnerPluginId, lease.owner().featurePluginId())
                    || expectedPublicationId != lease.publicationId()
                    || !capabilities.activate(lease)) {
                throw conflict(
                        "schedule.error.credential-policy-publication-changed",
                        "凭证策略已更新，请刷新后重试");
            }
            List<ScheduledTask> tasks = accountTasks(
                    expectedOwnerPluginId, policyId, accountKey);
            if (tasks.isEmpty()) {
                throw badRequest(
                        "schedule.error.credential-account-not-found",
                        "凭证账号下无计划任务");
            }
            List<ScheduledCredentialTaskSnapshot> snapshots = snapshots(tasks);
            ScheduledCredentialAccountActionPlan plan;
            try {
                plan = lease.capability().prepareAccountAction(
                                new ScheduledCredentialAccountActionRequest(
                                        accountKey, actionId,
                                        parameters == null ? Map.of() : parameters,
                                        System.currentTimeMillis(), snapshots))
                        .orElseThrow(() -> badRequest(
                                "schedule.error.credential-account-action-unsupported",
                                "当前凭证策略不支持该账号动作"));
            } catch (ScheduleManagementException failure) {
                throw failure;
            } catch (IllegalArgumentException failure) {
                throw badRequest(
                        "schedule.error.credential-account-action-invalid",
                        "凭证账号动作无效");
            } catch (RuntimeException failure) {
                throw badRequest(
                        "schedule.error.credential-account-action-failed",
                        "凭证账号动作暂时无法完成，请刷新后重试");
            }
            if (lease.cancellation().isCancellationRequested()) {
                throw conflict(
                        "schedule.error.credential-policy-publication-changed",
                        "凭证策略已更新，请刷新后重试");
            }
            Optional<Boolean> applied = capabilities.whileCurrentPublication(
                    lease,
                    () -> Boolean.TRUE.equals(transactions.execute(status -> {
                        applyPlan(expectedOwnerPluginId, policyId, accountKey, snapshots, plan);
                        return Boolean.TRUE;
                    })));
            if (!applied.orElse(false)) {
                throw conflict(
                        "schedule.error.credential-policy-publication-changed",
                        "凭证策略已更新，请刷新后重试");
            }
        }
    }

    private void bindInTransaction(
            ScheduledTask expectedTask,
            ScheduleCredentialBindingLease binding,
            ScheduledCredentialBindResult bindResult,
            List<ScheduledCredentialValue> candidates) {
        String secret = candidates.getFirst().secret();
        ScheduledTask current = requireExisting(expectedTask.id());
        if (current.stateVersion() != expectedTask.stateVersion()) {
            throw concurrentChange();
        }
        requireIdle(current);
        requireBindingActive(binding);
        String ownerPluginId = binding.policyOwnerPluginId();
        String policyId = binding.policyId();
        rejectUnchangedSecret(current.id(), ownerPluginId, policyId, candidates.stream().map(ScheduledCredentialValue::secret).toList());
        boolean sameBinding = ownerPluginId.equals(current.credentialPolicyOwnerPluginId())
                && policyId.equals(current.credentialPolicyId())
                && Objects.equals(
                        bindResult.probeResult().accountKey(), current.credentialAccountKey());
        String policyState = sameBinding && current.credentialPolicyStateJson() != null
                ? current.credentialPolicyStateJson()
                : bindResult.initialPolicyStateJson();
        OptionalLong bound = candidates.size() > 1 ? store.bindCredentials(
                current.id(), current.stateVersion(), ownerPluginId, policyId, policyState, candidates,
                "scheduled-task:" + current.id() + ":credential", System.currentTimeMillis()) : store.bindCredential(
                current.id(), current.stateVersion(), ownerPluginId, policyId,
                bindResult.probeResult().accountKey(), policyState, secret,
                "scheduled-task:" + current.id() + ":credential",
                System.currentTimeMillis());
        requireChanged(bound);
        long version = bound.getAsLong();
        if (current.suspendReason() == ScheduleSuspendReason.CREDENTIAL) {
            OptionalLong resumed = store.resume(
                    current.id(), version, ScheduleSuspendReason.CREDENTIAL,
                    current.suspendCode(), nextRunFor(current));
            requireChanged(resumed);
            version = resumed.getAsLong();
        }
        ScheduledGuardDecision postBind = bindResult.postBindResult().decision();
        if (postBind.action() == ScheduledGuardDecision.Action.SUSPEND_POLICY_TASK
                && (current.suspendReason() == null
                || current.suspendReason() == ScheduleSuspendReason.CREDENTIAL)) {
            requireChanged(store.suspend(
                    current.id(), version, ScheduleSuspendReason.POLICY,
                    postBind.reasonCode(), writeJson(
                            bindResult.postBindResult().evidence().attributes())));
        }
        requireBindingActive(binding);
    }

    private void applyPlan(
            String ownerPluginId,
            String policyId,
            String accountKey,
            List<ScheduledCredentialTaskSnapshot> expectedSnapshots,
            ScheduledCredentialAccountActionPlan plan) {
        List<ScheduledTask> currentTasks = accountTasks(ownerPluginId, policyId, accountKey);
        if (!snapshots(currentTasks).equals(expectedSnapshots)) {
            throw concurrentChange();
        }
        Map<Long, ScheduledCredentialTaskSnapshot> expectedById = new LinkedHashMap<>();
        expectedSnapshots.forEach(task -> expectedById.put(task.taskId(), task));
        Map<Long, Long> currentVersions = new LinkedHashMap<>();
        expectedSnapshots.forEach(task -> currentVersions.put(
                task.taskId(), task.stateVersion()));
        long updatedTime = System.currentTimeMillis();
        for (ScheduledCredentialTaskStateUpdate update : plan.stateUpdates()) {
            ScheduledCredentialTaskSnapshot expected = expectedById.get(update.taskId());
            if (expected == null || expected.stateVersion() != update.expectedStateVersion()) {
                throw badRequest(
                        "schedule.error.credential-account-action-invalid",
                        "凭证账号动作返回了无效任务状态");
            }
            OptionalLong changed = store.updateCredentialPolicyState(
                    update.taskId(), update.expectedStateVersion(), ownerPluginId, policyId,
                    update.expectedPolicyStateJson(), update.nextPolicyStateJson(),
                    updatedTime);
            requireChanged(changed);
            currentVersions.put(update.taskId(), changed.getAsLong());
        }
        List<ScheduledCredentialTaskSnapshot> resumeTargets = expectedSnapshots.stream()
                .filter(ScheduledCredentialTaskSnapshot::policySuspended)
                .filter(task -> plan.expectedSuspendCode().equals(task.suspendCode()))
                .toList();
        if (resumeTargets.isEmpty()) {
            throw badRequest(
                    "schedule.error.credential-account-action-invalid",
                    "凭证账号下没有可由该动作恢复的任务");
        }
        for (ScheduledCredentialTaskSnapshot target : resumeTargets) {
            requireChanged(store.resume(
                    target.taskId(), currentVersions.get(target.taskId()),
                    ScheduleSuspendReason.POLICY, plan.expectedSuspendCode(),
                    plan.nextRunTime()));
        }
    }

    private List<ScheduledTask> accountTasks(
            String ownerPluginId,
            String policyId,
            String accountKey) {
        List<ScheduledTask> tasks = new ArrayList<>();
        for (ScheduledTask task : store.findByCredentialAccount(
                ownerPluginId, policyId, accountKey)) {
            if (task != null
                    && Objects.equals(ownerPluginId,
                    task.credentialPolicyOwnerPluginId())
                    && Objects.equals(policyId, task.credentialPolicyId())
                    && Objects.equals(accountKey, task.credentialAccountKey())) {
                tasks.add(task);
            }
        }
        tasks.sort(Comparator.comparingLong(ScheduledTask::id));
        return List.copyOf(tasks);
    }

    private List<ScheduledCredentialTaskSnapshot> snapshots(List<ScheduledTask> tasks) {
        return tasks.stream().map(this::snapshot).toList();
    }

    private ScheduledCredentialTaskSnapshot snapshot(ScheduledTask task) {
        return new ScheduledCredentialTaskSnapshot(
                task.id(), task.stateVersion(),
                task.suspendReason() == ScheduleSuspendReason.CREDENTIAL,
                task.suspendReason() == ScheduleSuspendReason.POLICY,
                isBusy(task), task.suspendCode(), task.suspendDetailJson(),
                task.credentialPolicyStateJson());
    }

    private static ScheduleCapabilityLease<ScheduledCredentialPolicy> preparePolicyLease(
            ScheduleCapabilityAccess capabilities, String policyId) {
        if (policyId == null || policyId.isBlank()) {
            return null;
        }
        @SuppressWarnings("unchecked")
        ScheduleCapabilityLease<ScheduledCredentialPolicy> lease =
                (ScheduleCapabilityLease<ScheduledCredentialPolicy>) capabilities
                        .prepareCredentialPolicy(policyId.trim())
                        .orElse(null);
        return lease;
    }

    private ScheduledTask requireExisting(long taskId) {
        ScheduledTask task = store.findById(taskId);
        if (task == null) {
            throw badRequest("schedule.error.not-found", "计划任务不存在: {0}", taskId);
        }
        return task;
    }

    private void requireIdle(ScheduledTask task) {
        if (isBusy(task)) {
            throw badRequest("schedule.error.busy", "任务正在运行或排队中，请等待本轮结束后再操作");
        }
    }

    private boolean isBusy(ScheduledTask task) {
        return task.runState() != null || runState.get(task.id()) != null;
    }

    private void rejectUnchangedSecret(
            long taskId,
            String ownerPluginId,
            String policyId,
            List<String> secrets) {
        var current = store.findCredentialCandidates(taskId, ownerPluginId, policyId);
        if (current.stream().map(ScheduledCredentialValue::secret).toList().equals(secrets)) {
            throw badRequest(
                    "schedule.error.credential-unchanged",
                    "凭证与当前已绑定的相同，未做更新；若任务因凭证失效被挂起，请改用新的有效凭证");
        }
    }

    private void requireBindingActive(ScheduleCredentialBindingLease binding) {
        try {
            binding.throwIfCancellationRequested();
        } catch (ScheduledExecutionException failure) {
            throw concurrentChange();
        }
    }

    private void requireChanged(OptionalLong changed) {
        if (changed.isEmpty()) {
            throw concurrentChange();
        }
    }

    private String writeJson(Map<String, String> values) {
        try {
            return objectMapper.writeValueAsString(values == null ? Map.of() : values);
        } catch (JacksonException failure) {
            throw badRequest(
                    "schedule.error.credential-policy-result-invalid",
                    "凭证策略返回了无效结果");
        }
    }

    private static Long nextRunFor(ScheduledTask task) {
        return task.nextRunTime() == null ? System.currentTimeMillis() : task.nextRunTime();
    }

    private static ScheduleManagementException badRequest(
            String code,
            String message,
            Object... args) {
        return ScheduleManagementException.badRequest(code, message, args);
    }

    private static ScheduleManagementException conflict(
            String code,
            String message,
            Object... args) {
        return new ScheduleManagementException(ScheduleManagementException.Code.CONFLICT, code, message, args);
    }

    private static ScheduleManagementException concurrentChange() {
        return conflict(
                "schedule.error.concurrent-change",
                "任务状态已变化，请刷新后重试");
    }
}
