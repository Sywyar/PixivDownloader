package top.sywyar.pixivdownload.plugin.api.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Web 路由 contribution 纯数据契约")
class WebRouteContributionTest {

    @ParameterizedTest
    @CsvSource({
            "/api/files/**, /api/files/, true",
            "/api/files/**, /api/files/a/b, true",
            "/api/files/**, /api/files, false",
            "/api/files/**, /api/filesOther/a, false",
            "/api/files/**, /API/files/a, false",
            "/api/author**, /api/authors/1, true",
            "/api/author**, /api/auth, false",
            "/图像/**, /图像/一, true",
            "/图像/**, /图文/一, false",
            "**, '', true",
            "**, /any, true",
            "/api/exact, /api/exact, true",
            "/api/exact, /api/exact/extra, false",
            "/api/*/status, /api/one/status, true",
            "/api/*/status, /api/one/two/status, false"
    })
    @DisplayName("路由匹配保留前缀长度、斜杠、大小写、Unicode 与路径段语义")
    void preservesPathBoundaries(String pattern, String path, boolean expected) {
        assertThat(WebRouteContribution.admin(pattern).matches(path)).isEqualTo(expected);
        assertThat(WebRouteContribution.admin(pattern).matches(null)).isFalse();
    }

    @Test
    @DisplayName("路由工厂返回对应策略，任何公开路径工厂都不能授予宿主专用权限")
    void namedFactoriesExcludeHostOnlyActuatorPolicy() throws ReflectiveOperationException {
        String path = "/api/example";
        assertThat(WebRouteContribution.publicRoute(path).accessPolicy()).isEqualTo(AccessPolicy.PUBLIC);
        assertThat(WebRouteContribution.visitor(path).accessPolicy()).isEqualTo(AccessPolicy.ADMIN);
        assertThat(WebRouteContribution.visitorAndInvitedGuest(path).accessPolicy()).isEqualTo(AccessPolicy.INVITED_GUEST);
        assertThat(WebRouteContribution.invitedGuest(path).accessPolicy()).isEqualTo(AccessPolicy.INVITED_GUEST);
        assertThat(WebRouteContribution.admin(path).accessPolicy()).isEqualTo(AccessPolicy.ADMIN);
        assertThat(WebRouteContribution.local(path).accessPolicy()).isEqualTo(AccessPolicy.LOCAL);
        assertThat(WebRouteContribution.gui(path).accessPolicy()).isEqualTo(AccessPolicy.GUI);
        for (Method method : WebRouteContribution.class.getMethods()) {
            if (Modifier.isStatic(method.getModifiers()) && method.getReturnType() == WebRouteContribution.class
                    && Arrays.equals(method.getParameterTypes(), new Class<?>[]{String.class})) {
                var route = (WebRouteContribution) method.invoke(null, path);
                assertThat(route.pathPattern()).as(method.getName()).isEqualTo(path);
                assertThat(route.accessPolicy()).as(method.getName()).isNotEqualTo(AccessPolicy.ACTUATOR_PUBLIC);
            }
        }
    }
}
