package top.sywyar.pixivdownload.ai.controller;

import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import top.sywyar.pixivdownload.ai.AiClientSettings;
import top.sywyar.pixivdownload.ai.AiConfig;
import top.sywyar.pixivdownload.ai.multimodal.AiMultimodalInference;
import top.sywyar.pixivdownload.ai.probe.ImageProbeRequest;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference.Result;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference.Status;
import top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiGroup;
import top.sywyar.pixivdownload.plugin.api.web.RequestBodyLimit;

import java.util.random.RandomGenerator;

/** 用当前未保存的表单设置发送一张随机测试图，并核对模型是否真的识别了图片。 */
@HttpApiGroup("ai-ai")
@RestController
@RequiredArgsConstructor
public class AiImageTestController {

    private final AiMultimodalInference inference;
    private final AiConfig aiConfig;

    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json", schema = @Schema(implementation = AiImageTestResponse.Desktop.class)))
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "403", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @PostMapping("/api/gui/ai-image-test")
    public ResponseEntity<?> test(@RequestBody AiTestRequest body, HttpServletRequest request) {
        if (!AiTestController.trustedLocalRequest(request)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiErrorResponse.of("auth.local-only", "Forbidden: local access only"));
        }
        return testSettings(body, true);
    }

    /** 管理员入口使用临时设置；身份与 CSRF 由声明路由统一校验。 */
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json", schema = @Schema(implementation = AiImageTestResponse.class)))
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @PostMapping("/api/admin/ai/image-test")
    public ResponseEntity<?> testAdmin(@RequestBodyLimit(64 * 1024) @RequestBody AiTestRequest body) {
        return testSettings(body, false);
    }

    private ResponseEntity<?> testSettings(AiTestRequest body, boolean desktop) {
        if (body == null) {
            return ResponseEntity.badRequest()
                    .body(ApiErrorResponse.of("ai.settings.missing", "missing settings"));
        }
        AiClientSettings settings = body.toClientSettings();
        boolean newKey = desktop && body.hasNewKey(aiConfig.getApiKey());
        ImageProbeRequest probe = ImageProbeRequest.random(RandomGenerator.getDefault());
        Result result = inference.probe(settings, probe);
        AiImageTestResponse response;
        if (result.status() == Status.OK) {
            String reply = AiTestController.replyExcerpt(result.text(), settings.apiKey());
            response = probe.recognized(result.text())
                    ? AiImageTestResponse.recognized(reply) : AiImageTestResponse.notRecognized(reply);
        } else {
            response = AiImageTestResponse.failed(result.status(), result.detail());
        }
        return ResponseEntity.ok(desktop ? response.forDesktop(newKey) : response);
    }
}
