package top.sywyar.pixivdownload.plugin.api.gui;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** 将登记的作品迁移到当前运行中的存储目标。普通配置保存与此操作相互独立。 */
public interface DesktopWorkStorageMigration {
    /** 创建针对当前生效目标的迁移预览。
     * @return 当前目标、待迁作品与文件数量，以及待恢复的清理数量
     * @throws IOException 无法读取目标或登记记录 */
    Plan preview() throws IOException;

    /** 按确认过的预览启动迁移。
     * @param token 预览返回的确认令牌
     * @return 此次执行的回执，完成情况由状态查询给出 */
    Task start(UUID token);

    /** {@return 此后端实例最近一次执行的状态} */
    Optional<Task> current();

    /** 请求在当前作品处理完毕后停止迁移。
     * @param id 要取消的执行身份
     * @return 当前状态，后端会在安全边界停止，已迁作品继续使用新位置 */
    Task cancel(UUID id);

    /** 将迁移错误码映射到显示文案。
     * @param failure 宿主返回的稳定错误码
     * @return 可向用户展示的错误说明键 */
    static String errorKey(String failure) {
        return switch (String.valueOf(failure)) {
            case "DATABASE_BUSY" -> "error.database.busy";
            case "DATABASE_UNAVAILABLE" -> "gui.config.database.unavailable";
            case "WORK_STORAGE_UNAVAILABLE", "STORAGE_SOURCE_MISSING", "STORAGE_TARGET_EXISTS",
                 "STORAGE_TARGET_CHANGED", "STORAGE_MIGRATION_BUSY", "STORAGE_INCOMPLETE_WORK",
                 "STORAGE_REFERENCE_CHANGED", "STORAGE_CHECKSUM_MISMATCH", "STORAGE_CLEANUP_PENDING", "STORAGE_MIGRATION_EXPIRED" -> "storage.migration." + failure;
            default -> "storage.migration.STORAGE_MIGRATION_FAILED";
        };
    }

    /** 本机文件系统的位置标识，界面可据此显示本地化名称而非原始 URI。 */
    String LOCAL_FILES = "file:/";

    /** 一处已有存储位置及其待迁文件数量。
     * @param location 待迁文件当前所在的持久位置标识
     * @param files 该位置上的待迁文件数 */
    record Source(String location, long files) {}

    /** 当前目标的迁移预览，包含执行时核对的确认令牌。
     * @param token 确认此目标的令牌
     * @param target 实际写入目标标识
     * @param works 待迁工作组数
     * @param files 待迁文件数
     * @param pendingCleanup 待恢复的清理记录数
     * @param sources 待迁文件当前所在的位置，按文件数从多到少排列；没有待迁文件时为空 */
    record Plan(UUID token, String target, long works, long files, long pendingCleanup, List<Source> sources) {
        /** 冻结来源列表，避免调用方在确认前后修改预览。 */
        public Plan { sources = List.copyOf(sources); }
    }

    /** 当前执行阶段。 */
    enum State {
        /** 正在处理作品或旧副本。 */
        RUNNING,
        /** 已请求取消，正在等待安全停止。 */
        CANCELLING,
        /** 已按取消请求停止。 */
        CANCELLED,
        /** 已处理所有可迁作品，结果可另行报告旧副本清理情况。 */
        SUCCEEDED,
        /** 仍有作品因登记或清理问题未能迁移。 */
        PARTIAL,
        /** 因错误中止迁移。 */
        FAILED
    }

    /** 迁移过程中的一项实测进度。
     * @param label 已按读取方语言解析的步骤名称
     * @param detail 提供方给出的格式或页码
     * @param unit 计量单位
     * @param completed 已完成量
     * @param total 预计总量，零表示未知 */
    record Step(String label, String detail, String unit, long completed, long total) {
        /** {@return 带实测数量与单位的步骤说明} */
        public String text() {
            String suffix = switch (unit) { case "BYTES" -> " B"; case "MILLISECONDS" -> " ms"; default -> ""; };
            return label + (detail.isBlank() ? "" : " · " + detail) + "   " + completed + suffix
                    + (total == 0 ? "" : " / " + total + suffix);
        }
    }

    /** 一次迁移的执行状态及受阻、清理计数。
     * @param id 执行身份
     * @param state 当前执行阶段
     * @param works 已切换的工作组数
     * @param files 已切换的文件数
     * @param totalWorks 确认时待迁移的工作组数
     * @param step 当前实测步骤，空表示暂无测量
     * @param error 失败时的稳定错误码，其余阶段为空字符串
     * @param pendingCleanup 任务结束时仍需清理的旧副本记录数，未取得计数时为空
     * @param blockedWorks 因待清理或登记不完整而尚未切换的作品组数，未完成扫描时为空
     * @param blockedFiles 上述作品组中已识别且尚未切换的文件数，未完成扫描时为空
     * @param cleanupReasons 本次未能清理的记录按安全原因码计数 */
    record Task(UUID id, State state, long works, long files, long totalWorks,
                @top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable Step step, String error,
                @top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable Long pendingCleanup,
                @top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable Long blockedWorks,
                @top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable Long blockedFiles, Map<String, Long> cleanupReasons) {
        /** 冻结诊断计数，供状态查询与桌面界面共用。 */
        public Task { cleanupReasons = Map.copyOf(cleanupReasons); }

        /** {@return 是否正在运行或等待安全取消} */
        public boolean active() { return state == State.RUNNING || state == State.CANCELLING; }
    }
}
