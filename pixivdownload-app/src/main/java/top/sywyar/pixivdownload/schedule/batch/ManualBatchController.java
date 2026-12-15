package top.sywyar.pixivdownload.schedule.batch;

import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.links.Link;
import io.swagger.v3.oas.annotations.links.LinkParameter;
import io.swagger.v3.oas.annotations.media.SchemaProperty;

import top.sywyar.pixivdownload.core.web.KnownErrorCodes;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiGroup;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiNullable;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import top.sywyar.pixivdownload.core.web.AcquisitionCredentialBinding;
import top.sywyar.pixivdownload.core.web.AcquisitionCredentialResolver;
import top.sywyar.pixivdownload.core.web.AcquisitionCredentialsFilter;
import top.sywyar.pixivdownload.gui.ToolApiRequests;
import top.sywyar.pixivdownload.i18n.AppMessages;
import top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse;
import top.sywyar.pixivdownload.plugin.api.schedule.management.ScheduleManagementException;

import java.io.IOException;
import java.net.URI;
import top.sywyar.pixivdownload.setup.ProgramAccess;
import top.sywyar.pixivdownload.web.RequestFieldError;
import top.sywyar.pixivdownload.plugin.api.contract.InputFieldException;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.UUID;

/** 管理员手动批次入口，来源与定义格式由既有来源清单声明。 */
@HttpApiGroup("core-batch")
@RestController
@RequestMapping("/api/download/batches")
@ApiResponse(responseCode = "503", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
@KnownErrorCodes(status = "503", value = {"DATABASE_UNAVAILABLE", "DATABASE_BUSY"})
public final class ManualBatchController {
    private static final int BODY_LIMIT = 8 * 1024 * 1024;
    private final ManualBatchService service;
    private final ToolApiRequests requests;
    private final AppMessages messages;

    public ManualBatchController(ManualBatchService service, ToolApiRequests requests, AppMessages messages) {
        this.service = service; this.requests = requests; this.messages = messages;
    }
    @io.swagger.v3.oas.annotations.Operation(summary = "Append to a candidate or submit a sealed packet. Automatic explicit lists share a display group while the owner is busy and settings match.")
    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = Create.class)))
    @Parameter(name = AcquisitionCredentialResolver.HEADER_NAME, in = ParameterIn.HEADER, schema = @Schema(type = "string"))
    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.InvalidRequest.class)))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json",
            schema = @Schema(anyOf = {CapacityError.class, ReceiptLimitError.class, ApiErrorResponse.Basic.class})))
    @ApiResponse(responseCode = "413", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.BodyLimit.class)))
    @KnownErrorCodes(status = "409", value = {"batch.action-changed", "batch.capacity-exceeded", "batch.preparation-busy", "batch.receipt-limit", "batch.stopping",
            "batch.source-changed", "batch.source-unavailable", "batch.items-unconfirmed"})
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "500", value = "batch.enqueue-failed")
    @PostMapping(value = "/queue/enqueue", consumes = "application/json")
    public ManualBatchService.Receipt enqueue(@RequestParam(defaultValue = "false") boolean whenIdle,
            @RequestParam(defaultValue = "false") boolean whileDownloading, @RequestParam(required = false) UUID submissionId,
            @Parameter(schema = @Schema(pattern = "^[0-9a-f]{64}$")) @RequestParam(required = false) String replaceCandidateSnapshot,
            @Parameter(schema = @Schema(minimum = "1")) @RequestParam(required = false) Integer expectedItems,
            HttpServletRequest request) throws IOException {
        var body = ToolApiRequests.readStrictStrings(request, Create.class, BODY_LIMIT);
        if (body.definition() == null) throw new InputFieldException("/definition", "required");
        boolean explicitAnonymous = AcquisitionCredentialsFilter.ANONYMOUS.equals(request.getHeader(AcquisitionCredentialsFilter.HEADER));
        return service.enqueue(new ManualBatchService.Request(body.name(), body.sourceType(), body.activationToken(),
                body.definition().toString(), body.proxy()), AcquisitionCredentialResolver.resolve(request.getHeader(AcquisitionCredentialResolver.HEADER_NAME)),
                ProgramAccess.identity(request).orElse(null), new ManualBatchService.EnqueuePolicy(whenIdle, whileDownloading,
                        submissionId, replaceCandidateSnapshot, explicitAnonymous, expectedItems));
    }

    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ManualBatchService.Receipt.class)),
            headers = @Header(name = "Cache-Control", required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "204", content = @Content,
            headers = @Header(name = "Cache-Control", required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @GetMapping("/queue/receipts/{submissionId}")
    public ResponseEntity<ManualBatchService.Receipt> receipt(@PathVariable UUID submissionId, HttpServletRequest request) {
        var receipt = service.receipt(submissionId, ProgramAccess.identity(request).orElse(null));
        return receipt == null ? ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build()
                : ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(receipt);
    }

    public record Matches(java.util.List<ManualBatchService.Match> matches) {}
    public record Keys(java.util.List<top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey> keys) {}

    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = Keys.class)))
    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.InvalidRequest.class)))
    @ApiResponse(responseCode = "413", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.BodyLimit.class)))
    @PostMapping(value = "/queue/membership", consumes = "application/json")
    public Matches membership(@RequestParam(defaultValue = "false") boolean forEnqueue, HttpServletRequest request) throws IOException {
        var keys = ToolApiRequests.read(request, Keys.class, BODY_LIMIT).keys();
        return new Matches(service.membership(keys, ProgramAccess.identity(request).orElse(null), forEnqueue));
    }

    public record CandidateSubmission(@HttpApiNullable java.util.List<ManualBatchService.CandidateStamp> candidates,
                                      @HttpApiNullable Boolean requireAll) {}

    @io.swagger.v3.oas.annotations.parameters.RequestBody(content = @Content(mediaType = "application/json", schema = @Schema(implementation = CandidateSubmission.class)))
    @ApiResponse(responseCode = "204", content = @Content)
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.InvalidRequest.class)))
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "413", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.BodyLimit.class)))
    @KnownErrorCodes(status = "409", value = {"batch.action-changed", "batch.credentials-required"})
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "500", value = "batch.submit-failed")
    @PostMapping("/queue/submit")
    public ResponseEntity<Void> submitCandidates(HttpServletRequest request) throws IOException {
        var body = ToolApiRequests.readOptional(request, CandidateSubmission.class, BODY_LIMIT);
        service.submitCandidates(ProgramAccess.identity(request).orElse(null), body == null ? null : body.candidates(),
                body != null && Boolean.TRUE.equals(body.requireAll()));
        return ResponseEntity.noContent().build();
    }

    public record ClearResult(int cleared) {}

    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "202", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ManualBatchService.SubmittedClear.class)))
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = top.sywyar.pixivdownload.core.web.HttpParameterError.class)))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "409", value = {"batch.clear-active", "batch.action-changed"})
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "500", value = {"batch.stop-failed", "batch.clear-failed"})
    @PostMapping("/queue/clear-submitted")
    public ResponseEntity<ManualBatchService.SubmittedClear> clearSubmitted(
            @Parameter(schema = @Schema(pattern = "^[0-9a-f]{64}$")) @RequestParam String expectedSubmittedSnapshot,
            @RequestParam(defaultValue = "false") boolean cancelActive, HttpServletRequest request) {
        if (!expectedSubmittedSnapshot.matches("[0-9a-f]{64}"))
            throw new top.sywyar.pixivdownload.core.web.HttpParameterException("query", "/expectedSubmittedSnapshot", "invalid_value");
        var result = service.clearSubmitted(ProgramAccess.identity(request).orElse(null), expectedSubmittedSnapshot, cancelActive);
        return result.stopping().isEmpty() ? ResponseEntity.ok(result) : ResponseEntity.accepted().body(result);
    }

    @Parameter(name = "Prefer", in = ParameterIn.HEADER, schema = @Schema(type = "string", allowableValues = "return=representation"))
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ClearResult.class)))
    @ApiResponse(responseCode = "204", content = @Content)
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = top.sywyar.pixivdownload.core.web.HttpParameterError.class)))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "409", value = "batch.action-changed")
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "500", value = "batch.clear-failed")
    @PostMapping("/queue/clear-candidates")
    public ResponseEntity<ClearResult> clearCandidates(
            @Parameter(schema = @Schema(pattern = "^[0-9a-f]{64}$")) @RequestParam String expectedCandidateSnapshot,
            HttpServletRequest request) {
        if (!expectedCandidateSnapshot.matches("[0-9a-f]{64}"))
            throw new top.sywyar.pixivdownload.core.web.HttpParameterException("query", "/expectedCandidateSnapshot", "invalid_value");
        int cleared = service.clearCandidates(ProgramAccess.identity(request).orElse(null), expectedCandidateSnapshot);
        if ("return=representation".equalsIgnoreCase(request.getHeader("Prefer")))
            return ResponseEntity.ok(new ClearResult(cleared));
        return ResponseEntity.noContent().build();
    }

    @Parameter(name = "Prefer", in = ParameterIn.HEADER, schema = @Schema(type = "string", allowableValues = "return=representation"))
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json", schema = @Schema(implementation = PacketGroups.Applied.class)))
    @ApiResponse(responseCode = "204", content = @Content)
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "404", value = "batch.not-found")
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "409", value = {"batch.credentials-required", "batch.not-idle", "batch.work-already-queued"})
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "500", value = "batch.retry-failed")
    @PostMapping("/queue/retry")
    public ResponseEntity<PacketGroups.Applied> retryQueue(HttpServletRequest request) {
        var result = service.retryFailed(ProgramAccess.identity(request).orElse(null));
        if ("return=representation".equalsIgnoreCase(request.getHeader("Prefer"))) return ResponseEntity.ok(result);
        return ResponseEntity.noContent().build();
    }

    public record Create(
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minLength = 1, maxLength = 200) String name,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, pattern = "[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}") String sourceType,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, minLength = 1, maxLength = 128) String activationToken,
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED, type = "object", implementation = java.util.Map.class,
                    additionalProperties = Schema.AdditionalPropertiesValue.TRUE) tools.jackson.databind.node.ObjectNode definition,
            @Schema(maxLength = 512) String proxy) {
        @Override public String toString() { return "BatchCreate[redacted]"; }
    }

    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = Create.class)))
    @Parameter(name = AcquisitionCredentialResolver.HEADER_NAME, in = ParameterIn.HEADER,
            schema = @Schema(type = "string", maxLength = AcquisitionCredentialResolver.MAX_LENGTH))
    @ApiResponse(responseCode = "202", useReturnTypeSchema = true,
            headers = @Header(name = "Location", required = true, schema = @Schema(type = "string", format = "uri-reference", example = "/api/download/batches/00000000-0000-4000-8000-000000000042")),
            links = @Link(name = "inspectBatch", operationRef = "#/paths/~1api~1download~1batches~1%7Bid%7D/get",
                    parameters = @LinkParameter(name = "id", expression = "$response.body#/id")))
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(allOf = RequestFieldError.class),
            schemaProperties = @SchemaProperty(name = "code", schema = @Schema(type = "string", allowableValues = ToolApiRequests.INVALID_TOOL_REQUEST))))
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(allOf = ApiErrorResponse.Basic.class),
            schemaProperties = @SchemaProperty(name = "code", schema = @Schema(type = "string", allowableValues = "batch.not-found"))))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(anyOf = {CapacityError.class, ApiErrorResponse.Basic.class})))
    @ApiResponse(responseCode = "413", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.BodyLimit.class)))
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "409", value = {"batch.capacity-exceeded", "batch.preparation-busy", "batch.stopping", "batch.work-in-candidate"})
    @KnownErrorCodes(status = "500", value = {"batch.operation-failed", "error.io"})
    @PostMapping(consumes = "application/json")
    public ResponseEntity<ManualBatchService.View> create(HttpServletRequest request) throws IOException {
        var body = ToolApiRequests.readStrictStrings(request, Create.class, BODY_LIMIT);
        if (body.definition() == null) throw new InputFieldException("/definition", "required");
        String credential = AcquisitionCredentialResolver.resolve(request.getHeader(AcquisitionCredentialResolver.HEADER_NAME));
        var command = new ManualBatchService.Request(body.name(), body.sourceType(), body.activationToken(),
                body.definition().toString(), body.proxy());
        var batch = service.create(command, credential, ProgramAccess.identity(request).orElse(null));
        return ResponseEntity.accepted().location(URI.create("/api/download/batches/" + batch.id()))
                .cacheControl(CacheControl.noStore()).body(batch);
    }
    @ApiResponse(responseCode = "200", useReturnTypeSchema = true,
            headers = @Header(name = "Cache-Control", required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.InvalidRequest.class)))
    @GetMapping public ResponseEntity<ManualBatchService.Queue> current(
            @RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "100") int limit,
            @RequestParam(defaultValue = "false") boolean finishedLast, HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.queue(offset, limit,
                ProgramAccess.identity(request).orElse(null), finishedLast));
    }

    @ApiResponse(responseCode = "204", content = @Content)
    @PostMapping("/queue/start") public ResponseEntity<Void> startQueue() {
        service.queuePaused(false);
        return ResponseEntity.noContent().build();
    }

    @ApiResponse(responseCode = "204", content = @Content)
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "500", value = "batch.stop-failed")
    @PostMapping("/queue/pause") public ResponseEntity<Void> pauseQueue() {
        service.queuePaused(true);
        return ResponseEntity.noContent().build();
    }

    @Schema(minProperties = 1)
    public static final class SettingsUpdate {
        @com.fasterxml.jackson.annotation.JsonSetter(nulls = com.fasterxml.jackson.annotation.Nulls.FAIL)
        @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED, minimum = "1", maximum = "16") public Integer concurrency;
        @com.fasterxml.jackson.annotation.JsonSetter(nulls = com.fasterxml.jackson.annotation.Nulls.FAIL)
        @Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED, minimum = "0", maximum = "3600000") public Long intervalMs;
    }

    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = SettingsUpdate.class)))
    @ApiResponse(responseCode = "204", content = @Content)
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.InvalidRequest.class)))
    @ApiResponse(responseCode = "413", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.BodyLimit.class)))
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "500", value = "batch.settings-save-failed")
    @PutMapping(value = "/queue/settings", consumes = "application/json")
    public ResponseEntity<Void> settings(HttpServletRequest request) throws IOException {
        var input = ToolApiRequests.read(request, SettingsUpdate.class, 16 * 1024);
        service.updateSettings(input.concurrency, input.intervalMs);
        return ResponseEntity.noContent().build();
    }

    @ApiResponse(responseCode = "200", content = @Content(mediaType = "text/event-stream", schema = @Schema(type = "string")))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "409", value = "batch.stream-capacity")
    @GetMapping(value = "/events", produces = "text/event-stream")
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter events(
            @RequestHeader(value = "Last-Event-ID", required = false) String cursor, HttpServletRequest request) {
        return service.events(cursor, ProgramAccess.identity(request).orElse(null));
    }
    @ApiResponse(responseCode = "200", useReturnTypeSchema = true,
            headers = @Header(name = "Cache-Control", required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(allOf = ApiErrorResponse.Basic.class),
            schemaProperties = @SchemaProperty(name = "code", schema = @Schema(type = "string", allowableValues = "batch.not-found"))))
    @GetMapping("/{id}") public ResponseEntity<ManualBatchService.View> get(@PathVariable UUID id, HttpServletRequest request) {
        authorize(id, request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.get(id));
    }
    @ApiResponse(responseCode = "200", useReturnTypeSchema = true,
            headers = @Header(name = "Cache-Control", required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.InvalidRequest.class)))
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(allOf = ApiErrorResponse.Basic.class),
            schemaProperties = @SchemaProperty(name = "code", schema = @Schema(type = "string", allowableValues = "batch.not-found"))))
    @Parameter(name = "offset", in = ParameterIn.QUERY,
            schema = @Schema(type = "integer", format = "int32", defaultValue = "0", minimum = "0"))
    @Parameter(name = "limit", in = ParameterIn.QUERY,
            schema = @Schema(type = "integer", format = "int32", defaultValue = "100", minimum = "1", maximum = "200"))
    @Parameter(name = "finishedLast", in = ParameterIn.QUERY, schema = @Schema(type = "boolean", defaultValue = "false"))
    @Parameter(name = "category", in = ParameterIn.QUERY, schema = @Schema(type = "string",
            allowableValues = {"completed", "skipped", "failed", "cancelled", "paused", "active", "pending"}))
    @Parameter(name = "exportOrder", in = ParameterIn.QUERY, schema = @Schema(type = "boolean", defaultValue = "false"))
    @GetMapping("/{id}/items") public ResponseEntity<ManualBatchService.Items> items(@PathVariable UUID id,
            @RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "100") int limit,
            @RequestParam(defaultValue = "false") boolean finishedLast, @RequestParam(required = false) String category,
            @RequestParam(defaultValue = "false") boolean exportOrder,
            HttpServletRequest request) {
        authorize(id, request);
        var filter = category(category);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.items(id, offset, limit, finishedLast, filter, exportOrder));
    }
    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(allOf = ApiErrorResponse.Basic.class),
            schemaProperties = @SchemaProperty(name = "code", schema = @Schema(type = "string", allowableValues = "batch.not-found"))))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "409", value = "batch.action-changed")
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "500", value = "batch.stop-failed")
    @PostMapping("/{id}/pause") public ManualBatchService.View pause(@PathVariable UUID id, HttpServletRequest request) {
        authorize(id, request); return service.stop(id, true);
    }
    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(allOf = ApiErrorResponse.Basic.class),
            schemaProperties = @SchemaProperty(name = "code", schema = @Schema(type = "string", allowableValues = "batch.not-found"))))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "409", value = "batch.action-changed")
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "500", value = "batch.stop-failed")
    @PostMapping("/{id}/cancel") public ManualBatchService.View cancel(@PathVariable UUID id, HttpServletRequest request) {
        authorize(id, request); return service.stop(id, false);
    }
    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(allOf = ApiErrorResponse.Basic.class),
            schemaProperties = @SchemaProperty(name = "code", schema = @Schema(type = "string", allowableValues = "batch.not-found"))))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "409", value = {"batch.not-idle", "batch.cancelled", "batch.credentials-required", "batch.work-already-queued"})
    @PostMapping("/{id}/resume") public ManualBatchService.View resume(@PathVariable UUID id, HttpServletRequest request) {
        authorize(id, request); return service.resume(id, false, ProgramAccess.identity(request).orElse(null));
    }
    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(allOf = ApiErrorResponse.Basic.class),
            schemaProperties = @SchemaProperty(name = "code", schema = @Schema(type = "string", allowableValues = "batch.not-found"))))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "409", value = {"batch.not-idle", "batch.cancelled", "batch.no-failed-work", "batch.credentials-required", "batch.work-already-queued"})
    @PostMapping("/{id}/retry") public ManualBatchService.View retry(@PathVariable UUID id, HttpServletRequest request) {
        authorize(id, request); return service.resume(id, true, ProgramAccess.identity(request).orElse(null));
    }
    public record Credentials(@Schema(requiredMode = Schema.RequiredMode.REQUIRED, minimum = "0") int expectedRun) {}
    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = Credentials.class)))
    @Parameter(name = AcquisitionCredentialResolver.HEADER_NAME, in = ParameterIn.HEADER,
            schema = @Schema(type = "string", maxLength = AcquisitionCredentialResolver.MAX_LENGTH))
    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(anyOf = {ToolApiRequests.InvalidRequest.class, ApiErrorResponse.Basic.class})))
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(allOf = ApiErrorResponse.Basic.class),
            schemaProperties = @SchemaProperty(name = "code", schema = @Schema(type = "string", allowableValues = "batch.not-found"))))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "413", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.BodyLimit.class)))
    @KnownErrorCodes(status = "400", value = {"schedule.error.credential-fixed", "schedule.error.credential-policy-unavailable"})
    @KnownErrorCodes(status = "409", value = {"batch.not-idle", "batch.cancelled", "batch.action-changed", "schedule.error.credential-policy-publication-changed"})
    @AcquisitionCredentialBinding.ExplicitOnly
    @PutMapping(value = "/{id}/credentials", consumes = "application/json")
    public ManualBatchService.View credentials(@PathVariable UUID id, HttpServletRequest request) throws IOException {
        authorize(id, request);
        var body = ToolApiRequests.read(request, Credentials.class, 16 * 1024);
        String credential = AcquisitionCredentialResolver.resolve(request.getHeader(AcquisitionCredentialResolver.HEADER_NAME));
        return service.credentials(id, body.expectedRun(), credential);
    }
    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = ManualBatchService.Resolve.class)))
    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.InvalidRequest.class)))
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(allOf = ApiErrorResponse.Basic.class),
            schemaProperties = @SchemaProperty(name = "code", schema = @Schema(type = "string", allowableValues = "batch.not-found"))))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "413", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.BodyLimit.class)))
    @KnownErrorCodes(status = "409", value = {"batch.not-idle", "batch.cancelled", "batch.action-changed"})
    @PostMapping(value = "/{id}/resolve", consumes = "application/json")
    public ManualBatchService.View resolve(@PathVariable UUID id, HttpServletRequest request) throws IOException {
        authorize(id, request);
        return service.resolve(id, ToolApiRequests.readStrictStrings(request, ManualBatchService.Resolve.class, 16 * 1024));
    }
    @ApiResponse(responseCode = "204", content = @Content)
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(allOf = ApiErrorResponse.Basic.class),
            schemaProperties = @SchemaProperty(name = "code", schema = @Schema(type = "string", allowableValues = "batch.not-found"))))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.InvalidRequest.class)))
    @KnownErrorCodes(status = "409", value = {"batch.not-idle", "batch.action-changed"})
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable UUID id, @RequestParam(required = false) Long expectedCandidateRevision,
                                       HttpServletRequest request) {
        authorize(id, request);
        service.delete(id, expectedCandidateRevision);
        return ResponseEntity.noContent().build();
    }

    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey.class)))
    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.InvalidRequest.class)))
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "413", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.BodyLimit.class)))
    @KnownErrorCodes(status = "404", value = "batch.not-found")
    @KnownErrorCodes(status = "409", value = {"batch.not-idle", "batch.cancelled", "batch.work-started", "batch.action-changed",
            "batch.credentials-required", "batch.work-already-queued"})
    @ApiResponse(responseCode = "204", content = @Content)
    @PostMapping(value = "/{id}/items/{action}", consumes = "application/json")
    public ResponseEntity<ManualBatchService.View> item(@PathVariable UUID id,
            @Parameter(schema = @Schema(allowableValues = {"pause", "resume", "retry", "cancel", "delete"})) @PathVariable String action,
            HttpServletRequest request) throws IOException {
        authorize(id, request);
        var work = ToolApiRequests.readStrictStrings(request, top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey.class, 16 * 1024);
        return service.item(id, work, ManualBatchService.ItemAction.valueOf(action.toUpperCase(Locale.ROOT)),
                        ProgramAccess.identity(request).orElse(null))
                .map(ResponseEntity::ok).orElseGet(() -> ResponseEntity.noContent().build());
    }

    private static ManualBatchService.WorkCategory category(String category) {
        return category == null ? null : java.util.Arrays.stream(ManualBatchService.WorkCategory.values())
                .filter(value -> value.name().toLowerCase(Locale.ROOT).equals(category)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("category"));
    }

    @ApiResponse(responseCode = "200", useReturnTypeSchema = true,
            headers = @Header(name = "Cache-Control", required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @Parameter(name = "offset", in = ParameterIn.QUERY, schema = @Schema(defaultValue = "0", minimum = "0"))
    @Parameter(name = "limit", in = ParameterIn.QUERY, schema = @Schema(defaultValue = "100", minimum = "1", maximum = "200"))
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.InvalidRequest.class)))
    @GetMapping("/groups")
    public ResponseEntity<PacketGroups.Page> groups(@RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "100") int limit, @RequestParam(defaultValue = "false") boolean finishedLast,
            HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.groups(offset, limit, finishedLast,
                ProgramAccess.identity(request).orElse(null)));
    }

    @ApiResponse(responseCode = "200", useReturnTypeSchema = true,
            headers = @Header(name = "Cache-Control", required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "404", value = "batch.not-found")
    @Parameter(name = "offset", in = ParameterIn.QUERY, schema = @Schema(defaultValue = "0", minimum = "0"))
    @Parameter(name = "limit", in = ParameterIn.QUERY, schema = @Schema(defaultValue = "100", minimum = "1", maximum = "200"))
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.InvalidRequest.class)))
    @GetMapping("/groups/{id}/packets")
    public ResponseEntity<PacketGroups.Members> groupPackets(@PathVariable UUID id, @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "100") int limit, HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.groupPackets(id, offset, limit,
                ProgramAccess.identity(request).orElse(null)));
    }

    @ApiResponse(responseCode = "200", useReturnTypeSchema = true,
            headers = @Header(name = "Cache-Control", required = true, schema = @Schema(type = "string", allowableValues = "no-store")))
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "404", value = "batch.not-found")
    @Parameter(name = "offset", in = ParameterIn.QUERY, schema = @Schema(defaultValue = "0", minimum = "0"))
    @Parameter(name = "limit", in = ParameterIn.QUERY, schema = @Schema(defaultValue = "100", minimum = "1", maximum = "200"))
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ToolApiRequests.InvalidRequest.class)))
    @Parameter(name = "category", in = ParameterIn.QUERY, schema = @Schema(type = "string",
            allowableValues = {"completed", "skipped", "failed", "cancelled", "paused", "active", "pending"}))
    @Parameter(name = "finishedLast", in = ParameterIn.QUERY, schema = @Schema(type = "boolean", defaultValue = "false"))
    @Parameter(name = "exportOrder", in = ParameterIn.QUERY, schema = @Schema(type = "boolean", defaultValue = "false"))
    @GetMapping("/groups/{id}/items")
    public ResponseEntity<PacketGroups.Works> groupItems(@PathVariable UUID id, @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "100") int limit, @RequestParam(defaultValue = "false") boolean finishedLast,
            @RequestParam(required = false) String category, @RequestParam(defaultValue = "false") boolean exportOrder,
            HttpServletRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.groupItems(id, offset, limit,
                finishedLast, category(category), exportOrder, ProgramAccess.identity(request).orElse(null)));
    }

    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "404", value = "batch.not-found")
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "500", value = "batch.stop-failed")
    @PostMapping("/groups/{id}/pause")
    public PacketGroups.Applied groupPause(@PathVariable UUID id, HttpServletRequest request) {
        return service.groupAction(id, PacketGroups.Action.PAUSE, ProgramAccess.identity(request).orElse(null), null);
    }

    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "404", value = "batch.not-found")
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "409", value = {"batch.work-already-queued", "batch.credentials-required", "batch.not-idle"})
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "500", value = "batch.resume-failed")
    @PostMapping("/groups/{id}/resume")
    public PacketGroups.Applied groupResume(@PathVariable UUID id, HttpServletRequest request) {
        return service.groupAction(id, PacketGroups.Action.RESUME, ProgramAccess.identity(request).orElse(null), null);
    }

    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "404", value = "batch.not-found")
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "409", value = "batch.action-changed")
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "500", value = "batch.stop-failed")
    @PostMapping("/groups/{id}/cancel")
    public PacketGroups.Applied groupCancel(@PathVariable UUID id,
            @Parameter(schema = @Schema(pattern = "^[0-9a-f]{64}$")) @RequestParam(required = false) String expectedMembers,
            HttpServletRequest request) {
        return service.groupAction(id, PacketGroups.Action.CANCEL, ProgramAccess.identity(request).orElse(null), expectedMembers);
    }

    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "404", value = "batch.not-found")
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "409", value = {"batch.work-already-queued", "batch.credentials-required", "batch.not-idle"})
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "500", value = "batch.retry-failed")
    @PostMapping("/groups/{id}/retry")
    public PacketGroups.Applied groupRetry(@PathVariable UUID id, HttpServletRequest request) {
        return service.groupAction(id, PacketGroups.Action.RETRY, ProgramAccess.identity(request).orElse(null), null);
    }

    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "404", value = "batch.not-found")
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "409", value = {"batch.clear-active", "batch.action-changed"})
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "500", value = "batch.delete-failed")
    @DeleteMapping("/groups/{id}")
    public PacketGroups.Applied groupDelete(@PathVariable UUID id,
            @Parameter(schema = @Schema(pattern = "^[0-9a-f]{64}$")) @RequestParam(required = false) String expectedMembers,
            HttpServletRequest request) {
        return service.groupAction(id, PacketGroups.Action.DELETE, ProgramAccess.identity(request).orElse(null), expectedMembers);
    }

    @Parameter(name = AcquisitionCredentialResolver.HEADER_NAME, in = ParameterIn.HEADER,
            schema = @Schema(type = "string", maxLength = AcquisitionCredentialResolver.MAX_LENGTH))
    @ApiResponse(responseCode = "200", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(anyOf = {RequestFieldError.class, ApiErrorResponse.Basic.class})))
    @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "404", value = "batch.not-found")
    @ApiResponse(responseCode = "500", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @KnownErrorCodes(status = "500", value = "batch.credentials-save-failed")
    @AcquisitionCredentialBinding.ExplicitOnly
    @PutMapping("/groups/{id}/credentials")
    public PacketGroups.Applied groupCredentials(@PathVariable UUID id, HttpServletRequest request) {
        return service.groupCredentials(id, AcquisitionCredentialResolver.resolve(request.getHeader(AcquisitionCredentialResolver.HEADER_NAME)),
                ProgramAccess.identity(request).orElse(null));
    }

    private void authorize(UUID id, HttpServletRequest request) {
        service.authorize(id, ProgramAccess.identity(request).orElse(null));
    }

    @ExceptionHandler({IllegalArgumentException.class, tools.jackson.core.JacksonException.class})
    public ResponseEntity<ApiErrorResponse> invalid(Exception failure, Locale locale, HttpServletRequest request) {
        String path = request.getRequestURI();
        if (failure instanceof tools.jackson.core.JacksonException binding && !binding.getPath().isEmpty()) {
            String field = binding.getPath().getFirst().getPropertyName();
            var known = path.endsWith("/queue/settings") ? java.util.Set.of("intervalMs", "concurrency")
                    : path.endsWith("/queue/submit") ? java.util.Set.of("candidates", "requireAll")
                    : path.endsWith("/batches") ? java.util.Set.of("sourceType", "name", "activationToken", "proxy", "definition")
                    : java.util.Set.of();
            if (field != null && known.contains(field)) failure = new InputFieldException("/" + field, "type");
        }
        if (failure instanceof InputFieldException invalid)
            return ResponseEntity.badRequest().body(new RequestFieldError(ToolApiRequests.INVALID_TOOL_REQUEST,
                    messages.get(locale, "tools.api.invalid-request", BODY_LIMIT), invalid.field(), invalid.reason()));
        boolean batchBody = path.endsWith("/batches") || path.endsWith("/queue/submit")
                || path.endsWith("/queue/enqueue") || path.endsWith("/queue/membership");
        return requests.invalid(failure, locale, batchBody ? BODY_LIMIT : 16 * 1024);
    }
    @ExceptionHandler(ScheduleManagementException.class)
    public ResponseEntity<ApiErrorResponse> credentialPolicyError(ScheduleManagementException failure, Locale locale) {
        return ResponseEntity.status(failure.code() == ScheduleManagementException.Code.CONFLICT ? 409 : 400)
                .body(ApiErrorResponse.of(failure.messageCode(), messages.getOrDefault(locale, failure.messageCode(),
                        failure.defaultMessage(), failure.messageArgs())));
    }

    public record CapacityError(String code, String error, int capacity, boolean autoReclaim) implements ApiErrorResponse {}
    public record ReceiptLimitError(String code, String error, UUID packetId, int receiptLimit) implements ApiErrorResponse {}

    @ExceptionHandler(ManualBatchService.ControlFailed.class)
    public ResponseEntity<ApiErrorResponse> controlFailed(ManualBatchService.ControlFailed failure, Locale locale) {
        String code = failure.getMessage();
        return ResponseEntity.internalServerError().body(ApiErrorResponse.of(code, messages.get(locale, code)));
    }

    @ExceptionHandler(PacketStore.ReceiptLimitExceeded.class)
    public ResponseEntity<ReceiptLimitError> receiptLimit(PacketStore.ReceiptLimitExceeded failure, Locale locale) {
        String code = failure.getMessage();
        int limit = PacketStore.MAX_RECEIPTS;
        return ResponseEntity.status(409).body(new ReceiptLimitError(code, messages.get(locale, code, Integer.toString(limit)),
                failure.packetId, limit));
    }

    @ExceptionHandler(ManualBatchService.CapacityExceeded.class)
    public ResponseEntity<CapacityError> capacity(ManualBatchService.CapacityExceeded failure, Locale locale) {
        String code = failure.getMessage();
        return ResponseEntity.status(409).body(new CapacityError(code, messages.get(locale, code),
                failure.settings.capacity(), failure.settings.autoReclaim()));
    }

    @ExceptionHandler({IllegalStateException.class, NoSuchElementException.class})
    public ResponseEntity<ApiErrorResponse> rejected(RuntimeException failure, Locale locale) {
        if (failure instanceof top.sywyar.pixivdownload.core.database.DatabaseUnavailableException)
            return ResponseEntity.status(503).body(ApiErrorResponse.of("DATABASE_UNAVAILABLE",
                    messages.get(locale, "plugin.recovery.database-unavailable")));
        String code = failure.getMessage();
        boolean known = code != null && code.matches("batch\\.[a-z.-]{1,80}");
        if (!known) code = "batch.operation-failed";
        int status = !known ? 500 : failure instanceof NoSuchElementException ? 404 : 409;
        return ResponseEntity.status(status).body(ApiErrorResponse.of(code, messages.getOrDefault(locale, code,
                messages.get(locale, "desktop.ui.action.failed"))));
    }
}
