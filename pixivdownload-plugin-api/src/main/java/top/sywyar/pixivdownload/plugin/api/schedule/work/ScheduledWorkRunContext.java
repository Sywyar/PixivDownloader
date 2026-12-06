package top.sywyar.pixivdownload.plugin.api.schedule.work;

import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionContext;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;

import java.util.Map;

/**
 * 单个作品类型的轮末上下文，提供当前轮的统计与下载包的安全结果投影。
 */
public interface ScheduledWorkRunContext extends ScheduledExecutionContext {

    /**
     * 当前轮末动作对应的 canonical work type。
     *
     * @return 方法返回的字符串
     */
    String workType();

    /**
     * 当前 work type 在本轮 drain 完成后的最终记账统计。
     *
     * @return 方法返回的 {@code ScheduledWorkRunStatistics} 实例
     */
    ScheduledWorkRunStatistics statistics();

    /**
     * {@return 当前执行器在下载包中已下载及带有结果属性的复用作品结果，包括前几轮；周期计划返回空映射}
     * 只读快照沿用下载包容量，不含源载荷或运行期对象。
     */
    default Map<ScheduledWorkKey, ScheduledWorkResult> completedPacketWorks() {
        return Map.of();
    }

    /**
     * 在轮末回调中更新作品的结果码，保留作品原有的下载或复用状态及属性。
     * @param key 来自 {@link #completedPacketWorks()} 的作品
     * @param resultCode 宿主可安全投影的机器码
     * @throws ScheduledExecutionException 结果码不符合投影契约
     */
    default void reportPacketWorkResult(ScheduledWorkKey key, String resultCode) throws ScheduledExecutionException {
        throw new UnsupportedOperationException("Packet results are unavailable");
    }
}
