package top.sywyar.pixivdownload.core.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.support.StaticWebApplicationContext;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary;
import top.sywyar.pixivdownload.core.download.DownloadLifecycleRegistry;
import top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials;
import top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadAttempt;
import top.sywyar.pixivdownload.plugin.api.download.queue.QueueTaskTracker;
import top.sywyar.pixivdownload.plugin.api.download.submission.DownloadSubmission;
import top.sywyar.pixivdownload.plugin.api.download.submission.DownloadSubmissionHandler;
import top.sywyar.pixivdownload.plugin.api.download.submission.DownloadTaskException;
import top.sywyar.pixivdownload.plugin.api.download.task.DownloadTasks;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityOwner;
import top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentityResolver;
import java.util.List;
import java.util.Optional;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@DisplayName("多凭据请求鉴权与作用域")
class AcquisitionCredentialsFilterTest {
    @Test @DisplayName("程序读取凭据目录不授予使用权，显式使用权限才解析秘密")
    void programRequiresExplicitCredentialUse() throws Exception {
        var request = new MockHttpServletRequest();
        request.addHeader(AcquisitionCredentialsFilter.HEADER, "selected");
        request.setAttribute(top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity.REQUEST_ATTRIBUTE,
                new top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity(java.util.UUID.randomUUID(),
                        java.util.Set.of("core:credentials.read")));
        var denied = new MockHttpServletResponse();
        filter.doFilter(request, denied, (req, res) -> fail("Must not enter controller"));
        assertThat(denied.getStatus()).isEqualTo(403);
        verifyNoInteractions(library);
        var permitted = new MockHttpServletRequest();
        permitted.addHeader(AcquisitionCredentialsFilter.HEADER, "selected");
        permitted.setAttribute(top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity.REQUEST_ATTRIBUTE,
                new top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity(java.util.UUID.randomUUID(),
                        java.util.Set.of("core:credentials.use")));
        when(library.resolve(List.of("selected"))).thenReturn(new AcquisitionCredentials(List.of("fixture-secret")));
        filter.doFilter(permitted, new MockHttpServletResponse(), (req, res) ->
                assertThat(AcquisitionCredentials.current().primary()).isEqualTo("fixture-secret"));
        assertThat(AcquisitionCredentials.current()).isNull();
        verifyNoInteractions(identity);
    }
    private final AcquisitionCredentialLibrary library = mock(AcquisitionCredentialLibrary.class);
    private final RequestOwnerIdentityResolver identity = mock(RequestOwnerIdentityResolver.class);
    private final AcquisitionCredentialsFilter filter = new AcquisitionCredentialsFilter(library, identity,
            new top.sywyar.pixivdownload.i18n.AppMessages(new org.springframework.context.support.StaticMessageSource()),
            new top.sywyar.pixivdownload.i18n.AppLocaleResolver(top.sywyar.pixivdownload.i18n.LocaleCatalog.defaultCatalog()),
            new tools.jackson.databind.ObjectMapper(), mappings());

    @RestController
    static class Operations {
        @GetMapping("/optional") String optional(@RequestHeader(value = AcquisitionCredentialResolver.HEADER_NAME, required = false) String credential) { return ""; }
        @Parameter(name = AcquisitionCredentialResolver.HEADER_NAME, in = ParameterIn.HEADER)
        @PostMapping("/manual") String manual() { return ""; }
        @Parameter(name = AcquisitionCredentialResolver.HEADER_NAME, in = ParameterIn.HEADER)
        @AcquisitionCredentialBinding.ExplicitOnly
        @PutMapping("/explicit") String explicit() { return ""; }
        @PostMapping("/required") String required(@RequestHeader(AcquisitionCredentialResolver.HEADER_NAME) String credential) { return ""; }
        @GetMapping("/unrelated") String unrelated() { return ""; }
    }

    private static org.springframework.beans.factory.ObjectProvider<RequestMappingHandlerMapping> mappings() {
        var context = new StaticWebApplicationContext();
        context.registerSingleton("operations", Operations.class);
        context.refresh();
        var mapping = new RequestMappingHandlerMapping();
        mapping.setApplicationContext(context);
        mapping.afterPropertiesSet();
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("requestMappingHandlerMapping", mapping);
        return beans.getBeanProvider(RequestMappingHandlerMapping.class);
    }

    private static MockHttpServletRequest program(String method, String path, String... permissions) {
        var request = new MockHttpServletRequest(method, path);
        request.setAttribute(ProgramIdentity.REQUEST_ATTRIBUTE,
                new ProgramIdentity(java.util.UUID.randomUUID(), java.util.Set.of(permissions)));
        return request;
    }

