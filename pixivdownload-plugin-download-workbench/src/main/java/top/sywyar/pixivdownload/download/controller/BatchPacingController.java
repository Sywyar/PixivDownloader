package top.sywyar.pixivdownload.download.controller;

import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;
import top.sywyar.pixivdownload.download.state.BatchPacing;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.plugin.api.contract.InputFieldException;
import top.sywyar.pixivdownload.plugin.api.web.*;

import java.io.IOException;

@HttpApiGroup("download-workbench-workbench")
@RestController
@RequestMapping("/api/batch/pacing")
@ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
public final class BatchPacingController {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BatchPacingController.class);
    private final BatchPacing pacing;
    private final MessageResolver messages;

    public BatchPacingController(BatchPacing pacing, MessageResolver messages) {
        this.pacing = pacing;
        this.messages = messages;
    }

    @GetMapping
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json", schema = @Schema(implementation = BatchPacing.Values.class)),
            headers = @Header(name = "Cache-Control", required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    public ResponseEntity<BatchPacing.Values> get() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(pacing.current());
    }

    @Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE, minProperties = 1)
    public record Update(@Schema(minimum = "0", maximum = "2147483647", requiredMode = Schema.RequiredMode.NOT_REQUIRED) Integer imageDelayMs,
                         @Schema(types = {"integer", "null"}, minimum = "0", maximum = "2147483647", requiredMode = Schema.RequiredMode.NOT_REQUIRED) Integer pageDelayMs) {}
    public record Invalid(@Schema(allowableValues = "INVALID_TOOL_REQUEST") String code, String error, String field,
                          @Schema(allowableValues = {"required", "type", "out_of_range", "unknown_field"}) String reason) implements ApiErrorResponse {}

    @PutMapping(consumes = "application/json")
    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(schema = @Schema(implementation = Update.class)))
    @ApiResponse(responseCode = "204", content = @Content)
    @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(anyOf = {Invalid.class, ApiErrorResponse.Basic.class})))
    @ApiResponse(responseCode = "413", content = @Content(schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @top.sywyar.pixivdownload.core.web.KnownErrorCodes(status = "500", value = "batch.pacing-save-failed")
    public ResponseEntity<?> update(@RequestBody @RequestBodyLimit(BatchPacing.BODY_LIMIT) JsonNode changes) {
        try {
            pacing.update(changes);
        } catch (InputFieldException failure) {
            return ResponseEntity.badRequest().body(new Invalid("INVALID_TOOL_REQUEST", messages.get("error.request.param.invalid"),
                    failure.field(), failure.reason()));
        } catch (IOException failure) {
            LOG.warn("Could not save manual packet pacing errorType={}",
                    failure.getClass().getSimpleName());
            return ResponseEntity.internalServerError().body(ApiErrorResponse.of("batch.pacing-save-failed",
                    messages.get("batch.pacing-save-failed")));
        }
        return ResponseEntity.noContent().build();
    }
}
