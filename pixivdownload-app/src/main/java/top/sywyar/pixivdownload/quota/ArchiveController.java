package top.sywyar.pixivdownload.quota;

import top.sywyar.pixivdownload.archive.AdminArchiveService;

import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.links.Link;
import io.swagger.v3.oas.annotations.links.LinkParameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiGroup;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import top.sywyar.pixivdownload.core.appconfig.ArchiveConfig;
import top.sywyar.pixivdownload.core.db.ArtworkRecord;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.core.web.KnownErrorCodes;
import top.sywyar.pixivdownload.i18n.AppMessages;
import top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse;
import top.sywyar.pixivdownload.quota.request.AdminPackRequest;
import top.sywyar.pixivdownload.quota.response.AdminArchiveTasksResponse;
import top.sywyar.pixivdownload.quota.response.ArchiveStatusResponse;
import top.sywyar.pixivdownload.quota.response.TriggerPackResponse;
import top.sywyar.pixivdownload.setup.SetupService;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@HttpApiGroup("core-archives")
@RestController
@Slf4j
@RequiredArgsConstructor
public class ArchiveController {

    private final AdminArchiveService archiveService;
    private final ArchiveConfig archiveConfig;
    private final SetupService setupService;
    private final PixivDatabase pixivDatabase;
    private final AppMessages messages;

