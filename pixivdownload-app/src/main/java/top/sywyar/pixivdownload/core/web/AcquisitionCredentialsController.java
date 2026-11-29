package top.sywyar.pixivdownload.core.web;

import io.swagger.v3.oas.annotations.responses.ApiResponse;
import top.sywyar.pixivdownload.plugin.api.web.HttpApiGroup;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary;
import top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentityResolver;

import java.io.IOException;

/** 管理员的共享采集凭据库；HTTP 投影从不返回 secret。 */
@HttpApiGroup("core-credentials")
@RestController
@RequestMapping("/api/acquisition/credentials")
public final class AcquisitionCredentialsController {
    private static final Logger LOG = LoggerFactory.getLogger(AcquisitionCredentialsController.class);
    private final AcquisitionCredentialLibrary library;
    private final RequestOwnerIdentityResolver identities;
    private final top.sywyar.pixivdownload.i18n.AppMessages messages;
    public AcquisitionCredentialsController(AcquisitionCredentialLibrary library, RequestOwnerIdentityResolver identities,
                                            top.sywyar.pixivdownload.i18n.AppMessages messages) {
        this.library = library;
        this.identities = identities;
        this.messages = messages;
    }
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json",
            schema = @Schema(implementation = AcquisitionCredentialLibrary.Snapshot.class),
            examples = @io.swagger.v3.oas.annotations.media.ExampleObject(value = """
                    {"revision":"1111111111111111111111111111111111111111111111111111111111111111","entries":[{"id":"primary","name":"Pixiv","enabled":true}],"defaultId":"primary"}
                    """)))
    @ApiResponse(responseCode = "503", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @GetMapping
    public ResponseEntity<?> read(HttpServletRequest request) throws IOException {
        if (!allowed(request, "credentials.read")) return failure(403, "CREDENTIAL_FORBIDDEN");
        try { return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(library.read()); }
        catch (IOException failure) { return failure(503, "CREDENTIAL_IO"); }
    }
    @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true, content = @Content(
            mediaType = "application/json", schema = @Schema(implementation = AcquisitionCredentialLibrary.Update.class),
            examples = @io.swagger.v3.oas.annotations.media.ExampleObject(value = """
                    {"revision":"1111111111111111111111111111111111111111111111111111111111111111","entries":[{"id":"primary","name":"Pixiv","enabled":true,"secret":""}],"defaultId":"primary"}
                    """)))
    @ApiResponse(responseCode = "200", content = @Content(mediaType = "application/json",
            schema = @Schema(implementation = AcquisitionCredentialLibrary.Snapshot.class),
            examples = @io.swagger.v3.oas.annotations.media.ExampleObject(value = """
                    {"revision":"1111111111111111111111111111111111111111111111111111111111111111","entries":[{"id":"primary","name":"Pixiv","enabled":true}],"defaultId":"primary"}
                    """)))
    @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "413", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @ApiResponse(responseCode = "503", content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiErrorResponse.Basic.class)))
    @PutMapping(consumes = "application/json")
    public ResponseEntity<?> save(HttpServletRequest request) throws IOException {
        if (!allowed(request, "credentials.write")) return failure(403, "CREDENTIAL_FORBIDDEN");
        if (request.getContentLengthLong() > AcquisitionCredentialLibrary.MAX_BYTES) return failure(413, "CREDENTIAL_LIMIT");
        byte[] bytes = request.getInputStream().readNBytes(AcquisitionCredentialLibrary.MAX_BYTES + 1);
        try {
            if (bytes.length > AcquisitionCredentialLibrary.MAX_BYTES) return failure(413, "CREDENTIAL_LIMIT");
            var saved = library.save(AcquisitionCredentialLibrary.parse(bytes));
            LOG.info("Acquisition credential library saved: count={} defaultSet={}", saved.entries().size(), saved.defaultId() != null);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(saved);
        } catch (AcquisitionCredentialLibrary.Conflict conflict) {
            return failure(409, "CREDENTIAL_CONFLICT");
        } catch (IllegalArgumentException | tools.jackson.core.JacksonException invalid) {
            return failure(400, "CREDENTIAL_INVALID");
        } catch (IOException failure) {
            LOG.warn("Acquisition credential library save failed: errorType={}", failure.getClass().getSimpleName());
            return failure(503, "CREDENTIAL_IO");
        } finally { java.util.Arrays.fill(bytes, (byte) 0); }
    }
    private boolean allowed(HttpServletRequest request, String permission) {
        return top.sywyar.pixivdownload.setup.ProgramAccess.identity(request)
                .map(identity -> identity.permits("core", permission))
                .orElseGet(() -> identities.isAdminAuthenticated(request));
    }

    private ResponseEntity<?> failure(int status, String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(ApiErrorResponse.of(code, messages.get(status == 503 ? "error.io" : "error.request.param.invalid")));
    }
}
