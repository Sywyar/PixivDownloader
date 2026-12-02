package top.sywyar.pixivdownload.ai.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import top.sywyar.pixivdownload.ai.AiPlugin;
import top.sywyar.pixivdownload.ai.AiConfig;
import top.sywyar.pixivdownload.ai.multimodal.AiMultimodalInference;
import top.sywyar.pixivdownload.ai.probe.ImageProbeRequest;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference.Result;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference.Status;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("图片输入测试的远程入口与本机边界")
class AiImageTestControllerTest {

    private final AiMultimodalInference inference = mock(AiMultimodalInference.class);
    private final AiConfig config = new AiConfig();
    private final AiImageTestController controller = new AiImageTestController(inference, config);
    private final AiTestRequest body =
            new AiTestRequest("https://example.test/v1", "fixture-secret", "fixture-model", true);

    @Test
    @DisplayName("GUI 入口拒绝远程请求且不调用模型")
    void rejectsRemoteGuiRequest() {
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("203.0.113.2");
        request.addHeader("Host", "example.test");
        assertThat(controller.test(body, request).getStatusCode().value()).isEqualTo(403);
        assertThat(controller.testAdmin(null).getStatusCode().value()).isEqualTo(400);
        verifyNoInteractions(inference);
    }

    @Test
    @DisplayName("使用临时设置出题并判定两词答案")
    void verifiesAnswerAndRedactsReply() {
        when(inference.probe(any(), any())).thenAnswer(call -> {
            ImageProbeRequest probe = call.getArgument(1);
            return ok(probe.left() + ", " + probe.right());
        });
        var response = (AiImageTestResponse) controller.testAdmin(body).getBody();
        assertThat(response.success()).isTrue();
        assertThat(response.code()).isNull();
        assertThat(response.reply()).isNotBlank();
        var probe = ArgumentCaptor.forClass(ImageProbeRequest.class);
        verify(inference).probe(eq(body.toClientSettings()), probe.capture());
        assertThat(probe.getValue().left()).isNotEqualTo(probe.getValue().right());
    }

    @Test
    @DisplayName("图片测试在核对通过时提示保存新密钥")
    void reportsNewKeyAfterRecognizingImage() {
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("Host", "localhost");
        when(inference.probe(any(), any())).thenAnswer(call -> {
            ImageProbeRequest probe = call.getArgument(1);
            return ok(probe.left() + ", " + probe.right());
        });
        assertThat(((AiImageTestResponse.Desktop) controller.test(body, request).getBody()).newKey()).isTrue();
        assertThat(config.getApiKey()).isEmpty();
        config.setApiKey(body.apiKey());
        assertThat(((AiImageTestResponse.Desktop) controller.test(body, request).getBody()).newKey()).isFalse();
    }

    @Test
    @DisplayName("模型有回复但答案不对时不算通过")
    void reportsUnrecognizedImage() {
        when(inference.probe(any(), any())).thenReturn(ok("I cannot see any image. fixture-secret"));
        var response = (AiImageTestResponse) controller.testAdmin(body).getBody();
        assertThat(response.success()).isFalse();
        assertThat(response.code()).isEqualTo("not-recognized");
        assertThat(response.reply()).contains("I cannot see any image.", "[redacted]").doesNotContain("fixture-secret");
        assertThat(response.error()).isNull();
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"REJECTED", "RATE_LIMITED", "NOT_CONFIGURED", "BUSY"})
    @DisplayName("需要不同处理的失败各有稳定代码，并有对应的界面提示")
    void keepsFailureCodes(Status status) {
        when(inference.probe(any(), any())).thenReturn(new Result(status, null, null, null, null, "summary"));
        var response = (AiImageTestResponse) controller.testAdmin(body).getBody();
        String code = status.name().toLowerCase(Locale.ROOT).replace('_', '-');
        assertThat(response).isEqualTo(new AiImageTestResponse(false, code, "summary", null));
        var rules = new AiPlugin().guiConfigContributions().stream().flatMap(item -> item.sections().stream())
                .flatMap(section -> section.actions().stream())
                .filter(action -> action.endpoint().equals("ai-image-test")).findFirst().orElseThrow().resultRules();
        var generic = rules.stream().filter(rule ->
                rule.noticeKey().endsWith("image-test.notice.failed")).findFirst().orElseThrow();
        assertThat(rules).filteredOn(rule -> rule.noticeKey().endsWith("image-test.notice." + code))
                .singleElement().satisfies(rule -> assertThat(rule.order()).isLessThan(generic.order()));
    }

    private static Result ok(String text) {
        return new Result(Status.OK, text, "stop", null, null, null);
    }
}
