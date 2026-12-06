package top.sywyar.pixivdownload.download.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.extensions.Extension;
import io.swagger.v3.oas.annotations.extensions.ExtensionProperty;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.sywyar.pixivdownload.core.web.KnownErrorCodes;
import top.sywyar.pixivdownload.core.work.service.DownloadPathPlan;
import top.sywyar.pixivdownload.download.ArtworkDownloadExecutor;
import top.sywyar.pixivdownload.download.request.DownloadRequest;
import top.sywyar.pixivdownload.download.response.error.ErrorResponse;
import top.sywyar.pixivdownload.download.response.status.DownloadResponse;
import top.sywyar.pixivdownload.download.web.LocalizedException;
import top.sywyar.pixivdownload.download.web.WorkbenchErrorResponses;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiGroup;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentity;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentityResolver;

import java.util.Locale;

@HttpApiGroup("download-workbench-workbench")
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class DownloadTaskController {

    private final ArtworkDownloadExecutor artworkDownloadExecutor;
    private final RequestOwnerIdentityResolver requestOwnerIdentityResolver;
    private final MessageResolver messages;

    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json", schema = @Schema(implementation = DownloadResponse.class)))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(anyOf = {PathActionResponse.class, ErrorResponse.class})))
    @KnownErrorCodes(status = "429", value = "task.queue.full")
    @ApiResponse(responseCode = "429", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "503", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @Operation(extensions = @Extension(properties = @ExtensionProperty(
            name = "x-program-alternative", value = "POST /api/download/tasks")))
    @PostMapping("/download/pixiv")
    public ResponseEntity<?> downloadPixivImages(
            @Valid @RequestBody DownloadRequest request,
            HttpServletRequest httpRequest) {
        if (request.getOther() == null) {
            request.setOther(new DownloadRequest.Other());
        }
        // SSRF 防护：同步校验所有下载 URL，非法 URL 由本插件的异常投影返回 400。
        if (request.getOther().isUgoira() && request.getOther().getUgoiraZipUrl() != null) {
            ArtworkDownloadExecutor.validatePixivUrl(request.getOther().getUgoiraZipUrl());
        } else {
            for (String url : request.getImageUrls()) ArtworkDownloadExecutor.validatePixivUrl(url);
        }

        RequestOwnerIdentity identity = requestOwnerIdentityResolver.resolve(httpRequest);
        boolean isAdmin = identity.admin();
        request.getOther().setMediaOutputEnabled(isAdmin);
        if (isAdmin) {
            try {
                request.getOther().resolveMediaOutputSettings();
            } catch (IllegalArgumentException invalid) {
                throw LocalizedException.badRequest("download.media.invalid-settings", null);
            }
        }
        if (!isAdmin) {
            request.getOther().setPathOverflowAction(null);
            request.getOther().setCollectionId(null);
        }
        // 异步处理下载任务
        var attempt = artworkDownloadExecutor.submitImages(null,
                request.getArtworkId(),
                request.getTitle(),
                request.getImageUrls(),
                request.getReferer(),
                request.getOther(),
                top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials.current() == null
                        ? request.getCookie() : top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials.current().primary(),
                null
        );

        return ResponseEntity.ok(DownloadResponse.builder()
                .taskId(isAdmin && attempt != null ? attempt.attemptId() : null)
                .success(true)
                .message(messages.get("download.task.started"))
                .downloadPath(messages.get("download.download-path.pending", String.valueOf(request.getArtworkId())))
                .downloadedCount(request.getImageUrls().size())
                .build());
    }

    @ExceptionHandler(LocalizedException.class)
    public ResponseEntity<ErrorResponse> handleLocalized(LocalizedException failure, Locale locale) {
        return WorkbenchErrorResponses.localized(failure, messages, locale);
    }

    @ExceptionHandler(DownloadPathPlan.NeedsAction.class)
    public ResponseEntity<PathActionResponse> pathAction(DownloadPathPlan.NeedsAction failure,
                                                        HttpServletRequest request) {
        boolean admin = requestOwnerIdentityResolver.resolve(request).admin();
        return ResponseEntity.status(409).body(new PathActionResponse("DOWNLOAD_PATH_ACTION_REQUIRED",
                messages.get("download.path.action-required"), admin ? failure.problem() : null));
    }

    @ExceptionHandler(java.util.concurrent.CancellationException.class)
    public ResponseEntity<ErrorResponse> pathCancelled() {
        return ResponseEntity.status(409).body(new ErrorResponse("DOWNLOAD_PATH_CANCELLED",
                messages.get("download.cancelled")));
    }

    public record PathActionResponse(String code, String error,
                                     @HttpApiNullable DownloadPathPlan.Problem pathProblem)
            implements ApiErrorResponse {}
}
