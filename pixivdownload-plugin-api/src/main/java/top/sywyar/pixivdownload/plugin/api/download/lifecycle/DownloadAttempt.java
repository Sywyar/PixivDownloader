package top.sywyar.pixivdownload.plugin.api.download.lifecycle;

import top.sywyar.pixivdownload.plugin.api.contract.InputFieldException;

import java.util.Objects;
import java.util.UUID;

/**
 * 一次执行的公开身份；不携带用户、凭证、路径或内部请求对象。
 * @param attemptId 本次执行的随机标识
 * @param workType 稳定类型，小写字母起始，后续可包含数字和连字符，最多 64 字符
 * @param workId 类型内的不透明作品键，非空、无控制字符，最多 512 个 UTF-16 单元
 */
public record DownloadAttempt(UUID attemptId, String workType, String workId) {
    /** The current download execution ID, for correlated diagnostics only. */
    public static final ScopedValue<UUID> CURRENT_ID = ScopedValue.newInstance();

    /**
     * Bind the execution ID on the thread that performs a download operation.
     * @return scope that restores the previous ID on exit
     */
    public ScopedValue.Carrier diagnosticScope() {
        return ScopedValue.where(CURRENT_ID, attemptId);
    }

    /**
     * 校验公开身份的格式和长度。
     * @param attemptId 本次执行的随机标识
     * @param workType 稳定类型
     * @param workId 类型内的不透明作品键
     */
    public DownloadAttempt {
        Objects.requireNonNull(attemptId, "attemptId");
        if (workType == null || !workType.matches("[a-z][a-z0-9-]{0,63}"))
            throw new InputFieldException("/workType", workType == null ? "required" : "invalid_format");
        if (workId == null || workId.isBlank() || workId.length() > 512 || workId.chars().anyMatch(Character::isISOControl))
            throw new InputFieldException("/workId", workId == null ? "required" : "invalid_format");
    }
}
