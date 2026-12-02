package top.sywyar.pixivdownload.core.pixiv;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class PixivProxyAccessGuardTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void proxyRequiresNoLegacyIdentityOrQuota(boolean admin) {
        var policy = new PixivProxyAccessGuard();
        assertThat(policy.evaluate(null, admin).outcome()).isEqualTo(PixivProxyAccessOutcome.ALLOWED);
        assertThat(policy.resolveSearchFillLimitPage(admin)).isZero();
    }
}
