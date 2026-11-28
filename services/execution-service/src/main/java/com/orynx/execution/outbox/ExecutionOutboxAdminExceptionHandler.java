package com.orynx.execution.outbox;

import com.orynx.execution.observability.ExecutionObservabilitySanitizer;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@RestControllerAdvice(assignableTypes = ExecutionOutboxAdminController.class)
public class ExecutionOutboxAdminExceptionHandler {

    @ExceptionHandler(ExecutionOutboxAdminExceptions.UnauthorizedException.class)
    public ResponseEntity<Map<String, Object>> handleUnauthorized(
            ExecutionOutboxAdminExceptions.UnauthorizedException ex, HttpServletRequest req) {
        return build(HttpStatus.UNAUTHORIZED, ex.getMessage(), req);
    }

    @ExceptionHandler(ExecutionOutboxAdminExceptions.ForbiddenException.class)
    public ResponseEntity<Map<String, Object>> handleForbidden(
            ExecutionOutboxAdminExceptions.ForbiddenException ex, HttpServletRequest req) {
        return build(HttpStatus.FORBIDDEN, ex.getMessage(), req);
    }

    @ExceptionHandler(ExecutionOutboxAdminExceptions.EventNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNotFound(
            ExecutionOutboxAdminExceptions.EventNotFoundException ex, HttpServletRequest req) {
        return build(HttpStatus.NOT_FOUND, ex.getMessage(), req);
    }

    @ExceptionHandler(ExecutionOutboxAdminExceptions.EventNotReplayableException.class)
    public ResponseEntity<Map<String, Object>> handleConflict(
            ExecutionOutboxAdminExceptions.EventNotReplayableException ex, HttpServletRequest req) {
        return build(HttpStatus.CONFLICT, ex.getMessage(), req);
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<Map<String, Object>> handleBadRequest(Exception ex, HttpServletRequest req) {
        return build(HttpStatus.BAD_REQUEST, ExecutionObservabilitySanitizer.safeErrorMessage(ex), req);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidation(MethodArgumentNotValidException ex, HttpServletRequest req) {
        String msg = ex.getBindingResult().getFieldErrors().stream()
                .map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
                .findFirst()
                .orElse("Invalid request payload");
        return build(HttpStatus.BAD_REQUEST, msg, req);
    }

    private ResponseEntity<Map<String, Object>> build(HttpStatus status, String message, HttpServletRequest req) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", status.value());
        body.put("error", message);
        body.put("path", req != null ? req.getRequestURI() : "");
        return ResponseEntity.status(status).body(body);
    }
}
