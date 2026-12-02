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
import top.sywyar.pixivdownload.ai.AiChatClient;
import top.sywyar.pixivdownload.ai.AiClientException;
import top.sywyar.pixivdownload.ai.AiClientSettings;
import top.sywyar.pixivdownload.ai.AiConfig;
import top.sywyar.pixivdownload.ai.model.AiChatOptions;
import top.sywyar.pixivdownload.ai.model.AiChatResult;
import top.sywyar.pixivdownload.ai.probe.ConnectivityProbeRequest;
import top.sywyar.pixivdownload.ai.protocol.OpenAiProtocol;
import top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiGroup;
import top.sywyar.pixivdownload.web.LocalRequestTrust;

import java.util.regex.Pattern;

/**
 * GUI 配置页"测试 AI 连接"按钮对应的 REST 端点。
 * <p>
 * 路径 {@code /api/gui/ai-test} 由 {@code AuthFilter} 对 {@code /api/gui/**} 统一施加"本地请求 + GUI token"
 * 双校验；这里再次显式执行本地请求校验作为深度防御。
 * <p>
 * 接收 GUI 当前表单的 AI 设置 DTO（含 API Key，仅在 localhost 同进程内传递），用一条极短的探测 prompt 调用
 * {@link AiChatClient#chatTest}，把模型回复摘录 / 失败摘要原样回给 GUI；失败摘要绝不含 API Key。
 */
@HttpApiGroup("ai-ai")
@RestController
@RequiredArgsConstructor
public class AiTestController {

    /** 连通性探测请求实体：固定提示词，要求模型只回一个词，尽量少消耗 token。 */
    private static final ConnectivityProbeRequest PROBE = new ConnectivityProbeRequest();

    /** 回显给 GUI 的模型回复最多保留的字符数。 */
    private static final int MAX_REPLY_LENGTH = 200;

    private final AiChatClient aiService;
    private final AiConfig aiConfig;

    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json", schema = @Schema(implementation = AiTestResponse.Desktop.class)))
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "403", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @PostMapping("/api/gui/ai-test")
    public ResponseEntity<?> test(@RequestBody AiTestRequest body,
                                  HttpServletRequest request) {
        if (!trustedLocalRequest(request)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiErrorResponse.of("auth.local-only", "Forbidden: local access only"));
        }
        return testSettings(body, true);
    }

    /** 管理员入口使用临时设置；身份与 CSRF 由声明路由统一校验。 */
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json", schema = @Schema(implementation = AiTestResponse.class)))
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @PostMapping("/api/admin/ai/test")
    public ResponseEntity<?> testAdmin(@top.sywyar.pixivdownload.plugin.api.web.RequestBodyLimit(64 * 1024) @RequestBody AiTestRequest body) {
        return testSettings(body, false);
    }

    private ResponseEntity<?> testSettings(AiTestRequest body, boolean desktop) {
        if (body == null) {
            return ResponseEntity.badRequest()
                    .body(ApiErrorResponse.of("ai.settings.missing", "missing settings"));
        }

        AiClientSettings settings = body.toClientSettings();
        boolean newKey = desktop && body.hasNewKey(aiConfig.getApiKey());
        AiTestResponse response;
        try {
            AiChatResult result = aiService.chatTest(ConnectivityProbeRequest.CALL_TYPE,
                    settings, PROBE.toMessages(), AiChatOptions.defaults());
            response = AiTestResponse.ok(replyExcerpt(result.content(), settings.apiKey()));
        } catch (AiClientException e) {
            response = AiTestResponse.fail(e.getMessage());
        }
        return ResponseEntity.ok(desktop ? response.forDesktop(newKey) : response);
    }

    /** 回显前移除密钥，再压成单行并截断。 */
    static String replyExcerpt(String reply, String secret) {
        if (reply == null) {
            return "";
        }
        String bearer = OpenAiProtocol.bearerKey(secret);
        String redacted = reply;
        if (!bearer.isEmpty()) {
            String pattern = Pattern.quote(secret);
            if (!bearer.equals(secret)) {
                pattern += "|" + Pattern.quote(bearer);
            }
            redacted = reply.replaceAll(pattern, "[redacted]");
        }
        String oneLine = redacted.replaceAll("\\s+", " ").trim();
        return oneLine.length() > MAX_REPLY_LENGTH ? oneLine.substring(0, MAX_REPLY_LENGTH) + "…" : oneLine;
    }

    static boolean trustedLocalRequest(HttpServletRequest request) {
        return request != null && LocalRequestTrust.isTrustedLocalRequest(
                request.getRemoteAddr(),
                request.getHeader("Host"),
                request.getHeader("X-Forwarded-For"),
                request.getHeader("X-Real-IP"),
                request.getHeader("Forwarded"),
                request.getHeader("Origin"));
    }
}
