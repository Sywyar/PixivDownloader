package top.sywyar.pixivdownload.download.schedule.source.executor;

import java.io.UncheckedIOException;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledFailure;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey;
import top.sywyar.pixivdownload.download.schedule.snapshot.ScheduleTaskSnapshot;

/** Pixiv 来源发现使用的本地作品终态查询端口。 */
@FunctionalInterface
public interface PixivScheduledLocalWorkLookup {

    /**
     * 按任务保存时的下载设置判断作品是否已经完整存在于本地。
     *
     * <p>实现必须同时考虑 {@code workType + id}，并保持 {@code verifyFiles} 与
     * {@code redownloadDeleted} 的既有去重语义。
     */
    boolean isAlreadyCompleted(ScheduledWorkKey key, ScheduleTaskSnapshot.Download download);

    static boolean checkHistory(PixivScheduledLocalWorkLookup lookup, ScheduledWorkKey key,
                                ScheduleTaskSnapshot.Download download, long transientDelayMillis)
            throws ScheduledExecutionException {
        try {
            return download.skipHistory() && lookup.isAlreadyCompleted(key, download);
        } catch (UncheckedIOException failure) {
            if (!(failure.getCause() instanceof WorkStorageUnavailableException unavailable)) throw failure;
            boolean retryable = unavailable.isTransientNetworkFailure();
            var category = retryable ? ScheduledFailure.Category.RETRYABLE_NETWORK : ScheduledFailure.Category.ACCESS_UNAVAILABLE;
            throw new ScheduledExecutionException(category, unavailable.reason().messageKey(),
                    retryable ? transientDelayMillis : 0);
        }
    }
}
