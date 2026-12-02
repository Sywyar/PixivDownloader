package top.sywyar.pixivdownload.plugin;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.http.MediaType;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import top.sywyar.pixivdownload.plugin.lifecycle.ExternalPluginContextManager;
import top.sywyar.pixivdownload.plugin.runtime.PluginRuntimeManager;
import top.sywyar.pixivdownload.plugin.runtime.PluginRuntimeStatus;
import top.sywyar.pixivdownload.plugin.api.service.ServiceAccessException;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "pixivdownload.config-dir=target/test-runtime/multimodal-with-ai/config",
        "pixivdownload.state-dir=target/test-runtime/multimodal-with-ai/state",
        "pixivdownload.data-dir=target/test-runtime/multimodal-with-ai/data",
        "pixivdownload.plugins-dir=target/test-runtime/multimodal-with-ai/plugins",
        "download.root-folder=target/test-runtime/multimodal-with-ai/downloads/{artwork_id}",
        "setup.browser.auto-open=false"
})
@ContextConfiguration(initializers = PluginTestProvenance.VerifiedLocalSqliteBootstrapInitializer.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIf("staged")
@DisplayName("宿主未知的使用方经契约包调用 AI 插件的多模态能力")
class MultimodalInferencePluginContractTest {

    private static final MultimodalInferenceFixture FIXTURE = MultimodalInferenceFixture.stage("multimodal-with-ai", true);

    @SuppressWarnings("unused")
    static boolean staged() {
        return FIXTURE != null;
    }

    @Autowired
    private PluginRuntimeManager pluginRuntimeManager;
    @Autowired
    private PluginRuntimeStatus pluginRuntimeStatus;
    @Autowired
    private ExternalPluginContextManager contexts;
    @Autowired
    private WebApplicationContext web;

    @AfterAll
    void release() {
        if (pluginRuntimeManager != null) {
            pluginRuntimeManager.shutdown();
        }
        FIXTURE.close();
    }

    @Test
    @DisplayName("契约、AI 与使用方均启动，超过单次复制预算的图片分片送达模型服务")
    void unknownConsumerSendsLargeImage() throws Exception {
        assertThat(pluginRuntimeStatus.hasFailures()).isFalse();
        assertThat(pluginRuntimeStatus.startedPluginIds())
                .contains("multimodal-inference-contract", "ai", "image-reader");
        byte[] image = new byte[2 * 1024 * 1024 + 17];
        System.arraycopy(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A}, 0, image, 0, 8);
        image[image.length - 1] = 42;

        assertThat(call(reader(), "available")).isEqualTo(true);
        assertThat(call(reader(), "read", "image/png", image)).isEqualTo("OK:a picture");
        assertThat(FIXTURE.requestText.get()).isEqualTo("describe");
        assertThat(FIXTURE.requestUrl.get()).isEqualTo("data:image/png;base64,"
                + Base64.getEncoder().encodeToString(image));
    }

    @Test
    @DisplayName("与声明类型不符的内容跨插件返回稳定结果码，不到达模型服务")
    void reportsStableStatusAcrossPlugins() throws Exception {
        FIXTURE.requestUrl.set(null);
        assertThat(call(reader(), "read", "image/jpeg", new byte[]{1, 2, 3})).isEqualTo("INVALID_REQUEST");
        assertThat(call(reader(), "read", "image/gif", new byte[]{1, 2, 3})).isEqualTo("INVALID_REQUEST");
        assertThat(FIXTURE.requestUrl.get()).isNull();
    }

    @Test
    @DisplayName("实际服务代理同时交付上限输入和回复，并在触网上游前拒绝结构超限")
    void reservesCopyBudgetForMaxReply() throws Exception {
        Object consumer = reader();
        var limits = (List<?>) call(consumer, "textLimits");
        int messages = (Integer) limits.get(0);
        int parts = (Integer) limits.get(1);
        int chars = (Integer) limits.get(2);
        String fullReply = "答".repeat((Integer) limits.get(3));
        int requestsBefore = FIXTURE.requests.get();

        FIXTURE.reply.set(fullReply);
        try {
            assertThat(call(consumer, "inferText", messages, parts, chars))
                    .isEqualTo(List.of("OK", fullReply, ""));
            assertThat(FIXTURE.requests).hasValue(requestsBefore + 1);

            var tooManyParts = (List<?>) call(consumer, "inferText", 1, 3_000, 126_000);
            assertThat(tooManyParts.get(0)).isEqualTo("LIMIT_EXCEEDED");
            assertThat(tooManyParts.get(2).toString()).isNotBlank();
            var tooManyMessages = (List<?>) call(consumer, "inferText", messages + 1, messages + 1, 1_000);
            assertThat(tooManyMessages.get(0)).isEqualTo("LIMIT_EXCEEDED");
            assertThat(FIXTURE.requests).hasValue(requestsBefore + 1);
        } finally {
            FIXTURE.reply.set("a picture");
        }
    }

    @Test
    @DisplayName("提供者限制与宿主复制限制分别返回稳定结果与宿主异常，均不触网")
    void distinguishesProviderAndHostLimits() throws Exception {
        Object consumer = reader();
        int requestsBefore = FIXTURE.requests.get();
        var limits = (List<?>) call(consumer, "textLimits");
        int textLimit = (Integer) limits.get(2);
        var providerLimit = (List<?>) call(consumer, "inferText", 1, 1, textLimit + 1);
        assertThat(providerLimit.getFirst()).isEqualTo("LIMIT_EXCEEDED");
        assertThatThrownBy(() -> call(consumer, "inferText", 1, 1, 550_000))
                .hasCauseInstanceOf(ServiceAccessException.class)
                .cause().isInstanceOfSatisfying(ServiceAccessException.class, failure ->
                        assertThat(failure.reason()).isEqualTo(ServiceAccessException.Reason.INVALID_VALUE));
        assertThat(FIXTURE.requests).hasValue(requestsBefore);
    }

    @Test
    @DisplayName("图片测试接口向模型发送随机图并按答案判定")
    void imageTestEndpointChecksTheAnswer() throws Exception {
        FIXTURE.requestUrl.set(null);
        var body = imageTest();
        assertThat(body.path("success").asBoolean()).isFalse();
        assertThat(body.path("code").asString()).isEqualTo("not-recognized");
        assertThat(body.path("reply").asString()).isEqualTo("a picture");

        String url = FIXTURE.requestUrl.get();
        assertThat(url).startsWith("data:image/png;base64,");
        var image = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(url.substring(url.indexOf(',') + 1))));
        assertThat(image.getRGB(0, 0)).isNotEqualTo(image.getRGB(image.getWidth() - 1, 0));
    }

    @Test
    @DisplayName("连接与图片测试的本机上游回显发送值或表单原值时均会脱敏")
    void localTestEndpointsRedactBearerAndRawFormValues() throws Exception {
        String raw = "  fixture-padded-key  ";
        var json = JsonMapper.shared();
        try {
            FIXTURE.rawReply.set(json.writeValueAsString(Map.of("choices", List.of(Map.of("finish_reason", "stop",
                    "message", Map.of("content", "normal " + raw + " / " + raw.trim()))))));
            for (String endpoint : List.of("ai-test", "ai-image-test")) {
                var result = desktopAction(endpoint, FIXTURE.baseUrl(), raw);
                assertThat(FIXTURE.authorization.get()).isEqualTo("Bearer " + raw.trim());
                assertThat(result.path("reply").asString()).isEqualTo("normal [redacted] / [redacted]");
            }
        } finally {
            FIXTURE.rawReply.set(null);
        }
    }

    @Test
    @DisplayName("真实本机图片测试只投影内容过滤、拒答、权限和超时的安全摘要")
    void desktopImageTestProjectsOnlySafeSummaries() throws Exception {
        String echoed = "private-upstream-marker";
        try {
            for (var row : List.of(
                    List.of("200", "{\"choices\":[{\"message\":{\"content\":\"" + echoed
                            + "\"},\"finish_reason\":\"content_filter\"}]}", "rejected", "content filtering"),
                    List.of("200", "{\"choices\":[{\"message\":{\"refusal\":\"" + echoed
                            + "\"},\"finish_reason\":\"stop\"}]}", "rejected", "refused"),
                    List.of("403", "{\"error\":\"" + echoed + "\"}", "rejected", "HTTP 403"),
                    List.of("408", "{\"error\":\"" + echoed + "\"}", "failed", "HTTP 408"))) {
                FIXTURE.status.set(Integer.parseInt(row.get(0)));
                FIXTURE.rawReply.set(row.get(1));
                var body = desktopAction("ai-image-test", FIXTURE.baseUrl(), "fixture-only");
                assertThat(body.path("code").asString()).isEqualTo(row.get(2));
                assertThat(body.path("notice").asString()).contains(row.get(3));
                assertThat(body.has("error")).isFalse();
                assertThat(body.toString()).doesNotContain(echoed, "fixture-only");
                var admin = imageTest();
                assertThat(admin.path("error").asString()).isNotBlank().doesNotContain(echoed, "fixture-only");
                assertThat(admin.has("notice")).isFalse();
            }
        } finally {
            FIXTURE.rawReply.set(null);
            FIXTURE.status.set(200);
        }
    }

    @Test
    @DisplayName("五种语言的接口目录均包含图片测试的契约说明")
    void imageTestEndpointIsDocumented() throws Exception {
        for (String language : List.of("zh-CN", "en-US", "zh-Hant", "ja-JP", "ko-KR")) {
            var catalog = JsonMapper.shared().readTree(mvc().perform(get("/api/openapi.json").param("lang", language))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
            var operation = catalog.path("paths").path("/api/admin/ai/image-test").path("post");
            var desktop = catalog.path("paths").path("/api/gui/ai-image-test").path("post");
            String desktopSchema = desktop.at("/responses/200/content/application~1json/schema/$ref").asString("");
            assertThat(desktopSchema).as(language).endsWith("AiImageTestResponse.Desktop");
            assertThat(catalog.at(desktopSchema.substring(1) + "/properties/notice/description").asString(""))
                    .as(language).isNotBlank();
            assertThat(operation.path("summary").asString("")).as(language).isNotBlank();
            assertThat(operation.path("description").asString("")).as(language).contains("not-recognized", "busy");
            assertThat(operation.at("/responses/200/description").asString("")).as(language).isNotBlank();
            assertThat(operation.toString()).contains("ai:connection.test");
            var schema = catalog.at("/components/schemas").properties().stream()
                    .filter(entry -> entry.getKey().endsWith("AiImageTestResponse")).findFirst().orElseThrow().getValue();
            assertThat(schema.at("/properties/code/description").asString("")).as(language).contains("busy");
            for (String field : List.of("success", "code", "error", "reply")) {
                assertThat(schema.at("/properties/" + field + "/description").asString("")).as(language + field).isNotBlank();
            }
        }
    }

    private JsonNode desktopAction(String action, String address, String credential) throws Exception {
        return JsonMapper.shared().readTree(mvc().perform(post("/api/gui/" + action)
                        .header(HttpHeaders.HOST, "localhost").header(HttpHeaders.ACCEPT_LANGUAGE, "en-US")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JsonMapper.shared().writeValueAsString(Map.of("baseUrl", address,
                                "apiKey", credential, "model", "fixture-model", "useProxy", false))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    private JsonNode imageTest() throws Exception {
        return JsonMapper.shared().readTree(mvc().perform(post("/api/admin/ai/image-test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JsonMapper.shared().writeValueAsString(Map.of("baseUrl", FIXTURE.baseUrl(),
                                "apiKey", "", "model", "fixture-model", "useProxy", false))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    private MockMvc mvc() {
        return MockMvcBuilders.webAppContextSetup(web).build();
    }

    private Object reader() {
        return contexts.contextFor("image-reader").orElseThrow().getBean("imageReader");
    }

    private static Object call(Object reader, String method, Object... arguments) throws Exception {
        Class<?>[] types = Arrays.stream(arguments).map(Object::getClass).toArray(Class<?>[]::new);
        return reader.getClass().getMethod(method, types).invoke(reader, arguments);
    }
}
