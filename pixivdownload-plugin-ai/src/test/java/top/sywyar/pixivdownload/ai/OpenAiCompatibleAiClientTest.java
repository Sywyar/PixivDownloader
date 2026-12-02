package top.sywyar.pixivdownload.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.ai.model.AiChatOptions;
import top.sywyar.pixivdownload.ai.preset.AiPresetRegistry;
import top.sywyar.pixivdownload.ai.probe.ConnectivityProbeRequest;

import java.io.IOException;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

@DisplayName("OpenAI 兼容聊天与模型列表")
class OpenAiCompatibleAiClientTest {

    @Test @DisplayName("绑定配置允许更换凭据，但模型改变后在请求前拒绝继续")
    void boundConfigurationRejectsChangedModel() throws Exception {
        var config = new AiConfig(new AiConfig.Snapshot(true, "https://example.test/v1",
                "fixture-old-key", "fixture-model", false));
        var direct = new RestTemplate();
        var server = MockRestServiceServer.bindTo(direct).build();
        var client = new OpenAiCompatibleAiClient(config, mock(MessageResolver.class), direct, direct);
        String fingerprint = client.configurationFingerprint().orElseThrow();
        config.publish(new AiConfig.Snapshot(true, "https://example.test/v1", "fixture-new-key", "fixture-model", false));
        assertThat(client.configurationFingerprint()).contains(fingerprint);
        server.expect(requestTo("https://example.test/v1/chat/completions"))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer fixture-new-key"))
                .andRespond(withSuccess("{\"choices\":[{\"message\":{\"content\":\"OK\"}}]}", MediaType.APPLICATION_JSON));
        assertThat(client.chatBound(fingerprint, "test", new ConnectivityProbeRequest().toMessages(),
                AiChatOptions.defaults()).content()).isEqualTo("OK");
        config.publish(new AiConfig.Snapshot(true, "https://example.test/v1", "fixture-new-key", "fixture-different-model", false));
        assertThatThrownBy(() -> client.chatBound(fingerprint, "test", new ConnectivityProbeRequest().toMessages(),
                AiChatOptions.defaults())).isInstanceOf(AiClientException.class);
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{}", "{\"choices\":[]}", "{\"choices\":[null]}", "{\"choices\":[{}]}", "broken"})
    @DisplayName("缺少回复正文或响应无效时返回受控失败")
    void unusableRepliesFailInControlledWay(String body) {
        RestTemplate direct = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(direct).build();
        MessageResolver messages = mock(MessageResolver.class);
        when(messages.get(anyString(), any(Object[].class))).thenAnswer(call -> call.getArgument(0));
        var client = new OpenAiCompatibleAiClient(new AiConfig(), messages, direct, new RestTemplate());
        server.expect(requestTo("https://example.test/v1/chat/completions"))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.chatTest("test", new AiClientSettings(
                "https://example.test/v1", "", "test-model", false),
                new ConnectivityProbeRequest().toMessages(), AiChatOptions.defaults()))
                .isInstanceOf(AiClientException.class).hasMessage("ai.error.empty-response");
    }

    @Test
    @DisplayName("普通文本仍透传空字符串与上游结束原因")
    void preservesTextChatReplyContract() throws Exception {
        var direct = new RestTemplate();
        var server = MockRestServiceServer.bindTo(direct).build();
        server.expect(requestTo("https://example.test/v1/chat/completions")).andRespond(withSuccess(
                "{\"choices\":[{\"message\":{\"content\":\"\"},\"finish_reason\":\"content_filter\"}]}",
                MediaType.APPLICATION_JSON));
        var result = client(direct).chatTest("test", new AiClientSettings(
                "https://example.test/v1", "", "fixture-model", false),
                new ConnectivityProbeRequest().toMessages(), AiChatOptions.defaults());
        assertThat(result.content()).isEmpty();
        assertThat(result.finishReason()).isEqualTo("content_filter");
        server.verify();
    }

    @Test
    @DisplayName("AI 关闭时连接测试使用临时密钥，业务调用仍被拒绝")
    void disabledAiAllowsExplicitProbeOnly() throws Exception {
        RestTemplate direct = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(direct).build();
        var config = new AiConfig();
        var client = new OpenAiCompatibleAiClient(config, mock(MessageResolver.class), direct, new RestTemplate());
        var messages = new ConnectivityProbeRequest().toMessages();
        assertThatThrownBy(() -> client.chat("test", messages, AiChatOptions.defaults()))
                .isInstanceOf(AiClientException.class);
        server.expect(requestTo("https://example.test/v1/chat/completions"))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer test-draft-secret"))
                .andExpect(jsonPath("$.model").value("test-model"))
                .andRespond(withSuccess("{\"choices\":[{\"message\":{\"content\":\"OK\"}}]}",
                        MediaType.APPLICATION_JSON));
        assertThat(client.chatTest("test", new AiClientSettings(
                "https://example.test/v1", "test-draft-secret", "test-model", false),
                messages, AiChatOptions.defaults()).content()).isEqualTo("OK");
        assertThat(config.snapshot().enabled()).isFalse();
        assertThat(config.snapshot().apiKey()).isEmpty();
        server.verify();
    }

    @ParameterizedTest
    @CsvSource({"openai,max_completion_tokens,max_tokens", "openrouter,max_tokens,max_completion_tokens"})
    @DisplayName("内置 OpenAI 与路由预设保留温度和 JSON 输出，并传递兼容的输出上限")
    void presetsUseCompatibleParameters(String presetId, String limitField, String absentLimit) throws Exception {
        String model = new AiPresetRegistry().findById(presetId).orElseThrow().defaultModel();
        RestTemplate direct = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(direct).build();
        server.expect(requestTo("https://example.test/v1/chat/completions"))
                .andExpect(jsonPath("$.model").value(model))
                .andExpect(jsonPath("$.temperature").value(0.3))
                .andExpect(jsonPath("$.reasoning_effort").value("none"))
                .andExpect(jsonPath("$." + limitField).value(256))
                .andExpect(jsonPath("$." + absentLimit).doesNotExist())
                .andExpect(jsonPath("$.reasoning_split").doesNotExist())
                .andExpect(jsonPath("$.response_format.type").value("json_object"))
                .andRespond(withSuccess("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"{}\"}}]}",
                        MediaType.APPLICATION_JSON));
        var result = client(direct).chatTest("test", new AiClientSettings(
                "https://example.test/v1", "", model, false), new ConnectivityProbeRequest().toMessages(),
                AiChatOptions.json().withTemperature(0.3).withMaxTokens(256));
        assertThat(result.content()).isEqualTo("{}");
        server.verify();
    }

    @Test
    @DisplayName("MiniMax 分离思考字段，业务层仅收到回答正文")
    void minimaxSeparatesReasoning() throws Exception {
        String model = new AiPresetRegistry().findById("minimax").orElseThrow().defaultModel();
        RestTemplate direct = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(direct).build();
        server.expect(requestTo("https://example.test/v1/chat/completions"))
                .andExpect(jsonPath("$.reasoning_split").value(true))
                .andExpect(jsonPath("$.reasoning_effort").doesNotExist())
                .andRespond(withSuccess("""
                        {"choices":[{"message":{"role":"assistant","content":"OK",
                        "reasoning_content":"internal reasoning","reasoning_details":[]}}]}
                        """, MediaType.APPLICATION_JSON));
        var result = client(direct).chatTest("test", new AiClientSettings(
                "https://example.test/v1", "", model, false),
                new ConnectivityProbeRequest().toMessages(), AiChatOptions.defaults());
        assertThat(result.content()).isEqualTo("OK");
        server.verify();
    }

    @Test
    @DisplayName("自定义模型继续使用原有协议字段且不附加模型专用参数")
    void customModelKeepsOriginalParameters() throws Exception {
        RestTemplate direct = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(direct).build();
        AiConfig config = new AiConfig(new AiConfig.Snapshot(true, "https://example.test/v1",
                "", "user-selected-model", false));
        var client = new OpenAiCompatibleAiClient(config, mock(MessageResolver.class), direct, new RestTemplate());
        server.expect(requestTo("https://example.test/v1/chat/completions"))
                .andExpect(jsonPath("$.model").value(config.snapshot().model()))
                .andExpect(jsonPath("$.max_tokens").value(256))
                .andExpect(jsonPath("$.temperature").value(0.3))
                .andExpect(jsonPath("$.reasoning_effort").doesNotExist())
                .andExpect(jsonPath("$.reasoning_split").doesNotExist())
                .andExpect(jsonPath("$.max_completion_tokens").doesNotExist())
                .andRespond(withSuccess("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"OK\"}}]}",
                        MediaType.APPLICATION_JSON));
        assertThat(client.chat("test", new ConnectivityProbeRequest().toMessages(),
                AiChatOptions.defaults().withTemperature(0.3).withMaxTokens(256)).content()).isEqualTo("OK");
        server.verify();
    }

    @Test
    @DisplayName("公开目录优先匿名查询，填写密钥也不发送，并返回排序去重后的模型")
    void listsModelsWithCurrentSettings() throws Exception {
        RestTemplate direct = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(direct).build();
        OpenAiCompatibleAiClient client = client(direct);
        server.expect(requestTo("https://example.test/v1/models"))
                .andExpect(method(org.springframework.http.HttpMethod.GET))
                .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION))
                .andRespond(withSuccess("""
                        {"data":[
                          {"id":"zeta","owned_by":"vendor"},
                          {"id":"alpha","owned_by":"owner"},
                          {"id":"alpha","owned_by":"duplicate"},
                          {"id":"   ","owned_by":"ignored"}
                        ]}
                        """, MediaType.APPLICATION_JSON));

        var models = client.listModels(new AiClientSettings(
                "https://example.test/v1/", "sk-test-secret", "", false));

        assertThat(models).extracting(model -> model.id())
                .containsExactly("alpha", "zeta");
        assertThat(models.get(0).ownedBy()).isEqualTo("owner");
        server.verify();
    }

    @Test
    @DisplayName("模型接口错误不会回显 API Key")
    void redactsApiKeyFromModelListFailure() {
        RestTemplate direct = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(direct).build();
        OpenAiCompatibleAiClient client = client(direct);
        String apiKey = "sk-test-secret-value";
        server.expect(requestTo("https://example.test/v1/models"))
                .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        server.expect(requestTo("https://example.test/v1/models"))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"api_key\":\"" + apiKey + "\"}"));

        assertThatThrownBy(() -> client.listModels(new AiClientSettings(
                "https://example.test/v1", apiKey, "", false)))
                .isInstanceOf(AiClientException.class)
                .hasMessageContaining("HTTP 401")
                .hasMessageNotContaining(apiKey);
        server.verify();
    }

    @ParameterizedTest
    @CsvSource({"x,false", "x,true", "a7q,false", "a7q,true",
            "' padded-secret ',false", "' padded-secret ',true"})
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("聊天失败的日志和摘要隐藏短密钥及实际发送的裁剪密钥")
    void redactsChatFailures(String apiKey, boolean httpError, CapturedOutput output) {
        RestTemplate direct = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.bindTo(direct).build();
        String diagnostic = "credential rejected: " + apiKey.trim();
        var expectation = server.expect(requestTo("https://example.test/v1/chat/completions"))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey.trim()));
        if (httpError) {
            expectation.andRespond(withStatus(HttpStatus.UNAUTHORIZED)
                    .contentType(MediaType.TEXT_PLAIN).body(diagnostic));
        } else {
            expectation.andRespond(request -> { throw new IOException(diagnostic); });
        }
        MessageResolver resolver = mock(MessageResolver.class);
        when(resolver.getForLog(anyString(), any(Object[].class)))
                .thenAnswer(invocation -> Arrays.deepToString(invocation.getArguments()));
        var client = new OpenAiCompatibleAiClient(new AiConfig(), resolver, direct, new RestTemplate());

        assertThatThrownBy(() -> client.chatTest("test", new AiClientSettings(
                "https://example.test/v1", apiKey, "test-model", false),
                new ConnectivityProbeRequest().toMessages(), AiChatOptions.defaults()))
                .isInstanceOf(AiClientException.class)
                .hasMessageContaining("credential rejected: ***")
                .hasMessageNotContaining(apiKey.trim())
                .satisfies(failure -> {
                    assertThat(failure.getCause()).isNotNull();
                    if (httpError) assertThat(failure.getMessage()).startsWith("HTTP 401:");
                });
        assertThat(output.getAll()).contains("credential rejected: ***")
                .doesNotContain(diagnostic);
        server.verify();
    }

    private static OpenAiCompatibleAiClient client(RestTemplate direct) {
        return new OpenAiCompatibleAiClient(
                new AiConfig(), mock(MessageResolver.class), direct, new RestTemplate());
    }
}
