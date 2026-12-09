package top.sywyar.pixivdownload.gui.config;

import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import top.sywyar.pixivdownload.core.web.KnownErrorCodes;
import top.sywyar.pixivdownload.i18n.AppMessages;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration.Plan;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration.Task;
import top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiGroup;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import java.util.UUID;

/** 预览运行中的目标，明确确认后在后台迁移；保存存储配置不会调用此入口。 */
@RestController
@RequestMapping("/api/settings/storage")
@HttpApiGroup("core-settings")
public final class StorageMigrationController {
    private final StorageMigrationJobs jobs;
    private final AppMessages messages;

    public StorageMigrationController(StorageMigrationJobs jobs, AppMessages messages) {
        this.jobs = jobs;
        this.messages = messages;
    }

    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "503", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "409", value = {"STORAGE_MIGRATION_BUSY", "STORAGE_TARGET_CHANGED", "STORAGE_INCOMPLETE_WORK", "STORAGE_REFERENCE_CHANGED"})
    @KnownErrorCodes(status = "500", value = "STORAGE_MIGRATION_FAILED")
    @KnownErrorCodes(status = "503", value = {"WORK_STORAGE_UNAVAILABLE", "DATABASE_UNAVAILABLE", "DATABASE_BUSY"})
    @PostMapping("/migration-previews")
    public Plan preview() throws IOException { return jobs.preview(); }

    @ApiResponse(responseCode = "202", useReturnTypeSchema = true,
            headers = @Header(name = "Location", required = true, schema = @Schema(type = "string", format = "uri-reference")))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "409", value = {"STORAGE_MIGRATION_BUSY", "STORAGE_TARGET_CHANGED"})
    @PostMapping("/migrations")
    public ResponseEntity<Task> start(@RequestParam UUID token) {
        var task = jobs.start(token);
        return ResponseEntity.accepted().location(URI.create("/api/settings/storage/migrations/" + task.id())).body(task);
    }

    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "204", content = @Content)
    @GetMapping("/migrations")
    public ResponseEntity<Task> current() {
        return jobs.current().map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "404", value = "STORAGE_MIGRATION_EXPIRED")
    @GetMapping("/migrations/{id}")
    public Task status(@PathVariable UUID id) {
        return jobs.current().filter(task -> task.id().equals(id))
                .orElseThrow(() -> new IllegalStateException("STORAGE_MIGRATION_EXPIRED"));
    }

    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "404", value = "STORAGE_MIGRATION_EXPIRED")
    @PostMapping("/migrations/{id}/cancel")
    public Task cancel(@PathVariable UUID id) { return jobs.cancel(id); }

    @ExceptionHandler({IOException.class, IllegalStateException.class})
    public ResponseEntity<ApiErrorResponse> failure(Exception failure, Locale locale) {
        String code = failure instanceof IOException && failure.getCause() instanceof Exception cause
                ? StorageMigrationJobs.failureCode(cause) : StorageMigrationJobs.failureCode(failure);
        int status = switch (code) {
            case "STORAGE_MIGRATION_EXPIRED" -> 404;
            case "WORK_STORAGE_UNAVAILABLE", "DATABASE_BUSY", "DATABASE_UNAVAILABLE" -> 503;
            case "STORAGE_MIGRATION_FAILED" -> 500;
            default -> 409;
        };
        String key = top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration.errorKey(code);
        return ResponseEntity.status(status).body(ApiErrorResponse.of(code, messages.get(locale, key)));
    }
}
