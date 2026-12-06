package top.sywyar.pixivdownload.setup;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpStatus;
import top.sywyar.pixivdownload.i18n.LocalizedException;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentity;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentityResolver;
import top.sywyar.pixivdownload.setup.guest.GuestInviteSession;

import java.util.Objects;
import java.util.Optional;

/** 根据已认证的程序、邀请或管理员会话解析请求所属范围。 */
@Component
@RequiredArgsConstructor
public class HostRequestOwnerIdentityResolver implements RequestOwnerIdentityResolver {

    private final SetupService setupService;

    @Override
    public RequestOwnerIdentity resolve(HttpServletRequest request) {
        Objects.requireNonNull(request, "request");
        var program = ProgramAccess.identity(request);
        if (program.isPresent()) return RequestOwnerIdentity.owner(program.get().id().toString());
        if (request.getAttribute(GuestInviteSession.REQUEST_ATTR) instanceof GuestInviteSession guest) {
            // 同一邀请的作品所有权独立于可伪造的旧游客 Cookie。
            return RequestOwnerIdentity.owner(UUID.nameUUIDFromBytes(
                    ("invite:" + guest.id()).getBytes(StandardCharsets.UTF_8)).toString());
        }
        if (!GuestInviteSession.isGuestRequest(request) && setupService.isAdminLoggedIn(request)) {
            return RequestOwnerIdentity.adminScope();
        }
        throw new LocalizedException(HttpStatus.FORBIDDEN, "auth.unauthorized", "Authenticated owner required");
    }

    @Override
    public Optional<String> resolveExistingOwnerUuid(HttpServletRequest request) {
        Objects.requireNonNull(request, "request");
        return ProgramAccess.identity(request).map(identity -> identity.id().toString());
    }

    @Override
    public Optional<String> resolveInvitedGuestRateLimitSubject(HttpServletRequest request) {
        Objects.requireNonNull(request, "request");
        if (setupService.isAdminLoggedIn(request)) {
            return Optional.empty();
        }
        Object attribute = request.getAttribute(GuestInviteSession.REQUEST_ATTR);
        return attribute instanceof GuestInviteSession session
                ? Optional.of("invite:" + session.id())
                : Optional.empty();
    }

    @Override
    public boolean isAdminAuthenticated(HttpServletRequest request) {
        Objects.requireNonNull(request, "request");
        return setupService.isAdminLoggedIn(request);
    }
}
