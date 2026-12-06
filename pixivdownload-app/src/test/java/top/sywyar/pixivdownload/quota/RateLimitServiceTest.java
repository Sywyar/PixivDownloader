package top.sywyar.pixivdownload.quota;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;
import top.sywyar.pixivdownload.setup.guest.config.GuestInviteConfig;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

@DisplayName("RateLimitService 单元测试")
class RateLimitServiceTest {

    private GuestInviteConfig guestInviteConfig;
    private RateLimitService rateLimitService;

    @BeforeEach
    void setUp() {
        guestInviteConfig = new GuestInviteConfig();
        rateLimitService = new RateLimitService(guestInviteConfig, TestI18nBeans.appMessages());
    }

    @Test
    @DisplayName("清理旧窗口时不能删除并发请求刚建立的新窗口计数")
    @SuppressWarnings("unchecked")
    void cleanupKeepsReplacementWindow() {
        guestInviteConfig.setRequestLimitMinute(1);
        String key = "invite:cleanup";
        BooleanSupplier request = () -> rateLimitService.isAllowedForInvite(key);
        assertThat(request.getAsBoolean()).isTrue();
        var counters = spy((ConcurrentHashMap<String, Object>) ReflectionTestUtils.getField(rateLimitService, "counters"));
        ReflectionTestUtils.setField(rateLimitService, "counters", counters);
        ReflectionTestUtils.setField(counters.get(key), "window", -1L);
        var entries = spy(counters.entrySet());
        var iterator = entries.iterator();
        var replacementObserved = new AtomicBoolean();
        var interleaved = new Iterator<Map.Entry<String, Object>>() {
            @Override public boolean hasNext() { return iterator.hasNext(); }

            @Override public Map.Entry<String, Object> next() {
                var expired = iterator.next();
                // 固定在观察旧条目与删除之间到达的新请求，避免依赖线程调度和等待跨分钟。
                if (replacementObserved.compareAndSet(false, true)) {
                    assertThat(request.getAsBoolean()).isTrue();
                }
                return expired;
            }

            @Override public void remove() { iterator.remove(); }
        };
        doReturn(interleaved).when(entries).iterator();
        doReturn(entries).when(counters).entrySet();

        rateLimitService.cleanupExpiredCounters();

        assertThat(replacementObserved).isTrue();
        assertThat(request.getAsBoolean()).isFalse();
    }

    @Nested
    @DisplayName("速率限制启用时")
    class WhenLimitEnabled {

        @BeforeEach
        void setLimit() {
            guestInviteConfig.setRequestLimitMinute(3);
        }

        @Test
        @DisplayName("在同一分钟内请求次数超过限制后应返回 429")
        void shouldDenyRequestsAfterLimitExceeded() {
            String invite = "test-invite-001";

            // 前 3 次请求应放行
            assertThat(rateLimitService.isAllowedForInvite(invite)).isTrue();
            assertThat(rateLimitService.isAllowedForInvite(invite)).isTrue();
            assertThat(rateLimitService.isAllowedForInvite(invite)).isTrue();

            // 第 4 次及之后超出限制，应被拒绝（对应 429）
            assertThat(rateLimitService.isAllowedForInvite(invite)).isFalse();
            assertThat(rateLimitService.isAllowedForInvite(invite)).isFalse();
        }

        @Test
        @DisplayName("不同 邀请码 的计数互相独立")
        void shouldTrackCountersPerInvite() {
            String invite1 = "test-invite-001";
            String invite2 = "test-invite-002";

            // invite1 用完 3 次额度
            rateLimitService.isAllowedForInvite(invite1);
            rateLimitService.isAllowedForInvite(invite1);
            rateLimitService.isAllowedForInvite(invite1);
            assertThat(rateLimitService.isAllowedForInvite(invite1)).isFalse();

            // invite2 不受 invite1 影响，仍可正常请求
            assertThat(rateLimitService.isAllowedForInvite(invite2)).isTrue();
        }

        @Test
        @DisplayName("恰好到达限制时最后一次请求应被允许")
        void shouldAllowRequestExactlyAtLimit() {
            String invite = "test-invite-003";

            for (int i = 0; i < 2; i++) {
                rateLimitService.isAllowedForInvite(invite);
            }
            // 第 3 次恰好到达上限，应放行
            assertThat(rateLimitService.isAllowedForInvite(invite)).isTrue();
            // 第 4 次超出上限，应拒绝
            assertThat(rateLimitService.isAllowedForInvite(invite)).isFalse();
        }
    }


    @Nested
    @DisplayName("速率限制禁用时")
    class WhenLimitDisabled {

        @Test
        @DisplayName("requestLimitMinute 为 0 时所有请求均放行")
        void shouldAllowAllRequestsWhenLimitIsZero() {
            guestInviteConfig.setRequestLimitMinute(0);
            String invite = "test-invite-004";

            for (int i = 0; i < 1000; i++) {
                assertThat(rateLimitService.isAllowedForInvite(invite)).isTrue();
            }
        }

        @Test
        @DisplayName("requestLimitMinute 为负数时所有请求均放行")
        void shouldAllowAllRequestsWhenLimitIsNegative() {
            guestInviteConfig.setRequestLimitMinute(-1);
            String invite = "test-invite-005";

            for (int i = 0; i < 10; i++) {
                assertThat(rateLimitService.isAllowedForInvite(invite)).isTrue();
            }
        }
    }
}
