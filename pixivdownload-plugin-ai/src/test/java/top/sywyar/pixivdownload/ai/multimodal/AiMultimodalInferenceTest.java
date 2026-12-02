package top.sywyar.pixivdownload.ai.multimodal;

import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;
import org.springframework.web.client.RestTemplate;
import top.sywyar.pixivdownload.ai.AiClientSettings;
import top.sywyar.pixivdownload.ai.AiConfig;
import top.sywyar.pixivdownload.ai.OpenAiCompatibleAiClient;
import top.sywyar.pixivdownload.ai.controller.AiImageTestController;
import top.sywyar.pixivdownload.ai.controller.AiImageTestResponse;
import top.sywyar.pixivdownload.ai.controller.AiTestRequest;
import top.sywyar.pixivdownload.ai.probe.ImageProbeRequest;
import top.sywyar.pixivdownload.i18n.LocaleBundlePolicy;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.i18n.ResourceBundleMessageResolver;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference.Message;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference.Part;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference.Request;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference.Result;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference.Role;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference.Status;
import top.sywyar.pixivdownload.plugin.api.http.OutboundHttpTransportException;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

@ExtendWith(OutputCaptureExtension.class)
@DisplayName("多模态推理服务")
class AiMultimodalInferenceTest {

