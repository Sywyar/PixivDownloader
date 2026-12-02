package example.imagereader;

import org.pf4j.Plugin;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference;
import top.sywyar.pixivdownload.plugin.api.plugin.PixivFeaturePlugin;
import top.sywyar.pixivdownload.plugin.api.plugin.PixivPluginProvider;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginKind;
import top.sywyar.pixivdownload.plugin.api.service.PluginServices;
import top.sywyar.pixivdownload.plugin.api.service.ServiceKey;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** 宿主与 AI 插件都不认识的使用方；只依赖契约包。 */
public final class ImageReaderPlugin extends Plugin implements PixivPluginProvider {

    static final ServiceKey<MultimodalInference> KEY =
            new ServiceKey<>(MultimodalInference.CONTRACT_ID, MultimodalInference.class);

    public PixivFeaturePlugin featurePlugin() {
        return new PixivFeaturePlugin() {
            public String id() { return "image-reader"; }
            public String displayName() { return "plugin.name"; }
            public String description() { return "plugin.summary"; }
            public PluginKind kind() { return PluginKind.FEATURE; }
            public List<ServiceKey<?>> serviceImports() { return List.of(KEY); }
        };
    }

    @Configuration(proxyBeanMethods = false)
    public static class Beans {
        @Bean
        Reader imageReader(PluginServices services) { return new Reader(services); }
    }

    public static final class Reader {
        private final PluginServices services;

        Reader(PluginServices services) { this.services = services; }

        public boolean available() { return services.find(KEY).isPresent(); }

        public List<Integer> textLimits() {
            var caps = services.require(KEY).capabilities();
            return List.of(caps.maxMessages(), caps.maxParts(), caps.maxTextChars(), caps.maxReplyChars());
        }

        public List<String> inferText(Integer messageCount, Integer partCount, Integer textChars) {
            var inference = services.require(KEY);
            var messages = new ArrayList<MultimodalInference.Message>();
            for (int message = 0; message < messageCount; message++) {
                var parts = new ArrayList<MultimodalInference.Part>();
                for (int i = message; i < partCount; i += messageCount) {
                    int length = textChars / partCount + (i < textChars % partCount ? 1 : 0);
                    parts.add(new MultimodalInference.Part("字".repeat(length), null));
                }
                messages.add(new MultimodalInference.Message(MultimodalInference.Role.USER, parts));
            }
            var result = inference.infer(new MultimodalInference.Request("image-reader.text", messages,
                    null, false, inference.capabilities().fingerprint()));
            return List.of(result.status().name(),
                    result.text() == null ? "" : result.text(), result.detail() == null ? "" : result.detail());
        }

        public String read(String type, byte[] bytes) {
            MultimodalInference inference = services.require(KEY);
            var upload = inference.open(type, bytes.length);
            if (upload.status() != MultimodalInference.Status.OK) return upload.status().name();
            UUID media = upload.media();
            try {
                for (int offset = 0; offset < bytes.length; offset += MultimodalInference.CHUNK_BYTES) {
                    var status = inference.append(media, offset, Arrays.copyOfRange(bytes, offset,
                            Math.min(bytes.length, offset + MultimodalInference.CHUNK_BYTES)));
                    if (status != MultimodalInference.Status.OK) return status.name();
                }
                var result = inference.infer(new MultimodalInference.Request("image-reader.describe", List.of(
                        new MultimodalInference.Message(MultimodalInference.Role.USER, List.of(
                                new MultimodalInference.Part("describe", null),
                                new MultimodalInference.Part(null, media)))),
                        null, false, inference.capabilities().fingerprint()));
                return result.status() + ":" + result.text();
            } finally {
                inference.close(media);
            }
        }
    }
}
