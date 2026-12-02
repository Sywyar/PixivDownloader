package top.sywyar.pixivdownload.setup;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentity;
import top.sywyar.pixivdownload.setup.guest.GuestInviteSession;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("宿主请求 owner 解析器")
class HostRequestOwnerIdentityResolverTest {

    @Test
    @DisplayName("管理员会话解析为全 owner 作用域")
    void resolvesAdminScope() {
        SetupService setupService = mock(SetupService.class);
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(setupService.isAdminLoggedIn(request)).thenReturn(true);

        RequestOwnerIdentity identity = new HostRequestOwnerIdentityResolver(setupService).resolve(request);

        assertThat(identity).isEqualTo(RequestOwnerIdentity.adminScope());
    }

    @Test
    @DisplayName("遗留 UUID 不能授予请求所有权")
    void resolvesVisitorOwnerScope() {
        SetupService setupService = mock(SetupService.class);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-User-UUID", "11111111-2222-4333-8444-555555555555");

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> new HostRequestOwnerIdentityResolver(setupService).resolve(request))
                .isInstanceOf(top.sywyar.pixivdownload.i18n.LocalizedException.class);
    }

    @Test
    @DisplayName("遗留 UUID 不参与已有 owner 查询")
    void resolvesExistingOwnerUuid() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-User-UUID", "11111111-2222-4333-8444-555555555555");

        assertThat(new HostRequestOwnerIdentityResolver(mock(SetupService.class))
                .resolveExistingOwnerUuid(request))
                .isEmpty();
    }

    @Test
    void separatesInviteOwnersByVerifiedInviteId() {
        var resolver = new HostRequestOwnerIdentityResolver(mock(SetupService.class));
        var request = new MockHttpServletRequest();
        request.addHeader("X-User-UUID", "11111111-2222-4333-8444-555555555555");
        java.util.function.LongFunction<RequestOwnerIdentity> owner = id -> {
            request.setAttribute(GuestInviteSession.REQUEST_ATTR, new GuestInviteSession(id, "fixture",
                    true, false, false, true, Set.of(), true, Set.of(), true, Set.of(), true, Set.of()));
            return resolver.resolve(request);
        };
        var first = owner.apply(1);
        assertThat(first.admin()).isFalse();
        assertThat(first.ownerUuid()).isNotEqualTo(request.getHeader("X-User-UUID"));
        assertThat(owner.apply(1)).isEqualTo(first);
        assertThat(owner.apply(2)).isNotEqualTo(first);
    }

    @Test
    @DisplayName("邀请访客按宿主验证后的邀请行标识限流")
    void resolvesInvitedGuestRateLimitSubject() {
        SetupService setupService = mock(SetupService.class);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(GuestInviteSession.REQUEST_ATTR, new GuestInviteSession(
                42L, "secret-code", true, false, false,
                true, Set.of(), true, Set.of(), true, Set.of(), true, Set.of()));

        String subject = new HostRequestOwnerIdentityResolver(setupService)
                .resolveInvitedGuestRateLimitSubject(request)
                .orElseThrow();

        assertThat(subject).isEqualTo("invite:42").doesNotContain("secret-code");
    }

    @Test
    @DisplayName("非邀请请求与错误属性类型不产生邀请限流 subject")
    void rejectsUntrustedInvitedGuestRateLimitSubject() {
        HostRequestOwnerIdentityResolver resolver =
                new HostRequestOwnerIdentityResolver(mock(SetupService.class));
        MockHttpServletRequest missing = new MockHttpServletRequest();
        MockHttpServletRequest wrongType = new MockHttpServletRequest();
        wrongType.setAttribute(GuestInviteSession.REQUEST_ATTR, "invite:42");

        assertThat(resolver.resolveInvitedGuestRateLimitSubject(missing)).isEmpty();
        assertThat(resolver.resolveInvitedGuestRateLimitSubject(wrongType)).isEmpty();
    }

    @Test
    @DisplayName("纯管理员请求不产生邀请限流 subject")
    void exemptsAuthenticatedAdminFromInvitedGuestRateLimitSubject() {
        SetupService setupService = mock(SetupService.class);
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(setupService.isAdminLoggedIn(request)).thenReturn(true);

        assertThat(new HostRequestOwnerIdentityResolver(setupService)
                .resolveInvitedGuestRateLimitSubject(request))
                .isEmpty();
    }

    @Test
    @DisplayName("已有 owner 查询缺失时返回空且不生成指纹身份")
    void doesNotGenerateMissingExistingOwnerUuid() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("User-Agent", "JUnit");

        assertThat(new HostRequestOwnerIdentityResolver(mock(SetupService.class))
                .resolveExistingOwnerUuid(request))
                .isEmpty();
    }

    @Test
    @DisplayName("管理员认证查询精确委托宿主登录会话判定")
    void resolvesAuthenticatedAdminSession() {
        SetupService setupService = mock(SetupService.class);
        MockHttpServletRequest authenticated = new MockHttpServletRequest();
        MockHttpServletRequest unauthenticated = new MockHttpServletRequest();
        when(setupService.isAdminLoggedIn(authenticated)).thenReturn(true);

        HostRequestOwnerIdentityResolver resolver = new HostRequestOwnerIdentityResolver(setupService);

        assertThat(resolver.isAdminAuthenticated(authenticated)).isTrue();
        assertThat(resolver.isAdminAuthenticated(unauthenticated)).isFalse();
    }

    @Test
    @DisplayName("缺失 HTTP 请求时拒绝解析")
    void rejectsMissingRequest() {
        HostRequestOwnerIdentityResolver resolver =
                new HostRequestOwnerIdentityResolver(mock(SetupService.class));

        assertThatNullPointerException().isThrownBy(() -> resolver.resolve(null));
        assertThatNullPointerException().isThrownBy(() -> resolver.resolveExistingOwnerUuid(null));
        assertThatNullPointerException().isThrownBy(() -> resolver.resolveInvitedGuestRateLimitSubject(null));
        assertThatNullPointerException().isThrownBy(() -> resolver.isAdminAuthenticated(null));
    }
}
