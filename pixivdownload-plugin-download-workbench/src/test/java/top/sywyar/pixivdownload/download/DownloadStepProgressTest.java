package top.sywyar.pixivdownload.download;

import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.core.download.DownloadStepProgress;

import static org.assertj.core.api.Assertions.assertThat;

class DownloadStepProgressTest {
    @Test
    void countsEachPageOnceAcrossTransferAndProcessing() {
        var status = new DownloadStatus(7L, "", 3);
        status.plan(java.util.Set.of(), 3, false, false);
        status.setImageProgress(ImageDownloadProgress.builder().imageNumber(1).progress(100).build());
        status.updateProcessingImage(1, ImageDownloadProgress.builder().imageNumber(1).phase("verifying").build());
        int downloaded = status.overallPercent();
        assertThat(downloaded).isPositive();
        status.page(1).transfer().finish();
        assertThat(status.overallPercent()).isEqualTo(downloaded);
        status.page(1).store().measure(1, 2);
        int uploaded = status.overallPercent();
        assertThat(uploaded).isGreaterThan(downloaded);
        status.indexing().measure(1, 3);
        assertThat(status.overallPercent()).isGreaterThan(uploaded).isLessThan(99);
        status.updatePageStep(2, DownloadStepProgress.stage("example", "decode"));
        status.updatePageStep(1, DownloadStepProgress.stage("example", "verify"));
        assertThat(status.currentStep().labelKey()).isEqualTo("verify");
        status.updatePageStep(1, null);
        assertThat(status.currentStep().labelKey()).isEqualTo("decode");
        status.updatePageStep(2, null);
        assertThat(status.currentStep().unit()).isEqualTo(DownloadStepProgress.Unit.BYTES);
    }

    @Test
    void animationMeasuresFramesAndEncodingTimeWithoutCompletingTheWork() {
        var status = new DownloadStatus(7L, "", 1);
        status.setUgoiraProgress(UgoiraProgress.builder().phase("extract").extractedFrames(4).totalFrames(10).build());
        assertThat(status.currentStep().completed()).isEqualTo(4);
        assertThat(status.currentStep().total()).isEqualTo(10);
        status.setUgoiraProgress(UgoiraProgress.builder().phase("ffmpeg-waiting").outputIndex(1).outputCount(2)
                .outputFormat("webp").build());
        assertThat(status.currentStep().total()).isZero();
        assertThat(status.currentStep().detail()).isEqualTo("WEBP · 1/2");
        status.setUgoiraProgress(UgoiraProgress.builder().phase("ffmpeg").ffmpegOutTimeMs(220L).ffmpegDurationMs(200L).build());
        assertThat(status.currentStep().unit()).isEqualTo(DownloadStepProgress.Unit.MILLISECONDS);
        assertThat(status.currentStep().completed()).isEqualTo(200);
        assertThat(status.overallPercent()).isLessThan(100);
    }
}
