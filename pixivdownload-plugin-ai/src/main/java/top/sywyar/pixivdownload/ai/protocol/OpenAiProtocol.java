package top.sywyar.pixivdownload.ai.protocol;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import top.sywyar.pixivdownload.ai.AiClientSettings;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** OpenAI 兼容协议的地址、请求头、序列化与配置身份规则。 */
public final class OpenAiProtocol {

    public static final ObjectMapper MAPPER = JsonMapper.builderWithJackson2Defaults()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    public static final String CHAT_COMPLETIONS_PATH = "/chat/completions";

    private OpenAiProtocol() {
    }

    /** 在 base-url 后拼接协议路径，自动处理结尾斜杠。 */
    public static String endpointUrl(String baseUrl, String path) {
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed + path;
    }

    public static HttpHeaders headers(String apiKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        String bearer = bearerKey(apiKey);
        if (!bearer.isEmpty()) {
            headers.setBearerAuth(bearer);
        }
        return headers;
    }

    public static String bearerKey(String apiKey) {
        return apiKey == null || apiKey.isBlank() ? "" : apiKey.trim();
    }

    /** 凭据轮换不改变结果配置，也不把凭据摘要保存在任务中。 */
    public static String fingerprint(String protocol, AiClientSettings settings) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : List.of(protocol,
                    String.valueOf(settings.baseUrl()), String.valueOf(settings.model()))) {
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
