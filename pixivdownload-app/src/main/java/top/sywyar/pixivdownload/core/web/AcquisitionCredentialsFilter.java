package top.sywyar.pixivdownload.core.web;

import top.sywyar.pixivdownload.web.HttpParameterBinding;
import top.sywyar.pixivdownload.web.ApiErrorWriter;
import top.sywyar.pixivdownload.setup.ProgramAccess;
import top.sywyar.pixivdownload.setup.AuthFilter.ProgramCredentialError;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;
import top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary;
import top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentityResolver;

import top.sywyar.pixivdownload.i18n.AppMessages;
import top.sywyar.pixivdownload.i18n.AppLocaleResolver;
import top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse;
import top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.*;

/**
 * 鉴权后把不含 secret 的选择解析为当前请求作用域，保留旧单凭据调用方合同。
 * 程序密钥省略两个凭据头时，持有 {@code core:credentials.use} 且接口允许的请求采用凭据库的默认凭据。
 */
@Component
@Order(4)
public final class AcquisitionCredentialsFilter extends OncePerRequestFilter {
    public static final String CREDENTIAL_FORBIDDEN = "CREDENTIAL_FORBIDDEN";
    public static final String CREDENTIAL_SELECTION_REJECTED = "CREDENTIAL_SELECTION_REJECTED";
    public static final String ACQUISITION_CREDENTIALS_UNAVAILABLE = "ACQUISITION_CREDENTIALS_UNAVAILABLE";
    public static final String HEADER = "X-Acquisition-Credentials";
    public static final int MAX_SELECTION_LENGTH = 520;
    /** 明确匿名访问的选择值，不在凭据 ID 的字符范围内。 */
    public static final String ANONYMOUS = "_anonymous";
    /** 向程序密钥返回本次实际凭据来源的响应头。 */
    public static final String SOURCE_HEADER = "X-Acquisition-Source";
    private static final Logger LOG = LoggerFactory.getLogger(AcquisitionCredentialsFilter.class);
    private static final ScopedValue<Source> SOURCE = ScopedValue.newInstance();

    private static final ScopedValue<List<String>> SELECTED_IDS = ScopedValue.newInstance();

    public static List<String> selectedIds() { return SELECTED_IDS.orElse(List.of()); }

    /** 本次请求的凭据来源；响应头使用小写名称。 */
    public enum Source { ANONYMOUS, DEFAULT, SELECTED, SUPPLIED, TASK }

    /** {@return 当前请求是否采用了凭据库的默认凭据} */
    public static boolean usesDefault() { return SOURCE.isBound() && SOURCE.get() == Source.DEFAULT; }