    @ApiResponse(responseCode = "200", links = {
            @Link(name = "inspectArchive", operationRef = "#/paths/~1api~1archive~1status~1%7Btoken%7D/get",
                    parameters = @LinkParameter(name = "token", expression = "$response.body#/archiveToken")),
            @Link(name = "downloadArchive", operationRef = "#/paths/~1api~1archive~1download~1%7Btoken%7D/get",
                    parameters = @LinkParameter(name = "token", expression = "$response.body#/archiveToken"))
    }, content = @Content(mediaType = "application/json",
            schema = @Schema(implementation = TriggerPackResponse.class)))
    @ApiResponse(responseCode = "204", content = @Content)
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.class)))
    @ApiResponse(responseCode = "401", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.class)))
    @ApiResponse(responseCode = "503", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "503", value = "DATABASE_UNAVAILABLE")
    @PostMapping("/api/archive/pack-artworks")
    public ResponseEntity<?> triggerAdminPack(@Valid @RequestBody AdminPackRequest request,
                                              HttpServletRequest httpRequest) {
        if (!top.sywyar.pixivdownload.setup.ProgramAccess.identity(httpRequest)
                .map(identity -> identity.permits("core", "archives.create"))
                .orElseGet(() -> setupService.isAdminLoggedIn(httpRequest))) {
            return ResponseEntity.status(401).body(error("auth.unauthorized"));
        }

        if (request == null || request.getArtworkIds() == null || request.getArtworkIds().isEmpty()) {
            return ResponseEntity.badRequest()
                    .body(error("validation.archive.pack.artwork-ids.required"));
        }

        var folders = new LinkedHashMap<Path, Boolean>();
        for (Long artworkId : request.getArtworkIds()) {
            if (artworkId == null) {
                continue;
            }
            ArtworkRecord artwork = pixivDatabase.getArtwork(artworkId);
            if (artwork == null) {
                log.info(message("archive.log.admin-pack.skip.artwork-missing", artworkId));
                continue;
            }

            String folderString = resolveArtworkFolder(artwork);
            if (folderString == null || folderString.isBlank()) {
                log.info(message("archive.log.admin-pack.skip.folder-missing", artworkId));
                continue;
            }

            Path folder = Path.of(folderString).toAbsolutePath().normalize();
            if (!folders.computeIfAbsent(folder, archiveService::hasArchiveFolder)) {
                log.info("Archive skipped artworkId={} reason=folder-not-found", artworkId);
            }
        }

        var available = folders.entrySet().stream().filter(Map.Entry::getValue).map(Map.Entry::getKey).toList();
        if (available.isEmpty()) {
            return ResponseEntity.noContent().build();
        }

        String token = archiveService.triggerAdminArchive(available);
        long expireSeconds = (long) archiveConfig.getExpireMinutes() * 60;
        return ResponseEntity.ok(new TriggerPackResponse(token, expireSeconds));
    }

    /**
     * 管理员压缩任务列表：返回所有未过期的导出/打包任务，供任务列表模块展示。
     */
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json",
            schema = @Schema(implementation = AdminArchiveTasksResponse.class)))
    @GetMapping("/api/archive/list")
    public ResponseEntity<?> listAdminArchives(HttpServletRequest request) {
        if (!top.sywyar.pixivdownload.setup.ProgramAccess.identity(request)
                .map(identity -> identity.permits("core", "archives.read"))
                .orElseGet(() -> setupService.isAdminLoggedIn(request))) {
            return ResponseEntity.status(401).body(error("auth.unauthorized"));
        }
        long now = System.currentTimeMillis();
        List<AdminArchiveTasksResponse.Task> tasks = archiveService.listAdminArchives().stream()
                .map(entry -> new AdminArchiveTasksResponse.Task(
                        entry.getToken(),
                        entry.getStatus(),
                        entry.getExportType(),
                        entry.getWorkCount(),
                        entry.getProcessedWorks(),
                        entry.getFileCount(),
                        entry.getCreatedTime(),
                        Math.max(0, (entry.getExpireTime() - now) / 1000), entry.getSourceDeletion()))
                .toList();
        return ResponseEntity.ok(new AdminArchiveTasksResponse(tasks));
    }

    /**
     * 查询压缩包状态。
     */
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ArchiveStatusResponse.class),
            examples = {
                    @io.swagger.v3.oas.annotations.media.ExampleObject(name = "active", value = "{\"token\":\"example-token\",\"status\":\"ready\",\"expireSeconds\":300,\"sourceDeletion\":{\"status\":\"partial\",\"requestedWorks\":2,\"deletedWorks\":1}}"),
                    @io.swagger.v3.oas.annotations.media.ExampleObject(name = "expired", value = "{\"status\":\"expired\"}")}))
    @GetMapping("/api/archive/status/{token}")
    public ResponseEntity<ArchiveStatusResponse> archiveStatus(@PathVariable String token) {
        AdminArchiveService.ArchiveEntry entry = archiveService.getArchive(token);
        if (entry == null) {
            return ResponseEntity.ok(new ArchiveStatusResponse(null, "expired", null, null));
        }
        long now = System.currentTimeMillis();
        if (now > entry.getExpireTime()) {
            archiveService.deleteArchive(token);
            return ResponseEntity.ok(new ArchiveStatusResponse(null, "expired", null, null));
        }
        return ResponseEntity.ok(new ArchiveStatusResponse(
                token,
                entry.getStatus(),
                (entry.getExpireTime() - now) / 1000, entry.getSourceDeletion()
        ));
    }

    /**
     * 下载压缩包文件。
     */
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/octet-stream",
            schema = @Schema(type = "string", format = "binary")))
    @ApiResponse(responseCode = "202", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.class)))
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.class)))
    @ApiResponse(responseCode = "410", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.class)))
    @ApiResponse(responseCode = "204", content = @Content)
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.class)))
    @Parameter(name = "Range", in = ParameterIn.HEADER, example = "bytes=0-99", schema = @Schema(type = "string"))
    @GetMapping("/api/archive/download/{token}")
    public ResponseEntity<?> downloadArchive(@PathVariable String token) {
        AdminArchiveService.ArchiveEntry entry = archiveService.getArchive(token);
        if (entry == null || System.currentTimeMillis() > entry.getExpireTime()) {
            return ResponseEntity.status(410)
                    .body(error("archive.download.expired-or-missing"));
        }
        switch (entry.getStatus()) {
            case "pending", "creating" -> { return ResponseEntity.accepted().body(error("archive.download.preparing")); }
            case "empty" -> { return ResponseEntity.noContent().build(); }
            case "cancelled" -> { return ResponseEntity.status(410).body(error("archive.download.expired-or-missing")); }
            case "ready" -> { /* Serve the completed file below. */ }
            default -> { return ResponseEntity.status(409).body(error("archive.download.failed")); }
        }
        if (entry.getArchivePath() == null || !entry.getArchivePath().toFile().isFile()) {
            return ResponseEntity.status(404)
                    .body(error("archive.download.file.missing"));
        }

        String filename = "pixiv_download_" + token.substring(0, 8) + ".zip";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(new FileSystemResource(entry.getArchivePath()));
    }

    private String resolveArtworkFolder(ArtworkRecord artwork) {
        if (artwork.moved() && artwork.moveFolder() != null && !artwork.moveFolder().isBlank()) {
            return artwork.moveFolder();
        }
        return artwork.folder();
    }

    private String message(String code, Object... args) {
        return messages.getForLog(code, args);
    }

    private ApiErrorResponse error(String code) {
        return ApiErrorResponse.of(code, messages.get(code));
    }
}
