package top.sywyar.pixivdownload.download.controller;

import top.sywyar.pixivdownload.i18n.NamespaceMessageResolver;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.extensions.Extension;
import io.swagger.v3.oas.annotations.extensions.ExtensionProperty;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.sywyar.pixivdownload.download.ArtworkDownloadExecutor;
import top.sywyar.pixivdownload.download.DownloadStatus;
import top.sywyar.pixivdownload.download.response.status.ActiveDownloadResponse;
import top.sywyar.pixivdownload.download.response.status.DownloadResponse;
import top.sywyar.pixivdownload.download.response.status.DownloadStatusResponse;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiGroup;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentity;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentityResolver;

import java.util.List;

@HttpApiGroup("download-workbench-workbench")
@RestController
@RequestMapping("/api")
@Slf4j
@RequiredArgsConstructor
public class DownloadStatusController {

    private final ArtworkDownloadExecutor artworkDownloadExecutor;
    private final RequestOwnerIdentityResolver requestOwnerIdentityResolver;
    private final MessageResolver messages;
    private final NamespaceMessageResolver stepLabels;


    //获取作品下载状态
    @Operation(extensions = @Extension(properties = @ExtensionProperty(name = "x-program-alternative", value = "GET /api/download/tasks/{taskId}")))
    @io.swagger.v3.oas.annotations.Parameter(name = "scheduleRunIdentity", in = io.swagger.v3.oas.annotations.enums.ParameterIn.QUERY,
            schema = @io.swagger.v3.oas.annotations.media.Schema(type = "string", pattern = "[1-9][0-9]{0,18}"))
    @GetMapping("/download/status/{artworkId}")
    public ResponseEntity<DownloadStatusResponse> getDownloadStatus(@PathVariable Long artworkId,
                                                                    HttpServletRequest httpRequest) {
        RequestOwnerIdentity identity = requestOwnerIdentityResolver.resolve(httpRequest);
        String runIdentity = httpRequest.getParameter("scheduleRunIdentity");
        DownloadStatus status;
        if (runIdentity != null) status = identity.admin() ? artworkDownloadExecutor.getScheduleStatus(artworkId, runIdentity) : null;
        else status = identity.admin() ? artworkDownloadExecutor.getDownloadStatus(artworkId)
                : artworkDownloadExecutor.getDownloadStatus(artworkId, identity.ownerUuid(), false);
        if (status == null) {
            return ResponseEntity.ok(DownloadStatusResponse.builder()
                    .success(false)
                    .message(messages.get("download.status.not-found"))
                    .artworkId(artworkId)
                    .build());
        }

        log.info("artworkId: {},totalImages: {},downloadedCount: {}", artworkId, status.getTotalImages(), status.getDownloadedCount());
        return ResponseEntity.ok(DownloadStatusResponse.builder()
                .success(true)
                .message(messages.get(status.getStatusMessageCode(), status.getStatusMessageArgs(messages,
                        org.springframework.context.i18n.LocaleContextHolder.getLocale())))
                .artworkId(artworkId)
                .title(status.getTitle())
                .totalImages(status.getTotalImages())
                .downloadedCount(status.getDownloadedCount())
                .currentImageIndex(status.getCurrentImageIndex())
                .completed(status.isCompleted())
                .failed(status.isFailed())
                .errorCode(status.getErrorCode())
                .cancelled(status.isCancelled())
                .progressPercentage(status.getProgressPercentage())
                .downloadPath(status.getDownloadPath())
                .bookmarkResult(status.getBookmarkResult())
                .collectionResult(status.getCollectionResult())
                .ugoiraProgress(status.getUgoiraProgress())
                .overallPercent(status.overallPercent())
                .stepProgress(status.currentStep().display(stepLabels, org.springframework.context.i18n.LocaleContextHolder.getLocale()))
                .uploadProgress(status.getUploadProgress())
                .imageProgress(status.getImageProgress())
                .build());
    }

    @Operation(extensions = @Extension(properties = @ExtensionProperty(name = "x-program-alternative", value = "GET /api/download/tasks")))
    @GetMapping("download/status/active")
    public ResponseEntity<ActiveDownloadResponse> getActiveDownload(HttpServletRequest httpRequest) {
        RequestOwnerIdentity identity = requestOwnerIdentityResolver.resolve(httpRequest);
        List<Long> active = identity.admin()
                ? artworkDownloadExecutor.getDownloadStatus()
                : artworkDownloadExecutor.getDownloadStatus(identity.ownerUuid(), false);
        return ResponseEntity.ok(new ActiveDownloadResponse(active));
    }
}
