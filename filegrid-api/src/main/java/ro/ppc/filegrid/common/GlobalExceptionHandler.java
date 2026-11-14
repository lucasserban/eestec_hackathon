package ro.ppc.filegrid.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import ro.ppc.filegrid.bulkhead.BulkheadFullException;
import ro.ppc.filegrid.storage.StorageUnavailableException;
import ro.ppc.filegrid.trace.TraceContext;

import java.net.URI;
import java.util.Map;

/** Uniform RFC 7807 problem responses, always carrying the trace id. */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ProblemDetail> handleApi(ApiException e) {
        if (e.status().is5xxServerError()) {
            log.error("API error {}: {}", e.code(), e.getMessage());
        }
        return build(e.status(), e.code(), e.getMessage(), e.details());
    }

    @ExceptionHandler(BulkheadFullException.class)
    public ResponseEntity<ProblemDetail> handleBulkhead(BulkheadFullException e) {
        ResponseEntity<ProblemDetail> r = build(HttpStatus.TOO_MANY_REQUESTS, "CATEGORY_SATURATED", e.getMessage(),
                Map.of("category", e.category().name()));
        return ResponseEntity.status(r.getStatusCode()).header("Retry-After", "1").body(r.getBody());
    }

    @ExceptionHandler(StorageUnavailableException.class)
    public ResponseEntity<ProblemDetail> handleStorage(StorageUnavailableException e) {
        log.warn("Storage unavailable: {}", e.getMessage());
        ResponseEntity<ProblemDetail> r = build(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE", e.getMessage(), e.details());
        return ResponseEntity.status(r.getStatusCode()).header("Retry-After", "2").body(r.getBody());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> handleValidation(MethodArgumentNotValidException e) {
        String msg = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + ": " + f.getDefaultMessage())
                .reduce((a, b) -> a + "; " + b).orElse("Validation failed");
        return build(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", msg, Map.of());
    }

    @ExceptionHandler({MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class,
            HttpMediaTypeNotSupportedException.class, IllegalArgumentException.class})
    public ResponseEntity<ProblemDetail> handleBadRequest(Exception e) {
        return build(HttpStatus.BAD_REQUEST, "BAD_REQUEST", e.getMessage(), Map.of());
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ProblemDetail> handleMethod(HttpRequestMethodNotSupportedException e) {
        return build(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", e.getMessage(), Map.of());
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ProblemDetail> handleNoResource(NoResourceFoundException e) {
        return build(HttpStatus.NOT_FOUND, "NOT_FOUND", "No such endpoint", Map.of());
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ProblemDetail> handleTooLarge(MaxUploadSizeExceededException e) {
        return build(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                "File too large for single-shot upload; use the resumable /api/v1/uploads API", Map.of());
    }

    @ExceptionHandler(AsyncRequestTimeoutException.class)
    public ResponseEntity<ProblemDetail> handleAsyncTimeout(AsyncRequestTimeoutException e) {
        return build(HttpStatus.SERVICE_UNAVAILABLE, "TIMEOUT", "Request processing timed out", Map.of());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleAny(Exception e) {
        log.error("Unhandled error", e);
        return build(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "Unexpected server error", Map.of());
    }

    static ResponseEntity<ProblemDetail> build(HttpStatus status, String code, String message, Map<String, Object> details) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, message);
        pd.setTitle(status.getReasonPhrase());
        pd.setType(URI.create("https://filegrid.ppc.ro/problems/" + code.toLowerCase().replace('_', '-')));
        pd.setProperty("code", code);
        String traceId = TraceContext.traceId();
        if (traceId != null) pd.setProperty("traceId", traceId);
        if (details != null && !details.isEmpty()) pd.setProperty("details", details);
        return ResponseEntity.status(status).body(pd);
    }
}
