package top.sywyar.pixivdownload;

import top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import top.sywyar.pixivdownload.common.web.HttpJsonInput;
import top.sywyar.pixivdownload.web.HttpParameterBinding;
import top.sywyar.pixivdownload.core.web.AcquisitionCredentialBinding;
import top.sywyar.pixivdownload.core.web.HttpParameterError;
import top.sywyar.pixivdownload.core.web.HttpParameterException;
import top.sywyar.pixivdownload.core.archive.UnsupportedArchiveFormatException;
import top.sywyar.pixivdownload.setup.AuthFilter.ProgramCredentialError;
import top.sywyar.pixivdownload.setup.ProgramAccess;
import top.sywyar.pixivdownload.core.web.MissingProgramPermissionException;
import top.sywyar.pixivdownload.core.work.query.WorkSelectionException;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.core.io.Resource;
import org.springframework.http.converter.ResourceHttpMessageConverter;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.core.MethodParameter;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolation;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.web.server.ResponseStatusException;
import top.sywyar.pixivdownload.core.asset.StagedFileDeletion.UnsafeDeletionPathException;
import top.sywyar.pixivdownload.i18n.AppMessages;
import top.sywyar.pixivdownload.i18n.LocalizedException;
import top.sywyar.pixivdownload.plugin.api.download.queue.QueueNotAcceptingException;
import top.sywyar.pixivdownload.plugin.api.web.ApiErrorResponse;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxException;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxFailure;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.service.WorkDeletionException;
import top.sywyar.pixivdownload.core.work.service.WorkVisibilityDeniedException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@RestControllerAdvice
@Slf4j
@RequiredArgsConstructor
public class GlobalExceptionHandler implements ResponseBodyAdvice<Object> {
    public static final String INVALID_PARAMETER = "error.request.param.invalid";

    @Override
    public boolean supports(MethodParameter method, Class<? extends HttpMessageConverter<?>> converter) {
        return JacksonJsonHttpMessageConverter.class.isAssignableFrom(converter)
                || ResourceHttpMessageConverter.class.isAssignableFrom(converter);
    }

    @Override
    public Object beforeBodyWrite(Object body, MethodParameter method, MediaType media,
                                  Class<? extends HttpMessageConverter<?>> converter,
                                  ServerHttpRequest request, ServerHttpResponse response) {
        // MVC sets 416 and Content-Range for an unsatisfiable Range but still passes the original resource to the converter.
        if (body instanceof Resource && response instanceof ServletServerHttpResponse fileResponse
                && fileResponse.getServletResponse().getStatus() == 416) {
            response.getHeaders().remove(org.springframework.http.HttpHeaders.CONTENT_TYPE);
            response.getHeaders().setContentLength(0);
            return null;
        }
        if (body instanceof ApiErrorResponse failure && JacksonJsonHttpMessageConverter.class.isAssignableFrom(converter)
                && response instanceof ServletServerHttpResponse servlet && servlet.getServletResponse().getStatus() == 400
                && request instanceof ServletServerHttpRequest http) {
            return HttpParameterBinding.withLocation(failure, http.getServletRequest(), messages, LocaleContextHolder.getLocale());
        }
        if (body == null && JacksonJsonHttpMessageConverter.class.isAssignableFrom(converter)
                && response instanceof ServletServerHttpResponse servlet
                && servlet.getServletResponse().getStatus() == 404
                && request instanceof ServletServerHttpRequest http
                && http.getServletRequest().getRequestURI().startsWith(http.getServletRequest().getContextPath() + "/api/")) {
            return error("error.request.not-found", messages.get(LocaleContextHolder.getLocale(), "error.request.not-found"));
        }
        return body;
    }

    private final AppMessages messages;
    private final java.util.EnumMap<WorkStorageUnavailableException.Reason, StorageOutage> storageOutages =
            new java.util.EnumMap<>(WorkStorageUnavailableException.Reason.class);

    private static final class StorageOutage {
        long occurrences;
        long lastWarning;
    }

    private synchronized long reportStorageOutage(WorkStorageUnavailableException.Reason reason, long now) {
        var outage = storageOutages.computeIfAbsent(reason, ignored -> new StorageOutage());
        outage.occurrences++;
        if (outage.occurrences == 1 || now - outage.lastWarning >= java.util.concurrent.TimeUnit.SECONDS.toNanos(30)) {
            outage.lastWarning = now;
            return outage.occurrences;
        }
        return 0;
    }

