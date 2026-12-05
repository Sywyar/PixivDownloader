package top.sywyar.pixivdownload.schedule.batch;

import tools.jackson.databind.ObjectMapper;
import top.sywyar.pixivdownload.core.schedule.ScheduledPendingWork;
import top.sywyar.pixivdownload.plugin.api.schedule.capability.ScheduleCapabilityOwner;
import top.sywyar.pixivdownload.plugin.api.schedule.work.*;
import top.sywyar.pixivdownload.schedule.ScheduleRunQueue;
import top.sywyar.pixivdownload.schedule.persistence.ScheduleWorkPersistenceCodec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/** 单个手动批次的完整作品账本，在派发前检查容量，跨轮保留发现顺序和已完成作品的归属。 */
final class BatchWorkLedger extends ScheduleRunQueue {
    static final int MAX_ITEMS = 5000;
    static final String STATUS_HELD = "held";
    /** 尚未得到结果的作品状态；取消下载包时统一记为已取消。 */
    static final java.util.Set<String> REMAINING = java.util.Set.of(STATUS_PENDING, "running", "pausing", "cancelling",
            STATUS_HELD, STATUS_PAUSED);
    static final long MAX_BYTES = 64L * 1024 * 1024;
    private final LedgerRun run;

    BatchWorkLedger(ObjectMapper json, UUID id, PacketStore store, Consumer<Item> changed) {
        run = new LedgerRun(json, id, store, changed);
    }
    void restore(PacketStore.WorkRow row) { run.restore(row); }
    ScheduledWork work(ScheduledWorkKey key) { synchronized (run) { return run.works.get(key); } }
    Item item(ScheduledWorkKey key) { synchronized (run) { return run.items.get(key); } }
    @Override public Run begin(long taskId) { return run; }
    @Override public Run get(long taskId) { return run; }

    List<ScheduledPendingWork> retryRows(long taskId, ScheduleWorkPersistenceCodec codec, Map<ScheduledWorkKey, ScheduledPendingWork> pending) {
        return run.retryRows(taskId, codec, pending);
    }

    boolean cancelWork(ScheduledWorkKey key) { return run.stopWork(key, false); }
    boolean controlBeforeDiscovery(ScheduledWorkKey key, ManualBatchService.ItemAction action) {
        return run.controlBeforeDiscovery(key, action);
    }
    boolean pauseWork(ScheduledWorkKey key) { return run.stopWork(key, true); }
    void status(ScheduledWorkKey key, String status) { run.mark(key, status, null); }
    void replayQueued(Item item) { synchronized (run) { run.publish(item); } }

    boolean capacityExceeded() { return run.capacityExceeded; }
    void resetCapacityFailure() { run.capacityExceeded = false; }
    static final String DISCOVERY_INCOMPLETE = "batch.discovery-incomplete";
    /** 运行结束时把未派发和被中断的作品保存为等待，供下一轮继续。 */
    void pauseUndispatched(long taskId, ScheduleWorkPersistenceCodec codec, Map<ScheduledWorkKey, ScheduledPendingWork> pending) {
        run.pauseUndispatched(taskId, codec, pending);
    }
    /** 取消下载包时，把尚未得到结果的作品记为已取消。 */
    void cancelRemaining() { run.cancelRemaining(); }

    /** 作品统计口径：每个状态只属于一类，七类之和等于总数。 */
    record Counts(int total, long completed, long skipped, long failed, long cancelled, long paused, long active,
                  long pending, Map<String, Long> completedByType) {
        int unfinished() { return Math.toIntExact(total - completed - skipped); }
        boolean remaining() { return paused + active + pending > 0; }
        long count(ManualBatchService.WorkCategory category) {
            return switch (category) {
                case COMPLETED -> completed;
                case SKIPPED -> skipped;
                case FAILED -> failed;
                case CANCELLED -> cancelled;
                case PAUSED -> paused;
                case ACTIVE -> active;
                case PENDING -> pending;
            };
        }
    }
    static Counts storedCounts(Map<String, Long> counts, Map<String, Long> completedByType) {
        java.util.function.ToLongFunction<ManualBatchService.WorkCategory> sum = category ->
                category.statuses.stream().mapToLong(status -> counts.getOrDefault(status, 0L)).sum();
        return new Counts(Math.toIntExact(counts.values().stream().mapToLong(Long::longValue).sum() - counts.getOrDefault("removed", 0L)),
                sum.applyAsLong(ManualBatchService.WorkCategory.COMPLETED), sum.applyAsLong(ManualBatchService.WorkCategory.SKIPPED),
                sum.applyAsLong(ManualBatchService.WorkCategory.FAILED), sum.applyAsLong(ManualBatchService.WorkCategory.CANCELLED),
                sum.applyAsLong(ManualBatchService.WorkCategory.PAUSED), sum.applyAsLong(ManualBatchService.WorkCategory.ACTIVE),
                sum.applyAsLong(ManualBatchService.WorkCategory.PENDING), Map.copyOf(completedByType));
    }
    Counts counts() { return run.counts(); }
    ManualBatchService.Items page(int offset, int limit) { return run.page(offset, limit); }

