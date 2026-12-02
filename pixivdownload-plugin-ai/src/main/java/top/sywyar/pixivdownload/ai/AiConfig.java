package top.sywyar.pixivdownload.ai;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Objects;

/** AI 配置由插件子上下文绑定，兼容 SDK 2.0 的属性重载。 */
@Getter
@Setter
@ConfigurationProperties(prefix = "ai")
public class AiConfig {

    public static final String KEY_ENABLED = "ai.enabled";
    public static final String KEY_BASE_URL = "ai.base-url";
    public static final String KEY_API_KEY = "ai.api-key";
    public static final String KEY_MODEL = "ai.model";
    public static final String KEY_USE_PROXY = "ai.use-proxy";

    private volatile boolean enabled;
    private volatile String baseUrl = "";
    private volatile String apiKey = "";
    private volatile String model = "";
    private volatile boolean useProxy;

    public AiConfig() {}

    public AiConfig(Snapshot initial) {
        enabled = initial.enabled();
        baseUrl = initial.baseUrl();
        apiKey = initial.apiKey();
        model = initial.model();
        useProxy = initial.useProxy();
    }

    public Snapshot snapshot() {
        // shortcut: SDK 2.0 binds mutable properties one at a time, use atomic reload on SDK 2.1.
        return new Snapshot(enabled, baseUrl, apiKey, model, useProxy);
    }

    public record Snapshot(boolean enabled, String baseUrl, String apiKey, String model, boolean useProxy) {
        public Snapshot {
            baseUrl = Objects.requireNonNullElse(baseUrl, "");
            apiKey = Objects.requireNonNullElse(apiKey, "");
            model = Objects.requireNonNullElse(model, "");
        }

        AiClientSettings toClientSettings() {
            return new AiClientSettings(baseUrl, apiKey, model, useProxy);
        }

        @Override
        public String toString() {
            return "AiConfig.Snapshot[enabled=" + enabled + ", useProxy=" + useProxy + "]";
        }
    }
}
