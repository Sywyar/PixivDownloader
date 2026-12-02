package top.sywyar.pixivdownload.quota;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.core.quota.VisitorDownloadQuotaReservation;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("VisitorDownloadQuotaServiceAdapter 游客下载配额端口测试")
class VisitorDownloadQuotaServiceAdapterTest {

    @Test
    void legacyPluginCanDownloadWithoutReservingOrArchiving() {
        var adapter = new VisitorDownloadQuotaServiceAdapter();
        assertThat(adapter.isQuotaEnabled()).isFalse();
        assertThat(adapter.getPostDownloadMode()).isEqualTo("never-delete");
        assertThat(adapter.getLimitPage()).isZero();
        var expected = new VisitorDownloadQuotaReservation(true, 0, 0, 0);
        assertThat(adapter.checkAndReserve("visitor", 7)).isEqualTo(expected);
        adapter.recordFolder("visitor", Path.of("downloads", "novel-7"));
        assertThat(adapter.createArchive("visitor")).isNull();
        assertThat(adapter.checkAndReserve("visitor", 7)).isEqualTo(expected);
    }
}
