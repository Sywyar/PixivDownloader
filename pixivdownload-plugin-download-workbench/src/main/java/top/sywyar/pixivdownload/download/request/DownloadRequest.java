package top.sywyar.pixivdownload.download.request;

import com.fasterxml.jackson.annotation.JsonGetter;
import com.fasterxml.jackson.annotation.JsonSetter;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import tools.jackson.databind.JsonNode;
import top.sywyar.pixivdownload.download.media.MediaOutputSettings;
import top.sywyar.pixivdownload.core.work.model.WorkTag;

import java.util.List;

@Data
public class DownloadRequest {
    @NotNull(message = "{validation.download.artwork-id.required}")
    private Long artworkId;

    @NotNull(message = "{validation.download.title.required}")
    private String title;

    @NotEmpty(message = "{validation.download.image-urls.required}")
    private List<String> imageUrls;

    private String referer = "https://www.pixiv.net/";

    @jakarta.validation.Valid
    private Other other = new Other();

    private String cookie;

    @Data
    public static class Other {
        private boolean verifyAfterUpload = true;
        @com.fasterxml.jackson.annotation.JsonIgnore
        private String scheduleRunIdentity;

        /** Original zero-based page indices selected by a server-resolved submission. */
        @com.fasterxml.jackson.annotation.JsonIgnore
        private java.util.Set<Integer> selectedPages = java.util.Set.of();
        @com.fasterxml.jackson.annotation.JsonIgnore
        private boolean resolvedPageList;
        @com.fasterxml.jackson.annotation.JsonIgnore
        private String sourceUploadDate;

        private String imageFormats;
        private String ugoiraFormats;
        private int mediaQuality = MediaOutputSettings.DEFAULT_QUALITY;
        private boolean mediaWebpLossless;
        private int mediaMaximumEdge;

        @JsonSetter("mediaQuality")
        public void readMediaQuality(JsonNode value) {
            mediaQuality = MediaOutputSettings.readInteger(value, MediaOutputSettings.DEFAULT_QUALITY);
        }

        @JsonSetter("mediaMaximumEdge")
        public void readMediaMaximumEdge(JsonNode value) {
            mediaMaximumEdge = MediaOutputSettings.readInteger(value, 0);
        }

        @JsonSetter("mediaWebpLossless")
        public void readMediaWebpLossless(JsonNode value) {
            mediaWebpLossless = MediaOutputSettings.readBoolean(value);
        }

        public MediaOutputSettings resolveMediaOutputSettings() {
            var settings = new MediaOutputSettings();
            if (!mediaOutputEnabled) return settings;
            if (imageFormats != null) settings.setImageFormats(imageFormats);
            if (ugoiraFormats != null) settings.setUgoiraFormats(ugoiraFormats);
            settings.setQuality(mediaQuality);
            settings.setWebpLossless(mediaWebpLossless);
            settings.setMaximumEdge(mediaMaximumEdge);
            return settings;
        }

        @com.fasterxml.jackson.annotation.JsonIgnore
        private boolean mediaOutputEnabled = true;
        private boolean isUserDownload;
        @jakarta.validation.constraints.Size(max = 512)
        private String username;
        @jakarta.validation.constraints.Pattern(regexp = "single-import|user|series|search|quick")
        private String acquisitionMode;

        /** 优先采用明确的来源；旧 User 标记仍属于已知来源，不从系列元数据推断。 */
        public String directoryMode() {
            String mode = acquisitionMode == null || acquisitionMode.isBlank()
                    ? (isUserDownload() ? "user" : null) : acquisitionMode;
            var parsed = top.sywyar.pixivdownload.plugin.api.download.type.DownloadAcquisitionMode.fromCode(mode);
            return parsed == null ? null : parsed.code();
        }

        private Long authorId;
        private String authorName;
        private int xRestrict;
        private boolean isAi;
        private boolean isUgoira;
        private String ugoiraZipUrl;
        private List<Integer> ugoiraDelays;
        private int delayMs = 0;
        private boolean bookmark;
        private Long collectionId;
        private String description;
        private List<WorkTag> tags;
        private String fileNameTemplate;
        private String pathOverflowAction;
        private List<String> fileNames;
        /** Filename template timestamp, in epoch milliseconds. */
        private Long fileNameTimestamp;
        private Long seriesId;
        private Long seriesOrder;
        private String seriesTitle;
        /** 系列简介（{@code /ajax/series/{id}} → {@code body.illustSeries[0].caption}）。下载时一并落库，best-effort。 */
        private String seriesDescription;
        /** 系列封面 URL（pximg），下载时若本地尚无封面则尝试 SSRF-safe 拉取后落盘。 */
        private String seriesCoverUrl;
        /** Pixiv illustType: 0=illust, 1=manga, 2=ugoira。用于决定是否值得异步回填系列信息。 */
        private Integer illustType;
        /**
         * 前端转发的、轻剪枝后的 Pixiv 作品原始 body（{@code /ajax/illust/{id}}）JSON 串。
         * 由油猴脚本在下载前顺手附带（脚本本就已抓到完整 body，零额外请求），下载成功且作品行已落库后，
         * 后端旁路归一化为 meta 数据库快照 + {@code upload_time}/{@code is_original} 列投影；best-effort，
         * 解析 / 落盘失败不影响下载结果。仅前端交互下载链路填充；计划任务走后端自抓 body，不读此字段。
         */
        private String rawMetaJson;

        @JsonGetter("xRestrict")
        public int getXRestrict() {
            return xRestrict;
        }

        @JsonSetter("xRestrict")
        public void setXRestrict(int xRestrict) {
            this.xRestrict = xRestrict;
        }

        @JsonGetter("isAi")
        public boolean isAi() {
            return isAi;
        }

        @JsonSetter("isAi")
        public void setAi(boolean isAi) {
            this.isAi = isAi;
        }

        @JsonGetter("isUgoira")
        public boolean isUgoira() {
            return isUgoira;
        }

        @JsonSetter("isUgoira")
        public void setUgoira(boolean isUgoira) {
            this.isUgoira = isUgoira;
        }

        @JsonGetter("isUserDownload")
        public boolean isUserDownload() {
            return isUserDownload;
        }

        @JsonSetter("isUserDownload")
        public void setUserDownload(boolean isUserDownload) {
            this.isUserDownload = isUserDownload;
        }
    }
}
