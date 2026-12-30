package top.sywyar.pixivdownload.setup;

import acceptance.TomcatTestProperties;
import org.junit.jupiter.api.AutoClose;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageTestFixture;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServer;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import top.sywyar.pixivdownload.common.GuiTokenProvider;
import top.sywyar.pixivdownload.core.asset.WorkAssetFileController;
import top.sywyar.pixivdownload.core.work.model.WorkAssetFile;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.model.WorkVisibilityScope;
import top.sywyar.pixivdownload.core.work.service.WorkAssetService;
import top.sywyar.pixivdownload.core.work.service.WorkVisibilityService;
import top.sywyar.pixivdownload.i18n.AppLocaleResolver;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;
import top.sywyar.pixivdownload.maintenance.MaintenanceCoordinator;
import top.sywyar.pixivdownload.plugin.CorePlugin;
import top.sywyar.pixivdownload.plugin.registry.PluginRegistry;
import top.sywyar.pixivdownload.plugin.registry.route.RouteAccessRegistry;
import top.sywyar.pixivdownload.plugin.registry.web.StaticResourceRegistry;
import top.sywyar.pixivdownload.plugin.web.resource.StaticResourceConfig;
import top.sywyar.pixivdownload.plugin.registry.web.PageContributionRegistry;
import top.sywyar.pixivdownload.plugin.api.web.AccessPolicy;
import top.sywyar.pixivdownload.plugin.api.web.HttpMethod;
import top.sywyar.pixivdownload.plugin.api.web.WebRouteContribution;
import top.sywyar.pixivdownload.quota.RateLimitService;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.setup.guest.GuestAccessGuard;
import top.sywyar.pixivdownload.setup.guest.GuestInviteService;
import top.sywyar.pixivdownload.setup.guest.GuestInviteSession;
import top.sywyar.pixivdownload.setup.guest.GuestWorkVisibilityScopeFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("真实 Servlet 路由与鉴权一致性")
class AuthFilterServletTest {
    @AutoClose
    private final TomcatTestProperties tomcatProperties = new TomcatTestProperties();

    @TempDir
    static Path tempDir;

    private final SetupService setup = mock(SetupService.class);
    private final RouteAccessRegistry routes = new RouteAccessRegistry(new PluginRegistry(List.of()));
    @AutoClose
    private final HttpClient client = HttpClient.newHttpClient();
    private AnnotationConfigWebApplicationContext context;
    private WebServer server;
    private byte[] image;
    private final PolicyController policyController = new PolicyController();
    private ProgramKeyService programKeys;

