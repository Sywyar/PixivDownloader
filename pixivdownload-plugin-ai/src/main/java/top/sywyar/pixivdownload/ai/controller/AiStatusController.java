package top.sywyar.pixivdownload.ai.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.sywyar.pixivdownload.ai.AiChatClient;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiGroup;

/**
 * 文本模型（LLM）配置状态查询端点。
 * <p>
 * 浏览器读取 {@code /api/admin/ai/status} 需要管理员会话。前端按返回的配置状态决定
 * 是否展示小说或系列详情页的「AI 翻译」入口。
 * <p>
 * 仅下发一个 {@code configured} 布尔值，<b>绝不</b>回显 base-url / api-key / model 等配置明文。
 */
@HttpApiGroup("ai-ai")
@RestController
@RequestMapping("/api/admin/ai")
@RequiredArgsConstructor
public class AiStatusController {

    private final AiChatClient aiService;

    /** 文本模型是否已配置就绪（纯配置检查、不触网）。 */
    public record AiStatusResponse(boolean configured) {}

    @GetMapping("/status")
    public AiStatusResponse status() {
        return new AiStatusResponse(aiService.isConfigured());
    }
}
