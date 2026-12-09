package top.sywyar.pixivdownload.core.asset;

import top.sywyar.pixivdownload.core.web.KnownErrorCodes;
import top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiGroup;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorage;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import top.sywyar.pixivdownload.core.work.service.WorkAssetService.StoredFile;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.service.WorkAssetService;
import top.sywyar.pixivdownload.setup.guest.GuestAccessGuard;

import java.io.IOException;
import java.util.Optional;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 已下载插画图片文件的核心 serving 端点（{@code /api/downloaded/thumbnail|thumbnail-file|rawfile|image}）。
 * <p>
 * 「读已下载作品的本地图片字节」是核心本地资产能力，不随下载执行功能启停而变化：画廊 / 橱窗 /
 * 系列 / 作品详情页运行期都靠这些 URL 取图。因此本控制器归核心、按 {@code (WorkType, workId)}
 * 统一经 {@link WorkAssetService} 取文件（与小说封面 / 内嵌图自 serving 同形态），不直接依赖下载侧实现类。
 * 访问级别由 {@code CorePlugin.routes()} 声明、{@code AuthFilter} 执行（URL 不变，鉴权语义不变）。
 */
@HttpApiGroup("core-library")
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class WorkAssetFileController {

    private final WorkAssetService workAssetService;
    private final GuestAccessGuard guestAccessGuard;
    private final WorkStorage storage;
    private final PixivDatabase artworks;

    @ApiResponse(responseCode = "200", content = @Content(mediaType = "image/*", schema = @Schema(type = "string", format = "binary")))
    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "304", content = @Content)
    @ApiResponse(responseCode = "404", content = @Content)
    @KnownErrorCodes(status = "503", value = {"DATABASE_UNAVAILABLE", "WORK_STORAGE_UNAVAILABLE"})
    @ApiResponse(responseCode = "503", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @Parameter(name = "Range", in = ParameterIn.HEADER, example = "bytes=0-99", schema = @Schema(type = "string"))
    @Parameter(name = "If-None-Match", in = ParameterIn.HEADER, schema = @Schema(type = "string"))
    @GetMapping({
            "/downloaded/thumbnail/{artworkId}/{page}",
            "/downloaded/thumbnail-file/{artworkId}/{page}"
    })
    public ResponseEntity<Resource> getThumbnail(
            @PathVariable Long artworkId,
            @Parameter(example = "0", schema = @Schema(type = "integer", format = "int32", minimum = "0"))
            @PathVariable int page,
            @RequestParam(defaultValue = "512") int size,
            @RequestParam(defaultValue = "false") boolean cover,
            HttpServletRequest httpRequest) throws IOException {
        if (!hasVisibleArtwork(httpRequest, artworkId)) return ResponseEntity.notFound().build();
        return fileResponse(workAssetService.thumbnailContent(WorkType.ARTWORK, artworkId, page, size, cover));
    }

    @ApiResponse(responseCode = "200", content = {
            @Content(mediaType = "image/*", schema = @Schema(type = "string", format = "binary")),
            @Content(mediaType = "video/*", schema = @Schema(type = "string", format = "binary"))})
    @ApiResponse(responseCode = "404", content = @Content)
    @KnownErrorCodes(status = "503", value = {"DATABASE_UNAVAILABLE", "WORK_STORAGE_UNAVAILABLE"})
    @ApiResponse(responseCode = "503", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @Parameter(name = "Range", in = ParameterIn.HEADER, example = "bytes=0-99", schema = @Schema(type = "string"))
    @Parameter(name = "If-None-Match", in = ParameterIn.HEADER, schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "304", content = @Content)
    @GetMapping("/downloaded/image/{artworkId}/{page}")
    public ResponseEntity<Resource> getImage(
            @PathVariable Long artworkId,
            @Parameter(example = "0", schema = @Schema(type = "integer", format = "int32", minimum = "0"))
            @PathVariable int page,
            HttpServletRequest httpRequest) throws IOException {
        if (!hasVisibleArtwork(httpRequest, artworkId)) return ResponseEntity.notFound().build();
        return fileResponse(workAssetService.previewContent(WorkType.ARTWORK, artworkId, page));
    }

    @ApiResponse(responseCode = "200", content = {
            @Content(mediaType = "image/*", schema = @Schema(type = "string", format = "binary")),
            @Content(mediaType = "video/*", schema = @Schema(type = "string", format = "binary")),
            @Content(mediaType = "application/zip", schema = @Schema(type = "string", format = "binary"))})
    @ApiResponse(responseCode = "404", content = @Content)
    @KnownErrorCodes(status = "503", value = {"DATABASE_UNAVAILABLE", "WORK_STORAGE_UNAVAILABLE"})
    @ApiResponse(responseCode = "503", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @Parameter(name = "Range", in = ParameterIn.HEADER, example = "bytes=0-99", schema = @Schema(type = "string"))
    @Parameter(name = "If-None-Match", in = ParameterIn.HEADER, schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "304", content = @Content)
    @GetMapping("/downloaded/rawfile/{artworkId}/{page}")
    public ResponseEntity<Resource> getRawFile(
            @PathVariable Long artworkId,
            @Parameter(example = "0", schema = @Schema(type = "integer", format = "int32", minimum = "0"))
            @PathVariable int page,
            HttpServletRequest httpRequest) throws IOException {
        if (!hasVisibleArtwork(httpRequest, artworkId)) return ResponseEntity.notFound().build();
        return fileResponse(workAssetService.originalContent(WorkType.ARTWORK, artworkId, page));
    }

    private boolean hasVisibleArtwork(HttpServletRequest request, long artworkId) {
        guestAccessGuard.requireVisible(request, artworkId);
        return artworks.hasActiveArtwork(artworkId);
    }

    private ResponseEntity<Resource> fileResponse(Optional<StoredFile> content) throws IOException {
        if (content.isEmpty()) return ResponseEntity.notFound().build();
        var file = content.get();
        var resource = storage.resourceAt(file.reference());
        if (resource.isEmpty()) return ResponseEntity.notFound().build();
        var body = resource.get();
        var reference = file.reference();
        String representation = reference.location() + "\n" + reference.key() + "\n" + body.version();
        var version = UUID.nameUUIDFromBytes(representation.getBytes(StandardCharsets.UTF_8));
        return ResponseEntity.ok().contentType(mediaTypeForImageExtension(file.extension()))
                .eTag("W/\"" + version + "\"").cacheControl(CacheControl.noCache().cachePrivate())
                .body(body);
    }

    private MediaType mediaTypeForImageExtension(String extension) {
        String normalized = extension == null ? "" : extension.toLowerCase();
        return switch (normalized) {
            case "jpg", "jpeg" -> MediaType.IMAGE_JPEG;
            case "gif" -> MediaType.IMAGE_GIF;
            case "webp" -> MediaType.parseMediaType("image/webp");
            case "apng" -> MediaType.parseMediaType("image/apng");
            case "webm" -> MediaType.parseMediaType("video/webm");
            case "zip" -> MediaType.parseMediaType("application/zip");
            case "mp4" -> MediaType.parseMediaType("video/mp4");
            default -> MediaType.IMAGE_PNG;
        };
    }
}
