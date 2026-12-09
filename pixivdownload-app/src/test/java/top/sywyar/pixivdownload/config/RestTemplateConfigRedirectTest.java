package top.sywyar.pixivdownload.config;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Pixiv 稳定端口 HTTP 客户端重定向策略")
class RestTemplateConfigRedirectTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("Pixiv 专用客户端不跟随重定向且不跨请求保存 Cookie")
    void pixivClientsShouldNotFollowRedirectsOrRetainCookies() throws Exception {
        String sentinelCookie = "PHPSESSID=redirect-sentinel";
        List<String> firstHopCookies = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger redirectedTargetHits = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/redirect", exchange -> {
            firstHopCookies.add(String.valueOf(exchange.getRequestHeaders().getFirst(HttpHeaders.COOKIE)));
            exchange.getResponseHeaders().add(HttpHeaders.SET_COOKIE, "SERVER_COOKIE=must-not-stick; Path=/");
            exchange.getResponseHeaders().add("Location", localhostEndpoint("/target").toString());
            exchange.sendResponseHeaders(HttpStatus.FOUND.value(), -1);
            exchange.close();
        });
        server.createContext("/target", exchange -> {
            redirectedTargetHits.incrementAndGet();
            exchange.sendResponseHeaders(HttpStatus.OK.value(), -1);
            exchange.close();
        });
        server.start();

        ProxyConfig proxyConfig = new ProxyConfig();
        proxyConfig.setEnabled(false);
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(ProxyConfig.class, () -> proxyConfig);
            context.register(RestTemplateConfig.class);
            context.refresh();
            assertRedirectAndCookieIsolation(context.getBean("pixivCredentialRestTemplate", RestTemplate.class), sentinelCookie);
            assertRedirectAndCookieIsolation(context.getBean("pixivImageRestTemplate", RestTemplate.class), sentinelCookie);
            assertRedirectAndCookieIsolation(context.getBean("pixivMediaRestTemplate", RestTemplate.class), sentinelCookie);
        }
        assertThat(firstHopCookies).containsExactly(sentinelCookie, "null", sentinelCookie, "null", sentinelCookie, "null");
        assertThat(redirectedTargetHits).hasValue(0);
    }

    private void assertRedirectAndCookieIsolation(RestTemplate restTemplate, String sentinelCookie) {
        assertRedirectNotFollowed(restTemplate, sentinelCookie);
        assertRedirectNotFollowed(restTemplate, null);
    }

    @Test
    @DisplayName("Pixiv 客户端按应用设置与当次任务的路由发出请求")
    void pixivClientsUseApplicationProxyAndScopedRoute() throws Exception {
        var address = new InetSocketAddress("127.0.0.1", 0);
        server = HttpServer.create(address, 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(HttpStatus.OK.value(), -1);
            exchange.close();
        });
        var proxy = HttpServer.create(address, 0);
        try {
            proxy.createContext("/", exchange -> {
                exchange.sendResponseHeaders(HttpStatus.ACCEPTED.value(), -1);
                exchange.close();
            });
            server.start();
            proxy.start();
            var settings = new ProxyConfig();
            settings.setHost("127.0.0.1");
            settings.setPort(proxy.getAddress().getPort());
            var config = new RestTemplateConfig(settings);
            try (var context = new AnnotationConfigApplicationContext()) {
                context.registerBean(RestTemplateConfig.class, () -> config);
                context.refresh();
                for (var clientName : List.of("pixivCredentialRestTemplate", "pixivImageRestTemplate", "pixivMediaRestTemplate")) {
                    var client = context.getBean(clientName, RestTemplate.class);
                    var target = endpoint("/");
                    settings.setEnabled(true);
                    assertThat(client.getForEntity(target, byte[].class).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
                    OutboundProxyOverride.runDirectScoped(() ->
                            assertThat(client.getForEntity(target, byte[].class).getStatusCode()).isEqualTo(HttpStatus.OK));
                    settings.setEnabled(false);
                    assertThat(client.getForEntity(target, byte[].class).getStatusCode()).isEqualTo(HttpStatus.OK);
                    OutboundProxyOverride.runScoped("127.0.0.1:" + settings.getPort(), () ->
                            assertThat(client.getForEntity(target, byte[].class).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED));
                }
            }
        } finally {
            proxy.stop(0);
        }
    }

    private void assertRedirectNotFollowed(RestTemplate restTemplate, String cookie) {
        HttpHeaders headers = new HttpHeaders();
        if (cookie != null) {
            headers.set(HttpHeaders.COOKIE, cookie);
        }
        ResponseEntity<byte[]> response = restTemplate.exchange(
                endpoint("/redirect"), HttpMethod.GET, new HttpEntity<Void>(headers), byte[].class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FOUND);
    }

    private URI endpoint(String path) {
        return URI.create("http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort() + path);
    }

    private URI localhostEndpoint(String path) {
        return URI.create("http://localhost:" + server.getAddress().getPort() + path);
    }
}
