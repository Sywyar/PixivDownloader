package top.sywyar.pixivdownload.schedule.execution;

import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledCancellation;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;

/** Admission at the common dispatch point for scheduled and manual work. */
public interface ScheduleWorkAdmission {
    default boolean discover(long taskId, top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey key, Runnable record) {
        record.run();
        return true;
    }
    Permit acquire(long taskId, String workType, int executorLimit, ScheduledCancellation cancellation)
            throws ScheduledExecutionException;
    interface Attempt {
        top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkResult run() throws ScheduledExecutionException;
    }
    default top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkResult execute(long taskId,
            top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWork work, long publication,
            java.util.Map<String,String> actions, ScheduledCancellation cancellation, Attempt attempt) throws ScheduledExecutionException {
        return attempt.run();
    }
    default int parallelism(int planLimit) { return planLimit; }
    default long interval(long planDelayMillis) { return planDelayMillis; }
    interface Permit extends AutoCloseable {
        @Override void close();
    }
}
