package top.sywyar.pixivdownload.quota;

import org.springframework.stereotype.Component;
import top.sywyar.pixivdownload.core.quota.VisitorDownloadQuotaReservation;
import top.sywyar.pixivdownload.core.quota.VisitorDownloadQuotaService;

import java.nio.file.Path;
import top.sywyar.pixivdownload.config.MultiModeSettings;

/**
 * 为旧版插件保留无配额、无自动归档的端口。
 */
@Component
public class VisitorDownloadQuotaServiceAdapter implements VisitorDownloadQuotaService, MultiModeSettings {

    private static final VisitorDownloadQuotaReservation UNLIMITED = new VisitorDownloadQuotaReservation(true, 0, 0, 0);

    @Override public int getLimitPage() { return 0; }
    @Override public String getPostDownloadMode() { return "never-delete"; }
    @Override public boolean isQuotaEnabled() { return false; }
    @Override public int getArchiveExpireMinutes() { return 0; }
    @Override public int getMaxProxyRequests() { return 0; }
    @Override public int getResetPeriodHours() { return 0; }

    @Override
    public VisitorDownloadQuotaReservation checkAndReserve(String ownerUuid, int mediaCount) {
        return UNLIMITED;
    }

    @Override
    public String createArchive(String ownerUuid) {
        return null;
    }

    @Override
    public void recordFolder(String ownerUuid, Path folder) {
        // 已移除游客归档，不持有作品目录。
    }
}
