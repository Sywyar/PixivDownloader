package top.sywyar.pixivdownload.plugin;

import jakarta.servlet.http.Cookie;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import top.sywyar.pixivdownload.common.SessionUtils;
import top.sywyar.pixivdownload.config.InstanceCookies;
import top.sywyar.pixivdownload.i18n.LocalizedException;
import top.sywyar.pixivdownload.setup.SetupService;
import top.sywyar.pixivdownload.setup.guest.GuestInviteSession;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class PluginPageRequests {
    private static final String SESSION = "test-admin-session";

    private PluginPageRequests() {}

    static SetupService setupService() {
        var setup = mock(SetupService.class);
        when(setup.resolveAudience(any())).thenCallRealMethod();
        when(setup.isAdminLoggedIn(any())).thenCallRealMethod();
        when(setup.isValidSession(SESSION)).thenReturn(true);
        return setup;
    }

    static MockHttpServletRequest adminRequest() {
        var request = new MockHttpServletRequest();
        request.setCookies(new Cookie(InstanceCookies.name(request, SessionUtils.COOKIE_NAME), SESSION));
        return request;
    }

    static MockHttpServletRequest withInvite(MockHttpServletRequest request) {
        request.setAttribute(GuestInviteSession.REQUEST_ATTR, new GuestInviteSession(1L, "code", true, false, false,
                true, Set.of(), true, Set.of(), true, Set.of(), true, Set.of()));
        return request;
    }

    static void assertSessionRequired(ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(LocalizedException.class, error -> {
            assertThat(error.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(error.getMessageCode()).isEqualTo("auth.unauthorized");
        });
    }
}
