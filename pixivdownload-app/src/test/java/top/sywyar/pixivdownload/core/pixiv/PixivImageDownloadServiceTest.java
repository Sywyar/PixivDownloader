package top.sywyar.pixivdownload.core.pixiv;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RequestCallback;
import org.springframework.web.client.ResponseExtractor;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import top.sywyar.pixivdownload.common.PixivRequestHeaders;
import top.sywyar.pixivdownload.config.ProxyConfig;
import top.sywyar.pixivdownload.config.RestTemplateConfig;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;

@ExtendWith(MockitoExtension.class)
@DisplayName("PixivImageDownloadService 稳定端口")
class PixivImageDownloadServiceTest {

    @TempDir
    Path tempDir;

    @Mock
    private RestTemplate restTemplate;

    private final PixivCredentialRetry retryService = new PixivCredentialRetry();

    @AfterEach
    void tearDown() { retryService.destroy(); }

    @Test
    @DisplayName("校验 pximg 来源后使用统一图片请求头流式写入并报告响应信息")
    void shouldDownloadAllowedImageWithHeadersAndProgress() throws Exception {
        URI source = URI.create("https://i.pximg.net/img-original/example.jpg");
        URI referer = URI.create("https://www.pixiv.net/novel/show.php?id=42");
        Path target = tempDir.resolve("nested/example.jpg");
        byte[] body = "image-bytes".getBytes(StandardCharsets.UTF_8);
        HttpHeaders requestHeaders = new HttpHeaders();
        ClientHttpRequest request = mock(ClientHttpRequest.class);
        when(request.getHeaders()).thenReturn(requestHeaders);
        ClientHttpResponse response = mock(ClientHttpResponse.class);
        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.setContentLength(body.length);
        responseHeaders.setContentType(MediaType.IMAGE_JPEG);
        when(response.getStatusCode()).thenReturn(HttpStatus.OK);
        when(response.getHeaders()).thenReturn(responseHeaders);
        when(response.getBody()).thenReturn(new ByteArrayInputStream(body));
        when(restTemplate.execute(eq(source), eq(HttpMethod.GET),
                any(RequestCallback.class), any(ResponseExtractor.class)))
                .thenAnswer(invocation -> {
                    RequestCallback callback = invocation.getArgument(2);
                    ResponseExtractor<?> extractor = invocation.getArgument(3);
                    callback.doWithRequest(request);
                    return extractor.extractData(response);
                });
        AtomicLong contentLength = new AtomicLong(-1);
        AtomicLong transferred = new AtomicLong(-1);
        AtomicReference<String> contentType = new AtomicReference<>();
        PixivImageTransferObserver observer = new PixivImageTransferObserver() {
            @Override
            public void onContentType(String value) {
                contentType.set(value);
            }

            @Override
            public void onContentLength(long value) {
                contentLength.set(value);
            }

            @Override
            public void onBytesTransferred(long value) {
                transferred.set(value);
            }
        };

        boolean downloaded = new PixivImageDownloadService(restTemplate, retryService)
                .download(source, referer, target, "PHPSESSID=test", observer);

        assertThat(downloaded).isTrue();
        assertThat(Files.readAllBytes(target)).isEqualTo(body);
        assertThat(contentLength).hasValue(body.length);
        assertThat(transferred).hasValue(body.length);
        assertThat(contentType).hasValue(MediaType.IMAGE_JPEG_VALUE);
        assertThat(requestHeaders.getFirst(HttpHeaders.USER_AGENT)).isEqualTo(PixivRequestHeaders.USER_AGENT);
        assertThat(requestHeaders.getFirst(HttpHeaders.REFERER)).isEqualTo(referer.toString());
        assertThat(requestHeaders.getFirst(HttpHeaders.COOKIE)).isEqualTo("PHPSESSID=test");
    }

