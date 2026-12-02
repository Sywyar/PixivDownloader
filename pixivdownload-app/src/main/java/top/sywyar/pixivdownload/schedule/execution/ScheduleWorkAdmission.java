package top.sywyar.pixivdownload.schedule.execution;

import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledCancellation;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;

/** Admission at the common dispatch point for scheduled and manual work. */
public interface ScheduleWorkAdmission {
    Permit acquire(long taskId, String workType, int executorLimit, ScheduledCancellation cancellation)
            throws ScheduledExecutionException;
    default int parallelism(int planLimit) { return planLimit; }
    default long interval(long planDelayMillis) { return planDelayMillis; }
    interface Permit extends AutoCloseable {
        @Override void close();
    }
}
