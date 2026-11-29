package top.sywyar.pixivdownload.core.web;

import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 接口对采集凭据头的声明。运行时的默认凭据与接口目录共用这一判定，两者不会各自解释。 */
public enum AcquisitionCredentialBinding {
    /** 接口不读取采集凭据。 */
    NONE,
    /** 接口明确以匿名身份访问上游。 */
    FIXED_ANONYMOUS,
    /** 凭据可选，省略时可以采用默认凭据。 */
    DEFAULTABLE,
    /** 凭据可选，省略本身有业务含义，不采用默认凭据。 */
    EXPLICIT,
    /** 必须提供凭据。 */
    REQUIRED;

    /** 标记省略凭据头具有业务含义的接口。 */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    public @interface ExplicitOnly {}

    /**
     * 读取处理方法对 {@value AcquisitionCredentialResolver#HEADER_NAME} 的声明。
     *
     * @param handler MVC 实际选中的处理方法
     * @return 该方法的凭据声明
     */
    public static AcquisitionCredentialBinding of(HandlerMethod handler) {
        boolean declared = false;
        for (MethodParameter parameter : handler.getMethodParameters()) {
            RequestHeader header = parameter.getParameterAnnotation(RequestHeader.class);
            if (header == null || !AcquisitionCredentialResolver.HEADER_NAME.equalsIgnoreCase(header.name())) continue;
            if (header.required()) return REQUIRED;
            declared = true;
        }
        // 手工读取请求头的处理方法用接口参数注解声明同一契约。
        for (Parameter parameter : handler.getMethod().getAnnotationsByType(Parameter.class)) {
            if (parameter.in() != ParameterIn.HEADER
                    || !AcquisitionCredentialResolver.HEADER_NAME.equalsIgnoreCase(parameter.name())) continue;
            // 隐藏的凭据声明表示操作不接收凭据，并且固定匿名访问上游。
            if (parameter.hidden()) return FIXED_ANONYMOUS;
            if (parameter.required()) return REQUIRED;
            declared = true;
        }
        if (!declared) return NONE;
        return handler.hasMethodAnnotation(ExplicitOnly.class) ? EXPLICIT : DEFAULTABLE;
    }

    /**
     * 判断请求是否确定以匿名身份访问上游。账号不由凭据头决定的接口可能使用服务端保存的凭据，不能据此判断。
     *
     * @param request MVC 已选定处理方法的请求
     * @return 凭据头决定账号而请求没有携带时为 {@code true}
     */
    public static boolean anonymous(HttpServletRequest request) {
        String credential = request.getHeader(AcquisitionCredentialResolver.HEADER_NAME);
        if (!(request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE) instanceof HandlerMethod handler)) return false;
        var binding = of(handler);
        return binding == FIXED_ANONYMOUS || binding == DEFAULTABLE && (credential == null || credential.isBlank());
    }
}
