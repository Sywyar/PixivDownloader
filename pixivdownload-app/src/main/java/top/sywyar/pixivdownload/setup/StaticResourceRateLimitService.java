package top.sywyar.pixivdownload.setup;

import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import top.sywyar.pixivdownload.setup.guest.config.GuestInviteConfig;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** 按邀请码分别累计当前分钟的请求。 */
@Service
@RequiredArgsConstructor
public class StaticResourceRateLimitService {

    static final int MAX_TRACKED_INVITES = 50_000;

    private final GuestInviteConfig guestInviteConfig;

    private final ConcurrentHashMap<String, WindowCounter> counters = new ConcurrentHashMap<>();

    /** 邀请访客按邀请码限流，同一邀请码的浏览器共享计数。 */
    public boolean isAllowedForInvite(String key) {
        int limit = guestInviteConfig.getStaticResourceRequestLimitMinute();
        if (limit <= 0) {
            return true;
        }
        long currentWindow = System.currentTimeMillis() / 60_000L;
        boolean atCapacity = counters.size() >= MAX_TRACKED_INVITES;
        WindowCounter counter = counters.compute(key, (k, existing) -> {
            if (existing == null) {
                if (atCapacity) {
                    return null;
                }
                return new WindowCounter(currentWindow);
            }
            if (existing.window != currentWindow) {
                return new WindowCounter(currentWindow);
            }
            return existing;
        });
        if (counter == null) {
            return false;
        }
        return counter.count.incrementAndGet() <= limit;
    }

    @Scheduled(fixedDelay = 60_000)
    public void cleanupExpiredCounters() {
        long currentWindow = System.currentTimeMillis() / 60_000L;
        counters.entrySet().removeIf(e -> e.getValue().window < currentWindow);
    }

    @RequiredArgsConstructor
    private static class WindowCounter {
        final long window;
        final AtomicInteger count = new AtomicInteger(0);
    }
}
