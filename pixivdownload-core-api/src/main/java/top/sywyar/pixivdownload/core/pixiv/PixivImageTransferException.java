package top.sywyar.pixivdownload.core.pixiv;

import java.io.IOException;
import java.util.Objects;
import top.sywyar.pixivdownload.config.OutboundTransportFailure;

/** 原图传输失败的脱敏诊断。 */
public final class PixivImageTransferException extends IOException {
    /** 不含请求或响应内容的出站传输诊断。 */
    private final OutboundTransportFailure transportFailure;

    /** 创建 Pixiv 插画图片传输失败异常。
     * @param transportFailure 已从底层异常提取的诊断 */
    public PixivImageTransferException(OutboundTransportFailure transportFailure) {
        super("Pixiv image transfer failed");
        this.transportFailure = Objects.requireNonNull(transportFailure);
    }

    /** {@return 脱敏的传输失败原因} */
    public OutboundTransportFailure transportFailure() {
        return transportFailure;
    }
}
