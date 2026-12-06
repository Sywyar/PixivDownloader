package top.sywyar.pixivdownload.quota;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import top.sywyar.pixivdownload.i18n.AppMessages;
import top.sywyar.pixivdownload.setup.guest.config.GuestInviteConfig;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** 按邀请码分别累计当前分钟的请求。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RateLimitService {

    private final GuestInviteConfig guestInviteConfig;
    private final AppMessages messages;

    /** 限流键（{@code invite:<code>}）→ 当前分钟窗口计数器 */
    private final ConcurrentHashMap<String, WindowCounter> counters = new ConcurrentHashMap<>();

    /**
     * 邀请访客：按邀请码限流（同一邀请码跨浏览器共享额度），上限取
     * {@code guest-invite.request-limit-minute}。
     */
    public boolean isAllowedForInvite(String key) {
        int limit = guestInviteConfig.getRequestLimitMinute();
        if (limit <= 0) {
            return true;
        }
        long currentWindow = System.currentTimeMillis() / 60_000L;
        WindowCounter counter = counters.compute(key, (k, existing) -> {
            if (existing == null || existing.window != currentWindow) {
                return new WindowCounter(currentWindow);
            }
            return existing;
        });
        return counter.count.incrementAndGet() <= limit;
    }

    /** 每分钟清理已过期的分钟窗口计数器，防止内存泄漏。 */
    @Scheduled(fixedDelay = 60_000)
    public void cleanupExpiredCounters() {
        long currentWindow = System.currentTimeMillis() / 60_000L;
        int removed = 0;
        for (var entry : counters.entrySet()) {
            if (entry.getValue().window < currentWindow && counters.remove(entry.getKey(), entry.getValue())) {
                removed++;
            }
        }
        if (removed > 0) {
            log.debug(message("quota.log.rate-limit.cleanup-expired", removed));
        }
    }

    private String message(String code, Object... args) {
        return messages.getForLog(code, args);
    }

    @RequiredArgsConstructor
    private static class WindowCounter {
        final long window;
        final AtomicInteger count = new AtomicInteger(0);
    }
}