    private static final class LedgerRun extends Run {
        private final ObjectMapper json;
        private final Map<ScheduledWorkKey, ScheduledWork> works = new LinkedHashMap<>();
        private final Map<ScheduledWorkKey, Item> items = new LinkedHashMap<>();
        private final UUID id;
        private final PacketStore store;
        private final Map<ScheduledWorkKey, String> initialStatuses;
        private final Consumer<Item> changed;
        private final Map<String, Long> completedByType = new LinkedHashMap<>();
        private int completed, skipped, cancelled, failed, paused, removed, active, waiting;
        private long bytes;
        private volatile boolean capacityExceeded;

        LedgerRun(ObjectMapper json, UUID id, PacketStore store, Consumer<Item> changed) {
            super(System.currentTimeMillis());
            this.json = json;
            this.id = id;
            this.store = store;
            this.initialStatuses = store.initialStatuses(id);
            this.changed = changed;
        }

        synchronized void restore(PacketStore.WorkRow row) {
            works.put(row.work().key(), row.work());
            items.put(row.work().key(), row.item());
            bytes += 2L * json.writeValueAsBytes(row.work()).length + ScheduledWorkResult.MAX_ATTRIBUTE_TOTAL_BYTES + 1024;
            count(row.item(), 1);
        }

        private void count(Item item, int delta) {
            switch (item.status()) {
                case STATUS_DOWNLOADED -> {
                    completed += delta;
                    if (completedByType.merge(item.key().workType(), (long) delta, Long::sum) == 0L)
                        completedByType.remove(item.key().workType());
                }
                case STATUS_PENDING -> waiting += delta;
                case "running", "pausing", "cancelling" -> active += delta;
                case STATUS_SKIPPED_DOWNLOADED, STATUS_SKIPPED_FILTER -> skipped += delta;
                case STATUS_CANCELLED -> cancelled += delta;
                case STATUS_FAILED -> failed += delta;
                case STATUS_PAUSED, STATUS_HELD -> paused += delta;
                case "removed" -> removed += delta;
                default -> { }
            }
        }

        private void publish(Item item) {
            Item previous = items.put(item.key(), item);
            if (previous != null) count(previous, -1);
            count(item, 1);
            changed.accept(item);
        }

        private void update(Item item) {
            store.mark(id, item);
            publish(item);
        }

        @Override public synchronized void discovered(ScheduledWork work, ScheduleCapabilityOwner owner, long publication) {
            var key = work.key();
            var previous = works.get(key);
            if (alreadyResolved(key)) return;
            // 同一作品换载荷时只结算大小差额，拒绝超限替换时保留旧信封。
            long cost = 0;
            if (!work.equals(previous)) {
                cost = 2L * json.writeValueAsBytes(work).length;
                cost += previous == null ? ScheduledWorkResult.MAX_ATTRIBUTE_TOTAL_BYTES + 1024
                        : -2L * json.writeValueAsBytes(previous).length;
            }
            if ((previous == null && works.size() >= MAX_ITEMS) || cost > MAX_BYTES - bytes) {
                capacityExceeded = true;
                throw new CapacityExceeded();
            }
            var previousItem = items.get(key);
            String initial = previousItem == null ? initialStatuses.getOrDefault(key, STATUS_PENDING) : STATUS_PENDING;
            var item = new Item(key, work.presentation(), previousItem == null ? owner : previousItem.workExecutorOwner(),
                    previousItem == null ? publication : previousItem.workExecutorPublicationId(), null, initial, null);
            store.discover(id, items.size(), work, item);
            works.put(key, work);
            publish(item);
            bytes += cost;
        }

        @Override public synchronized void dispatched(ScheduledWorkKey key, ScheduleCapabilityOwner owner, long publicationId) {
            var item = items.get(key);
            if (workCancelled(key)) return;
            if (!"running".equals(item.status()) || item.workExecutorPublicationId() != publicationId) {
                update(new Item(key, item.presentation(), owner, publicationId, null, "running", null));
            }
        }

        @Override public synchronized void mark(ScheduledWorkKey key, String status, String message) {
            var item = items.get(key);
            if (item == null || "removed".equals(item.status())) return;
            if (STATUS_CANCELLED.equals(status) && ("pausing".equals(item.status()) || "held".equals(item.status()))) {
                status = "held";
                message = "batch.work.paused";
            }
            update(replace(item, item.result(), status, message));
        }

        @Override public synchronized void markResult(ScheduledWorkKey key, ScheduledWorkResult result, String status, String message) {
            var item = items.get(key);
            if (item != null && !STATUS_CANCELLED.equals(item.status())) update(replace(item, result, status, message));
        }

