package top.sywyar.pixivdownload.ai.multimodal;

import lombok.extern.slf4j.Slf4j;
import org.springframework.web.client.RestTemplate;
import top.sywyar.pixivdownload.ai.AiClientSettings;
import top.sywyar.pixivdownload.ai.OpenAiCompatibleAiClient;
import top.sywyar.pixivdownload.ai.model.AiChatResult;
import top.sywyar.pixivdownload.ai.probe.ImageProbeRequest;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * 以当前 AI 配置提供多模态推理。图片只随显式请求发送，不写盘、不进日志；
 * 配置、凭据、代理与文本调用相同，所选模型是否支持图片由模型服务判定。
 */
@Slf4j
public class AiMultimodalInference implements MultimodalInference {

    static final List<String> MEDIA_TYPES = List.of("image/jpeg", "image/png", "image/webp");
    static final int MAX_MEDIA_PER_REQUEST = 20;
    static final int MAX_MEDIA_BYTES = 6 * 1024 * 1024;
    static final int MAX_REQUEST_MEDIA_BYTES = 12 * 1024 * 1024;
    // 按宿主复制计费：每条消息 128 字节，每个片段 96 字节，文本每个 UTF-16 单元 2 字节。
    // 各项同时达上限时合计 992 KiB，为请求与结果的其余字段和容器预留 32 KiB。
    static final int MAX_MESSAGES = 256;
    static final int MAX_PARTS = 2048;
    static final int MAX_TEXT_CHARS = 128 * 1024;
    static final int MAX_REPLY_CHARS = 256 * 1024;
    static final int MAX_CONCURRENT = 2;
    private static final int MAX_CONCURRENT_PROBES = 1;
    private static final int MAX_FINISH_REASON_CHARS = 64;
    private static final Pattern CALL_TYPE = Pattern.compile("[a-z0-9._-]{1,64}");

    private record Prepared(List<MultimodalClient.Message> messages, int images, long imageBytes) {
    }

    private final OpenAiCompatibleAiClient configuration;
    private final MessageResolver messages;
    private final MultimodalClient client;
    private final MediaUploads uploads;
    private final Semaphore slots = new Semaphore(MAX_CONCURRENT);
    private final Semaphore probeSlots = new Semaphore(MAX_CONCURRENT_PROBES);

    public AiMultimodalInference(OpenAiCompatibleAiClient configuration, MessageResolver messages,
                                 RestTemplate direct, RestTemplate proxied) {
        this(configuration, messages, direct, proxied, System::nanoTime);
    }

    AiMultimodalInference(OpenAiCompatibleAiClient configuration, MessageResolver messages,
                          RestTemplate direct, RestTemplate proxied, LongSupplier clock) {
        this.configuration = configuration;
        this.messages = messages;
        this.client = new MultimodalClient(direct, proxied);
        this.uploads = new MediaUploads(clock);
    }

    @Override
    public Capabilities capabilities() {
        Optional<String> fingerprint = configuration.configurationFingerprint();
        return new Capabilities(fingerprint.isPresent(), fingerprint.orElse(null), MEDIA_TYPES,
                MAX_MEDIA_PER_REQUEST, MAX_MEDIA_BYTES, MAX_REQUEST_MEDIA_BYTES, MAX_TEXT_CHARS,
                MAX_MESSAGES, MAX_PARTS, MAX_REPLY_CHARS);
    }

    @Override
    public Upload open(String mediaType, int length) {
        if (!configuration.isConfigured()) {
            return new Upload(Status.NOT_CONFIGURED, null);
        }
        if (mediaType == null || !MEDIA_TYPES.contains(mediaType) || length <= 0) {
            return new Upload(Status.INVALID_REQUEST, null);
        }
        if (length > MAX_MEDIA_BYTES) {
            return new Upload(Status.LIMIT_EXCEEDED, null);
        }
        return uploads.open(mediaType, length).map(media -> new Upload(Status.OK, media))
                .orElseGet(() -> new Upload(Status.BUSY, null));
    }

