package top.sywyar.pixivdownload.ai;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;
import tools.jackson.core.JacksonException;
import top.sywyar.pixivdownload.ai.model.AiChatMessage;
import top.sywyar.pixivdownload.ai.model.AiChatOptions;
import top.sywyar.pixivdownload.ai.model.AiChatResult;
import top.sywyar.pixivdownload.ai.model.AiModelInfo;
import top.sywyar.pixivdownload.ai.protocol.AiDiagnostics;
import top.sywyar.pixivdownload.ai.protocol.ChatRequest;
import top.sywyar.pixivdownload.ai.protocol.ChatResponse;
import top.sywyar.pixivdownload.ai.protocol.OpenAiProtocol;
import top.sywyar.pixivdownload.i18n.MessageResolver;

import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * 大语言模型（LLM）调用服务。统一走 <b>OpenAI Chat Completions 兼容协议</b>：
 * {@code POST {base-url}/chat/completions}，鉴权头 {@code Authorization: Bearer <api-key>}。
 * <p>
 * 三个入口：
 * <ul>
 *   <li>{@link #chat} —— 业务路径，使用当前 {@link AiConfig}；总开关关闭 / 缺关键配置 / 请求失败时抛
 *       {@link AiClientException}（调用方决定如何处理）</li>
 *   <li>{@link #chatTest} —— GUI 连通性测试路径，使用调用方传入的临时 {@link AiClientSettings}（不读取
 *       {@link AiConfig}，也不检查总开关），失败抛 {@link AiClientException}</li>
 *   <li>{@link #listModels} —— GUI 模型查询路径，用同一组临时设置读取 OpenAI 兼容的模型列表</li>
 * </ul>
 * 是否走 HTTP 代理由 {@link AiClientSettings#useProxy()} 决定：为 {@code true} 时使用注入的
 * {@code aiProxyRestTemplate}（路由经 {@link top.sywyar.pixivdownload.config.OutboundProxySettings} 的 host:port），
 * 否则直连。全程 UTF-8；API Key 绝不写入日志 / 失败摘要 / 响应。
 */
@Service
@Slf4j
public class OpenAiCompatibleAiClient implements AiChatClient {

    private static final String FINGERPRINT_PROTOCOL = "openai-compatible-v1";
    private static final String MODELS_PATH = "/models";
    private static final int MAX_MODELS = 2_000;
    private static final int MAX_MODEL_PAGE_BYTES = 2 * 1024 * 1024;
    private static final int MAX_MODEL_TOTAL_BYTES = 8 * 1024 * 1024;
    private static final int MAX_MODEL_PAGES = 20;
    private static final long MODEL_QUERY_BUDGET_NANOS = Duration.ofSeconds(30).toNanos();
    private static final int MAX_MODEL_ID_LENGTH = 256;
    private static final int MAX_MODEL_OWNER_LENGTH = 128;

    private final AiConfig aiConfig;
    private final MessageResolver messages;
    private final RestTemplate aiRestTemplate;
    private final RestTemplate aiProxyRestTemplate;

    public OpenAiCompatibleAiClient(AiConfig aiConfig,
                                    MessageResolver messages,
                                    @Qualifier("aiRestTemplate") RestTemplate aiRestTemplate,
                                    @Qualifier("aiProxyRestTemplate") RestTemplate aiProxyRestTemplate) {
        this.aiConfig = aiConfig;
        this.messages = messages;
        this.aiRestTemplate = aiRestTemplate;
        this.aiProxyRestTemplate = aiProxyRestTemplate;
    }

    /**
     * 业务路径对话：使用当前 {@link AiConfig}。总开关关闭、未配置 base-url / model 或请求失败时抛
     * {@link AiClientException}。
     *
     * @param callType 调用类型标签（如 {@code translation} / {@code translation.lang-probe}），仅用于日志标识
     * @param messages 对话消息序列（至少一条）
     * @param options  可选调参；{@code null} 等价于 {@link AiChatOptions#defaults()}
     */
    public AiChatResult chat(String callType, List<AiChatMessage> messages,
                             AiChatOptions options) throws AiClientException {
        AiConfig.Snapshot snapshot = aiConfig.snapshot();
        if (!snapshot.enabled()) {
            throw new AiClientException(localized("ai.error.disabled"));
        }
        return deliver(callType, snapshot.toClientSettings(), messages, options);
    }

    @Override
    public java.util.Optional<String> configurationFingerprint() {
        return activeSettings().map(OpenAiCompatibleAiClient::fingerprint);
    }

    @Override
    public AiChatResult chatBound(String expectedFingerprint, String callType,
                                 List<AiChatMessage> messages, AiChatOptions options) throws AiClientException {
        AiConfig.Snapshot snapshot = aiConfig.snapshot();
        if (!snapshot.enabled()) throw new AiClientException("AI_UNAVAILABLE");
        AiClientSettings settings = snapshot.toClientSettings();
        if (!fingerprint(settings).equals(expectedFingerprint)) throw new AiClientException("AI_CONFIG_CHANGED");
        return deliver(callType, settings, messages, options);
    }

    /** 当前已启用且填写完整的配置快照；凭据不参与就绪判断。 */
    public java.util.Optional<AiClientSettings> activeSettings() {
        AiConfig.Snapshot snapshot = aiConfig.snapshot();
        AiClientSettings settings = snapshot.toClientSettings();
        return snapshot.enabled()
                && settings.baseUrl() != null && !settings.baseUrl().isBlank()
                && settings.model() != null && !settings.model().isBlank()
                ? java.util.Optional.of(settings) : java.util.Optional.empty();
    }

    /** 与 {@link #configurationFingerprint()} 相同的配置身份；凭据轮换不改变身份。 */
    public static String fingerprint(AiClientSettings settings) {
        return OpenAiProtocol.fingerprint(FINGERPRINT_PROTOCOL, settings);
    }

    /**
     * GUI 连通性测试：使用调用方传入的临时设置（不读取 {@link AiConfig}、不检查总开关），失败抛
     * {@link AiClientException} 让 GUI 显示失败原因。失败摘要绝不含 API Key。
     *
     * @param callType 调用类型标签（如 {@code probe.connectivity}），仅用于日志标识
     */
    public AiChatResult chatTest(String callType, AiClientSettings settings,
                                 List<AiChatMessage> messages, AiChatOptions options) throws AiClientException {
        if (settings == null) {
            throw new AiClientException(localized("ai.error.settings-missing"));
        }
        return deliver(callType, settings, messages, options);
    }

    /**
     * 读取当前服务暴露的模型目录；目录可见不代表账户有调用权限。分页失败或超限不返回部分列表。
     */
    public List<AiModelInfo> listModels(AiClientSettings settings) throws AiClientException {
        if (settings == null) {
            throw new AiClientException(localized("ai.error.settings-missing"));
        }
        if (settings.baseUrl() == null || settings.baseUrl().isBlank()) {
            throw new AiClientException(localized("ai.error.base-url-missing"));
        }

        RestTemplate restTemplate = settings.useProxy() ? aiProxyRestTemplate : aiRestTemplate;
        try {
            URI endpoint = URI.create(OpenAiProtocol.endpointUrl(settings.baseUrl(), MODELS_PATH));
            boolean anthropic = "https".equalsIgnoreCase(endpoint.getScheme())
                    && "api.anthropic.com".equalsIgnoreCase(endpoint.getHost())
                    && (endpoint.getPort() == -1 || endpoint.getPort() == 443)
                    && "/v1/models".equals(endpoint.getPath())
                    && endpoint.getRawQuery() == null && endpoint.getRawFragment() == null;
            HttpHeaders headers = OpenAiProtocol.headers(null);
            if (anthropic) {
                headers.set("anthropic-version", "2023-06-01");
            }
            boolean authenticated = false;
            List<AiModelInfo> models = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            Set<String> cursors = new HashSet<>();
            String cursor = null;
            int totalBytes = 0;
            long started = System.nanoTime();
            for (int page = 0; page < MAX_MODEL_PAGES;) {
                if (Thread.currentThread().isInterrupted()
                        || System.nanoTime() - started >= MODEL_QUERY_BUDGET_NANOS) throw modelListFailure();
                URI uri = cursor == null ? endpoint : UriComponentsBuilder.fromUri(endpoint)
                        .queryParam("after_id", "{cursor}").encode().buildAndExpand(cursor).toUri();
                // 复用受管传输，直接检查状态，避免默认错误处理器先无界缓存错误正文。
                var request = restTemplate.getRequestFactory().createRequest(uri, HttpMethod.GET);
                request.getHeaders().putAll(headers);
                byte[] bytes;
                try (var response = request.execute()) {
                    if (!response.getStatusCode().is2xxSuccessful()) {
                        int status = response.getStatusCode().value();
                        if ((status == 401 || status == 403) && !authenticated
                                && settings.apiKey() != null && !settings.apiKey().isBlank()) {
                            if (anthropic) headers.set("x-api-key", settings.apiKey().trim());
                            else headers.setBearerAuth(settings.apiKey().trim());
                            authenticated = true;
                            // 整轮只允许一次鉴权重试，保留当前游标和累计预算。
                            continue;
                        }
                        String message = "HTTP " + status;
                        throw new AiClientException(message, new RestClientResponseException(
                                message, status, "", null, null, StandardCharsets.UTF_8));
                    }
                    int remaining = Math.min(MAX_MODEL_PAGE_BYTES, MAX_MODEL_TOTAL_BYTES - totalBytes);
                    if (response.getHeaders().getContentLength() > remaining) throw modelListFailure();
                    bytes = response.getBody().readNBytes(remaining + 1);
                    if (bytes.length > remaining) throw modelListFailure();
                }
                page++;
                totalBytes += bytes.length;
                if (System.nanoTime() - started >= MODEL_QUERY_BUDGET_NANOS) throw modelListFailure();
                ModelListResponse response = OpenAiProtocol.MAPPER.readValue(
                        new String(bytes, StandardCharsets.UTF_8), ModelListResponse.class);
                if (response == null || response.data() == null
                        || (response.nextPageToken() != null && !response.nextPageToken().isBlank()))
                    throw modelListFailure();
                for (ModelEntry entry : response.data()) {
                    if (entry == null || !entry.chatCandidate()) continue;
                    String id = entry.id() == null ? "" : entry.id().trim();
                    if (id.isEmpty()) continue;
                    if (id.length() > MAX_MODEL_ID_LENGTH
                            || id.codePoints().anyMatch(Character::isISOControl)) throw modelListFailure();
                    if (!seen.add(id)) continue;
                    if (models.size() >= MAX_MODELS) throw modelListFailure();
                    String owner = scalar(entry.ownedBy());
                    if (owner.length() > MAX_MODEL_OWNER_LENGTH)
                        owner = owner.substring(0, MAX_MODEL_OWNER_LENGTH) + "…";
                    models.add(new AiModelInfo(id, owner));
                }
                if (!Boolean.TRUE.equals(response.hasMore())) {
                    models.sort(Comparator.comparing(AiModelInfo::id, String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(AiModelInfo::id));
                    return List.copyOf(models);
                }
                cursor = response.lastId();
                if (!anthropic || cursor == null || cursor.isBlank() || cursor.length() > MAX_MODEL_ID_LENGTH
                        || !cursors.add(cursor) || response.data().isEmpty()) throw modelListFailure();
            }
            throw modelListFailure();
        } catch (JacksonException | IOException | RestClientException | IllegalArgumentException e) {
            throw modelListFailure();
        }
    }

    private AiClientException modelListFailure() {
        return new AiClientException(localized("ai.error.models-response-invalid"));
    }

    /**
     * 文本模型（LLM）是否已配置就绪：总开关开启且 base-url / model 均已填写。<b>纯配置检查、不触网、不读取密钥</b>，
     * 与 {@link #chat} 的前置校验（启用 + base-url + model）一致。供前端按可用性显隐依赖 LLM 的入口
     * （如「AI 翻译」按钮、「富感情朗读」选项），避免后端未配置时仍展示无法工作的入口。
     */
    public boolean isConfigured() {
        return activeSettings().isPresent();
    }

    // ── 内部 ─────────────────────────────────────────────────────────────────

    private AiChatResult deliver(String callType, AiClientSettings settings,
                                 List<AiChatMessage> chatMessages, AiChatOptions options) throws AiClientException {
        if (settings.baseUrl() == null || settings.baseUrl().isBlank()) {
            throw new AiClientException(localized("ai.error.base-url-missing"));
        }
        if (settings.model() == null || settings.model().isBlank()) {
            throw new AiClientException(localized("ai.error.model-missing"));
        }
        if (chatMessages == null || chatMessages.isEmpty()) {
            throw new AiClientException(localized("ai.error.messages-missing"));
        }
        AiChatOptions opts = options == null ? AiChatOptions.defaults() : options;

        String url = OpenAiProtocol.endpointUrl(settings.baseUrl(), OpenAiProtocol.CHAT_COMPLETIONS_PATH);
        byte[] requestBody = serialize(ChatRequest.of(settings.model(), chatMessages,
                opts.temperature(), opts.maxTokens(), opts.jsonObject()));
        HttpEntity<byte[]> entity = new HttpEntity<>(requestBody, OpenAiProtocol.headers(settings.apiKey()));
        RestTemplate restTemplate = settings.useProxy() ? aiProxyRestTemplate : aiRestTemplate;

        String type = callType == null || callType.isBlank() ? "unknown" : callType;
        String model = settings.model();
        String apiKey = settings.apiKey();
        long startedAtNs = System.nanoTime();
        try {
            ResponseEntity<byte[]> response = restTemplate.exchange(url, HttpMethod.POST, entity, byte[].class);
            AiChatResult result = parseResult(response.getBody());
            long elapsedMs = (System.nanoTime() - startedAtNs) / 1_000_000;
            log.info(logMessage("ai.log.chat.success", type, model, elapsedMs,
                    tokenStr(result.promptTokens()), tokenStr(result.completionTokens())));
            return result;
        } catch (RestClientException e) {
            long elapsedMs = (System.nanoTime() - startedAtNs) / 1_000_000;
            String msg = e instanceof RestClientResponseException response
                    ? AiDiagnostics.httpError(response.getStatusCode().value(),
                            response.getResponseBodyAsString(StandardCharsets.UTF_8), apiKey)
                    : AiDiagnostics.safeMessage(e, apiKey);
            log.warn(logMessage("ai.log.chat.failed", type, model, elapsedMs, msg));
            throw new AiClientException(msg, e);
        }
    }

    /** token 计数可能为 null（部分模型不回报），统一成日志字符串。 */
    private static String tokenStr(Integer count) {
        return count == null ? "?" : String.valueOf(count);
    }

    private AiChatResult parseResult(byte[] body) throws AiClientException {
        if (body == null || body.length == 0) {
            throw new AiClientException(localized("ai.error.empty-response"));
        }
        try {
            return ChatResponse.parse(body)
                    .orElseThrow(() -> new AiClientException(localized("ai.error.empty-response")));
        } catch (JacksonException e) {
            throw new AiClientException(localized("ai.error.empty-response"), e);
        }
    }

    private byte[] serialize(ChatRequest request) throws AiClientException {
        try {
            return OpenAiProtocol.MAPPER.writeValueAsBytes(request);
        } catch (Exception e) {
            throw new AiClientException(AiDiagnostics.safeMessage(e, null), e);
        }
    }

    private static String scalar(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").trim();
    }

    private String logMessage(String code, Object... args) {
        return messages.getForLog(code, args);
    }

    private String localized(String code, Object... args) {
        return messages.get(code, args);
    }

    // ── OpenAI 兼容协议的线缆 DTO（仅本服务内部使用）────────────────────────────

    private record ModelListResponse(List<ModelEntry> data,
                                     @JsonProperty("has_more") Boolean hasMore,
                                     @JsonProperty("last_id") String lastId,
                                     @JsonProperty("next_page_token") String nextPageToken) {
    }

    private record ModelEntry(String id, @JsonProperty("owned_by") String ownedBy,
                              String type, Capabilities capabilities) {
        private static final Set<String> NON_CHAT_TYPES = Set.of(
                "embedding", "embeddings", "rerank", "text2image", "text2video", "tts", "asr");

        boolean chatCandidate() {
            return (capabilities == null || !Boolean.FALSE.equals(capabilities.completionChat()))
                    && (type == null || !NON_CHAT_TYPES.contains(type));
        }
    }

    private record Capabilities(@JsonProperty("completion_chat") Boolean completionChat) {
    }

}
