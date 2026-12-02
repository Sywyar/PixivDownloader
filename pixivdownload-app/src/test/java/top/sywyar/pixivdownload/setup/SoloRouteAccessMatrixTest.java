package top.sywyar.pixivdownload.setup;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import top.sywyar.pixivdownload.common.GuiTokenProvider;
import top.sywyar.pixivdownload.config.InstanceCookies;
import top.sywyar.pixivdownload.i18n.AppLocaleResolver;
import top.sywyar.pixivdownload.i18n.AppMessages;
import top.sywyar.pixivdownload.plugin.api.web.*;
import top.sywyar.pixivdownload.plugin.registry.PluginRegistry;
import top.sywyar.pixivdownload.plugin.registry.route.*;
import top.sywyar.pixivdownload.plugin.registry.web.*;
import top.sywyar.pixivdownload.quota.RateLimitService;
import top.sywyar.pixivdownload.setup.guest.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SoloRouteAccessMatrixTest {
    enum Identity { ANONYMOUS, ADMIN, INVITED_GUEST, PROGRAM }

    @Test
    void checksDeclaredRoutesFromRemoteClient() throws Exception {
        var modules = List.of("ai", "mail", "push", "tts", "gallery", "gallery-tools", "novel", "notification",
                "download-workbench", "translation", "page-editor", "captcha", "multi-mode-decision-survey",
                "posthog", "pixiv-content", "pixiv-batch-downloader-import");
        BusinessProgramAuthorizationTest.withRoutes(modules, (loader, features) -> {
            var plugins = new PluginRegistry(features);
            var routes = new RouteAccessRegistry(plugins);
            var filter = createFilter(plugins, routes);
            var rows = new ArrayList<String>();
            for (var registered : routes.routes()) {
                var route = registered.route();
                String path = route.pathPattern().replace("**", "matrix").replace("*", "123");
                for (var method : HttpMethod.values()) {
                    if (!route.acceptsMethod(method)) continue;
                    var row = new StringJoiner("\t").add(registered.pluginId()).add(route.pathPattern())
                            .add(method.name()).add(route.accessPolicy().name());
                    for (var identity : Identity.values()) {
                        String result = decision(filter, method, path, identity);
                        if (method != HttpMethod.OPTIONS && identity == Identity.ANONYMOUS
                                && route.accessPolicy() == AccessPolicy.ADMIN) {
                            assertThat(result).as("%s %s", method, path).isNotEqualTo("ALLOW");
                        }
                        row.add(result);
                    }
                    rows.add(row.toString());
                }
            }
            Collections.sort(rows);
            rows.addFirst("owner\tpattern\tmethod\tpolicy\tanonymous\tadmin\tinvited_guest\tprogram");
            Files.write(Path.of("target/solo-route-access.tsv"), rows, StandardCharsets.UTF_8);
        });
    }

    private static AuthFilter createFilter(PluginRegistry plugins, RouteAccessRegistry routes) throws Exception {
        var setup = mock(SetupService.class);
        when(setup.isSetupComplete()).thenReturn(true);
        when(setup.getMode()).thenReturn("solo");
        when(setup.isValidSession("admin")).thenReturn(true);
        when(setup.isAdminLoggedIn(any())).thenAnswer(call -> "admin".equals(
                ((jakarta.servlet.http.HttpServletRequest) call.getArgument(0)).getHeader("X-Session-Token")));
        var keys = mock(ProgramKeyService.class);
        Set<String> permissions = new HashSet<>();
        routes.routes().forEach(r -> r.route().programPermissions().values()
                .forEach(p -> permissions.add(r.pluginId() + ":" + p.id())));
        when(keys.authenticate("program", "192.0.2.1", true))
                .thenReturn(new ProgramIdentity(UUID.randomUUID(), permissions));
        var invites = mock(GuestInviteService.class);
        when(invites.resolveSession("invite")).thenReturn(Optional.of(new GuestInviteSession(
                1, "invite", true, true, true, true, Set.of(), true, Set.of(), true, Set.of(), true, Set.of())));
        var resources = mock(StaticResourceRateLimitService.class);
        when(resources.isAllowed(any())).thenReturn(true);
        when(resources.isAllowedForInvite(any())).thenReturn(true);
        var limits = mock(RateLimitService.class);
        when(limits.isAllowedForInvite(any())).thenReturn(true);
        return new AuthFilter(setup, resources, limits, mock(AppLocaleResolver.class),
                new AppMessages(new StaticMessageSource()), mock(ObjectProvider.class), invites,
                mock(GuiTokenProvider.class), routes, new StartupRouteRegistry(plugins),
                new LandingRegistry(plugins), new NavigationRegistry(plugins), keys);
    }

    private static String decision(AuthFilter filter, HttpMethod method, String path, Identity identity)
            throws Exception {
        var request = new MockHttpServletRequest(method.name(), path);
        request.setSecure(true);
        request.setRemoteAddr("192.0.2.1");
        switch (identity) {
            case ADMIN -> request.addHeader("X-Session-Token", "admin");
            case INVITED_GUEST -> request.setCookies(new Cookie(
                    InstanceCookies.name(request, GuestInviteSession.COOKIE_NAME), "invite"));
            case PROGRAM -> request.addHeader("Authorization", "Bearer program");
            case ANONYMOUS -> { }
        }
        var response = new MockHttpServletResponse();
        var allowed = new AtomicBoolean();
        filter.doFilter(request, response, (req, res) -> allowed.set(true));
        if (allowed.get()) return "ALLOW";
        return response.getRedirectedUrl() == null ? Integer.toString(response.getStatus())
                : response.getStatus() + " " + response.getRedirectedUrl();
    }
}