    private final AcquisitionCredentialLibrary library;
    private final RequestOwnerIdentityResolver identities;
    private final AppMessages messages;
    private final AppLocaleResolver locales;
    private final ObjectMapper json;
    private final ObjectProvider<RequestMappingHandlerMapping> mappings;
    public AcquisitionCredentialsFilter(AcquisitionCredentialLibrary library, RequestOwnerIdentityResolver identities,
                                        AppMessages messages, AppLocaleResolver locales, ObjectMapper json,
                                        @Qualifier("requestMappingHandlerMapping") ObjectProvider<RequestMappingHandlerMapping> mappings) {
        this.library = library;
        this.identities = identities;
        this.messages = messages;
        this.locales = locales;
        this.json = json;
        this.mappings = mappings;
    }
    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String selection = request.getHeader(HEADER);
        var program = ProgramAccess.identity(request);
        var declared = program.isPresent() || selection != null ? binding(request) : AcquisitionCredentialBinding.NONE;
        var binding = program.isPresent() ? declared : AcquisitionCredentialBinding.NONE;
        if (declared == AcquisitionCredentialBinding.FIXED_ANONYMOUS) {
            proceed(request, response, chain, binding, Source.ANONYMOUS);
            return;
        }
        if (selection == null) {
            String supplied = request.getHeader(AcquisitionCredentialResolver.HEADER_NAME);
            if (supplied != null && !supplied.isBlank()) {
                proceed(request, response, chain, binding, Source.SUPPLIED);
                return;
            }
            Optional<AcquisitionCredentialLibrary.Selection> fallback = Optional.empty();
            if (binding == AcquisitionCredentialBinding.DEFAULTABLE
                    && program.filter(identity -> identity.permits("core", "credentials.use")).isPresent()) {
                try { fallback = library.defaultSelection(); }
                catch (IOException | AcquisitionCredentialsUnavailableException unavailable) {
                    unavailable(request, response, Source.DEFAULT);
                    return;
                }
            }
            if (fallback.isPresent()) proceed(request, response, chain, binding, Source.DEFAULT, fallback.get().credentials(), List.of(fallback.get().id()));
            else proceed(request, response, chain, binding, Source.ANONYMOUS);
            return;
        }
        if (ANONYMOUS.equals(selection) && !ambiguous(request)) {
            proceed(request, response, chain, binding, Source.ANONYMOUS);
            return;
        }
        boolean allowed = program
                .map(identity -> identity.permits("core", "credentials.use"))
                .orElseGet(() -> identities.isAdminAuthenticated(request));
        if (!allowed) {
            if (program.isPresent()) {
                String permission = "core:credentials.use";
                String message = messages.get(locales.resolveLocale(request), "auth.program.forbidden.permission", permission);
                response.setHeader("Cache-Control", "no-store");
                ApiErrorWriter.write(response, 403, new ProgramCredentialError(CREDENTIAL_FORBIDDEN, message, permission));
            } else reject(request, response, 403, CREDENTIAL_FORBIDDEN, "auth.unauthorized");
            return;
        }
        AcquisitionCredentials credentials;
        try {
            if (selection.length() > MAX_SELECTION_LENGTH || ambiguous(request)) throw new IllegalArgumentException();
            credentials = library.resolve(List.of(selection.split(",", -1)));
        } catch (IllegalArgumentException invalid) {
            String reason = selection.length() > MAX_SELECTION_LENGTH ? "out_of_range" : "invalid_value";
            writeError(response, 400, HttpParameterBinding.error(CREDENTIAL_SELECTION_REJECTED,
                    "header", HEADER, reason, messages, locales.resolveLocale(request)));
            return;
        } catch (IOException | AcquisitionCredentialsUnavailableException unavailable) {
            unavailable(request, response, Source.SELECTED);
            return;
        }
        proceed(request, response, chain, binding, Source.SELECTED, credentials, List.of(selection.split(",", -1)));
    }

    private static boolean ambiguous(HttpServletRequest request) {
        return request.getHeader(AcquisitionCredentialResolver.HEADER_NAME) != null
                || Collections.list(request.getHeaders(HEADER)).size() != 1;
    }

    /** 与 MVC 使用同一映射；没有对应处理方法的请求交给 MVC 返回原有错误。 */
    private AcquisitionCredentialBinding binding(HttpServletRequest request) {
        RequestMappingHandlerMapping mapping = mappings.getIfAvailable();
        if (mapping == null) return AcquisitionCredentialBinding.NONE;
        try {
            ServletRequestPathUtils.parseAndCache(request);
            var selected = mapping.getHandler(request);
            return selected != null && selected.getHandler() instanceof HandlerMethod handler
                    ? AcquisitionCredentialBinding.of(handler) : AcquisitionCredentialBinding.NONE;
        } catch (Exception unmatched) {
            return AcquisitionCredentialBinding.NONE;
        }
    }

    /** 由业务端在任务凭据完成鉴权和解析后报告实际来源。 */
    public static void reportSource(HttpServletRequest request, HttpServletResponse response, Source source) {
        if (ProgramAccess.identity(request).isPresent())
            response.setHeader(SOURCE_HEADER, source.name().toLowerCase(Locale.ROOT));
    }

    private static void proceed(HttpServletRequest request, HttpServletResponse response, FilterChain chain,
                                AcquisitionCredentialBinding binding, Source source) throws IOException, ServletException {
        if (binding != AcquisitionCredentialBinding.NONE)
            response.setHeader(SOURCE_HEADER, source.name().toLowerCase(Locale.ROOT));
        chain.doFilter(request, response);
    }

    private static void proceed(HttpServletRequest request, HttpServletResponse response, FilterChain chain,
                                AcquisitionCredentialBinding binding, Source source, AcquisitionCredentials credentials, List<String> ids)
            throws IOException, ServletException {
        HttpServletRequest wrapped = new HttpServletRequestWrapper(request) {
            @Override public String getHeader(String name) {
                return AcquisitionCredentialResolver.HEADER_NAME.equalsIgnoreCase(name) ? credentials.primary() : super.getHeader(name);
            }
            @Override public Enumeration<String> getHeaders(String name) {
                return AcquisitionCredentialResolver.HEADER_NAME.equalsIgnoreCase(name)
                        ? Collections.enumeration(List.of(credentials.primary())) : super.getHeaders(name);
            }
            @Override public Enumeration<String> getHeaderNames() {
                var names = new ArrayList<>(Collections.list(super.getHeaderNames()));
                names.add(AcquisitionCredentialResolver.HEADER_NAME);
                return Collections.enumeration(names);
            }
        };
        try {
            credentials.call(() -> ScopedValue.where(SOURCE, source).where(SELECTED_IDS, ids).call(() -> {
                proceed(wrapped, response, chain, binding, source);
                return null;
            }));
        }
        catch (IOException | ServletException | RuntimeException failure) { throw failure; }
        catch (Exception failure) { throw new ServletException("Acquisition request failed"); }
    }
    private void unavailable(HttpServletRequest request, HttpServletResponse response, Source source) throws IOException {
        LOG.warn("Acquisition credentials unavailable: source={}", source.name().toLowerCase(Locale.ROOT));
        reject(request, response, 503, ACQUISITION_CREDENTIALS_UNAVAILABLE, "error.acquisition.credentials-unavailable");
    }
    private void reject(HttpServletRequest request, HttpServletResponse response, int status, String code, String key) throws IOException {
        writeError(response, status, ApiErrorResponse.of(code, messages.get(locales.resolveLocale(request), key)));
    }

    private void writeError(HttpServletResponse response, int status, Object body) throws IOException {
        response.setStatus(status);
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(json.writeValueAsString(body));
    }
}
