package top.sywyar.pixivdownload.ai.controller;

import top.sywyar.pixivdownload.multimodal.api.MultimodalInference.Status;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable;

import java.util.Locale;

/**
 * 图片输入测试的响应。
 *
 * @param success 模型是否正确识别了测试图片
 * @param code    失败原因的稳定代码；已有图片测试时为 {@code busy}，成功时为 {@code null}
 * @param error   本应用生成的安全失败摘要；成功或模型未识别图片时为 {@code null}
 * @param reply   模型回复的简短摘录；没有收到回复时为 {@code null}
 */
public record AiImageTestResponse(
        boolean success,
        @HttpApiNullable String code,
        @HttpApiNullable String error,
        @HttpApiNullable String reply
) {

    /** 本机 GUI 只投影受控摘要到可展示字段。 */
    public record Desktop(
            boolean success,
            @HttpApiNullable String code,
            @HttpApiNullable String notice,
            @HttpApiNullable String reply,
            boolean newKey
    ) {}

    Desktop forDesktop(boolean newKey) {
        return new Desktop(success, code, error, reply, success && newKey);
    }

    static AiImageTestResponse recognized(String reply) {
        return new AiImageTestResponse(true, null, null, reply);
    }

    static AiImageTestResponse notRecognized(String reply) {
        return new AiImageTestResponse(false, "not-recognized", null, reply);
    }

    static AiImageTestResponse failed(Status status, String error) {
        return new AiImageTestResponse(false, status.name().toLowerCase(Locale.ROOT).replace('_', '-'), error, null);
    }
}
