package top.sywyar.pixivdownload.schedule.batch;

import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledCancellation;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;
import top.sywyar.pixivdownload.schedule.execution.ScheduleWorkAdmission;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/** Gives the next available slot to the oldest eligible Packet. Each run has one discovery thread. */
final class PacketAdmission implements ScheduleWorkAdmission {
    @FunctionalInterface interface WorkDiscovery {
        boolean discover(long taskId, top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey key, Runnable record);
    }
    @FunctionalInterface interface WorkResults {
        top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkResult execute(long taskId,
                top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWork work, long publication, Map<String,String> actions,
                ScheduledCancellation cancellation, Attempt attempt) throws ScheduledExecutionException;
    }
    private final WorkResults results;
    private final WorkDiscovery discovery;
    private final TreeMap<Long, Run> byPosition = new TreeMap<>();
    private final Map<Long, Run> byId = new HashMap<>();
    private final top.sywyar.pixivdownload.schedule.execution.ScheduleWorkConcurrencyLimiter executors;

    PacketAdmission(top.sywyar.pixivdownload.schedule.execution.ScheduleWorkConcurrencyLimiter executors) {
        this(executors, (id, key, record) -> { record.run(); return true; },
                (id, work, publication, actions, cancellation, attempt) -> attempt.run());
    }

    PacketAdmission(top.sywyar.pixivdownload.schedule.execution.ScheduleWorkConcurrencyLimiter executors, WorkDiscovery discovery, WorkResults results) {
        this.discovery = discovery;
        this.results = results;
        this.executors = executors;
    }
    private PacketStore.Settings settings = new PacketStore.Settings(3, 0);
    private int active;
    private long lastGrant;
    private boolean granted;

    private static final class Run {
        String waitingType;
        int limit;
    }

    synchronized void register(long position, long taskId) {
        Run run = new Run();
        byPosition.put(position, run);
        byId.put(taskId, run);
        notifyAll();
    }

    synchronized void finish(long position, long taskId) {
        byPosition.remove(position, byId.remove(taskId));
        notifyAll();
    }

    synchronized void settings(PacketStore.Settings value) {
        settings = value;
        notifyAll();
    }

    @Override public top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkResult execute(long taskId,
            top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWork work, long publication, Map<String,String> actions,
            ScheduledCancellation cancellation, Attempt attempt) throws ScheduledExecutionException {
        return results.execute(taskId, work, publication, actions, cancellation, attempt);
    }

    @Override public boolean discover(long taskId, top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey key, Runnable record) {
        return discovery.discover(taskId, key, record);
    }

    @Override public int parallelism(int planLimit) { return 16; }
    @Override public long interval(long planDelayMillis) { return 0; }

    @Override public synchronized Permit acquire(long taskId, String type, int limit, ScheduledCancellation cancellation)
            throws ScheduledExecutionException {
        Run run = byId.get(taskId);
        if (run == null) throw ScheduledExecutionException.cancelled();
        run.waitingType = type;
        run.limit = limit;
        try {
            while (true) {
                cancellation.throwIfCancellationRequested();
                long now = System.nanoTime();
                long remaining = granted ? TimeUnit.MILLISECONDS.toNanos(settings.intervalMs()) - (now - lastGrant) : 0;
                var slot = active < settings.concurrency() && remaining <= 0 && next() == run
                        ? executors.tryAcquire(type, limit) : null;
                if (slot != null) {
                    active++;
                    granted = true;
                    lastGrant = now;
                    return new Permit() {
                        private boolean closed;
                        @Override public synchronized void close() {
                            if (!closed) { closed = true; slot.close(); release(); }
                        }
                    };
                }
                try { wait(remaining > 0 ? Math.clamp(TimeUnit.NANOSECONDS.toMillis(remaining), 1, 50) : 50); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw ScheduledExecutionException.cancelled();
                }
            }
        } finally {
            run.waitingType = null;
            notifyAll();
        }
    }

    private Run next() {
        for (Run run : byPosition.values()) {
            if (run.waitingType != null && executors.available(run.waitingType, run.limit)) return run;
        }
        return null;
    }

    private synchronized void release() {
        active--;
        notifyAll();
    }
}