    private static final String ENDPOINT = "https://example.test/v1/chat/completions";
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3};

    private final AiConfig config = new AiConfig();
    private final AtomicLong clock = new AtomicLong(1);
    private RestTemplate direct;
    private RestTemplate proxied;
    private MockRestServiceServer server;
    private AiMultimodalInference service;

    @BeforeEach
    void setUp() {
        config.publish(new AiConfig.Snapshot(true, "https://example.test/v1/", "fixture-secret", "fixture-model", false));
        direct = new RestTemplate();
        proxied = new RestTemplate();
        server = MockRestServiceServer.bindTo(direct).build();
        service = newService();
    }

    private AiMultimodalInference newService() {
        MessageResolver host = mock(MessageResolver.class);
        when(host.currentLocale()).thenReturn(Locale.SIMPLIFIED_CHINESE);
        LocaleBundlePolicy policy = mock(LocaleBundlePolicy.class);
        when(policy.fallbackLocale()).thenReturn(Locale.US);
        when(policy.normalize(any())).thenAnswer(call -> call.getArgument(0));
        when(policy.resourceSuffixChain(Locale.SIMPLIFIED_CHINESE)).thenReturn(List.of(""));
        when(policy.resourceSuffixChain(Locale.US)).thenReturn(List.of("en", ""));
        var messages = ResourceBundleMessageResolver.of(host, getClass().getClassLoader(), policy, "i18n.ai.messages");
        return new AiMultimodalInference(new OpenAiCompatibleAiClient(config, messages, direct, proxied),
                messages, direct, proxied, clock::get);
    }

    @Test
    @DisplayName("分片上传的图片按原顺序编码，与文本一起使用当前配置发送")
    void sendsChunkedImageWithText() {
        UUID image = upload("image/png", PNG, 4);
        server.expect(requestTo(ENDPOINT))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer fixture-secret"))
                .andExpect(jsonPath("$.model").value("fixture-model"))
                .andExpect(jsonPath("$.max_tokens").value(32))
                .andExpect(jsonPath("$.response_format.type").value("json_object"))
                .andExpect(jsonPath("$.messages[0].role").value("system"))
                .andExpect(jsonPath("$.messages[0].content").value("rules"))
                .andExpect(jsonPath("$.messages[1].content[0].type").value("text"))
                .andExpect(jsonPath("$.messages[1].content[0].text").value("describe"))
                .andExpect(jsonPath("$.messages[1].content[1].type").value("image_url"))
                .andExpect(jsonPath("$.messages[1].content[1].image_url.url")
                        .value("data:image/png;base64," + Base64.getEncoder().encodeToString(PNG)))
                .andRespond(success("{\\\"tag\\\":1}"));

        Result result = service.infer(new Request("gallery.tags", List.of(
                new Message(Role.SYSTEM, List.of(new Part("rules", null))),
                new Message(Role.USER, List.of(new Part("describe", null), new Part(null, image)))),
                32, true, service.capabilities().fingerprint()));

        assertThat(result.status()).isEqualTo(Status.OK);
        assertThat(result.text()).isEqualTo("{\"tag\":1}");
        assertThat(result.finishReason()).isEqualTo("stop");
        assertThat(result.promptTokens()).isEqualTo(11);
        assertThat(result.completionTokens()).isEqualTo(7);
        assertThat(result.detail()).isNull();
        server.verify();
    }

    @Test
    @DisplayName("只有文本时仍发送纯文本正文，同一图片可重复用于多次请求")
    void keepsPlainTextAndReusesImage() {
        UUID image = upload("image/png", PNG, PNG.length);
        server.expect(ExpectedCount.once(), requestTo(ENDPOINT))
                .andExpect(jsonPath("$.messages[0].content").value("hello"))
                .andRespond(success("one"));
        server.expect(ExpectedCount.times(2), requestTo(ENDPOINT))
                .andExpect(jsonPath("$.messages[0].content[0].type").value("image_url"))
                .andRespond(success("two"));
        assertThat(service.infer(request(new Part("hello", null))).text()).isEqualTo("one");
        assertThat(service.infer(request(new Part(null, image))).text()).isEqualTo("two");
        assertThat(service.infer(request(new Part(null, image))).text()).isEqualTo("two");
        server.verify();
    }

    @Test
    @DisplayName("AI 关闭时图片测试使用临时设置，不读取已保存配置")
    void probesWithTemporarySettings() {
        config.publish(new AiConfig().snapshot());
        var probe = new ImageProbeRequest(ImageProbeRequest.Swatch.GREEN, ImageProbeRequest.Swatch.YELLOW);
        server.expect(requestTo("https://draft.test/v1/chat/completions"))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer draft-secret"))
                .andExpect(jsonPath("$.model").value("draft-model"))
                .andExpect(jsonPath("$.messages[0].content[0].text").value(probe.prompt()))
                .andExpect(jsonPath("$.messages[0].content[1].image_url.url")
                        .value("data:image/png;base64," + Base64.getEncoder().encodeToString(probe.png())))
                .andRespond(success("green, yellow"));
        assertThat(service.probe(new AiClientSettings("https://draft.test/v1", "draft-secret", "draft-model", false),
                probe).text()).isEqualTo("green, yellow");
        assertThat(service.probe(new AiClientSettings("", "", "draft-model", false), probe).status())
                .isEqualTo(Status.NOT_CONFIGURED);
        assertThat(service.probe(new AiClientSettings("https://draft.test/v1", "", " ", false), probe).status())
                .isEqualTo(Status.NOT_CONFIGURED);
        assertThat(config.snapshot().enabled()).isFalse();
        server.verify();
    }

    @Test
    @DisplayName("使用代理时改走代理客户端，不经直连客户端")
    void usesProxyClient() {
        config.publish(new AiConfig.Snapshot(true, "https://example.test/v1/", "fixture-secret", "fixture-model", true));
        MockRestServiceServer proxyServer = MockRestServiceServer.bindTo(proxied).build();
        proxyServer.expect(requestTo(ENDPOINT)).andRespond(success("via-proxy"));
        assertThat(service.infer(request(new Part("hello", null))).text()).isEqualTo("via-proxy");
        proxyServer.verify();
        server.verify();
    }

    @Test
    @DisplayName("未启用时不暂存图片也不触网，能力查询如实报告")
    void disabledConfigurationNeverSends() {
        config.publish(new AiConfig().snapshot());
        assertThat(service.capabilities().configured()).isFalse();
        assertThat(service.capabilities().fingerprint()).isNull();
        assertThat(service.open("image/png", 8).status()).isEqualTo(Status.NOT_CONFIGURED);
        assertThat(service.infer(request(new Part("hello", null))).status()).isEqualTo(Status.NOT_CONFIGURED);
        server.verify();
    }

    @Test
    @DisplayName("配置身份改变时拒绝继续，仅更换密钥不改变身份")
    void rejectsChangedConfiguration() {
        String fingerprint = service.capabilities().fingerprint();
        config.publish(new AiConfig.Snapshot(true, "https://example.test/v1/", "rotated-secret", "fixture-model", false));
        server.expect(requestTo(ENDPOINT)).andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer rotated-secret"))
                .andRespond(success("ok"));
        assertThat(service.infer(bound(fingerprint)).status()).isEqualTo(Status.OK);
        config.publish(new AiConfig.Snapshot(true, "https://example.test/v1/", "rotated-secret", "fixture-other-model", false));
        assertThat(service.infer(bound(fingerprint)).status()).isEqualTo(Status.CONFIG_CHANGED);
        server.verify();
    }

    @Test
    @DisplayName("地址缺少协议时返回未配置而不是抛出异常")
    void rejectsInvalidBaseUrl() {
        config.publish(new AiConfig.Snapshot(true, "example.test/v1", "fixture-secret", "fixture-model", false));
        assertThat(service.infer(request(new Part("hello", null))).status()).isEqualTo(Status.NOT_CONFIGURED);
        server.verify();
    }

    @Test
    @DisplayName("上传拒绝不支持的类型、超限长度、乱序片段和与类型不符的内容")
    void validatesUploads() {
        assertThat(service.open("image/gif", 8).status()).isEqualTo(Status.INVALID_REQUEST);
        assertThat(service.open(null, 8).status()).isEqualTo(Status.INVALID_REQUEST);
        assertThat(service.open("image/png", 0).status()).isEqualTo(Status.INVALID_REQUEST);
        assertThat(service.open("image/png", AiMultimodalInference.MAX_MEDIA_BYTES).status()).isEqualTo(Status.OK);
        assertThat(service.open("image/png", AiMultimodalInference.MAX_MEDIA_BYTES + 1).status())
                .isEqualTo(Status.LIMIT_EXCEEDED);

        UUID image = service.open("image/png", PNG.length).media();
        assertThat(service.append(image, 1, new byte[]{1})).isEqualTo(Status.INVALID_REQUEST);
        assertThat(service.append(image, 0, new byte[0])).isEqualTo(Status.INVALID_REQUEST);
        assertThat(service.append(image, 0, new byte[PNG.length + 1])).isEqualTo(Status.INVALID_REQUEST);
        assertThat(service.append(image, 0, new byte[MultimodalInference.CHUNK_BYTES + 1]))
                .isEqualTo(Status.LIMIT_EXCEEDED);
        assertThat(service.append(UUID.randomUUID(), 0, new byte[]{1})).isEqualTo(Status.MEDIA_UNAVAILABLE);
        assertThat(service.append(image, 0, new byte[]{(byte) 0x89})).isEqualTo(Status.OK);
        assertThat(service.infer(request(new Part(null, image))).status()).isEqualTo(Status.MEDIA_UNAVAILABLE);

        UUID disguised = service.open("image/jpeg", PNG.length).media();
        assertThat(service.append(disguised, 0, PNG)).isEqualTo(Status.INVALID_REQUEST);
        assertThat(service.infer(request(new Part(null, disguised))).status()).isEqualTo(Status.MEDIA_UNAVAILABLE);
        server.verify();
    }

    @Test
    @DisplayName("暂存容量有上限，关闭、过期和停止都会释放空间")
    void releasesHeldMedia() {
        int size = AiMultimodalInference.MAX_MEDIA_BYTES;
        List<UUID> held = IntStream.range(0, (int) (MediaUploads.MAX_HELD_BYTES / size))
                .mapToObj(ignored -> service.open("image/png", size).media()).toList();
        assertThat(service.open("image/png", 1).status()).isEqualTo(Status.BUSY);
        service.close(held.get(0));
        service.close(held.get(0));
        assertThat(service.open("image/png", size).status()).isEqualTo(Status.OK);
        clock.addAndGet(MediaUploads.IDLE_NANOS);
        assertThat(service.append(held.get(1), 0, new byte[]{1})).isEqualTo(Status.MEDIA_UNAVAILABLE);
        for (int i = 0; i < held.size(); i++) {
            assertThat(service.open("image/png", size).status()).isEqualTo(Status.OK);
        }
        assertThat(service.open("image/png", 1).status()).isEqualTo(Status.BUSY);
        service.shutdown();
        clock.addAndGet(MediaUploads.IDLE_NANOS);
        assertThat(service.open("image/png", 8).status()).isEqualTo(Status.BUSY);
    }

    @Test
    @DisplayName("请求在触网前拒绝空内容、图文并存、非用户图片、非法用途和超限输入")
    void validatesRequests() {
        UUID image = upload("image/png", PNG, PNG.length);
        assertThat(service.infer(null).status()).isEqualTo(Status.INVALID_REQUEST);
        assertThat(service.infer(new Request("Bad Type\n", List.of(user(new Part("x", null))), null, false, null))
                .status()).isEqualTo(Status.INVALID_REQUEST);
        assertThat(service.infer(new Request("test", List.of(), null, false, null)).status())
                .isEqualTo(Status.INVALID_REQUEST);
        assertThat(service.infer(new Request("test", List.of(user(new Part("x", null))), 0, false, null)).status())
                .isEqualTo(Status.INVALID_REQUEST);
        assertThat(service.infer(request(new Part(null, null))).status()).isEqualTo(Status.INVALID_REQUEST);
        assertThat(service.infer(request(new Part("x", image))).status()).isEqualTo(Status.INVALID_REQUEST);
        assertThat(service.infer(new Request("test", List.of(
                new Message(Role.SYSTEM, List.of(new Part(null, image)))), null, false, null)).status())
                .isEqualTo(Status.INVALID_REQUEST);
        assertThat(service.infer(request(new Part("x".repeat(AiMultimodalInference.MAX_TEXT_CHARS + 1), null)))
                .status()).isEqualTo(Status.LIMIT_EXCEEDED);
        Part[] tooMany = new Part[AiMultimodalInference.MAX_MEDIA_PER_REQUEST + 1];
        Arrays.fill(tooMany, new Part(null, image));
        assertThat(service.infer(request(tooMany)).status()).isEqualTo(Status.LIMIT_EXCEEDED);
        byte[] large = Arrays.copyOf(PNG, AiMultimodalInference.MAX_MEDIA_BYTES);
        UUID big = upload("image/png", large, MultimodalInference.CHUNK_BYTES);
        assertThat(service.infer(request(new Part(null, big), new Part(null, big), new Part(null, image))).status())
                .isEqualTo(Status.LIMIT_EXCEEDED);
        server.verify();
    }

    @ParameterizedTest
    @CsvSource({"400,REJECTED,拒绝请求", "401,REJECTED,身份验证", "403,REJECTED,禁止访问",
            "413,REJECTED,拒绝请求", "408,FAILED,超时", "429,RATE_LIMITED,限流",
            "500,FAILED,请求失败", "503,FAILED,请求失败"})
    @DisplayName("上游 HTTP 状态及分类可区分，日志与即时摘要都舍弃回显的输入")
    void classifiesUpstreamFailures(int code, Status expected, String reason, CapturedOutput output) {
        UUID image = upload("image/png", PNG, PNG.length);
        String dataUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(PNG);
        String prompt = "private-prompt-marker";
        server.expect(requestTo(ENDPOINT))
                .andExpect(jsonPath("$.messages[0].content[0].text").value(prompt))
                .andExpect(jsonPath("$.messages[0].content[1].image_url.url").value(dataUrl))
                .andRespond(withStatus(HttpStatus.valueOf(code))
                        .body("{\"error\":\"fixture-secret " + prompt + " " + dataUrl + "\"}"));
        Result result = service.infer(request(new Part(prompt, null), new Part(null, image)));
        assertThat(result.status()).isEqualTo(expected);
        assertThat(result.text()).isNull();
        assertThat(result.detail()).contains("HTTP " + code, reason)
                .doesNotContain("fixture-secret", prompt, "data:image/", Base64.getEncoder().encodeToString(PNG));
        assertThat(output.getAll()).contains("WARN", "AI multimodal failed", "status=" + expected.name(),
                        "HTTP " + code)
                .doesNotContain("fixture-secret", prompt, "data:image/", reason, Base64.getEncoder().encodeToString(PNG));
        server.verify();
    }

    @Test
    @DisplayName("受管传输的超时包装与关闭异常只返回受控摘要")
    void reportsSafeTransportFailures(CapturedOutput output) {
        String echoed = "private-transport-marker";
        server.expect(requestTo(ENDPOINT)).andRespond(withException(new IOException("Outbound HTTP transport failed",
                new OutboundHttpTransportException(echoed, new SocketTimeoutException(echoed)))));
        server.expect(requestTo(ENDPOINT)).andRespond(request -> new MockClientHttpResponse(
                reply("done").getBytes(StandardCharsets.UTF_8), HttpStatus.OK) {
            @Override
            public void close() {
                throw new OutboundHttpTransportException(echoed);
            }
        });
        Request input = request(new Part(echoed, null));
        Result timeout = service.infer(input);
        Result closeFailure = service.infer(input);
        assertThat(timeout.status()).isEqualTo(Status.FAILED);
        assertThat(closeFailure.status()).isEqualTo(Status.FAILED);
        assertThat(timeout.detail()).contains("超时").doesNotContain(echoed);
        assertThat(closeFailure.detail()).contains("通信失败").doesNotContain(echoed);
        assertThat(output.getAll()).contains("Timed out", "Could not communicate").doesNotContain(echoed);
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"content\":\"\"}", "{\"content\":null}", "null", "{\"content\":\"partial\"}"})
    @DisplayName("明确的内容过滤优先于正文是否存在")
    void reportsContentFiltering(String message) {
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess(
                "{\"choices\":[{\"message\":" + message + ",\"finish_reason\":\"content_filter\"}]}",
                MediaType.APPLICATION_JSON));
        Result result = service.infer(request(new Part("hello", null)));
        assertThat(result.status()).isEqualTo(Status.REJECTED);
        assertThat(result.text()).isNull();
        assertThat(result.detail()).contains("内容过滤");
        server.verify();
    }

    @Test
    @DisplayName("模型显式拒答使用内置摘要，拒答原文不进入结果或日志")
    void reportsExplicitRefusal(CapturedOutput output) {
        String echoed = "private-refusal-marker";
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess(
                "{\"choices\":[{\"message\":{\"refusal\":\"" + echoed + "\"},\"finish_reason\":\"stop\"}]}",
                MediaType.APPLICATION_JSON));
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess(
                "{\"choices\":[{\"message\":{\"refusal\":\"  \"},\"finish_reason\":\"stop\"}]}",
                MediaType.APPLICATION_JSON));
        Request input = request(new Part(echoed, null));
        Result refused = service.infer(input);
        assertThat(refused.status()).isEqualTo(Status.REJECTED);
        assertThat(refused.text()).isNull();
        assertThat(refused.detail()).contains("拒绝生成回复").doesNotContain(echoed);
        assertThat(service.infer(input).status()).isEqualTo(Status.FAILED);
        assertThat(output.getAll()).contains("explicitly refused").doesNotContain(echoed);
        server.verify();
    }

    @Test
    @DisplayName("传输中断、无效回复和超限回复均返回失败，不产生部分结果")
    void reportsUnusableReplies() {
        server.expect(requestTo(ENDPOINT)).andRespond(withException(new IOException("reset")));
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess("not json", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess("{\"choices\":[]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess("null", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess("{\"choices\":[null]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess(
                new byte[MultimodalClient.MAX_RESPONSE_BYTES + 1], MediaType.APPLICATION_JSON));
        server.expect(requestTo(ENDPOINT)).andRespond(success("x".repeat(AiMultimodalInference.MAX_REPLY_CHARS + 1)));
        server.expect(requestTo(ENDPOINT)).andRespond(success(""));
        server.expect(requestTo(ENDPOINT)).andRespond(success("   "));
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess(
                "{\"choices\":[{\"message\":{\"content\":null}}]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ENDPOINT)).andRespond(success("y".repeat(AiMultimodalInference.MAX_REPLY_CHARS)));
        for (int i = 0; i < 10; i++) {
            Result result = service.infer(request(new Part("hello", null)));
            assertThat(result.status()).isEqualTo(Status.FAILED);
            assertThat(result.text()).isNull();
        }
        assertThat(service.infer(request(new Part("hello", null))).status()).isEqualTo(Status.OK);
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("图片测试与推理分开限额，忙碌时接口不触网，成功或失败都释放名额")
    void boundsConcurrency(boolean failProbe) throws Exception {
        int inferenceSlots = AiMultimodalInference.MAX_CONCURRENT;
        var entered = new CountDownLatch(inferenceSlots + 1);
        var upstreamCalls = new AtomicInteger();
        var probeCalls = new AtomicInteger();
        var release = new CountDownLatch(1);
        direct = new RestTemplate();
        direct.setRequestFactory((uri, method) -> {
            return new MockClientHttpRequest(method, uri) {
                @Override
                protected ClientHttpResponse executeInternal() {
                    upstreamCalls.incrementAndGet();
                    boolean rejected = "draft.test".equals(uri.getHost()) && probeCalls.incrementAndGet() == 1
                            && failProbe;
                    entered.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    var response = new MockClientHttpResponse(
                            reply("done").getBytes(StandardCharsets.UTF_8),
                            rejected ? HttpStatus.FORBIDDEN : HttpStatus.OK);
                    response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                    return response;
                }
            };
        });
        service = newService();
        UUID image = upload("image/png", PNG, PNG.length);
        var settings = new AiClientSettings("https://draft.test/v1", "", "draft-model", false);
        var probe = new ImageProbeRequest(ImageProbeRequest.Swatch.RED, ImageProbeRequest.Swatch.BLUE);
        var controller = new AiImageTestController(service);
        try (var pool = Executors.newFixedThreadPool(inferenceSlots + 1)) {
            var running = IntStream.range(0, inferenceSlots)
                    .mapToObj(ignored -> pool.submit(() -> service.infer(request(new Part(null, image))))).toList();
            var testing = pool.submit(() -> service.probe(settings, probe));
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(service.infer(request(new Part("hello", null))).status()).isEqualTo(Status.BUSY);
                var body = (AiImageTestResponse) controller.testAdmin(
                        new AiTestRequest(settings.baseUrl(), settings.apiKey(), settings.model(), false)).getBody();
                assertThat(body.code()).isEqualTo("busy");
                assertThat(body.error()).contains("正在运行");
                assertThat(upstreamCalls).hasValue(inferenceSlots + 1);
                service.close(image);
            } finally {
                release.countDown();
            }
            for (var task : running) {
                assertThat(task.get(10, TimeUnit.SECONDS).text()).isEqualTo("done");
            }
            assertThat(testing.get(10, TimeUnit.SECONDS).status()).isEqualTo(failProbe ? Status.REJECTED : Status.OK);
        }
        assertThat(service.probe(settings, probe).status()).isEqualTo(Status.OK);
        assertThat(service.infer(request(new Part("hello", null))).status()).isEqualTo(Status.OK);
        assertThat(upstreamCalls).hasValue(inferenceSlots + 3);
    }

    private UUID upload(String type, byte[] bytes, int chunk) {
        MultimodalInference.Upload opened = service.open(type, bytes.length);
        assertThat(opened.status()).isEqualTo(Status.OK);
        for (int offset = 0; offset < bytes.length; offset += chunk) {
            assertThat(service.append(opened.media(), offset,
                    Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset + chunk)))).isEqualTo(Status.OK);
        }
        return opened.media();
    }

    private static Message user(Part... parts) {
        return new Message(Role.USER, List.of(parts));
    }

    private static Request request(Part... parts) {
        return new Request("test", List.of(user(parts)), null, false, null);
    }

    private static Request bound(String fingerprint) {
        return new Request("test", List.of(user(new Part("hello", null))), null, false, fingerprint);
    }

    private static String reply(String content) {
        return "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"" + content
                + "\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7}}";
    }

    private static ResponseCreator success(String content) {
        return withSuccess(reply(content), MediaType.APPLICATION_JSON);
    }
}
