package top.sywyar.pixivdownload.core.asset.storage;

/** 将清理记录的受控原因码映射到宿主语言目录。 */
public final class WorkStorageCleanupReason {
    private WorkStorageCleanupReason() {}

    /** 将清理失败原因转换为可显示的文案键。
     * @param code 存储迁移提供的受控原因码
     * @return 对应的文案键，未知原因使用通用说明 */
    public static String messageKey(String code) {
        for (var reason : WorkStorageUnavailableException.Reason.values()) {
            if (reason.name().equals(code)) return reason.messageKey();
        }
        return switch (code) {
            case "STORAGE_PATH_OCCUPIED" -> "storage.migration.cleanup.path-occupied";
            case "STORAGE_OWNERSHIP_CONFLICT" -> "storage.migration.cleanup.ownership-conflict";
            case "STORAGE_SOURCE_CHANGED", "STORAGE_REFERENCE_CHANGED", "STORAGE_DELETE_PRECONDITION_FAILED" ->
                    "storage.migration.cleanup.reference-changed";
            case "STORAGE_DELETE_EVIDENCE_MISSING" -> "storage.migration.cleanup.evidence-missing";
            case "FILE_MISSING" -> "storage.migration.cleanup.file-missing";
            case "FILE_EXISTS" -> "storage.migration.STORAGE_TARGET_EXISTS";
            case "STORAGE_CHECKSUM_MISMATCH" -> "storage.migration.STORAGE_CHECKSUM_MISMATCH";
            case "DATABASE_BUSY" -> "error.database.busy";
            case "DATABASE_UNAVAILABLE" -> "gui.config.database.unavailable";
            default -> "storage.migration.cleanup.unknown";
        };
    }
}
