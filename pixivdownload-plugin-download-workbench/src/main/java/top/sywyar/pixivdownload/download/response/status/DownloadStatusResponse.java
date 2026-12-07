package top.sywyar.pixivdownload.download.response.status;

import io.swagger.v3.oas.annotations.media.Schema;
import top.sywyar.pixivdownload.core.download.DownloadStepProgress;
import top.sywyar.pixivdownload.core.asset.storage.WorkUploadProgress;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable;

import lombok.Builder;
import lombok.Getter;
import top.sywyar.pixivdownload.core.work.WorkActionResult;
import top.sywyar.pixivdownload.download.ImageDownloadProgress;
import top.sywyar.pixivdownload.download.UgoiraProgress;

@Getter
@Builder
public class DownloadStatusResponse {
    private boolean success;
    private String message;
    private Long artworkId;
    @HttpApiNullable private String title;
    private int totalImages;
    private int downloadedCount;
    private int currentImageIndex;
    private boolean completed;
    private boolean failed;
    @HttpApiNullable private String errorCode;
    private boolean cancelled;
    private double progressPercentage;
    @Schema(minimum = "0", maximum = "100")
    private int overallPercent;
    @HttpApiNullable private DownloadStepProgress.Display stepProgress;
    @HttpApiNullable private String downloadPath;
    @HttpApiNullable private WorkActionResult bookmarkResult;
    @HttpApiNullable private WorkActionResult collectionResult;
    @HttpApiNullable private UgoiraProgress ugoiraProgress;
    @HttpApiNullable private ImageDownloadProgress imageProgress;
    @HttpApiNullable private WorkUploadProgress uploadProgress;
}