    @ExceptionHandler(top.sywyar.pixivdownload.core.work.directory.DirectoryTemplateException.class)
    public ResponseEntity<ApiErrorResponse> handleDirectoryTemplate(
            top.sywyar.pixivdownload.core.work.directory.DirectoryTemplateException failure, Locale locale) {
        String code = "directory-template." + failure.reason();
        log.warn("Download directory rejected: reason={}", failure.reason());
        return ResponseEntity.badRequest().body(error(code, messages.get(locale, code, failure.variable())));
    }

    @ExceptionHandler(top.sywyar.pixivdownload.core.database.DatabaseBusyException.class)
    public ResponseEntity<ApiErrorResponse> handleDatabaseBusy(Locale locale) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(error(
                top.sywyar.pixivdownload.core.database.DatabaseBusyException.CODE, messages.get(locale, "error.database.busy")));
    }

    @ExceptionHandler(top.sywyar.pixivdownload.core.database.DatabaseUnavailableException.class)
    public ResponseEntity<ApiErrorResponse> handleDatabaseUnavailable(Locale locale) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(error("DATABASE_UNAVAILABLE",
                messages.get(locale, "plugin.recovery.database-unavailable")));
    }

    @ExceptionHandler(UnsupportedArchiveFormatException.class)
    public ResponseEntity<ApiErrorResponse> handleArchiveFormat(UnsupportedArchiveFormatException failure, Locale locale) {
        String code = UnsupportedArchiveFormatException.CODE;
        log.warn(logMessage("error.log.request.failed", messages.getForLog(code, failure.format())));
        return ResponseEntity.badRequest().body(error(code, messages.get(locale, code, failure.format())));
    }

    @ExceptionHandler(LocalizedException.class)
    public ResponseEntity<ApiErrorResponse> handleLocalized(LocalizedException e, Locale locale) {
        String message = messages.getOrDefault(locale, e.getMessageCode(), e.getDefaultMessage(), e.getMessageArgs());
        String logDetail = messages.getForLog(e.getMessageCode(), e.getMessageArgs());
        log.warn(logMessage("error.log.request.failed", logDetail));
        if (e instanceof ProgramAccess.MissingPermission missing)
            return ResponseEntity.status(e.getStatus()).body(new ProgramCredentialError("auth.program.forbidden", message, missing.permission()));
        return ResponseEntity.status(e.getStatus()).body(error(e.getMessageCode(), message));
    }

    @ExceptionHandler(MissingProgramPermissionException.class)
    public ResponseEntity<ApiErrorResponse> handlePluginPermission(
            MissingProgramPermissionException e, Locale locale) {
        return handleLocalized(new ProgramAccess.MissingPermission(e.permission()), locale);
    }

    @ExceptionHandler(WorkSelectionException.class)
    public ResponseEntity<ApiErrorResponse> handleUnconfirmedSelection(Locale locale) {
        String code = "work.selection.confirm-all";
        return ResponseEntity.badRequest().body(error(code, messages.get(locale, code)));
    }

    @ExceptionHandler(WorkVisibilityDeniedException.class)
    public ResponseEntity<ApiErrorResponse> handleWorkVisibilityDenied(
            WorkVisibilityDeniedException e, Locale locale) {
        String code = e.workType() == WorkType.NOVEL
                ? "guest.invite.novel.forbidden"
                : "guest.invite.forbidden";
        String fallback = e.workType() == WorkType.NOVEL
                ? "该小说不在你的可见范围内"
                : "该作品不在你的可见范围内";
        String message = messages.getOrDefault(locale, code, fallback);
        String logDetail = messages.getForLog(code);
        log.warn(logMessage("error.log.request.failed",
                logDetail + " [workType=" + e.workType() + ", workId=" + e.workId() + "]"));
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(code, message));
    }

    @ExceptionHandler(WorkDeletionException.class)
    public ResponseEntity<ApiErrorResponse> handleWorkDeletion(
            WorkDeletionException e, Locale locale) {
        String typeName = workTypeName(locale, e.workType());
        String logTypeName = messages.getForLog("work.type." + e.workType().name().toLowerCase(Locale.ROOT));
        String code = switch (e.reason()) {
            case LOCAL_FILE_DELETE_FAILED -> "work.delete.file-failed";
            case INCOMPLETE_FILE_OWNERSHIP -> "work.delete.ownership-incomplete";
        };
        String message = messages.get(locale, code, typeName, e.workId());
        log.warn(logMessage("error.log.request.failed", messages.getForLog(code, logTypeName, e.workId())));
        return ResponseEntity.status(HttpStatus.CONFLICT).body(error(code, message));
    }

    @ExceptionHandler(UnsafeDeletionPathException.class)
    public ResponseEntity<ApiErrorResponse> handleUnsafeDeletionPath(
            UnsafeDeletionPathException e, Locale locale) {
        String message = messages.getOrDefault(
                locale,
                "work.delete.path-unsafe",
                "删除目标路径不安全，已中止文件与数据库清理，请检查下载目录");
        String logDetail = messages.getForLog("work.delete.path-unsafe") + " [path=" + e.path() + "]";
        log.warn(logMessage("error.log.request.failed", logDetail));
        return ResponseEntity.status(HttpStatus.CONFLICT).body(error("work.delete.path-unsafe", message));
    }

    @ExceptionHandler(QueueNotAcceptingException.class)
    public ResponseEntity<ApiErrorResponse> handleQueueNotAccepting(
            QueueNotAcceptingException e, Locale locale) {
        String message = messages.getOrDefault(locale, "plugin.unavailable.quiesced",
                "插件正在停用中，暂时不可用，请稍后重试");
        String logDetail = messages.getForLog("plugin.unavailable.quiesced");
        log.warn(logMessage("error.log.request.failed", logDetail + " [queueType=" + e.queueType() + "]"));
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(error("plugin.unavailable.quiesced", message));
    }

    @ExceptionHandler(TaskRejectedException.class)
    public ResponseEntity<ApiErrorResponse> handleQueueFull(
            TaskRejectedException e, Locale locale) {
        String message = messages.getOrDefault(locale, "task.queue.full",
                "任务排队已满，请稍后重试");
        String logDetail = messages.getForLog("task.queue.full");
        log.warn(logMessage("error.log.request.failed", logDetail));
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(error("task.queue.full", message));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiErrorResponse> handleResponseStatus(ResponseStatusException e, Locale locale) {
        String detail = fallbackLogDetail(e.getReason(), e.getStatusCode().toString());
        log.warn(logMessage("error.log.request.failed", detail));
        String messageCode = switch (e.getStatusCode().value()) {
            case 400 -> INVALID_PARAMETER;
            case 401 -> "auth.unauthorized";
            case 403 -> "error.request.security";
            case 404 -> "error.request.not-found";
            case 405 -> "http.status.405";
            case 429 -> "auth.too-many-requests";
            default -> "error.unexpected";
        };
        return ResponseEntity.status(e.getStatusCode())
                .body(error("http.status." + e.getStatusCode().value(), messages.get(locale, messageCode)));
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<ApiErrorResponse> handleNotFound(Exception e, Locale locale) {
        log.debug(logMessage("error.log.request.not-found", fallbackLogDetail(e.getMessage(), e.getClass().getSimpleName())));
        String message = messages.getOrDefault(locale, "error.request.not-found", "请求的资源不存在");
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error("error.request.not-found", message));
    }

    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<ApiErrorResponse> handleSecurity(SecurityException e, Locale locale) {
        log.warn(logMessage("error.log.security.failed", fallbackLogDetail(e.getMessage(), e.getClass().getSimpleName())));
        return ResponseEntity.badRequest().body(error("error.request.security",
                messages.get(locale, "error.request.security")));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<?> handleValidation(MethodArgumentNotValidException e, Locale locale) {
        String message = buildValidationMessage(e, locale, false);
        String logDetail = buildValidationMessage(e, messages.currentLocale(), true);
        log.warn(logMessage("error.log.request.param.validation-failed", logDetail));
        var first = e.getBindingResult().getFieldError();
        if (first != null) {
            boolean body = e.getParameter().hasParameterAnnotation(RequestBody.class);
            String field = body ? HttpJsonInput.pointer(first) : first.getField();
            return ResponseEntity.badRequest().body(new HttpParameterError("error.request.validation", message,
                    body ? "body" : "query", field, validationReason(first)));
        }
        return ResponseEntity.badRequest().body(error("error.request.validation", message));
    }

    /**
     * 上传文件超过 {@code spring.servlet.multipart.max-*} 硬上限：返回受控的 413，而不是 Tomcat 原始错误页。
     * 比 {@link MultipartException} 更具体，Spring 会优先匹配本处理器。
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiErrorResponse> handleMaxUpload(MaxUploadSizeExceededException e, Locale locale) {
        String message = messages.getOrDefault(locale, "error.upload.too-large", "上传文件过大");
        log.warn(logMessage("error.log.request.failed", fallbackLogDetail(e.getMessage(), e.getClass().getSimpleName())));
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(error("error.upload.too-large", message));
    }

    /** 其它 multipart 解析失败（请求体损坏 / 非 multipart 等）：返回受控的 400。 */
    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<ApiErrorResponse> handleMultipart(MultipartException e, Locale locale) {
        String message = messages.getOrDefault(locale, "error.upload.invalid", "上传请求格式错误");
        log.warn(logMessage("error.log.request.failed", fallbackLogDetail(e.getMessage(), e.getClass().getSimpleName())));
        return ResponseEntity.badRequest().body(error("error.upload.invalid", message));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<?> handleUnreadable(HttpMessageNotReadableException e, Locale locale) {
        if (e.getCause() instanceof tools.jackson.core.JacksonException binding) {
            String field = HttpJsonInput.pointer(binding);
            if (field != null) return parameter("error.request.body.invalid", "body", field, HttpJsonInput.reason(binding), locale);
        }
        String message = messages.getOrDefault(locale, "error.request.body.invalid", "请求体格式错误");
        log.warn(logMessage("error.log.request.body.parse-failed", fallbackLogDetail(e.getMessage(), e.getClass().getSimpleName())));
        return ResponseEntity.badRequest().body(error("error.request.body.invalid", message));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiErrorResponse> handleMethod(HttpRequestMethodNotSupportedException failure, Locale locale) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).headers(failure.getHeaders())
                .contentType(MediaType.APPLICATION_JSON).body(error("http.status.405", messages.get(locale, "http.status.405")));
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<Void> notAcceptable(HttpMediaTypeNotAcceptableException failure) {
        return ResponseEntity.status(406).headers(failure.getHeaders()).build();
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiErrorResponse> handleMediaType(HttpMediaTypeNotSupportedException failure, Locale locale) {
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE).headers(failure.getHeaders())
                .contentType(MediaType.APPLICATION_JSON).body(error("http.status.415", messages.get(locale, "http.status.415")));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiErrorResponse> handleIllegalArgument(IllegalArgumentException e, Locale locale) {
        String rawMessage = e.getMessage();
        String message = messages.getOrDefault(locale, INVALID_PARAMETER, "请求参数错误");
        log.warn(logMessage("error.log.request.failed", fallbackLogDetail(rawMessage, e.getClass().getSimpleName())));
        return ResponseEntity.badRequest().body(error(INVALID_PARAMETER, message));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<HttpParameterError> handleMissingParameter(
            MissingServletRequestParameterException e, Locale locale) {
        return parameter(INVALID_PARAMETER, "query", e.getParameterName(), "required", locale);
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<HttpParameterError> handleMissingHeader(MissingRequestHeaderException e, Locale locale) {
        return parameter(INVALID_PARAMETER, "header", e.getHeaderName(), "required", locale);
    }

    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<HttpParameterError> handleMissingPart(MissingServletRequestPartException e, Locale locale) {
        return parameter(INVALID_PARAMETER, "part", e.getRequestPartName(), "required", locale);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<HttpParameterError> handleMismatch(MethodArgumentTypeMismatchException e, Locale locale) {
        return parameter(HttpParameterBinding.mismatch(e, INVALID_PARAMETER, messages, locale));
    }

    @ExceptionHandler(HttpParameterException.class)
    public ResponseEntity<HttpParameterError> handleParameter(HttpParameterException e, Locale locale) {
        return parameter(INVALID_PARAMETER, e.in(), e.field(), e.reason(), locale);
    }

    private ResponseEntity<HttpParameterError> parameter(String code, String in, String field, String reason, Locale locale) {
        return parameter(HttpParameterBinding.error(code, in, field, reason, messages, locale));
    }

    private ResponseEntity<HttpParameterError> parameter(HttpParameterError error) {
        log.warn("HTTP input rejected: code={} in={} reason={}", error.code(), error.in(), error.reason());
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(error);
    }

    @ExceptionHandler(WorkStorageUnavailableException.class)
    public ResponseEntity<ApiErrorResponse> handleWorkStorageUnavailable(WorkStorageUnavailableException failure, Locale locale) {
        long count = reportStorageOutage(failure.reason(), System.nanoTime());
        if (count > 0) log.warn("WORK_STORAGE_UNAVAILABLE reason={} scheme={} occurrences={}", failure.reason(), failure.scheme(), count);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(error("WORK_STORAGE_UNAVAILABLE", messages.get(locale, "work.storage.unavailable")));
    }

    @ExceptionHandler(UncheckedIOException.class)
    public ResponseEntity<ApiErrorResponse> handleUncheckedIOException(UncheckedIOException failure, Locale locale) {
        if (failure.getCause() instanceof WorkStorageUnavailableException unavailable)
            return handleWorkStorageUnavailable(unavailable, locale);
        return handleGeneric(failure, locale);
    }

    @ExceptionHandler(IOException.class)
    public ResponseEntity<?> handleIOException(IOException e, Locale locale) {
        if (e instanceof top.sywyar.pixivdownload.core.web.ResponseStreamAbortedException) {
            // 内容 owner 已记录中止原因；响应通常已提交，这里只结束连接，不重复记录堆栈。
            log.debug("Streaming response aborted by its owner: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
        }
        if (isClientDisconnect(e)) {
            log.debug(logMessage("error.log.client-disconnected",
                    fallbackLogDetail(e.getMessage(), e.getClass().getSimpleName())));
            return ResponseEntity.noContent().build();
        }
        String message = messages.getOrDefault(locale, "error.io", "服务器读写失败，请稍后重试");
        log.error(logMessage("error.log.io.exception", fallbackLogDetail(e.getMessage(), e.getClass().getSimpleName())), e);
        return ResponseEntity.internalServerError().body(error("error.io", message));
    }

    /**
     * 转发给 Pixiv 的上游请求返回非 2xx（如 Cookie 失效时的 401、作品不存在的 404）。
     * 这是预期内的运营状况而非未处理 bug，因此 WARN 记录、向调用方返回 502 + 可读提示，
     * 不再落到 {@link #handleGeneric} 的 ERROR「未处理的异常」+ 500。
     */
    @ExceptionHandler(RestClientResponseException.class)
    public ResponseEntity<ApiErrorResponse> handleUpstream(RestClientResponseException e, HttpServletRequest request, Locale locale) {
        return upstreamFailure(e.getStatusCode().value(), request, locale, bodySnippet(e.getResponseBodyAsString()));
    }

    @ExceptionHandler(top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException.class)
    public ResponseEntity<ApiErrorResponse> handleAcquisitionCredentials(
            top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException failure, Locale locale) {
        log.warn("Acquisition request paused: credentials unavailable");
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", Long.toString(Math.max(1, failure.retryAfterMillis() / 1000)))
                .body(error("ACQUISITION_CREDENTIALS_UNAVAILABLE",
                        messages.get(locale, "error.acquisition.credentials-unavailable")));
    }

    @ExceptionHandler(PixivAjaxException.class)
    public ResponseEntity<ApiErrorResponse> handlePixivAjax(PixivAjaxException e, HttpServletRequest request, Locale locale) {
        if (e.failure() == PixivAjaxFailure.RESPONSE_TOO_LARGE) {
            String message = messages.getOrDefault(locale, "error.pixiv.response.too-large",
                    "Pixiv 响应超过安全大小上限，已拒绝处理");
            log.warn(logMessage("error.log.request.failed", e.getMessage()));
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(error("error.pixiv.response.too-large", message));
        }
        if (e.failure() != PixivAjaxFailure.HTTP_STATUS) {
            return handleGeneric(e, locale);
        }
        return upstreamFailure(e.statusCode(), request, locale, "<body unavailable>");
    }

    private ResponseEntity<ApiErrorResponse> upstreamFailure(int status, HttpServletRequest request, Locale locale, String bodyForLog) {
        boolean authIssue = status == 401 || status == 403;
        String code = authIssue ? "error.pixiv.upstream.unauthorized" : "error.pixiv.upstream.failed";
        String message;
        // 匿名请求没有凭据可失效，错误码不变，只换成能指导调用方的原因。
        if (authIssue && AcquisitionCredentialBinding.anonymous(request)) {
            message = messages.getOrDefault(locale, "error.pixiv.upstream.unauthorized.anonymous",
                    "Pixiv 拒绝了匿名请求。请指定有权访问该内容的 Cookie 后重试。");
        } else if (authIssue) {
            message = messages.getOrDefault(locale, code,
                    "Pixiv 拒绝了请求：登录 Cookie 可能已失效或无权访问该内容，请重新获取并保存 Cookie 后重试。");
        } else {
            message = messages.getOrDefault(locale, code, "请求 Pixiv 失败（HTTP {0}），请稍后重试。", status);
        }
        log.warn(logMessage("error.log.pixiv.upstream", status, bodyForLog));
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(error(code, message));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleGeneric(Exception e, Locale locale) {
        String message = messages.getOrDefault(locale, "error.unexpected", "发生未处理异常");
        log.error(logMessage("error.log.unexpected.exception"), e);
        return ResponseEntity.internalServerError().body(error("error.unexpected", message));
    }

    private String buildValidationMessage(MethodArgumentNotValidException e, Locale locale, boolean forLog) {
        return e.getBindingResult().getFieldErrors().stream()
                .map(fe -> fe.getField() + ": " + resolveFieldMessage(fe, locale, forLog))
                .collect(Collectors.joining("; "));
    }

    private String resolveFieldMessage(FieldError fieldError, Locale locale, boolean forLog) {
        if (fieldError.isBindingFailure()) {
            return forLog ? messages.getForLog("error.request.field.type", fieldError.getField())
                    : messages.get(locale, "error.request.field.type", fieldError.getField());
        }
        String code = extractValidationMessageCode(fieldError);
        if (code != null) {
            return forLog
                    ? messages.getForLog(code)
                    : messages.getOrDefault(locale, code, fieldError.getDefaultMessage());
        }
        if (forLog) {
            return messages.getForLog(fieldError);
        }
        return messages.get(locale, fieldError);
    }

    private static String validationReason(FieldError error) {
        if (error.isBindingFailure()) return "type";
        return switch (error.getCode()) {
            case "NotNull", "NotBlank", "NotEmpty" -> "required";
            case null, default -> "invalid_value";
        };
    }

    private String extractValidationMessageCode(FieldError fieldError) {
        try {
            ConstraintViolation<?> violation = fieldError.unwrap(ConstraintViolation.class);
            String template = violation.getMessageTemplate();
            if (template != null && template.length() > 2 && template.startsWith("{") && template.endsWith("}")) {
                return template.substring(1, template.length() - 1);
            }
        } catch (IllegalArgumentException ignored) {
            // Non-Bean-Validation errors may not carry a ConstraintViolation source.
        }
        return null;
    }

    private String fallbackLogDetail(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private String workTypeName(Locale locale, WorkType workType) {
        return switch (workType) {
            case ARTWORK -> messages.getOrDefault(locale, "work.type.artwork", "作品");
            case NOVEL -> messages.getOrDefault(locale, "work.type.novel", "小说");
        };
    }

    /** 上游响应体可能很长，日志里截断到 300 字符即可定位问题。 */
    private String bodySnippet(String body) {
        if (body == null || body.isBlank()) {
            return "<empty>";
        }
        String trimmed = body.strip();
        return trimmed.length() <= 300 ? trimmed : trimmed.substring(0, 300) + "…";
    }

    private boolean isClientDisconnect(IOException e) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = e;
        while (current != null && visited.add(current)) {
            if (current instanceof AsyncRequestNotUsableException
                    || "org.apache.catalina.connector.ClientAbortException".equals(current.getClass().getName())) {
                return true;
            }
            String message = current.getMessage();
            if (message != null) {
                String normalized = message.toLowerCase(Locale.ROOT);
                if (normalized.contains("broken pipe")
                        || normalized.contains("connection reset")
                        || normalized.contains("connection was aborted")
                        || normalized.contains("connection aborted")
                        || normalized.contains("forcibly closed")
                        || message.contains("你的主机中的软件中止")
                        || message.contains("远程主机强迫关闭")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private String logMessage(String code, Object... args) {
        return messages.getForLog(code, args);
    }

    private static ApiErrorResponse error(String code, String message) {
        return ApiErrorResponse.of(code, message);
    }
}
