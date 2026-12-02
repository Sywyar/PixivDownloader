package top.sywyar.pixivdownload.ai.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/** Chat Completions 请求体；文本与多模态调用共用同一套模型参数规则。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatRequest(
        String model,
        List<?> messages,
        Double temperature,
        @JsonProperty("max_tokens") Integer maxTokens,
        @JsonProperty("max_completion_tokens") Integer maxCompletionTokens,
        @JsonProperty("reasoning_effort") String reasoningEffort,
        @JsonProperty("reasoning_split") Boolean reasoningSplit,
        @JsonProperty("response_format") ResponseFormat responseFormat,
        boolean stream
) {

    public record ResponseFormat(String type) {
    }

    public static ChatRequest of(String model, List<?> messages, Double temperature,
                                 Integer maxTokens, boolean jsonObject) {
        boolean luna = "gpt-6-luna".equals(model);
        boolean routedLuna = "openai/gpt-6-luna".equals(model);
        // Luna 关闭推理才接受调用方的 temperature；直连接口使用新的输出上限字段。
        // MiniMax 必须分离思考内容，避免 <think> 标签混入翻译正文和结构化分析结果。
        return new ChatRequest(model, messages, temperature,
                luna ? null : maxTokens, luna ? maxTokens : null,
                luna || routedLuna ? "none" : null,
                "MiniMax-M3".equals(model) ? Boolean.TRUE : null,
                jsonObject ? new ResponseFormat("json_object") : null, false);
    }
}
