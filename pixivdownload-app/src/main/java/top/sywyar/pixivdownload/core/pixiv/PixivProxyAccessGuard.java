package top.sywyar.pixivdownload.core.pixiv;

import org.springframework.stereotype.Service;

@Service
public class PixivProxyAccessGuard implements PixivProxyAccessPolicy {
    @Override
    public PixivProxyAccessDecision evaluate(String existingOwnerUuid, boolean adminAuthenticated) {
        return new PixivProxyAccessDecision(PixivProxyAccessOutcome.ALLOWED, null, 0, 0);
    }

    @Override
    public int resolveSearchFillLimitPage(boolean adminAuthenticated) {
        return 0;
    }
}
