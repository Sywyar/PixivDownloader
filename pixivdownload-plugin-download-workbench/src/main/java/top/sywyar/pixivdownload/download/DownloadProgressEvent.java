package top.sywyar.pixivdownload.download;

import lombok.Getter;
import org.springframework.context.ApplicationEvent;

@Getter
public class DownloadProgressEvent extends ApplicationEvent {
    private final Long artworkId;
    private final DownloadStatus downloadStatus;
    /** 下载任务的作用域标识。管理员任务可为空。 */
    private final String userUuid;

    public DownloadProgressEvent(Object source, Long artworkId) {
        this(source, artworkId, null, null);
    }

    public DownloadProgressEvent(Object source, Long artworkId, DownloadStatus downloadStatus) {
        this(source, artworkId, downloadStatus, null);
    }

    public DownloadProgressEvent(Object source, Long artworkId, DownloadStatus downloadStatus, String userUuid) {
        super(source);
        this.artworkId = artworkId;
        this.downloadStatus = downloadStatus;
        this.userUuid = userUuid;
    }

}