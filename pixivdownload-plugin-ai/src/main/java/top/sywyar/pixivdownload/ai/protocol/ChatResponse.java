package top.sywyar.pixivdownload.ai.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;
import top.sywyar.pixivdownload.ai.model.AiChatResult;

import java.util.List;
import java.util.Optional;

/** Chat Completions 响应体；缺少回复正文时不产生结果。 */
public record ChatResponse(List<Choice> choices, Usage usage) {

    public record Choice(Message message, @JsonProperty("finish_reason") String finishReason) {
    }

    public record Message(String content, String refusal) {
    }

    public record Usage(
            @JsonProperty("prompt_tokens") Integer promptTokens,
            @JsonProperty("completion_tokens") Integer completionTokens,
            @JsonProperty("total_tokens") Integer totalTokens
    ) {
    }

    /** 正文为 JSON null 或缺少回复时返回空值；JSON 无效时抛出解析异常。 */
    public static Optional<AiChatResult> parse(byte[] body) {
        ChatResponse response = OpenAiProtocol.MAPPER.readValue(body, ChatResponse.class);
        return response == null ? Optional.empty() : response.result();
    }

    public Choice firstChoice() {
        return choices == null || choices.isEmpty() ? null : choices.getFirst();
    }

    public Optional<AiChatResult> result() {
        Choice choice = firstChoice();
        if (choice == null || choice.message() == null || choice.message().content() == null) {
            return Optional.empty();
        }
        return Optional.of(new AiChatResult(choice.message().content(), choice.finishReason(),
                usage == null ? null : usage.promptTokens(),
                usage == null ? null : usage.completionTokens(),
                usage == null ? null : usage.totalTokens()));
    }
}