    @Override
    public Status append(UUID media, int offset, byte[] bytes) {
        if (media == null || bytes == null || bytes.length == 0) {
            return Status.INVALID_REQUEST;
        }
        return bytes.length > CHUNK_BYTES ? Status.LIMIT_EXCEEDED : uploads.append(media, offset, bytes);
    }

    @Override
    public Result infer(Request request) {
        if (request == null || request.callType() == null || !CALL_TYPE.matcher(request.callType()).matches()) {
            return refused("unknown", Status.INVALID_REQUEST);
        }
        String type = request.callType();
        Optional<AiClientSettings> configured = configuration.activeSettings();
        if (configured.isEmpty()) {
            return refused(type, Status.NOT_CONFIGURED);
        }
        AiClientSettings settings = configured.get();
        if (request.expectedFingerprint() != null
                && !request.expectedFingerprint().equals(OpenAiCompatibleAiClient.fingerprint(settings))) {
            return refused(type, Status.CONFIG_CHANGED);
        }
        Prepared prepared;
        try {
            prepared = prepare(request);
        } catch (MultimodalCallException invalid) {
            return refused(type, invalid.status(),
                    invalid.getMessage() == null ? null : messages.get(invalid.getMessage(), invalid.arguments()));
        }
        if (!slots.tryAcquire()) {
            return refused(type, Status.BUSY);
        }
        try {
            return send(type, settings, request.maxTokens(), request.jsonObject(), prepared);
        } finally {
            slots.release();
        }
    }

    /** 连接测试：使用调用方传入的临时设置，不读取已保存配置，也不占用暂存空间与业务并发。 */
    public Result probe(AiClientSettings settings, ImageProbeRequest probe) {
        if (settings.baseUrl() == null || settings.baseUrl().isBlank()) {
            return notConfigured("ai.error.base-url-missing");
        }
        if (settings.model() == null || settings.model().isBlank()) {
            return notConfigured("ai.error.model-missing");
        }
        if (!probeSlots.tryAcquire()) {
            return refused(ImageProbeRequest.CALL_TYPE, Status.BUSY, messages.get("ai.multimodal.error.probe-busy"));
        }
        try {
            MediaUploads.Image image = new MediaUploads.Image("image/png", probe.png());
            return send(ImageProbeRequest.CALL_TYPE, settings, null, false, new Prepared(
                    List.of(new MultimodalClient.Message("user", List.of(
                            new MultimodalClient.Part(probe.prompt(), null),
                            new MultimodalClient.Part(null, image)))), 1, image.bytes().length));
        } finally {
            probeSlots.release();
        }
    }

    @Override
    public void close(UUID media) {
        if (media != null) {
            uploads.close(media);
        }
    }

    /** 插件停止时释放全部暂存图片；在途推理由宿主的服务租约等待退出。 */
    public void shutdown() {
        uploads.shutdown();
    }

    private Result notConfigured(String messageKey) {
        return new Result(Status.NOT_CONFIGURED, null, null, null, null, messages.get(messageKey));
    }

    private Result send(String type, AiClientSettings settings, Integer maxTokens, boolean jsonObject,
                        Prepared prepared) {
        long started = System.nanoTime();
        try {
            AiChatResult reply = client.send(settings, prepared.messages(), maxTokens, jsonObject);
            if (reply.content().length() > MAX_REPLY_CHARS) {
                throw new MultimodalCallException(Status.FAILED, "ai.multimodal.error.reply-too-large");
            }
            log.info(messages.getForLog("ai.log.multimodal.success", type, settings.model(), elapsed(started),
                    prepared.images(), prepared.imageBytes(),
                    tokens(reply.promptTokens()), tokens(reply.completionTokens())));
            return new Result(Status.OK, reply.content(), bounded(reply.finishReason()),
                    reply.promptTokens(), reply.completionTokens(), null);
        } catch (MultimodalCallException failure) {
            log.warn(messages.getForLog("ai.log.multimodal.failed", type, settings.model(), elapsed(started),
                    prepared.images(), prepared.imageBytes(), failure.status().name(),
                    messages.getForLog(failure.getMessage(), failure.arguments())));
            return new Result(failure.status(), null, null, null, null,
                    messages.get(failure.getMessage(), failure.arguments()));
        }
    }

