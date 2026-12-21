package top.sywyar.pixivdownload.plugin.web.remote;

import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockHttpServletRequest;
import top.sywyar.pixivdownload.i18n.AppLocaleResolver;
import top.sywyar.pixivdownload.i18n.AppMessages;
import top.sywyar.pixivdownload.plugin.api.service.*;
import top.sywyar.pixivdownload.plugin.api.web.*;
import top.sywyar.pixivdownload.plugin.lifecycle.*;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.*;
import top.sywyar.pixivdownload.plugin.registry.route.RouteAccessRegistry;
import top.sywyar.pixivdownload.plugin.web.remote.RemoteLeaseContract.Value;
import top.sywyar.pixivdownload.setup.CsrfProtectionFilter;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@DisplayName("生成远程入口保持请求开始时的精确服务代理")
class GeneratedRemoteOperationsTest {
    private static final ServiceKey<RemoteLeaseContract> KEY =
            new ServiceKey<>("remote-test-contract", RemoteLeaseContract.class);

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @DisplayName("会话与程序调用均保留权限、CSRF 和精确服务租约")
    void replacementWhileReadingBody(boolean programRequest) throws Exception {
        var admission = new PluginLifecycleState();
        var registry = new ExternalCapabilityInvocationRegistry(admission);
        var consumer = registry.allocatePreparation("consumer", "consumer", 1); registry.installPreparation(consumer);
        PluginServices services = registry.servicesFor(consumer, List.of(KEY));
        registry.publish(consumer); admission.set("consumer", PluginRuntimePhase.STARTED);
        var oldCalls = new AtomicInteger(); var newCalls = new AtomicInteger();
        var provider = registry.allocatePreparation("provider", "provider", 1); registry.installPreparation(provider);
        registry.prepareService(provider, KEY, input -> { oldCalls.incrementAndGet(); return input; });
        var publication = registry.publish(provider); admission.set("provider", PluginRuntimePhase.STARTED);
        var identities = mock(RequestOwnerIdentityResolver.class);
        when(identities.isAdminAuthenticated(any())).thenReturn(!programRequest);
        var csrf = mock(CsrfProtectionFilter.class); when(csrf.allowsWrite(any())).thenReturn(true);
        var routes = mock(RouteAccessRegistry.class);
        when(routes.resolve("/api/remote-test", HttpMethod.POST)).thenReturn(Optional.of(new RouteAccessRegistry.RegisteredRoute(
                "consumer", new WebRouteContribution("/api/remote-test", AccessPolicy.ADMIN, Set.of(HttpMethod.POST), false)
                        .withProgramPermissions(Map.of(HttpMethod.POST, new ProgramPermission("execute", "permission.execute"))))));
        var messages = mock(AppMessages.class); var locales = mock(AppLocaleResolver.class);
        var remote = new GeneratedRemoteOperations(identities, routes, csrf, messages, locales).create("consumer", services);

        String identity;
        String resource = "/META-INF/pixivdownload/schema/" + KEY.type().getName() + ".remote.json";
        try (var input = KEY.type().getResourceAsStream(resource)) {
            assertThat(input).as(resource).isNotNull();
            identity = RemoteValues.JSON.readTree(input).path("identity").asString();
        }
        var request = new MockHttpServletRequest("POST", "/api/remote-test") {
            @Override public jakarta.servlet.ServletInputStream getInputStream() {
                var drain = registry.withdraw(publication).orElseThrow();
                assertThat(drain.isDrained()).isTrue(); registry.retireDrained(drain); registry.acknowledgeRetired(drain);
                var next = registry.allocatePreparation("provider", "provider", 2); registry.installPreparation(next);
                registry.prepareService(next, KEY, input -> { newCalls.incrementAndGet(); return input; }); registry.publish(next);
                return super.getInputStream();
            }
        };
        request.setContentType("application/json"); request.addHeader("X-Pixiv-Contract", identity);
        request.setContent("{\"text\":\"safe\"}".getBytes(StandardCharsets.UTF_8));
        try {
            assertThatThrownBy(() -> remote.invoke(KEY, "execute", identity)).hasMessage("NOT_ACTIVE");
            var valid = new MockHttpServletRequest("POST", "/api/remote-test");
            valid.setContentType("application/json"); valid.addHeader("X-Pixiv-Contract", identity);
            valid.setContent("{\"text\":\"safe\"}".getBytes(StandardCharsets.UTF_8));
            var program = new ProgramIdentity(UUID.randomUUID(), Set.of("consumer:execute"));
            if (programRequest) {
                valid.setAttribute(ProgramIdentity.REQUEST_ATTRIBUTE, program);
                request.setAttribute(ProgramIdentity.REQUEST_ATTRIBUTE, program);
            }
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                    new org.springframework.web.context.request.ServletRequestAttributes(valid));
            assertThat(remote.invoke(KEY, "execute", "0".repeat(64)).status()).isEqualTo(409);
            var result = remote.invoke(KEY, "execute", identity);
            assertThat(result.status()).isEqualTo(200);
            assertThat(result.json()).isEqualTo("{\"text\":\"safe\"}");
            assertThat(oldCalls).hasValue(1);
            if (programRequest) {
                valid.setAttribute(ProgramIdentity.REQUEST_ATTRIBUTE, new ProgramIdentity(program.id(), Set.of()));
                assertThat(remote.invoke(KEY, "execute", identity).status()).isEqualTo(403);
                valid.setAttribute(ProgramIdentity.REQUEST_ATTRIBUTE, program);
                when(csrf.allowsWrite(any())).thenReturn(false);
                assertThat(remote.invoke(KEY, "execute", identity).status()).isEqualTo(403);
                assertThat(oldCalls).hasValue(1);
                when(csrf.allowsWrite(any())).thenReturn(true);
            }
            valid.setContent("\"localOnly\"".getBytes(StandardCharsets.UTF_8));
            assertThat(remote.invoke(KEY, "execute", identity).status()).isEqualTo(400);
            assertThat(remote.invoke(KEY, "localOnly", identity).status()).isEqualTo(404);
            assertThat(oldCalls).hasValue(1); oldCalls.set(0);
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                    new org.springframework.web.context.request.ServletRequestAttributes(request));
            var response = remote.invoke(KEY, "execute", identity);
            assertThat(response.status()).isEqualTo(503); assertThat(response.json()).contains("REMOTE_UNAVAILABLE");
            assertThat(oldCalls).hasValue(0); assertThat(newCalls).hasValue(0);
            assertThat(services.require(KEY).execute(new Value("new"))).isEqualTo(new Value("new"));
            assertThat(newCalls).hasValue(1);
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }
}
