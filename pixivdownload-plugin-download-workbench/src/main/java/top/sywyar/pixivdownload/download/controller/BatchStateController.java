package top.sywyar.pixivdownload.download.controller;

import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import top.sywyar.pixivdownload.download.request.BatchStateRequest;
import top.sywyar.pixivdownload.download.response.status.BatchStateResponse;
import top.sywyar.pixivdownload.download.state.BatchStateFiles;
import top.sywyar.pixivdownload.download.state.LegacyQueue;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiGroup;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.function.Consumer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

@HttpApiGroup("download-workbench-workbench")
@RestController
@RequestMapping("/api/batch")
@Slf4j
public class BatchStateController {

    private final Path stateFile;
    private final Path legacyFile;
    private boolean migrationPending;
    private volatile String cachedState = "{}";
    private final MessageResolver messages;
    private final Consumer<String> initializeAcquisitionDefault;

    public BatchStateController(BatchStateFiles batchStateFiles,
                                MessageResolver messages,
                                Consumer<String> initializeAcquisitionDefault) {
        this.initializeAcquisitionDefault = initializeAcquisitionDefault;
        this.messages = messages;
        this.legacyFile = batchStateFiles.legacyQueueFile();
        this.stateFile = batchStateFiles.stateFile();
    }

    @PostConstruct
    public synchronized void loadState() throws IOException {
        tools.jackson.databind.node.ObjectNode saved;
        try {
            String raw = Files.readString(stateFile, StandardCharsets.UTF_8);
            if (!(LegacyQueue.parseState(raw) instanceof tools.jackson.databind.node.ObjectNode object))
                throw new IOException("Invalid workbench state");
            saved = object;
            cachedState = raw;
        } catch (java.nio.file.NoSuchFileException missing) {
            cachedState = "{}";
            migrationPending = false;
            migrateAcquisitionDefault();
            return;
        } catch (IOException | JacksonException failure) {
            migrationPending = true;
            cachedState = "{}";
            log.warn("Workbench state could not be loaded errorType={}", failure.getClass().getSimpleName());
            return;
        }
        migrationPending = false;
        if (saved.has("pixiv_batch_queue")) {
            migrationPending = true;
            try {
                var queue = LegacyQueue.read(legacyFile);
                int moved = queue.merge(saved.get("pixiv_batch_queue"));
                queue.save(legacyFile);
                saved.remove("pixiv_batch_queue");
                writeState(saved.toString());
                migrationPending = false;
                log.info("Moved legacy workbench queue added={} total={}", moved, queue.size());
            } catch (IOException failure) {
                saved.remove("pixiv_batch_queue");
                cachedState = saved.toString();
                log.warn("Legacy workbench queue migration pending errorType={}", failure.getClass().getSimpleName());
            }
        }
        log.info("Loaded batch state from {}", stateFile);
        migrateAcquisitionDefault();
    }

