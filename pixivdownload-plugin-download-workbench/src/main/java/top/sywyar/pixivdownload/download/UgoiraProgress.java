package top.sywyar.pixivdownload.download;

import top.sywyar.pixivdownload.core.download.DownloadStepProgress;

import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Getter;

@Getter
@Builder(toBuilder = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class UgoiraProgress {
    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_COMPLETED = "completed";
    public static final String STATUS_FAILED = "failed";

    public static final String PHASE_ZIP = "zip";
    public static final String PHASE_EXTRACT = "extract";
    public static final String PHASE_FFMPEG = "ffmpeg";
    public static final String PHASE_WAITING_FFMPEG = "ffmpeg-waiting";
    public static final String PHASE_FINALIZING = "finalizing";

    @Schema(allowableValues = {PHASE_ZIP, PHASE_EXTRACT, PHASE_WAITING_FFMPEG, PHASE_FFMPEG, PHASE_FINALIZING})
    private final String phase;
    @Schema(allowableValues = {STATUS_RUNNING, STATUS_COMPLETED, STATUS_FAILED})
    private final String status;
    private final String message;
    private final Integer attempt;
    private final Integer maxAttempts;

    private final Long zipDownloadedBytes;
    private final Long zipTotalBytes;
    private final Integer zipProgress;

    private final Integer extractedFrames;
    private final Integer totalFrames;

    private final Long ffmpegOutTimeMs;
    private final Long ffmpegDurationMs;
    private final Integer ffmpegProgress;
    DownloadStepProgress step() {
        if (STATUS_FAILED.equals(status)) return new DownloadStepProgress("batch-alt", "queue.media.failed", null, DownloadStepProgress.Unit.COUNT, 0, 0, true);
        String key;
        long done = 0, total = 0;
        var unit = DownloadStepProgress.Unit.COUNT;
        switch (phase == null ? "" : phase) {
            case PHASE_ZIP -> {
                key = "queue.ugoira.zip";
                unit = DownloadStepProgress.Unit.BYTES;
                done = zipDownloadedBytes == null ? 0 : zipDownloadedBytes;
                total = zipTotalBytes == null ? 0 : Math.max(0, zipTotalBytes);
            }
            case PHASE_EXTRACT -> {
                key = "queue.ugoira.extracting";
                done = extractedFrames == null ? 0 : extractedFrames;
                total = totalFrames == null ? 0 : totalFrames;
            }
            case PHASE_FFMPEG -> {
                key = "queue.media.converting";
                unit = DownloadStepProgress.Unit.MILLISECONDS;
                total = ffmpegDurationMs == null ? 0 : ffmpegDurationMs;
                done = ffmpegOutTimeMs == null ? 0 : Math.max(0, ffmpegOutTimeMs);
            }
            case PHASE_WAITING_FFMPEG -> key = "queue.media.waiting";
            case PHASE_FINALIZING -> key = "queue.step.publish.animation";
            default -> key = "queue.media.label";
        }
        String detail = outputFormat == null ? null : outputFormat.toUpperCase(java.util.Locale.ROOT);
        if (outputIndex != null && outputCount != null)
            detail = (detail == null ? "" : detail + " · ") + outputIndex + "/" + outputCount;
        return new DownloadStepProgress("batch-alt", key, detail, unit, total > 0 ? Math.min(done, total) : done, total);
    }

    double overallFraction() {
        int count = Math.max(1, outputCount == null ? 1 : outputCount);
        int index = Math.max(0, (outputIndex == null ? 1 : outputIndex) - 1);
        double done = switch (phase == null ? "" : phase) {
            case PHASE_EXTRACT -> 1 + (totalFrames == null || totalFrames == 0 || extractedFrames == null
                    ? 0 : (double) extractedFrames / totalFrames);
            case PHASE_WAITING_FFMPEG, PHASE_FFMPEG -> 2 + 2 * index + (ffmpegProgress == null ? 0 : ffmpegProgress / 100.0);
            case PHASE_FINALIZING -> 3 + 2 * index;
            default -> zipProgress == null ? 0 : zipProgress / 100.0;
        };
        return done / (3 + count * 2);
    }

    private final String outputFormat;
    private final Integer outputIndex;
    private final Integer outputCount;
}
