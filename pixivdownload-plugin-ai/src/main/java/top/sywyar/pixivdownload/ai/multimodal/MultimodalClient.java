package top.sywyar.pixivdownload.ai.multimodal;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.web.client.RestTemplate;
import tools.jackson.core.JacksonException;
import top.sywyar.pixivdownload.ai.AiClientSettings;
import top.sywyar.pixivdownload.ai.model.AiChatResult;
import top.sywyar.pixivdownload.ai.protocol.ChatRequest;
import top.sywyar.pixivdownload.ai.protocol.ChatResponse;
import top.sywyar.pixivdownload.ai.protocol.OpenAiProtocol;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference.Status;
import top.sywyar.pixivdownload.plugin.api.http.OutboundHttpTransportException;

import java.io.IOException;
import java.net.URI;
import java.net.SocketTimeoutException;
import java.util.AbstractList;
import java.util.Base64;
import java.util.List;

/** 经 OpenAI 兼容端点发送图文消息；传输、鉴权与代理沿用 AI 插件已有的受管客户端。 */
final class MultimodalClient {

    static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;

    /** 文本与图片二选一。 */
    record Part(String text, MediaUploads.Image image) {
    }

    record Message(String role, List<Part> parts) {
    }

    private final RestTemplate direct;
    private final RestTemplate proxied;

    MultimodalClient(RestTemplate direct, RestTemplate proxied) {
        this.direct = direct;
        this.proxied = proxied;
    }

    AiChatResult send(AiClientSettings settings, List<Message> input, Integer maxTokens,
                      boolean jsonObject) throws MultimodalCallException {
        URI endpoint = endpoint(settings.baseUrl());
        ChatRequest body = ChatRequest.of(settings.model(),
                input.stream().map(MultimodalClient::wire).toList(), null, maxTokens, jsonObject);
        try {
            ClientHttpRequest request = (settings.useProxy() ? proxied : direct)
                    .getRequestFactory().createRequest(endpoint, HttpMethod.POST);
            request.getHeaders().putAll(OpenAiProtocol.headers(settings.apiKey()));
            // 直接写入请求体，避免再保留一份完整的序列化结果。
            OpenAiProtocol.MAPPER.writeValue(request.getBody(), body);
            try (var response = request.execute()) {
                int status = response.getStatusCode().value();
                if (!response.getStatusCode().is2xxSuccessful()) {
                    throw httpFailure(status);
                }
                byte[] bytes = response.getHeaders().getContentLength() > MAX_RESPONSE_BYTES
                        ? null : response.getBody().readNBytes(MAX_RESPONSE_BYTES + 1);
                if (bytes == null || bytes.length > MAX_RESPONSE_BYTES) {
                    throw invalidResponse();
                }
                ChatResponse decoded = OpenAiProtocol.MAPPER.readValue(bytes, ChatResponse.class);
                ChatResponse.Choice choice = decoded == null ? null : decoded.firstChoice();
                if (choice != null && "content_filter".equals(choice.finishReason())) {
                    throw new MultimodalCallException(Status.REJECTED, "ai.multimodal.error.content-filtered");
                }
                if (choice == null) {
                    throw invalidResponse();
                }
                if (choice.message() != null && choice.message().refusal() != null
                        && !choice.message().refusal().isBlank()) {
                    throw new MultimodalCallException(Status.REJECTED, "ai.multimodal.error.refused");
                }
                return decoded.result().filter(reply -> !reply.content().isBlank())
                        .orElseThrow(this::invalidResponse);
            }
        } catch (JacksonException e) {
            throw invalidResponse();
        } catch (IOException | OutboundHttpTransportException e) {
            boolean timedOut = NestedExceptionUtils.getMostSpecificCause(e) instanceof SocketTimeoutException;
            throw new MultimodalCallException(Status.FAILED, timedOut
                    ? "ai.multimodal.error.transport-timeout" : "ai.multimodal.error.transport");
        }
    }

    private URI endpoint(String baseUrl) throws MultimodalCallException {
        try {
            URI uri = URI.create(OpenAiProtocol.endpointUrl(baseUrl, OpenAiProtocol.CHAT_COMPLETIONS_PATH));
            if (("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null) {
                return uri;
            }
        } catch (IllegalArgumentException ignored) {
            // 与其它无效地址使用同一分类。
        }
        throw new MultimodalCallException(Status.NOT_CONFIGURED, "ai.multimodal.error.base-url-invalid");
    }

    private MultimodalCallException invalidResponse() {
        return new MultimodalCallException(Status.FAILED, "ai.error.empty-response");
    }

    private static MultimodalCallException httpFailure(int status) {
        return switch (status) {
            case 401 -> new MultimodalCallException(Status.REJECTED, "ai.multimodal.error.http-auth", status);
            case 403 -> new MultimodalCallException(Status.REJECTED, "ai.multimodal.error.http-forbidden", status);
            case 408 -> new MultimodalCallException(Status.FAILED, "ai.multimodal.error.http-timeout", status);
            case 429 -> new MultimodalCallException(Status.RATE_LIMITED, "ai.multimodal.error.http-rate-limited", status);
            default -> status >= 400 && status < 500
                    ? new MultimodalCallException(Status.REJECTED, "ai.multimodal.error.http-rejected", status)
                    : new MultimodalCallException(Status.FAILED, "ai.multimodal.error.http-failed", status);
        };
    }

    private static WireMessage wire(Message message) {
        List<Part> parts = message.parts();
        if (parts.size() == 1 && parts.get(0).image() == null) {
            return new WireMessage(message.role(), parts.get(0).text());
        }
        // 序列化到某张图片时才编码，不同时持有全部图片的 base64 文本。
        return new WireMessage(message.role(), new AbstractList<>() {
            @Override
            public Object get(int index) {
                Part part = parts.get(index);
                return part.image() == null ? new TextPart("text", part.text())
                        : new ImagePart("image_url", new ImageUrl("data:" + part.image().mediaType() + ";base64,"
                                + Base64.getEncoder().encodeToString(part.image().bytes())));
            }

            @Override
            public int size() {
                return parts.size();
            }
        });
    }

    private record WireMessage(String role, Object content) {
    }

    private record TextPart(String type, String text) {
    }

    private record ImagePart(String type, @JsonProperty("image_url") ImageUrl imageUrl) {
    }

    private record ImageUrl(String url) {
    }
}
