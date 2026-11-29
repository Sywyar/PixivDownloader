package top.sywyar.pixivdownload.download.controller;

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
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiGroup;
import top.sywyar.pixivdownload.setup.ApplicationModeProvider;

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
    private volatile String cachedState = "{}";
    private final ApplicationModeProvider applicationModeProvider;
    private final MessageResolver messages;
    private final Consumer<String> initializeAcquisitionDefault;

    public BatchStateController(BatchStateFiles batchStateFiles,
                                ApplicationModeProvider applicationModeProvider,
                                MessageResolver messages,
                                Consumer<String> initializeAcquisitionDefault) {
        this.initializeAcquisitionDefault = initializeAcquisitionDefault;
        this.applicationModeProvider = applicationModeProvider;
        this.messages = messages;
        this.stateFile = batchStateFiles.stateFile();
    }

    @PostConstruct
    public void loadState() throws IOException {
        if (Files.exists(stateFile)) {
            cachedState = Files.readString(stateFile, StandardCharsets.UTF_8);
            log.info("Loaded batch state from {}", stateFile);
        }
        migrateAcquisitionDefault();
    }

    private void migrateAcquisitionDefault() {
        if (initializeAcquisitionDefault == null || !"solo".equals(applicationModeProvider.getMode())) return;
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
        if (!"solo".equals(applicationModeProvider.getMode())) {
            return ResponseEntity.status(403)
                    .body(ApiErrorResponse.of("batch.state.solo-only", "Batch state is available only in solo mode"));
        }
        return ResponseEntity.ok(new BatchStateResponse(cachedState));
    }

    @ApiResponse(responseCode = "200", content = @Content)
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "403", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @PostMapping(value = "/state", consumes = MediaType.APPLICATION_JSON_VALUE)
    public synchronized ResponseEntity<?> saveState(@RequestBody BatchStateRequest request) throws IOException {
        if (!"solo".equals(applicationModeProvider.getMode())) {
            return ResponseEntity.status(403)
                    .body(ApiErrorResponse.of("batch.state.solo-only", "Batch state is available only in solo mode"));
        }
        if (request.getState() == null || !request.getState().isObject()) {
            return ResponseEntity.badRequest().body(ApiErrorResponse.of(
                    "error.request.param.invalid", messages.get("error.request.param.invalid")));
        }
        String state = request.getState().toString();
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
        return ResponseEntity.ok().build();
    }
}
