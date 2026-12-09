package top.sywyar.pixivdownload.download;

import top.sywyar.pixivdownload.core.download.DownloadStepProgress;

import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Getter;

@Getter
@Builder(toBuilder = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ImageDownloadProgress {
    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_COMPLETED = "completed";
    public static final String STATUS_FAILED = "failed";

    @Schema(allowableValues = {STATUS_RUNNING, STATUS_COMPLETED, STATUS_FAILED})
    private final String status;
    @Schema(examples = {"processing", "verifying", "ffmpeg-waiting", "ffmpeg", "thumbnail", "finalizing"})
    private final String phase;
    @com.fasterxml.jackson.annotation.JsonIgnore
    private final DownloadStepProgress processingStep;
    private final String outputFormat;

    DownloadStepProgress step() {
        if (processingStep != null) return processingStep;
        if (STATUS_FAILED.equals(status)) return new DownloadStepProgress("batch-alt", "queue.media.failed", null, DownloadStepProgress.Unit.COUNT, 0, 0, true);
        String page = imageNumber != null && totalImages != null ? imageNumber + "/" + totalImages : null;
        return new DownloadStepProgress("batch-alt", "queue.image-download.label", page, DownloadStepProgress.Unit.BYTES,
                downloadedBytes == null ? 0 : downloadedBytes, totalBytes == null || totalBytes < 0 || downloadedBytes != null && downloadedBytes > totalBytes ? 0 : totalBytes);
    }

    double pageUnits() {
        if (phase == null) return progress == null ? 0 : progress / 100.0;
        int count = outputCount == null ? 0 : outputCount;
        int index = outputIndex == null ? 0 : outputIndex;
        int done = switch (phase) {
            case "finalizing" -> 2 + count * 2;
            case "thumbnail" -> 1 + count * 2;
            default -> index == 0 ? 0 : 1 + (index - 1) * 2 + ("verifying".equals(phase) ? 1 : 0);
        };
        return 1 + (double) done / (3 + count * 2);
    }

    private final Integer outputIndex;
    private final Integer outputCount;
    private final Integer imageNumber;
    private final Integer totalImages;
    private final Long downloadedBytes;
    private final Long totalBytes;
    private final Integer progress;
    /** 同一作品仍在处理的图片；只包含一层快照，不重复携带传输字节。 */
    private final java.util.List<ImageDownloadProgress> processing;
}
