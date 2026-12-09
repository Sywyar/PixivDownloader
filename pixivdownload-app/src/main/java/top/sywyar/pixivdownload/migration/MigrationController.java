package top.sywyar.pixivdownload.migration;

import top.sywyar.pixivdownload.plugin.api.web.HttpApiAccess;

import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiGroup;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import top.sywyar.pixivdownload.common.NetworkUtils;
import top.sywyar.pixivdownload.i18n.LocalizedException;

@HttpApiGroup("core-database")
@HttpApiAccess(HttpApiAccess.Condition.LOCAL_ONLY)
@RestController
@RequestMapping("/api/migration")
@RequiredArgsConstructor
public class MigrationController {

    private final JsonToSqliteMigration migration;

    /**
     * 触发 JSON → SQLite 迁移。
     * 幂等操作，已迁移的数据不会重复写入。
     * 仅允许本地 IP 调用。
     */
    @PostMapping("/json-to-sqlite")
    public ResponseEntity<MigrationResponse> migrate(HttpServletRequest request) throws Exception {
        ensureLocal(request);
        return ResponseEntity.ok(migration.migrate());
    }

    /**
     * 带实时进度的迁移端点（SSE 流）。
     * 仅允许本地 IP 调用。
     * curl 用法：curl -N http://localhost:6999/api/migration/json-to-sqlite/stream
     */
    @ApiResponse(responseCode = "200", content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE,
            schema = @Schema(type = "string"),
            extensions = @io.swagger.v3.oas.annotations.extensions.Extension(properties = @io.swagger.v3.oas.annotations.extensions.ExtensionProperty(name = "x-sse-data-event", value = "message")),
            examples = @io.swagger.v3.oas.annotations.media.ExampleObject(value = "data: Processing records\n\n")))
    @GetMapping(value = "/json-to-sqlite/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter migrateWithProgress(HttpServletRequest request) {
        ensureLocal(request);
        SseEmitter emitter = new SseEmitter(600_000L);
        emitter.onTimeout(emitter::complete);
        migration.migrateAsync(emitter);
        return emitter;
    }

    private static void ensureLocal(HttpServletRequest request) {
        if (!NetworkUtils.isTrustedLocalRequest(request)) {
            throw new LocalizedException(
                    HttpStatus.FORBIDDEN,
                    "migration.error.local-only",
                    "Forbidden: local access only"
            );
        }
    }
}
