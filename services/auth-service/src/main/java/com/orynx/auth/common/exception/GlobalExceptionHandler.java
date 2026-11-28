package com.orynx.auth.common.exception;

import com.orynx.auth.common.response.ApiResponse;
import com.orynx.auth.security.AuthSecurityExceptions;
import com.orynx.auth.security.AuthSecurityMetrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
@Slf4j
public class GlobalExceptionHandler {

    @Autowired(required = false)
    private AuthSecurityMetrics metrics;

    @ExceptionHandler(AuthSecurityExceptions.InvalidCredentialsException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public ApiResponse<String> handleInvalidCredentials(AuthSecurityExceptions.InvalidCredentialsException ex) {
        return ApiResponse.<String>builder()
                .success(false)
                .message("Invalid email or password")
                .data(null)
                .build();
    }

    @ExceptionHandler(AuthSecurityExceptions.LoginThrottledException.class)
    public ResponseEntity<ApiResponse<String>> handleThrottled(AuthSecurityExceptions.LoginThrottledException ex) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(ex.getRetryAfterSeconds()))
                .body(ApiResponse.<String>builder()
                        .success(false)
                        .message(ex.getMessage())
                        .data(null)
                        .build());
    }

    @ExceptionHandler(AuthSecurityExceptions.DuplicateEmailException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ApiResponse<String> handleDuplicateEmail(AuthSecurityExceptions.DuplicateEmailException ex) {
        return ApiResponse.<String>builder()
                .success(false)
                .message(ex.getMessage())
                .data(null)
                .build();
    }

    @ExceptionHandler({
            AuthSecurityExceptions.PasswordPolicyViolationException.class,
            IllegalArgumentException.class,
            HttpMessageNotReadableException.class
    })
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<String> handleBadRequest(Exception ex) {
        String message = ex instanceof HttpMessageNotReadableException
                ? "Malformed request body"
                : ex.getMessage();
        return ApiResponse.<String>builder()
                .success(false)
                .message(message)
                .data(null)
                .build();
    }

    @ExceptionHandler({AuthSecurityExceptions.ForbiddenOperationException.class, AccessDeniedException.class})
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public ApiResponse<String> handleForbidden(Exception ex) {
        if (metrics != null) {
            metrics.recordAuthorizationFailure("forbidden");
        }
        String message = ex instanceof AccessDeniedException ? "Access denied" : ex.getMessage();
        return ApiResponse.<String>builder()
                .success(false)
                .message(message)
                .data(null)
                .build();
    }

    @ExceptionHandler(AuthSecurityExceptions.UserNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ApiResponse<String> handleUserNotFound(AuthSecurityExceptions.UserNotFoundException ex) {
        return ApiResponse.<String>builder()
                .success(false)
                .message(ex.getMessage())
                .data(null)
                .build();
    }

    @ExceptionHandler(AuthSecurityExceptions.AuthInfrastructureUnavailableException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public ApiResponse<String> handleInfraUnavailable(AuthSecurityExceptions.AuthInfrastructureUnavailableException ex) {
        return ApiResponse.<String>builder()
                .success(false)
                .message("Authentication service temporarily unavailable")
                .data(null)
                .build();
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<String> handleValidationException(MethodArgumentNotValidException ex) {
        String errorMessage = ex.getBindingResult().getFieldError() != null
                ? ex.getBindingResult().getFieldError().getDefaultMessage()
                : "Validation failed";
        return ApiResponse.<String>builder()
                .success(false)
                .message(errorMessage)
                .data(null)
                .build();
    }

    @ExceptionHandler(NoResourceFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ApiResponse<String> handleNoResourceFound(NoResourceFoundException ex) {
        return ApiResponse.<String>builder()
                .success(false)
                .message("Resource not found")
                .data(null)
                .build();
    }

    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public ApiResponse<String> handleGenericException(Exception ex) {
        log.error("Unhandled exception in auth-service: {}", ex.getClass().getSimpleName());
        return ApiResponse.<String>builder()
                .success(false)
                .message("Internal server error")
                .data(null)
                .build();
    }
}