    @Test
    @DisplayName("声明长度超过观察器预算时应在落盘前拒绝")
    void shouldRejectOversizedDeclaredContentLength() throws Exception {
        URI source = URI.create("https://i.pximg.net/oversized.jpg");
        URI referer = URI.create("https://www.pixiv.net/artworks/42");
        Path target = tempDir.resolve("oversized.jpg.part");
        ClientHttpResponse response = mock(ClientHttpResponse.class);
        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.setContentLength(5);
        when(response.getStatusCode()).thenReturn(HttpStatus.OK);
        when(response.getHeaders()).thenReturn(responseHeaders);
        when(restTemplate.execute(eq(source), eq(HttpMethod.GET),
                any(RequestCallback.class), any(ResponseExtractor.class)))
                .thenAnswer(invocation -> invocation.<ResponseExtractor<?>>getArgument(3).extractData(response));

        assertThatThrownBy(() -> new PixivImageDownloadService(restTemplate, retryService).download(
                source, referer, target, null, observerWithMaximumBytes(4)))
                .isInstanceOf(java.io.IOException.class);
        assertThat(target).doesNotExist();
    }

    @Test
    @DisplayName("未知声明长度的展开响应超过实际流预算时应删除部分文件")
    void shouldDeletePartialFileWhenExpandedStreamExceedsLimit() throws Exception {
        URI source = URI.create("https://i.pximg.net/expanded.jpg");
        URI referer = URI.create("https://www.pixiv.net/artworks/42");
        Path target = tempDir.resolve("expanded.jpg");
        byte[] existing = "existing".getBytes(StandardCharsets.UTF_8);
        Files.write(target, existing);
        ClientHttpResponse response = mock(ClientHttpResponse.class);
        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.set(HttpHeaders.CONTENT_ENCODING, "gzip");
        when(response.getStatusCode()).thenReturn(HttpStatus.OK);
        when(response.getHeaders()).thenReturn(responseHeaders);
        when(response.getBody()).thenReturn(new ByteArrayInputStream(new byte[5]));
        when(restTemplate.execute(eq(source), eq(HttpMethod.GET),
                any(RequestCallback.class), any(ResponseExtractor.class)))
                .thenAnswer(invocation -> invocation.<ResponseExtractor<?>>getArgument(3).extractData(response));

        assertThatThrownBy(() -> new PixivImageDownloadService(restTemplate, retryService).download(
                source, referer, target, null, observerWithMaximumBytes(4)))
                .isInstanceOf(java.io.IOException.class);
        assertThat(Files.readAllBytes(target)).isEqualTo(existing);
        assertThat(target.resolveSibling("expanded.jpg.part")).doesNotExist();
    }

    @Test
    @DisplayName("非 pximg 子域名在发起请求前拒绝")
    void shouldRejectDisallowedImageHost() throws Exception {
        Path target = tempDir.resolve("example.jpg");

        boolean downloaded = new PixivImageDownloadService(restTemplate, retryService).download(
                URI.create("https://example.com/example.jpg"),
                URI.create("https://www.pixiv.net/novel/show.php?id=42"),
                target,
                null,
                new PixivImageTransferObserver() {
                });

        assertThat(downloaded).isFalse();
        assertThat(target).doesNotExist();
        verifyNoInteractions(restTemplate);
    }

    @Test
    @DisplayName("非 HTTPS CDN 或非 Pixiv Referer 在发起请求前拒绝")
    void shouldRejectUnsafeSourceOrReferer() throws Exception {
        PixivImageDownloadService service = new PixivImageDownloadService(restTemplate, retryService);
        PixivImageTransferObserver observer = new PixivImageTransferObserver() {
        };

        assertThat(service.download(
                URI.create("http://i.pximg.net/example.jpg"),
                URI.create("https://www.pixiv.net/novel/show.php?id=42"),
                tempDir.resolve("http-source.jpg"),
                null,
                observer)).isFalse();
        assertThat(service.download(
                URI.create("https://i.pximg.net/example.jpg"),
                URI.create("https://example.com/novel/42"),
                tempDir.resolve("foreign-referer.jpg"),
                null,
                observer)).isFalse();

        assertThat(tempDir.resolve("http-source.jpg")).doesNotExist();
        assertThat(tempDir.resolve("foreign-referer.jpg")).doesNotExist();
        verifyNoInteractions(restTemplate);
    }