    private void migrateAcquisitionDefault() {
        if (initializeAcquisitionDefault == null) return;
        String preferred = null;
        try {
            var json = JsonMapper.shared();
            var preference = json.readTree(cachedState).path("pixiv_credential_selection");
            if (preference.isString()) {
                var ids = json.readTree(preference.asString());
                if (ids.isArray() && ids.path(0).isString()) preferred = ids.path(0).asString();
            }
        } catch (JacksonException failure) {
            log.warn("Could not read the saved acquisition preference: {}", failure.getClass().getSimpleName());
        }
        try {
            initializeAcquisitionDefault.accept(preferred);
        } catch (UncheckedIOException failure) {
            log.warn("Could not migrate the saved API acquisition default: {}", failure.getClass().getSimpleName());
        }
    }

    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json", schema = @Schema(implementation = BatchStateResponse.class)))
    @ApiResponse(responseCode = "403", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @GetMapping(value = "/state", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> getState() {
        return ResponseEntity.ok(new BatchStateResponse(cachedState));
    }

    @ApiResponse(responseCode = "200", content = @Content)
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "403", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @top.sywyar.pixivdownload.core.web.KnownErrorCodes(status = "500", value = "batch.legacy-unreadable")
    @PostMapping(value = "/state", consumes = MediaType.APPLICATION_JSON_VALUE)
    public synchronized ResponseEntity<?> saveState(@RequestBody BatchStateRequest request) throws IOException {
        if (request.getState() == null || !request.getState().isObject()) {
            return ResponseEntity.badRequest().body(ApiErrorResponse.of(
                    "error.request.param.invalid", messages.get("error.request.param.invalid")));
        }
        var preferences = (tools.jackson.databind.node.ObjectNode) request.getState();
        if (migrationPending) {
            loadState();
            if (migrationPending) return legacyError(500, "batch.legacy-unreadable");
        }
        preferences.remove("pixiv_batch_queue");
        writeState(preferences.toString());
        return ResponseEntity.ok().build();
    }

    private LegacyQueue legacy() throws IOException {
        if (migrationPending) throw new IOException("Legacy migration pending");
        return LegacyQueue.read(legacyFile);
    }

    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "403", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @top.sywyar.pixivdownload.core.web.KnownErrorCodes(status = "500", value = "batch.legacy-unreadable")
    @GetMapping("/legacy-queue")
    @Parameter(name = "offset", in = ParameterIn.QUERY, schema = @Schema(type = "integer", defaultValue = "0", minimum = "0"))
    @Parameter(name = "limit", in = ParameterIn.QUERY, schema = @Schema(type = "integer", defaultValue = "100", minimum = "1", maximum = "200"))
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json", schema = @Schema(implementation = LegacyQueue.Page.class)),
            headers = @Header(name = "Cache-Control", required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    public synchronized ResponseEntity<?> legacyQueue(@RequestParam(defaultValue = "0") int offset,
                                                      @RequestParam(defaultValue = "100") int limit) {
        if (offset < 0 || limit < 1 || limit > 200) return legacyError(400, "error.request.param.invalid");
        try {
            return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(legacy().page(offset, limit));
        } catch (IOException failure) { return legacyUnavailable(failure); }
    }

    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "403", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @top.sywyar.pixivdownload.core.web.KnownErrorCodes(status = "500", value = "batch.legacy-unreadable")
    @top.sywyar.pixivdownload.core.web.KnownErrorCodes(status = "409", value = "batch.legacy-changed")
    @PostMapping(value = "/legacy-queue/remove", consumes = MediaType.APPLICATION_JSON_VALUE)
    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = LegacyQueue.Removal.class)))
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json", schema = @Schema(implementation = LegacyQueue.Snapshot.class)))
    public synchronized ResponseEntity<?> removeLegacyQueue(@RequestBody LegacyQueue.Removal request) {
        if (request.keys() == null || request.keys().stream().anyMatch(k -> k == null || k.kind() == null
                || k.kind().isBlank() || k.id() == null || k.id().isBlank())) return legacyError(400, "error.request.param.invalid");
        return removeLegacy(request.fingerprint(), request.keys());
    }

    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "403", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @top.sywyar.pixivdownload.core.web.KnownErrorCodes(status = "500", value = "batch.legacy-unreadable")
    @top.sywyar.pixivdownload.core.web.KnownErrorCodes(status = "409", value = "batch.legacy-changed")
    @DeleteMapping("/legacy-queue")
    @Parameter(name = "fingerprint", in = ParameterIn.QUERY, required = true, schema = @Schema(type = "string", pattern = "^[0-9a-f]{64}$"))
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json", schema = @Schema(implementation = LegacyQueue.Snapshot.class)))
    public synchronized ResponseEntity<?> discardLegacyQueue(@RequestParam String fingerprint) {
        return removeLegacy(fingerprint, null);
    }

    private ResponseEntity<?> removeLegacy(String fingerprint, java.util.List<LegacyQueue.Key> keys) {
        if (fingerprint == null || !fingerprint.matches("[0-9a-f]{64}")) return legacyError(400, "error.request.param.invalid");
        try {
            var queue = legacy();
            int before = queue.size();
            var result = queue.remove(fingerprint, keys, legacyFile);
            log.info("Updated legacy workbench queue operation={} removed={} remaining={}", keys == null ? "discard" : "remove",
                    before - result.total(), result.total());
            return ResponseEntity.ok(result);
        } catch (LegacyQueue.Changed changed) {
            log.info("Skipped legacy workbench queue update operation={} reason=snapshot-changed", keys == null ? "discard" : "remove");
            return legacyError(409, "batch.legacy-changed");
        } catch (IOException failure) { return legacyUnavailable(failure); }
    }

    private ResponseEntity<?> legacyUnavailable(IOException failure) {
        log.warn("Could not access legacy workbench queue errorType={}", failure.getClass().getSimpleName());
        return legacyError(500, "batch.legacy-unreadable");
    }

    private ResponseEntity<?> legacyError(int status, String code) {
        return ResponseEntity.status(status).body(ApiErrorResponse.of(code, messages.get(code)));
    }

    private void writeState(String state) throws IOException {
        Files.createDirectories(stateFile.getParent());
        Path temporary = Files.createTempFile(stateFile.getParent(), "batch-state-", ".tmp");
        try {
            Files.writeString(temporary, state, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, stateFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, stateFile, StandardCopyOption.REPLACE_EXISTING);
            }
            cachedState = state;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
