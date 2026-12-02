package top.sywyar.pixivdownload.ai;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import top.sywyar.pixivdownload.plugin.api.plugin.AtomicConfigurationProperties;

import java.util.Objects;

/** AI 配置由插件子上下文绑定，普通配置与专属凭据一起发布。 */
@ConfigurationProperties(prefix = "ai")
public class AiConfig implements AtomicConfigurationProperties<AiConfig.Snapshot> {

    public static final String KEY_ENABLED = "ai.enabled";
    public static final String KEY_BASE_URL = "ai.base-url";
    public static final String KEY_API_KEY = "ai.api-key";
    public static final String KEY_MODEL = "ai.model";
    public static final String KEY_USE_PROXY = "ai.use-proxy";

    private volatile Snapshot current;

    public AiConfig() {
        this(new Snapshot(false, "", "", "", false));
    }

    public AiConfig(Snapshot initial) {
        current = Objects.requireNonNull(initial);
    }

    public Snapshot snapshot() {
        return current;
    }

    @Override
    public Class<Snapshot> snapshotType() {
        return Snapshot.class;
    }

    @Override
    public void publish(Snapshot snapshot) {
        current = Objects.requireNonNull(snapshot);
    }

    public record Snapshot(@DefaultValue("false") boolean enabled,
                           String baseUrl, String apiKey, String model,
                           @DefaultValue("false") boolean useProxy) {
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