    @Test
    @DisplayName("宿主 HTTP 传输失败收敛为不携实现类型的 IO 异常")
    void shouldTranslateTransportFailureToIoException() {
        URI source = URI.create("https://i.pximg.net/example.jpg");
        URI referer = URI.create("https://www.pixiv.net/novel/show.php?id=42");
        when(restTemplate.execute(eq(source), eq(HttpMethod.GET),
                any(RequestCallback.class), any(ResponseExtractor.class)))
                .thenThrow(new ResourceAccessException("timeout for sensitive target",
                        new java.net.SocketTimeoutException("sensitive target")));

        assertThatThrownBy(() -> new PixivImageDownloadService(restTemplate, retryService).download(
                source,
                referer,
                tempDir.resolve("failed.jpg"),
                "PHPSESSID=secret",
                new PixivImageTransferObserver() {
                }))
                .isInstanceOfSatisfying(PixivImageTransferException.class, failure -> {
                    assertThat(failure.getMessage()).isEqualTo("Pixiv image transfer failed");
                    assertThat(failure.getCause()).isNull();
                    assertThat(failure.transportFailure()).isEqualTo(top.sywyar.pixivdownload.config.OutboundTransportFailure.TIMEOUT);
                });
    }

    @Test
    @DisplayName("HTTP 失败状态保持为未下载且不落盘")
    void shouldReturnFalseForHttpFailure() throws Exception {
        URI source = URI.create("https://i.pximg.net/example.jpg");
        URI referer = URI.create("https://www.pixiv.net/novel/show.php?id=42");
        Path target = tempDir.resolve("not-found.jpg");
        when(restTemplate.execute(eq(source), eq(HttpMethod.GET),
                any(RequestCallback.class), any(ResponseExtractor.class)))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.NOT_FOUND, "not found", HttpHeaders.EMPTY, null, null));

        boolean downloaded = new PixivImageDownloadService(restTemplate, retryService).download(
                source,
                referer,
                target,
                "PHPSESSID=secret",
                new PixivImageTransferObserver() {
                });

        assertThat(downloaded).isFalse();
        assertThat(target).doesNotExist();
    }

    @Test
    @DisplayName("禁重定向客户端返回 302 时保持为未下载且不落盘")
    void shouldReturnFalseForRedirectResponse() throws Exception {
        URI source = URI.create("https://i.pximg.net/example.jpg");
        URI referer = URI.create("https://www.pixiv.net/novel/show.php?id=42");
        Path target = tempDir.resolve("redirected.jpg");
        ClientHttpResponse response = mock(ClientHttpResponse.class);
        when(response.getStatusCode()).thenReturn(HttpStatus.FOUND);
        when(restTemplate.execute(eq(source), eq(HttpMethod.GET),
                any(RequestCallback.class), any(ResponseExtractor.class)))
                .thenAnswer(invocation -> {
                    ResponseExtractor<?> extractor = invocation.getArgument(3);
                    return extractor.extractData(response);
                });

        boolean downloaded = new PixivImageDownloadService(restTemplate, retryService).download(
                source,
                referer,
                target,
                "PHPSESSID=secret",
                new PixivImageTransferObserver() {
                });

        assertThat(downloaded).isFalse();
        assertThat(target).doesNotExist();
    }

    private static PixivImageTransferObserver observerWithMaximumBytes(long maximumBytes) {
        return new PixivImageTransferObserver() {
            @Override
            public long maximumBytes() {
                return maximumBytes;
            }
        };
    }

    @Test
    @DisplayName("实际图片客户端拒绝 HTTP 错误且不读取正文或改写已有文件")
    void configuredClientDoesNotBufferErrorBody() throws Exception {
        RestTemplate client = new RestTemplateConfig(new ProxyConfig()).pixivImageRestTemplate();
        try {
            var server = MockRestServiceServer.bindTo(client).build();
            var body = new ByteArrayInputStream(new byte[]{1, 2, 3});
            var response = new MockClientHttpResponse(body, HttpStatus.INTERNAL_SERVER_ERROR);
            server.expect(requestTo("https://i.pximg.net/example.jpg"))
                    .andRespond(request -> response);
            Path target = tempDir.resolve("existing.jpg");
            Files.writeString(target, "original", StandardCharsets.UTF_8);

            boolean downloaded = new PixivImageDownloadService(client, retryService).download(
                    URI.create("https://i.pximg.net/example.jpg"),
                    URI.create("https://www.pixiv.net/artworks/42"),
                    target, "PHPSESSID=secret", observerWithMaximumBytes(1));

            assertThat(downloaded).isFalse();
            assertThat(body.available()).isEqualTo(3);
            assertThat(Files.readString(target, StandardCharsets.UTF_8)).isEqualTo("original");
            assertThat(target.resolveSibling("existing.jpg.part")).doesNotExist();
            server.verify();
        } finally {
            ((DisposableBean) client).destroy();
        }
    }

    @Test
    @DisplayName("传输结束后失库仍拒绝发布，原文件保持且部分文件删除")
    void databaseLossBeforePublishPreservesOriginal() throws Exception {
        URI source = URI.create("https://i.pximg.net/image.jpg");
        Path target = tempDir.resolve("image.jpg");
        Files.writeString(target, "original");
        var available = new java.util.concurrent.atomic.AtomicBoolean(true);
        var response = mock(ClientHttpResponse.class);
        when(response.getStatusCode()).thenReturn(HttpStatus.OK);
        when(response.getHeaders()).thenReturn(new HttpHeaders());
        when(response.getBody()).thenReturn(new ByteArrayInputStream(new byte[]{1, 2, 3}));
        when(restTemplate.execute(eq(source), eq(HttpMethod.GET), any(RequestCallback.class), any(ResponseExtractor.class)))
                .thenAnswer(call -> call.<ResponseExtractor<?>>getArgument(3).extractData(response));
        var observer = new PixivImageTransferObserver() {
            @Override public void onBytesTransferred(long bytes) { available.set(false); }
            @Override public void checkCancelled() {
                if (!available.get()) throw new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException();
            }
        };
        assertThatThrownBy(() -> new PixivImageDownloadService(restTemplate, retryService).download(source,
                URI.create("https://www.pixiv.net/artworks/42"), target, null, observer))
                .isInstanceOf(top.sywyar.pixivdownload.core.database.DatabaseUnavailableException.class);
        assertThat(Files.readString(target)).isEqualTo("original");
        assertThat(target.resolveSibling("image.jpg.part")).doesNotExist();
    }

    @Test @DisplayName("图片上游 429 只重试本次读取并按选择顺序发送 Cookie")
    void shouldFallbackImageReadWithoutPartialOutput() throws Exception {
        var template = new RestTemplate();
        template.setErrorHandler(new org.springframework.web.client.NoOpResponseErrorHandler());
        var server = MockRestServiceServer.bindTo(template).build();
        URI source = URI.create("https://i.pximg.net/img-original/42.jpg");
        server.expect(requestTo(source)).andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header("Cookie", "PHPSESSID=1_a"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withStatus(HttpStatus.TOO_MANY_REQUESTS)
                        .header("Retry-After", "120"));
        server.expect(requestTo(source)).andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header("Cookie", "PHPSESSID=2_b"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess("image", MediaType.IMAGE_JPEG));
        var service = new PixivImageDownloadService(template, retryService);
        var credentials = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(
                java.util.List.of("PHPSESSID=1_a", "PHPSESSID=2_b"));
        Path target = tempDir.resolve("fallback.jpg");
        assertThat(credentials.call(() -> service.download(source, URI.create("https://www.pixiv.net/artworks/42"),
                target, credentials.primary(), new PixivImageTransferObserver() {}))).isTrue();
        assertThat(Files.readString(target)).isEqualTo("image");
        assertThat(target.resolveSibling("fallback.jpg.part")).doesNotExist();
        server.verify();
    }
}