    @ParameterizedTest @CsvSource({"GET,/optional,true", "POST,/manual,true", "PUT,/explicit,false", "POST,/required,false", "GET,/unrelated,false", "GET,/missing,false"})
    @DisplayName("默认凭据只用于声明凭据可选的接口")
    void appliesDefaultOnlyWhereOmissionHasNoMeaning(String method, String path, boolean applied) throws Exception {
        var credentials = new AcquisitionCredentials(List.of("fixture-secret"));
        when(library.defaultSelection()).thenReturn(Optional.of(new AcquisitionCredentialLibrary.Selection("first", credentials)));
        var response = new MockHttpServletResponse();
        filter.doFilter(program(method, path, "core:credentials.use"), response, (req, res) -> {
            assertThat(AcquisitionCredentials.current()).isSameAs(applied ? credentials : null);
            assertThat(((HttpServletRequest) req).getHeader(AcquisitionCredentialResolver.HEADER_NAME)).isEqualTo(applied ? "fixture-secret" : null);
            assertThat(AcquisitionCredentialsFilter.usesDefault()).isEqualTo(applied);
        });
        boolean declared = !path.equals("/unrelated") && !path.equals("/missing");
        assertThat(response.getHeader(AcquisitionCredentialsFilter.SOURCE_HEADER))
                .isEqualTo(applied ? "default" : declared ? "anonymous" : null);
        assertThat(AcquisitionCredentialsFilter.usesDefault()).isFalse();
        if (!applied) verifyNoInteractions(library);
    }