    @BeforeAll
    void startServer() throws Exception {
        when(setup.isSetupComplete()).thenReturn(true);
        when(setup.isValidSession("admin")).thenReturn(true);
        AppLocaleResolver locale = mock(AppLocaleResolver.class);
        when(locale.resolveLocale(any())).thenReturn(Locale.ENGLISH);
        var staticLimits = mock(StaticResourceRateLimitService.class);
        when(staticLimits.isAllowedForInvite(anyString())).thenReturn(true);
        var limits = mock(RateLimitService.class);
        when(limits.isAllowedForInvite(anyString())).thenReturn(true);
        var invites = mock(GuestInviteService.class);
        when(invites.resolveSession("invited")).thenReturn(Optional.of(new GuestInviteSession(
                1L, "invited", true, false, false, true, Set.of(), true, Set.of(),
                true, Set.of(), true, Set.of())));
        routes.register("core", new CorePlugin().routes());
        var programPlugin = mock(top.sywyar.pixivdownload.plugin.api.plugin.PixivFeaturePlugin.class);
        when(programPlugin.id()).thenReturn("program-fixture");
        when(programPlugin.displayNamespace()).thenReturn("fixture");
        when(programPlugin.displayName()).thenReturn("fixture");
        var plugins = new PluginRegistry(List.of(programPlugin));
        programKeys = new ProgramKeyService(tempDir.resolve("program-keys.json"), routes, plugins);
        AuthFilter auth = new AuthFilter(setup, staticLimits, limits, locale, TestI18nBeans.appMessages(),
                new StaticListableBeanFactory().getBeanProvider(MaintenanceCoordinator.class),
                invites, mock(GuiTokenProvider.class), routes,
                new top.sywyar.pixivdownload.plugin.registry.route.StartupRouteRegistry(plugins),
                new top.sywyar.pixivdownload.plugin.registry.web.LandingRegistry(plugins),
                new top.sywyar.pixivdownload.plugin.registry.web.NavigationRegistry(plugins), programKeys);

        Path file = tempDir.resolve("pixel.png");
        ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "png", file.toFile());
        image = Files.readAllBytes(file);
        var assets = mock(WorkAssetService.class, org.mockito.Answers.CALLS_REAL_METHODS);
        when(assets.rawFile(eq(WorkType.ARTWORK), any(Long.class), eq(0)))
                .thenReturn(Optional.of(new WorkAssetFile(0, file, "png")));
        when(assets.previewFile(eq(WorkType.ARTWORK), any(Long.class), eq(0)))
                .thenReturn(Optional.of(new WorkAssetFile(0, file, "png")));
        when(assets.thumbnail(eq(WorkType.ARTWORK), any(Long.class), eq(0), eq(512)))
                .thenReturn(Optional.of(new WorkAssetFile(0, file, "png")));
        var visibility = mock(WorkVisibilityService.class);
        doAnswer(call -> {
            WorkVisibilityScope scope = call.getArgument(0);
            long id = call.getArgument(2);
            if (scope.enforceVisibility() && id != 12345L) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
            return null;
        }).when(visibility).requireVisible(any(), eq(WorkType.ARTWORK), any(Long.class));
        var artworks = mock(PixivDatabase.class);
        when(artworks.hasActiveArtwork(12345L)).thenReturn(true);
        var controller = new WorkAssetFileController(assets,
                new GuestAccessGuard(new GuestWorkVisibilityScopeFactory(), visibility), WorkStorageTestFixture.local(), artworks);

