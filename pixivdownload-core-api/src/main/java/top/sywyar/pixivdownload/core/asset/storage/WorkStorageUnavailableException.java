package top.sywyar.pixivdownload.core.asset.storage;

import java.io.IOException;

/** 该存储位置的引擎当前不可用，作品登记仍然有效。 */
public final class WorkStorageUnavailableException extends IOException {
    /** 可供宿主诊断的受控失败原因。 */
    public enum Reason {
        /** 存储提供方缺席或已撤回。 */ PROVIDER_UNAVAILABLE,
        /** 必要配置不完整或无效。 */ CONFIGURATION,
        /** 缺少此服务所需的凭据。 */ MISSING_CREDENTIALS,
        /** 服务拒绝身份验证或访问授权。 */ ACCESS_DENIED,
        /** 客户端无法连接服务。 */ NETWORK,
        /** 服务对客户端限流。 */ THROTTLED,
        /** 服务返回其他失败响应。 */ SERVICE_ERROR,
        /** 传输发生故障，未获得服务响应。 */ CLIENT_ERROR;

        /** {@return 由宿主 common 语言目录解析的错误文案键} */
        public String messageKey() {
            return "work.storage.reason." + name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
        }
    }

    /** 跨插件边界保留的失败分类。 */
    private final Reason reason;
    /** 可安全用于诊断的已登记存储协议。 */
    private final String scheme;
    /** 提供方判定短暂退避后是否可能恢复。 */
    private final boolean transientNetworkFailure;

    /**
     * 报告存储引擎不可用。
     * @param scheme 不可用的存储协议
     */
    public WorkStorageUnavailableException(String scheme) {
        this(scheme, null);
    }

    /**
     * 保留导致存储访问中断的异常。
     * @param scheme 不可用的存储协议
     * @param cause 底层存储异常
     */
    public WorkStorageUnavailableException(String scheme, Throwable cause) {
        this(scheme, Reason.PROVIDER_UNAVAILABLE, cause);
    }

    /**
     * 创建带受控诊断原因的异常。
     * @param scheme 存储提供方的协议
     * @param reason 受控失败原因
     * @param cause 可为空的底层异常
     */
    public WorkStorageUnavailableException(String scheme, Reason reason, Throwable cause) {
        this(scheme, reason, cause, false);
    }

    /**
     * 记录提供方的有限重试判断及独立的失败分类。
     * @param scheme 存储提供方的协议
     * @param reason 受控失败分类
     * @param cause 可为空的底层异常
     * @param transientNetworkFailure 等待短暂退避后是否可能恢复
     */
    public WorkStorageUnavailableException(String scheme, Reason reason, Throwable cause, boolean transientNetworkFailure) {
        super("Work storage engine unavailable: " + safeScheme(scheme) + " reason=" + java.util.Objects.requireNonNull(reason), cause);
        this.scheme = safeScheme(scheme);
        this.reason = reason;
        this.transientNetworkFailure = reason == Reason.NETWORK && transientNetworkFailure;
    }

    /** {@return 提供方是否判定为临时网络故障} */
    public boolean isTransientNetworkFailure() {
        return transientNetworkFailure;
    }

    private static String safeScheme(String scheme) {
        return scheme != null && scheme.matches("[a-z][a-z0-9+.\\-]{0,63}") ? scheme : "unknown";
    }

    /**
     * 标识受影响的存储协议。
     * @return 存储协议，协议无效时为 {@code unknown}
     */
    public String scheme() { return scheme; }

    /**
     * 返回失败分类，隐藏远端响应文本。
     * @return 受控诊断分类
     */
    public Reason reason() {
        return reason;
    }
}
