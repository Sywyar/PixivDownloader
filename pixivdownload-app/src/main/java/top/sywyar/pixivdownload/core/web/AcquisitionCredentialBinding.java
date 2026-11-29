package top.sywyar.pixivdownload.core.web;

import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.method.HandlerMethod;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 接口对采集凭据头的声明。运行时的默认凭据与接口目录共用这一判定，两者不会各自解释。 */
public enum AcquisitionCredentialBinding {
    /** 接口不读取采集凭据。 */
    NONE,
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
            if (parameter.required()) return REQUIRED;
            declared = true;
        }
        if (!declared) return NONE;
        return handler.hasMethodAnnotation(ExplicitOnly.class) ? EXPLICIT : DEFAULTABLE;
    }
}
