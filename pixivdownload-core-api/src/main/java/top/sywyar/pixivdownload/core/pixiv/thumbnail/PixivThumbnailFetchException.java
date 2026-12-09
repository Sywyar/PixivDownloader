package top.sywyar.pixivdownload.core.pixiv.thumbnail;

import java.util.Objects;
import top.sywyar.pixivdownload.config.OutboundTransportFailure;

/**
 * Pixiv 缩略图请求的受控失败，不携带目标地址、凭证或具体 HTTP 客户端异常。
 */
public final class PixivThumbnailFetchException extends RuntimeException {

    /**
     * 失败信息。
     */
    private final PixivThumbnailFailure failure;
    /**
     * 状态码。
     */
    private final int statusCode;
    /** 不含请求或响应内容的出站传输诊断。 */
    private final OutboundTransportFailure transportFailure;

    /**
     * 创建 {@code PixivThumbnailFetchException} 实例。
     *
     * @param failure 失败信息
     * @param statusCode 状态码
     */
    public PixivThumbnailFetchException(PixivThumbnailFailure failure, int statusCode) {
        this(failure, statusCode, OutboundTransportFailure.UNKNOWN);
    }

    /** 创建 Pixiv 缩略图传输失败异常。
     * @param transportFailure 已从底层异常提取的诊断 */
    public PixivThumbnailFetchException(OutboundTransportFailure transportFailure) {
        this(PixivThumbnailFailure.TRANSPORT, 0, transportFailure);
    }

    private PixivThumbnailFetchException(PixivThumbnailFailure failure, int statusCode,
                                         OutboundTransportFailure transportFailure) {
        super(message(failure, statusCode));
        this.transportFailure = Objects.requireNonNull(transportFailure);
        this.failure = failure;
        if (failure == PixivThumbnailFailure.HTTP_STATUS) {
            if (statusCode < 100 || statusCode > 599) {
                throw new IllegalArgumentException("HTTP status code must be between 100 and 599");
            }
        } else if (statusCode != 0) {
            throw new IllegalArgumentException("non-HTTP failure must use status code 0");
        }
        this.statusCode = statusCode;
    }

    /**
     * 返回失败信息。
     *
     * @return 方法返回的 {@code PixivThumbnailFailure} 实例
     */
    public PixivThumbnailFailure failure() {
        return failure;
    }

    /**
     * 返回上游 HTTP 状态码；非 HTTP 失败返回 {@code 0}。
     *
     * @return 方法返回的数值
     */
    public int statusCode() {
        return statusCode;
    }

    /** {@return 脱敏的传输失败原因} */
    public OutboundTransportFailure transportFailure() {
        return transportFailure;
    }

    private static String message(PixivThumbnailFailure failure, int statusCode) {
        Objects.requireNonNull(failure, "failure");
        return failure == PixivThumbnailFailure.HTTP_STATUS
                ? "Pixiv thumbnail request failed with HTTP status " + statusCode
                : "Pixiv thumbnail request failed: " + failure;
    }
}