    private Prepared prepare(Request request) throws MultimodalCallException {
        if (request.messages() == null || request.messages().isEmpty()
                || request.maxTokens() != null && request.maxTokens() <= 0) {
            throw invalid(Status.INVALID_REQUEST);
        }
        if (request.messages().size() > MAX_MESSAGES) {
            throw structureLimit();
        }
        int partsRemaining = MAX_PARTS;
        List<MultimodalClient.Message> result = new ArrayList<>();
        long text = 0;
        long bytes = 0;
        int images = 0;
        for (Message message : request.messages()) {
            if (message == null || message.role() == null || message.parts() == null || message.parts().isEmpty()) {
                throw invalid(Status.INVALID_REQUEST);
            }
            partsRemaining -= message.parts().size();
            if (partsRemaining < 0) {
                throw structureLimit();
            }
            List<MultimodalClient.Part> parts = new ArrayList<>();
            for (Part part : message.parts()) {
                if (part == null || (part.text() == null) == (part.media() == null)
                        || part.media() != null && message.role() != Role.USER) {
                    throw invalid(Status.INVALID_REQUEST);
                }
                MediaUploads.Image image = null;
                if (part.media() == null) {
                    text += part.text().length();
                } else {
                    image = uploads.complete(part.media()).orElseThrow(() -> invalid(Status.MEDIA_UNAVAILABLE));
                    images++;
                    bytes += image.bytes().length;
                }
                if (text > MAX_TEXT_CHARS || images > MAX_MEDIA_PER_REQUEST || bytes > MAX_REQUEST_MEDIA_BYTES) {
                    throw invalid(Status.LIMIT_EXCEEDED);
                }
                parts.add(new MultimodalClient.Part(part.text(), image));
            }
            result.add(new MultimodalClient.Message(switch (message.role()) {
                case SYSTEM -> "system";
                case USER -> "user";
                case ASSISTANT -> "assistant";
            }, List.copyOf(parts)));
        }
        return new Prepared(List.copyOf(result), images, bytes);
    }

    private Result refused(String type, Status status) {
        return refused(type, status, null);
    }

    private Result refused(String type, Status status, String detail) {
        // 并发已满和未配置可能被调用方反复查询，结果本身已携带原因。
        if (status == Status.BUSY || status == Status.NOT_CONFIGURED) {
            log.debug(messages.getForLog("ai.log.multimodal.refused", type, status.name()));
        } else {
            log.info(messages.getForLog("ai.log.multimodal.refused", type, status.name()));
        }
        return new Result(status, null, null, null, null, detail != null ? detail : messages.get(switch (status) {
            case NOT_CONFIGURED -> "ai.multimodal.error.not-configured";
            case CONFIG_CHANGED -> "ai.multimodal.error.config-changed";
            case MEDIA_UNAVAILABLE -> "ai.multimodal.error.media-unavailable";
            case LIMIT_EXCEEDED -> "ai.multimodal.error.limit-exceeded";
            case BUSY -> "ai.multimodal.error.busy";
            default -> "ai.multimodal.error.invalid-request";
        }));
    }

    private static MultimodalCallException structureLimit() {
        return new MultimodalCallException(Status.LIMIT_EXCEEDED, "ai.multimodal.error.structure-limit",
                MAX_MESSAGES, MAX_PARTS);
    }

    private static MultimodalCallException invalid(Status status) {
        return new MultimodalCallException(status, null);
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    private static String tokens(Integer count) {
        return count == null ? "?" : String.valueOf(count);
    }

    private static String bounded(String reason) {
        return reason == null || reason.length() <= MAX_FINISH_REASON_CHARS
                ? reason : reason.substring(0, MAX_FINISH_REASON_CHARS);
    }
}