        synchronized boolean controlBeforeDiscovery(ScheduledWorkKey key, ManualBatchService.ItemAction action) {
            if (items.containsKey(key) || "removed".equals(initialStatuses.get(key))) return false;
            String status = switch (action) {
                case PAUSE -> "held";
                case CANCEL -> STATUS_CANCELLED;
                case DELETE -> "removed";
                default -> null;
            };
            if (status == null && !initialStatuses.containsKey(key)) return false;
            if (!store.initialStatus(id, key, status)) return false;
            if (status == null) initialStatuses.remove(key);
            else initialStatuses.put(key, status);
            return true;
        }

        synchronized boolean stopWork(ScheduledWorkKey key, boolean pause) {
            Item item = items.get(key);
            if (item == null) return false;
            if ("removed".equals(item.status())) return false;
            boolean stopping = "running".equals(item.status()) || "pausing".equals(item.status());
            // 暂停只让作品不再开始；已开始的作品只能取消。
            if (pause && stopping) throw new IllegalStateException("batch.work-started");
            if (pause && "held".equals(item.status())) return true;
            if (!pause && (STATUS_CANCELLED.equals(item.status()) || "cancelling".equals(item.status()))) return true;
            if (alreadyResolved(key) && !"held".equals(item.status()) && !"pausing".equals(item.status())) return false;
            String next = pause ? (stopping ? "pausing" : "held") : (stopping ? "cancelling" : STATUS_CANCELLED);
            update(replace(item, null, next, pause ? "batch.work.paused" : "batch.work.cancelled"));
            return true;
        }

        @Override public synchronized boolean workCancelled(ScheduledWorkKey key) {
            Item item = items.get(key);
            return item != null && (STATUS_CANCELLED.equals(item.status()) || "cancelling".equals(item.status())
                    || "held".equals(item.status()) || "pausing".equals(item.status()) || "removed".equals(item.status()));
        }

        private static Item replace(Item item, ScheduledWorkResult result, String status, String message) {
            return new Item(item.key(), item.presentation(), item.workExecutorOwner(), item.workExecutorPublicationId(), result, status, message);
        }

        @Override public synchronized boolean alreadyResolved(ScheduledWorkKey key) {
            var item = items.get(key);
            return item != null && (workCancelled(key) || STATUS_DOWNLOADED.equals(item.status())
                    || STATUS_SKIPPED_DOWNLOADED.equals(item.status()) || STATUS_SKIPPED_FILTER.equals(item.status()));
        }

        @Override public synchronized List<Item> snapshot() { return List.copyOf(items.values()); }
        @Override public boolean truncated() { return false; }

        synchronized Counts counts() {
            return new Counts(items.size() - removed, completed, skipped, failed, cancelled, paused, active, waiting, Map.copyOf(completedByType));
        }

        synchronized void cancelRemaining() {
            for (var item : List.copyOf(items.values())) {
                if (!REMAINING.contains(item.status())) continue;
                update(replace(item, null, STATUS_CANCELLED, "batch.work.cancelled"));
            }
        }

        synchronized void pauseUndispatched(long taskId, ScheduleWorkPersistenceCodec codec, Map<ScheduledWorkKey, ScheduledPendingWork> pending) {
            for (var entry : items.entrySet()) {
                var item = entry.getValue();
                if (!STATUS_PENDING.equals(item.status()) && !"running".equals(item.status())) continue;
                pending.computeIfAbsent(item.key(), key -> {
                    var row = codec.toPendingWork(taskId, works.get(key), DISCOVERY_INCOMPLETE, "{}", 0, System.currentTimeMillis(), null);
                    store.pending(id, key, row);
                    return row;
                });
                update(replace(item, null, STATUS_PENDING, DISCOVERY_INCOMPLETE));
            }
        }

        synchronized ManualBatchService.Items page(int offset, int limit) {
            int start = Math.min(offset, items.size());
            return new ManualBatchService.Items(start, items.size(), items.values().stream().skip(start).limit(limit).toList());
        }

        synchronized List<ScheduledPendingWork> retryRows(long taskId, ScheduleWorkPersistenceCodec codec, Map<ScheduledWorkKey, ScheduledPendingWork> pending) {
            var retry = new ArrayList<ScheduledPendingWork>();
            for (var item : items.values()) {
                if (!STATUS_FAILED.equals(item.status())) continue;
                var row = pending.get(item.key());
                if (row == null) {
                    retry.add(codec.toPendingWork(taskId, works.get(item.key()), item.message() == null ? "schedule.work.retry" : item.message(),
                            "{}", 0, System.currentTimeMillis(), null));
                } else {
                    retry.add(new ScheduledPendingWork(row.taskId(), row.workType(), row.workId(), row.payloadSchema(), row.payloadVersion(),
                            row.payloadJson(), row.relationsJson(), row.presentationJson(), row.reasonCode(), row.reasonDetailJson(), 0,
                            row.firstSeenTime(), row.lastAttemptTime()));
                }
            }
            return retry;
        }
    }

    static final class CapacityExceeded extends IllegalStateException {
        CapacityExceeded() { super("batch.work.capacity-exceeded"); }
    }
}