        context = new AnnotationConfigWebApplicationContext();
        context.register(WebConfig.class, StaticResourceConfig.class);
        context.addBeanFactoryPostProcessor(factory -> factory.registerSingleton("pagePublications",
                mock(top.sywyar.pixivdownload.plugin.web.page.PagePublicationRequest.class)));
        context.addBeanFactoryPostProcessor(factory -> factory.registerSingleton("pages",
                mock(PageContributionRegistry.class)));
        context.addBeanFactoryPostProcessor(factory -> factory.registerSingleton("staticResources",
                new StaticResourceRegistry(new PluginRegistry(List.of()))));
        context.addBeanFactoryPostProcessor(factory -> factory.registerSingleton("assets", controller));
        context.addBeanFactoryPostProcessor(factory -> factory.registerSingleton("policy", policyController));
        var factory = new TomcatServletWebServerFactory(0);
        factory.setAddress(InetAddress.getByName("127.0.0.1"));
        factory.setContextPath("/test");
        factory.setBaseDirectory(tempDir.resolve("tomcat").toFile());
        server = factory.getWebServer(servletContext -> {
            context.setServletContext(servletContext);
            context.refresh();
            var servlet = servletContext.addServlet("mvc", new DispatcherServlet(context));
            servlet.setLoadOnStartup(1);
            servlet.addMapping("/");
            // 用生产反向代理过滤器建立远端身份，真实请求不能命中回环 LOCAL 特例。
            servletContext.addFilter("forwarded", new TrustedForwardedRequestFilter("127.0.0.1/32"))
                    .addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), false, "/*");
            servletContext.addFilter("auth", auth)
                    .addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), true, "/*");
            servletContext.addFilter("csrf", new CsrfProtectionFilter(locale, TestI18nBeans.appMessages(), routes))
                    .addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), true,
                            "/api/policy/forwarded", "/api/policy/program");
        });
        server.start();
    }

    @AfterAll
    void stopServer() {
        try {
            if (server != null) TomcatTestProperties.shutdown(server);
        } finally {
            if (context != null) context.close();
        }
    }

    @Test
    @DisplayName("普通与编码资产路径都执行远端身份和单作品可见性检查")
    void assetPathsPreserveAuthorization() throws Exception {
        for (String mode : List.of("multi", "solo")) {
            when(setup.getMode()).thenReturn(mode);
            for (String endpoint : List.of("rawfile", "image", "thumbnail", "thumbnail-file")) {
                String base = "/api/downloaded/" + endpoint + "/";
                String encoded = "/api/downloaded/%" + Integer.toHexString(endpoint.charAt(0))
                        + endpoint.substring(1) + "/";
                for (String path : List.of(base, encoded, base.replace("/api/", "/%61pi/"),
                        base.replace("/downloaded/", "/%64ownloaded/"))) {
                    assertThat(request(path + "12345/0", "").statusCode()).as(mode + " " + path).isEqualTo(401);
                    assertThat(request(path + "12345/0", "pixiv_session=admin").body()).isEqualTo(image);
                    for (String credentials : List.of("pixiv_invite_token=invited",
                            "pixiv_invite_token=invited; pixiv_session=admin")) {
                        assertThat(request(path + "12345/0", credentials).body()).isEqualTo(image);
                        assertThat(request(path + "54321/0", credentials).statusCode()).isEqualTo(403);
                    }
                }
            }
        }
    }

    private HttpResponse<byte[]> request(String path, String cookie) throws Exception {
        return request("GET", path, cookie, false);
    }

    @ParameterizedTest
    @CsvSource({
            "false, solo, login.html",
            "true, solo, login.html",
            "true, multi, login.html",
            "true, solo, intro.html",
            "true, solo, maintenance.html",
            "true, solo, error/404.html",
            "false, solo, setup.html"
    })
    @DisplayName("匿名与受邀访客能读取实际页面及转换后注入的脚本和样式")
    void pageDependenciesPreservePublicAccess(boolean setupComplete, String mode, String page) throws Exception {
        when(setup.isSetupComplete()).thenReturn(setupComplete);
        when(setup.getMode()).thenReturn(mode);
        try {
            for (String cookie : setupComplete ? List.of("", "pixiv_invite_token=invited") : List.of("")) {
                var response = request("GET", "/" + page, cookie, !setupComplete);
                assertThat(response.statusCode()).as(page).isEqualTo(200);
                var html = Jsoup.parse(new String(response.body(), StandardCharsets.UTF_8));
                assertThat(html.select("script[data-pixiv-assets]")).hasSize(1);
                var dependencies = html.select("script[src], link[href]");
                assertThat(dependencies).isNotEmpty();
                for (var element : dependencies) {
                    URI url = URI.create(element.attr(element.tagName().equals("script") ? "src" : "href"));
                    if (url.isAbsolute() || url.getRawAuthority() != null) continue;
                    String path = url.getRawPath().replaceFirst("^/test/", "/");
                    String target = path + (url.getRawQuery() == null ? "" : "?" + url.getRawQuery());
                    var asset = request("GET", target, cookie, !setupComplete);
                    assertThat(asset.statusCode()).as("%s 引用的 %s", page, target).isEqualTo(200);
                    assertThat(asset.headers().firstValue("Location")).as(target).isEmpty();
                    assertThat(asset.body()).as(target).isNotEmpty();
                    if (path.endsWith(".css")) {
                        assertThat(asset.headers().firstValue("Content-Type")).hasValue("text/css");
                    } else if (path.endsWith(".js")) {
                        assertThat(asset.headers().firstValue("Content-Type").orElseThrow())
                                .isIn("text/javascript", "application/javascript");
                        assertThat(asset.body()).isEqualTo(new ClassPathResource("static" + path).getContentAsByteArray());
                    }
                }
                for (String path : List.of("/i18n-static/meta.json", "/i18n-static/login.zh-CN.json")) {
                    var fallback = request("GET", path, cookie, !setupComplete);
                    assertThat(fallback.statusCode()).as(path).isEqualTo(200);
                    assertThat(fallback.body()).isEqualTo(new ClassPathResource("static" + path).getContentAsByteArray());
                }
            }
        } finally {
            when(setup.isSetupComplete()).thenReturn(true);
        }
    }

    @Test
    @DisplayName("真实 IPv6 代理请求保留本机身份与同源写入，拒绝越界端口和跨源请求")
    void forwardedIpv6PreservesLocalAndCsrfChecks() throws Exception {
        when(setup.getMode()).thenReturn("solo");
        routes.register("forwarded-policy", List.of(WebRouteContribution.local("/api/policy/forwarded")));
        try {
            for (String[] scenario : List.of(
                    new String[]{"[::1]:8443", "https://[::1]:8443", "200"},
                    new String[]{"[::1]:8443", "https://[::1]:9443", "403"},
                    new String[]{"[::1]:65536", "https://[::1]:65536", "400"})) {
                int before = policyController.calls.get();
                var request = HttpRequest.newBuilder(URI.create(
                                "http://127.0.0.1:" + server.getPort() + "/test/api/policy/forwarded"))
                        .timeout(Duration.ofSeconds(10))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .header("Forwarded", "for=\"[::1]\";proto=https;host=\"" + scenario[0] + "\"")
                        .header("Origin", scenario[1]).build();
                var response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int status = Integer.parseInt(scenario[2]);
                assertThat(response.statusCode()).as(scenario[0] + " " + scenario[1]).isEqualTo(status);
                assertThat(policyController.calls.get()).isEqualTo(before + (status == 200 ? 1 : 0));
                if (status == 200) {
                    assertThat(response.body()).isEqualTo("https://[::1]:8443/test/api/policy/forwarded");
                }
            }
        } finally {
            routes.unregister("forwarded-policy");
        }
    }

    @Test
    @DisplayName("真实请求按方法与最具体声明鉴权，路由撤回后不保留放行")
    void effectivePolicyFollowsMethodSpecificityAndLifecycle() throws Exception {
        List<WebRouteContribution> declarations = List.of(
                new WebRouteContribution("/api/policy/method", AccessPolicy.PUBLIC, Set.of(HttpMethod.GET), false),
                new WebRouteContribution("/api/policy/method", AccessPolicy.ADMIN, Set.of(HttpMethod.POST), false),
                new WebRouteContribution("/api/policy/local-method", AccessPolicy.LOCAL, Set.of(HttpMethod.GET), false),
                WebRouteContribution.publicRoute("/api/policy/open/**"),
                WebRouteContribution.admin("/api/policy/open/admin"),
                WebRouteContribution.admin("/api/policy/open/visitor"),
                WebRouteContribution.local("/api/policy/local/**"),
                WebRouteContribution.admin("/api/policy/local/admin"),
                WebRouteContribution.invitedGuest("/api/policy/guest/**"),
                WebRouteContribution.admin("/api/policy/guest/admin"),
                WebRouteContribution.admin("/api/policy/admin/**"),
                WebRouteContribution.publicRoute("/api/policy/admin/open"));
        for (String mode : List.of("solo", "multi")) {
            when(setup.getMode()).thenReturn(mode);
            try {
                routes.register("policy", declarations);
                expectPolicy("GET", "/method", "", false, 200);
                expectPolicy("POST", "/method", "", false, 401);
                expectPolicy("POST", "/method", "pixiv_session=admin", false, 200);
                expectPolicy("PUT", "/method", "", false, 404);
                expectPolicy("GET", "/local-method", "", true, 200);
                expectPolicy("POST", "/local-method", "", true, 404);
                expectPolicy("GET", "/open/admin", "", false, 401);
                expectPolicy("GET", "/open/admin", "pixiv_invite_token=invited", false, 403);
                expectPolicy("GET", "/open/admin", "pixiv_invite_token=invited; pixiv_session=admin", false, 403);
                expectPolicy("POST", "/method", "pixiv_invite_token=invited; pixiv_session=admin", false, 403);
                expectPolicy("GET", "/open/admin", "pixiv_session=admin", false, 200);
                expectPolicy("GET", "/open/visitor", "", false, 401);
                expectPolicy("GET", "/local/admin", "", true, 401);
                expectPolicy("GET", "/guest/admin", "pixiv_invite_token=invited", false, 403);
                expectPolicy("GET", "/admin/open", "", false, 200);
                routes.unregister("policy");
                expectPolicy("GET", "/method", "", false, 404);
                expectPolicy("GET", "/local-method", "", true, 404);
                routes.register("policy", declarations);
                expectPolicy("GET", "/method", "", false, 200);
            } finally {
                routes.unregister("policy");
            }
        }
    }

    @Test
    @DisplayName("真实代理、鉴权及来源过滤器阻止越界密钥请求且不执行业务")
    void programKeyHonorsServletSecurityChain() throws Exception {
        routes.register("program-fixture", List.of(WebRouteContribution.admin("/api/policy/program")
                .withProgramPermissions(java.util.Map.of(HttpMethod.POST,
                        new top.sywyar.pixivdownload.plugin.api.web.ProgramPermission("write", "write")))));
        try {
            var created = programKeys.create(new ProgramKeyStore.Policy("fixture",
                    Set.of("program-fixture:write"), false, List.of("192.0.2.0/24")));
            for (String[] scenario : List.of(
                    new String[]{"192.0.2.10", "", "", "200"},
                    new String[]{"198.51.100.10", "", "", "401"},
                    new String[]{"192.0.2.10", "https://foreign.example", "", "403"},
                    new String[]{"192.0.2.10", "", "pixiv_session=admin", "401"})) {
                int before = policyController.calls.get();
                var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort()
                                + "/test/api/policy/program"))
                        .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.noBody())
                        .header("Forwarded", "for=" + scenario[0] + ";proto=https;host=fixture.example")
                        .header("Authorization", "Bearer " + created.secret());
                if (!scenario[1].isEmpty()) builder.header("Origin", scenario[1]);
                if (!scenario[2].isEmpty()) builder.header("Cookie", scenario[2]);
                int status = Integer.parseInt(scenario[3]);
                assertThat(client.send(builder.build(), HttpResponse.BodyHandlers.discarding()).statusCode())
                        .isEqualTo(status);
                assertThat(policyController.calls.get()).isEqualTo(before + (status == 200 ? 1 : 0));
            }
            programKeys.revoke(created.key().id(), created.key().revision());
            int before = policyController.calls.get();
            var revoked = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort()
                            + "/test/api/policy/program"))
                    .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.noBody())
                    .header("Forwarded", "for=192.0.2.10;proto=https;host=fixture.example")
                    .header("Authorization", "Bearer " + created.secret()).build();
            assertThat(client.send(revoked, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
            assertThat(policyController.calls.get()).isEqualTo(before);
        } finally {
            routes.unregister("program-fixture");
        }
    }

    private void expectPolicy(String method, String path, String cookie, boolean local, int status) throws Exception {
        int before = policyController.calls.get();
        assertThat(request(method, "/api/policy" + path, cookie, local).statusCode())
                .as(setup.getMode() + " " + method + " " + path).isEqualTo(status);
        assertThat(policyController.calls.get()).isEqualTo(before + (status == 200 ? 1 : 0));
    }

    private HttpResponse<byte[]> request(String method, String path, String cookie, boolean local) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getPort() + "/test" + path))
                .timeout(Duration.ofSeconds(10))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .header("Forwarded", "for=" + (local ? "\"[::1]\";proto=http;host=localhost"
                        : "192.0.2.10;proto=http;host=fixture.example"))
                .header("Accept-Language", "en");
        if (!cookie.isEmpty()) request.header("Cookie", cookie);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    @RestController
    static class PolicyController {
        private final AtomicInteger calls = new AtomicInteger();

        @RequestMapping("/api/policy/**")
        String invoke(HttpServletRequest request) {
            calls.incrementAndGet();
            return request.getRequestURL().toString();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    static class WebConfig {
    }
}
