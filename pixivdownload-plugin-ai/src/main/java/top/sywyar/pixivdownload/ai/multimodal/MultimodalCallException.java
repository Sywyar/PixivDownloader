package top.sywyar.pixivdownload.ai.multimodal;

import top.sywyar.pixivdownload.multimodal.api.MultimodalInference.Status;

/** 携带受控文案键和参数的多模态调用失败；不携带可能回显请求内容的底层异常。 */
final class MultimodalCallException extends Exception {

    private final Status status;
    private final Object[] arguments;

    MultimodalCallException(Status status, String messageKey, Object... arguments) {
        super(messageKey, null, false, false);
        this.status = status;
        this.arguments = arguments;
    }

    Object[] arguments() {
        return arguments;
    }

    Status status() {
        return status;
    }
}
