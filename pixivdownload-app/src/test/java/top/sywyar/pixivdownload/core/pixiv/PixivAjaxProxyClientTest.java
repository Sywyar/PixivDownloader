package top.sywyar.pixivdownload.core.pixiv;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestTemplate;
import top.sywyar.pixivdownload.common.PixivRequestHeaders;
import top.sywyar.pixivdownload.config.ProxyConfig;
import top.sywyar.pixivdownload.config.RestTemplateConfig;

import java.net.UnknownHostException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

@DisplayName("PixivAjaxProxyClient 稳定端口")
class PixivAjaxProxyClientTest {

    private RestTemplate restTemplate;
    private MockRestServiceServer server;
    private final PixivCredentialRetry retryService = new PixivCredentialRetry();

    @BeforeEach
    void setUp() {
        restTemplate = new RestTemplateConfig(new ProxyConfig()).pixivCredentialRestTemplate();
        server = MockRestServiceServer.bindTo(restTemplate).build();
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            server.verify();
        } finally {
            retryService.destroy();
            ((DisposableBean) restTemplate).destroy();
        }
    }

    @Test
    @DisplayName("按原 URI 发送统一 AJAX 请求头并显式按 UTF-8 解码")
    void shouldUseExactUriAjaxHeadersAndUtf8() {
        URI uri = URI.create("https://www.pixiv.net/ajax/novel/42?lang=zh");
        byte[] body = "{\"title\":\"日本語\"}".getBytes(StandardCharsets.UTF_8);
        server.expect(requestTo(uri))
                .andExpect(header(HttpHeaders.USER_AGENT, PixivRequestHeaders.USER_AGENT))
                .andExpect(header(HttpHeaders.COOKIE, "PHPSESSID=test"))
                .andExpect(header("X-Requested-With", "XMLHttpRequest"))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        PixivAjaxClient client = new PixivAjaxProxyClient(restTemplate, retryService);

        assertThat(client.get(uri, "PHPSESSID=test"))
                .isEqualTo("{\"title\":\"日本語\"}");
    }

    @Test
    @DisplayName("空响应体映射为空字符串")
    void shouldMapNullBodyToEmptyString() {
        URI uri = URI.create("https://www.pixiv.net/ajax/novel/42");
        server.expect(requestTo(uri)).andRespond(withSuccess());

        assertThat(new PixivAjaxProxyClient(restTemplate, retryService).get(uri, null)).isEmpty();
    }

    @Test
    @DisplayName("携带 Cookie 前拒绝非 HTTPS Pixiv JSON 目标")
    void shouldRejectUnsafeTargetsBeforeDispatch() {
        PixivAjaxProxyClient client = new PixivAjaxProxyClient(restTemplate, retryService);

        for (URI uri : List.of(
                URI.create("http://www.pixiv.net/ajax/novel/42"),
                URI.create("https://example.com/ajax/novel/42"),
                URI.create("https://www.pixiv.net/novel/show.php?id=42"),
                URI.create("https://www.pixiv.net/novel/show.php?id=42&format=json"),
                URI.create("https://www.pixiv.net/ranking.php?mode=daily"),
                URI.create("https://www.pixiv.net/ranking.php?mode=daily&format=jsonp"),
                URI.create("https://www.pixiv.net/logout.php"),
                URI.create("https://www.pixiv.net/rpc/../logout.php?format=json"),
                URI.create("https://www.pixiv.net/ajax/../account"),
                URI.create("https://www.pixiv.net/ajax/%2e%2e/account"),
                URI.create("https://www.pixiv.net/ajax%2f..%2faccount"),
                URI.create("https://www.pixiv.net/ajax/%5c..%5caccount"))) {
            assertThatThrownBy(() -> client.get(uri, "PHPSESSID=secret"))
                    .isInstanceOfSatisfying(PixivAjaxException.class, failure -> {
                        assertThat(failure.failure()).isEqualTo(PixivAjaxFailure.INVALID_TARGET);
                        assertThat(failure.statusCode()).isZero();
                        assertThat(failure.getMessage()).doesNotContain("secret", uri.toString());
                    });
        }

    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://www.pixiv.net/ranking.php?mode=daily&format=json&p=1",
            "https://www.pixiv.net/rpc/cps.php?keyword=a%2Bb&lang=en",
            "https://www.pixiv.net/rpc/index.php?mode=get_illust_detail_by_ids"})
    @DisplayName("JSON 命名空间与显式 format=json 的旧版页面按同一请求头发送")
    void shouldSendJsonNamespacesAndExplicitJsonPages(String target) {
        URI uri = URI.create(target);
        server.expect(requestTo(uri))
                .andExpect(header(HttpHeaders.USER_AGENT, PixivRequestHeaders.USER_AGENT))
                .andExpect(header(HttpHeaders.COOKIE, "PHPSESSID=test"))
                .andRespond(withSuccess("{}".getBytes(StandardCharsets.UTF_8), MediaType.APPLICATION_JSON));

        assertThat(new PixivAjaxProxyClient(restTemplate, retryService).get(uri, "PHPSESSID=test")).isEqualTo("{}");
    }

    @Test
    @DisplayName("搜索词的普通 UTF-8 路径编码仍可发送")
    void shouldAllowEncodedUtf8PathSegment() {
        URI uri = URI.create("https://www.pixiv.net/ajax/search/novels/%E5%B0%8F%E8%AF%B4?lang=zh");
        server.expect(requestTo(uri)).andRespond(withSuccess(
                "{}".getBytes(StandardCharsets.UTF_8),
                MediaType.APPLICATION_JSON));

        assertThat(new PixivAjaxProxyClient(restTemplate, retryService).get(uri, null)).isEqualTo("{}");
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 404, 429, 503})
    @DisplayName("上游 HTTP 失败不读取正文并收敛为稳定异常")
    void shouldTranslateHttpFailureWithoutLeakingResponse(int status) {
        URI uri = URI.create("https://www.pixiv.net/ajax/novel/42");
        CountingInputStream body = new CountingInputStream(1024);
        server.expect(requestTo(uri)).andRespond(request -> {
            var response = new MockClientHttpResponse(body, HttpStatusCode.valueOf(status));
            if (status == 429) response.getHeaders().add("Retry-After", "19");
            return response;
        });

        assertThatThrownBy(() -> new PixivAjaxProxyClient(restTemplate, retryService)
                .get(uri, "PHPSESSID=secret"))
                .isInstanceOfSatisfying(PixivAjaxException.class, failure -> {
                    assertThat(failure.failure()).isEqualTo(PixivAjaxFailure.HTTP_STATUS);
                    assertThat(failure.statusCode()).isEqualTo(status);
                    assertThat(failure.retryAfterMillis()).isEqualTo(status == 429 ? 19_000 : 0);
                    assertThat(failure.getCause()).isNull();
                    assertThat(failure.getMessage())
                            .doesNotContain("sensitive-upstream-body", "PHPSESSID", "secret");
                });
        assertThat(body.bytesRead).isZero();
        assertThat(body.closed).isTrue();
    }

    @Test
    @DisplayName("自定义错误处理器返回的非 2xx 响应仍归类为 HTTP 失败")
    void shouldClassifyReturnedNonSuccessResponse() {
        URI uri = URI.create("https://www.pixiv.net/ajax/novel/42");
        restTemplate.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(ClientHttpResponse response) {
                return false;
            }
        });
        server.expect(requestTo(uri)).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE)
                .body("ignored-body"));

        assertThatThrownBy(() -> new PixivAjaxProxyClient(restTemplate, retryService).get(uri, null))
                .isInstanceOfSatisfying(PixivAjaxException.class, failure -> {
                    assertThat(failure.failure()).isEqualTo(PixivAjaxFailure.HTTP_STATUS);
                    assertThat(failure.statusCode()).isEqualTo(503);
                    assertThat(failure.getMessage()).doesNotContain("ignored-body");
                });
    }

    @Test
    @DisplayName("传输失败收敛为不携客户端实现的稳定类别")
    void shouldTranslateTransportFailure() {
        URI uri = URI.create("https://www.pixiv.net/ajax/novel/42");
        server.expect(requestTo(uri)).andRespond(request -> {
            throw new UnknownHostException("sensitive target");
        });

        assertThatThrownBy(() -> new PixivAjaxProxyClient(restTemplate, retryService).get(uri, null))
                .isInstanceOfSatisfying(PixivAjaxException.class, failure -> {
                    assertThat(failure.failure()).isEqualTo(PixivAjaxFailure.TRANSPORT);
                    assertThat(failure.statusCode()).isZero();
                    assertThat(failure.transportFailure()).isEqualTo(top.sywyar.pixivdownload.config.OutboundTransportFailure.DNS);
                    assertThat(failure.getCause()).isNull();
                    assertThat(failure.getMessage()).doesNotContain("sensitive target");
                });
    }

    @Test
    @DisplayName("Content-Length 已声明超限时拒绝 Pixiv 小说响应")
    void shouldRejectDeclaredOversizedNovelResponse() {
        URI uri = URI.create("https://www.pixiv.net/ajax/novel/42");
        CountingInputStream body = new CountingInputStream(16);
        server.expect(requestTo(uri)).andRespond(request -> {
            MockClientHttpResponse response = new MockClientHttpResponse(new byte[0], HttpStatus.OK) {
                @Override
                public InputStream getBody() {
                    return body;
                }
            };
            response.getHeaders().setContentLength(PixivAjaxProxyClient.MAX_JSON_RESPONSE_BYTES + 1L);
            return response;
        });

        assertThatThrownBy(() -> new PixivAjaxProxyClient(restTemplate, retryService).get(uri, null))
                .isInstanceOfSatisfying(PixivAjaxException.class, failure ->
                        assertThat(failure.failure()).isEqualTo(PixivAjaxFailure.RESPONSE_TOO_LARGE));
        assertThat(body.bytesRead).isZero();
        assertThat(body.closed).isTrue();
    }

    @Test
    @DisplayName("Content-Length 缺失时流式读取到系列响应上限后一字节即拒绝")
    void shouldRejectUndeclaredOversizedSeriesResponse() {
        URI uri = URI.create("https://www.pixiv.net/ajax/novel/series_content/42");
        CountingInputStream body = new CountingInputStream(
                PixivAjaxProxyClient.MAX_SERIES_RESPONSE_BYTES + 1024);
        server.expect(requestTo(uri)).andRespond(request -> new MockClientHttpResponse(
                new byte[0], HttpStatus.OK) {
            @Override
            public InputStream getBody() {
                return body;
            }
        });

        assertThatThrownBy(() -> new PixivAjaxProxyClient(restTemplate, retryService).get(uri, null))
                .isInstanceOfSatisfying(PixivAjaxException.class, failure ->
                        assertThat(failure.failure()).isEqualTo(PixivAjaxFailure.RESPONSE_TOO_LARGE));
        assertThat(body.bytesRead)
                .isEqualTo(PixivAjaxProxyClient.MAX_SERIES_RESPONSE_BYTES + 1);
        assertThat(body.closed).isTrue();
    }

    private static final class CountingInputStream extends InputStream {

        private int remaining;
        private int bytesRead;
        private boolean closed;

        private CountingInputStream(int remaining) {
            this.remaining = remaining;
        }

        @Override
        public int read() {
            if (remaining == 0) {
                return -1;
            }
            remaining--;
            bytesRead++;
            return 0;
        }

        @Override
        public int read(byte[] target, int offset, int length) {
            if (remaining == 0) {
                return -1;
            }
            int count = Math.min(length, remaining);
            remaining -= count;
            bytesRead += count;
            return count;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
