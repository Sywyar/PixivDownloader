package top.sywyar.pixivdownload.setup;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import top.sywyar.pixivdownload.setup.guest.config.GuestInviteConfig;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("StaticResourceRateLimitService 单元测试")
class StaticResourceRateLimitServiceTest {

    private GuestInviteConfig guestInviteConfig;
    private StaticResourceRateLimitService service;

    @BeforeEach
    void setUp() {
        guestInviteConfig = new GuestInviteConfig();
        service = new StaticResourceRateLimitService(guestInviteConfig);
    }

    @Nested
    @DisplayName("限流启用时")
    class WhenLimitEnabled {

        @BeforeEach
        void setLimit() {
            guestInviteConfig.setStaticResourceRequestLimitMinute(3);
        }

        @Test
        @DisplayName("同一 邀请码 超出每分钟限制后应拒绝")
        void shouldDenyRequestsAfterLimitExceeded() {
            String invite = "invite:a";

            assertThat(service.isAllowedForInvite(invite)).isTrue();
            assertThat(service.isAllowedForInvite(invite)).isTrue();
            assertThat(service.isAllowedForInvite(invite)).isTrue();
            assertThat(service.isAllowedForInvite(invite)).isFalse();
        }

        @Test
        @DisplayName("不同 邀请码 的计数应互相独立")
        void shouldTrackCountersPerInvite() {
            String invite1 = "invite:a";
            String invite2 = "invite:b";

            service.isAllowedForInvite(invite1);
            service.isAllowedForInvite(invite1);
            service.isAllowedForInvite(invite1);

            assertThat(service.isAllowedForInvite(invite1)).isFalse();
            assertThat(service.isAllowedForInvite(invite2)).isTrue();
        }
    }

    @Nested
    @DisplayName("限流禁用时")
    class WhenLimitDisabled {

        @Test
        @DisplayName("配置为 0 时应全部放行")
        void shouldAllowAllRequestsWhenLimitIsZero() {
            guestInviteConfig.setStaticResourceRequestLimitMinute(0);

            for (int i = 0; i < 1000; i++) {
                assertThat(service.isAllowedForInvite("invite:a")).isTrue();
            }
        }

        @Test
        @DisplayName("配置为负数时应全部放行")
        void shouldAllowAllRequestsWhenLimitIsNegative() {
            guestInviteConfig.setStaticResourceRequestLimitMinute(-1);

            for (int i = 0; i < 10; i++) {
                assertThat(service.isAllowedForInvite("invite:a")).isTrue();
            }
        }
    }


    @Nested
    @DisplayName("跟踪 邀请码 数量上限")
    class WhenTrackedInvitesAtCapacity {

        @Test
        @DisplayName("达到上限后新 邀请码 应被拒绝，已记录 邀请码 仍正常计数")
        void shouldDenyNewInvitesAtCapacityButKeepExistingTracked() {
            guestInviteConfig.setStaticResourceRequestLimitMinute(1000);

            for (int i = 0; i < StaticResourceRateLimitService.MAX_TRACKED_INVITES; i++) {
                assertThat(service.isAllowedForInvite("invite:" + i)).isTrue();
            }

            assertThat(service.isAllowedForInvite("invite:new")).isFalse();
            assertThat(service.isAllowedForInvite("invite:0")).isTrue();

            Logger logger = (Logger) LoggerFactory.getLogger(StaticResourceRateLimitService.class);
            ListAppender<ILoggingEvent> captured = new ListAppender<>();
            captured.start();
            logger.addAppender(captured);
            try {
                String inviteCode = "fixture-invite-credential";
                assertThat(service.isAllowedForInvite("invite:" + inviteCode)).isFalse();
                assertThat(captured.list).allSatisfy(event ->
                        assertThat(event.getFormattedMessage()).doesNotContain(inviteCode));
            } finally {
                logger.detachAppender(captured);
                captured.stop();
            }
        }
    }
}