    @Test @DisplayName("缺少使用权的密钥、管理员页面和明确匿名的请求都不读取凭据库")
    void neverAdoptsDefaultWithoutGrantOrAfterAnonymousChoice() throws Exception {
        var chosenAnonymous = program("GET", "/optional", "core:credentials.use");
        chosenAnonymous.addHeader(AcquisitionCredentialsFilter.HEADER, AcquisitionCredentialsFilter.ANONYMOUS);
        var visitor = new MockHttpServletRequest("GET", "/optional");
        visitor.addHeader(AcquisitionCredentialsFilter.HEADER, AcquisitionCredentialsFilter.ANONYMOUS);
        for (var request : List.of(program("GET", "/optional", "core:credentials.read"), chosenAnonymous, visitor,
                new MockHttpServletRequest("GET", "/optional"))) {
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> assertThat(AcquisitionCredentials.current()).isNull());
            assertThat(response.getStatus()).isEqualTo(200);
        }
        verifyNoInteractions(library);
    }

    @Test @DisplayName("默认凭据不可用时返回稳定错误，不退回匿名")
    void unavailableDefaultDoesNotFallBackToAnonymous() throws Exception {
        for (Exception failure : List.of(new java.io.IOException("secret fixture"),
                new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException(0))) {
            doThrow(failure).when(library).defaultSelection();
            var response = new MockHttpServletResponse();
            filter.doFilter(program("GET", "/optional", "core:credentials.use"), response, (req, res) -> fail("Must not enter controller"));
            assertThat(response.getStatus()).isEqualTo(503);
            assertThat(response.getContentAsString()).contains("ACQUISITION_CREDENTIALS_UNAVAILABLE").doesNotContain("secret fixture");
        }
    }

    @Test @DisplayName("更换默认条目后原样重试得到原任务，改用明确选择的凭据仍按冲突拒绝")
    void retryKeepsTaskIdentityAcrossDefaultChange() throws Exception {
        var lifecycle = new DownloadLifecycleRegistry();
        var tracker = new QueueTaskTracker("example");
        lifecycle.register(new ExternalCapabilityOwner("example", "example", 1, 1), new DownloadLifecycleRegistry.Contribution(
                List.of(), List.of(), List.of(), java.util.Map.of("example", new DownloadSubmissionHandler() {
                    @Override public String workType() { return "example"; }
                    @Override public void submit(DownloadSubmission submission, DownloadAttempt attempt, String credential) {
                        lifecycle.track(attempt, tracker.prepareQueued(null), null, "example", "Example", true);
                    }
                })));
        var caller = new ProgramIdentity(java.util.UUID.randomUUID(),
                java.util.Set.of("core:credentials.use", "core:downloads.create", "example:downloads.create"));
        var command = new DownloadSubmission(java.util.UUID.randomUUID(), "example", "42", java.util.Map.of());
        var receipts = new java.util.ArrayList<DownloadTasks.Receipt>();
        for (String secret : List.of("first-default", "second-default")) {
            when(library.defaultSelection()).thenReturn(Optional.of(new AcquisitionCredentialLibrary.Selection("first", new AcquisitionCredentials(List.of(secret)))));
            var request = program("POST", "/manual");
            request.setAttribute(ProgramIdentity.REQUEST_ATTRIBUTE, caller);
            filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> receipts.add(lifecycle.submitForProgram(command,
                    ((HttpServletRequest) req).getHeader(AcquisitionCredentialResolver.HEADER_NAME), caller)));
        }
        assertThat(receipts.getLast().duplicate()).isTrue();
        assertThat(receipts.getLast().task().attempt()).isEqualTo(receipts.getFirst().task().attempt());
        assertThatThrownBy(() -> lifecycle.submitForProgram(command, "first-default", caller))
                .isInstanceOfSatisfying(DownloadTaskException.class, failure ->
                        assertThat(failure.code()).isEqualTo(DownloadTaskException.Code.CONFLICT));
    }

    @Test @DisplayName("明确匿名不能与原始凭据同时发送")
    void rejectsAnonymousChoiceWithRawCredential() throws Exception {
        var request = program("GET", "/optional", "core:credentials.use");
        request.addHeader(AcquisitionCredentialsFilter.HEADER, AcquisitionCredentialsFilter.ANONYMOUS);
        request.addHeader(AcquisitionCredentialResolver.HEADER_NAME, "raw");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> fail("Must not enter controller"));
        assertThat(response.getStatus()).isEqualTo(400);
        verifyNoInteractions(library);
    }

    @Test @DisplayName("非管理员请求在读取凭据前拒绝，不能依靠请求体或选择头提升权限")
    void rejectsNonAdminBeforeReadingSecrets() throws Exception {
        var request = new MockHttpServletRequest();
        request.addHeader(AcquisitionCredentialsFilter.HEADER, "a,b");
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> fail("Must not enter controller"));
        assertThat(response.getStatus()).isEqualTo(403);
        verifyNoInteractions(library);
        assertThat(AcquisitionCredentials.current()).isNull();
    }

    @Test @DisplayName("只在当前已鉴权调用中解析候选，异常退出也不遗留凭据")
    void bindsOnlyThisRequest() throws Exception {
        var request = new MockHttpServletRequest();
        request.addHeader(AcquisitionCredentialsFilter.HEADER, "b,a");
        when(identity.isAdminAuthenticated(request)).thenReturn(true);
        var credentials = new AcquisitionCredentials(List.of("second-secret", "first-secret"));
        when(library.resolve(List.of("b", "a"))).thenReturn(credentials);
        assertThatThrownBy(() -> filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            assertThat(AcquisitionCredentials.current()).isSameAs(credentials);
            assertThat(((jakarta.servlet.http.HttpServletRequest) req).getHeader(AcquisitionCredentialResolver.HEADER_NAME))
                    .isEqualTo("second-secret");
            throw new IllegalStateException("controlled failure");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(AcquisitionCredentials.current()).isNull();
    }

    @Test @DisplayName("多个选择头或同时提交原始凭据会在解析前拒绝")
    void rejectsAmbiguousCredentialInputs() throws Exception {
        for (boolean duplicate : List.of(true, false)) {
            var request = new MockHttpServletRequest();
            request.addHeader(AcquisitionCredentialsFilter.HEADER, "a");
            request.addHeader(duplicate ? AcquisitionCredentialsFilter.HEADER : AcquisitionCredentialResolver.HEADER_NAME, "b");
            when(identity.isAdminAuthenticated(request)).thenReturn(true);
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> fail("Must not enter controller"));
            assertThat(response.getStatus()).isEqualTo(400);
            var error = tools.jackson.databind.json.JsonMapper.shared().readTree(response.getContentAsString());
            assertThat(error.path("code").asString()).isEqualTo(AcquisitionCredentialsFilter.CREDENTIAL_SELECTION_REJECTED);
            assertThat(error.path("in").asString()).isEqualTo("header");
            assertThat(error.path("field").asString()).isEqualTo(AcquisitionCredentialsFilter.HEADER);
        }
        verifyNoInteractions(library);
    }
    @Test @DisplayName("凭据被删除或存储不可用时返回可暂停的机器码且不回显底层错误")
    void unavailableSelectionPausesWithoutDisclosingSecrets() throws Exception {
        for (Exception failure : List.of(new java.io.IOException("secret fixture"),
                new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException(0))) {
            var request = new MockHttpServletRequest();
            request.addHeader(AcquisitionCredentialsFilter.HEADER, "removed");
            when(identity.isAdminAuthenticated(request)).thenReturn(true);
            doThrow(failure).when(library).resolve(List.of("removed"));
            var response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> fail("Must not enter controller"));
            assertThat(response.getStatus()).isEqualTo(503);
            assertThat(response.getContentAsString()).contains("ACQUISITION_CREDENTIALS_UNAVAILABLE").doesNotContain("secret fixture");
            assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        }
    }

}
