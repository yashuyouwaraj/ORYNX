package com.orynx.orchestrator.common.exception;

import com.orynx.orchestrator.agent.AgentConflictException;
import com.orynx.orchestrator.agent.AgentNotFoundException;
import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.memory.MemoryConflictException;
import com.orynx.orchestrator.memory.MemoryNotFoundException;
import com.orynx.orchestrator.memory.MemoryServiceUnavailableException;
import com.orynx.orchestrator.memory.MemoryValidationException;
import com.orynx.orchestrator.capability.CapabilityConflictException;
import com.orynx.orchestrator.capability.CapabilityNotFoundException;
import com.orynx.orchestrator.capability.CapabilityValidationException;
import com.orynx.orchestrator.common.response.ApiErrorResponse;
import com.orynx.orchestrator.hitl.HumanWaitConflictException;
import com.orynx.orchestrator.hitl.HumanWaitNotFoundException;
import com.orynx.orchestrator.hitl.HumanWaitValidationException;
import com.orynx.orchestrator.form.FormTriggerConflictException;
import com.orynx.orchestrator.form.FormTriggerNotFoundException;
import com.orynx.orchestrator.form.FormValidationException;
import com.orynx.orchestrator.connector.ConnectorConflictException;
import com.orynx.orchestrator.connector.ConnectorNotFoundException;
import com.orynx.orchestrator.connector.ConnectorUnauthorizedException;
import com.orynx.orchestrator.connector.ConnectorValidationException;
import com.orynx.orchestrator.webhook.WebhookTriggerConflictException;
import com.orynx.orchestrator.webhook.WebhookTriggerNotFoundException;
import com.orynx.orchestrator.webhook.WebhookUnauthorizedException;
import com.orynx.orchestrator.webhook.WebhookValidationException;
import com.orynx.orchestrator.httptrigger.HttpTriggerException;
import com.orynx.orchestrator.coordination.admission.WorkflowAdmissionException;
import com.orynx.orchestrator.outbox.OutboxAdminForbiddenException;
import com.orynx.orchestrator.outbox.OutboxEventNotFoundException;
import com.orynx.orchestrator.outbox.OutboxEventNotReplayableException;
import com.orynx.orchestrator.schedule.ScheduleAccessDeniedException;
import jakarta.persistence.OptimisticLockException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.mapping.PropertyReferenceException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.time.Instant;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(HttpTriggerException.class)
    public ResponseEntity<ApiErrorResponse> handleHttpTriggerException(HttpTriggerException ex, HttpServletRequest request) {
        return ResponseEntity.status(ex.getStatus()).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(ex.getStatus().value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(WorkflowAdmissionException.class)
    public ResponseEntity<ApiErrorResponse> handleWorkflowAdmission(WorkflowAdmissionException ex, HttpServletRequest request) {
        return ResponseEntity.status(ex.getHttpStatus())
                .header("Retry-After", String.valueOf(ex.getRetryAfterSeconds()))
                .body(
                        ApiErrorResponse.builder()
                                .timestamp(Instant.now().toString())
                                .status(ex.getHttpStatus().value())
                                .error(ex.getMessage())
                                .path(request.getRequestURI())
                                .requestId(request.getHeader("X-Request-ID"))
                                .build()
                );
    }

    @ExceptionHandler(AgentNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ResponseEntity<ApiErrorResponse> handleAgentNotFound(AgentNotFoundException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.NOT_FOUND.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(AgentConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ResponseEntity<ApiErrorResponse> handleAgentConflict(AgentConflictException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.CONFLICT.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(AgentValidationException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseEntity<ApiErrorResponse> handleAgentValidation(AgentValidationException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.BAD_REQUEST.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(MemoryNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ResponseEntity<ApiErrorResponse> handleMemoryNotFound(MemoryNotFoundException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.NOT_FOUND.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(MemoryConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ResponseEntity<ApiErrorResponse> handleMemoryConflict(MemoryConflictException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.CONFLICT.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(MemoryValidationException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseEntity<ApiErrorResponse> handleMemoryValidation(MemoryValidationException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.BAD_REQUEST.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(MemoryServiceUnavailableException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public ResponseEntity<ApiErrorResponse> handleMemoryServiceUnavailable(
            MemoryServiceUnavailableException ex,
            HttpServletRequest request
    ) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.SERVICE_UNAVAILABLE.value())
                        .error("Memory service is temporarily unavailable")
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(WorkflowNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ResponseEntity<ApiErrorResponse> handleWorkflowNotFound(WorkflowNotFoundException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.NOT_FOUND.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(UnauthorizedException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public ResponseEntity<ApiErrorResponse> handleUnauthorized(UnauthorizedException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.UNAUTHORIZED.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(OutboxAdminForbiddenException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public ResponseEntity<ApiErrorResponse> handleForbidden(OutboxAdminForbiddenException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.FORBIDDEN.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(OutboxEventNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ResponseEntity<ApiErrorResponse> handleOutboxNotFound(OutboxEventNotFoundException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.NOT_FOUND.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(OutboxEventNotReplayableException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ResponseEntity<ApiErrorResponse> handleOutboxNotReplayable(OutboxEventNotReplayableException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.CONFLICT.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(WorkflowVersionConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ResponseEntity<ApiErrorResponse> handleVersionConflict(WorkflowVersionConflictException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.CONFLICT.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(CapabilityNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ResponseEntity<ApiErrorResponse> handleCapabilityNotFound(CapabilityNotFoundException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.NOT_FOUND.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(CapabilityConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ResponseEntity<ApiErrorResponse> handleCapabilityConflict(CapabilityConflictException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.CONFLICT.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(CapabilityValidationException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseEntity<ApiErrorResponse> handleCapabilityValidation(CapabilityValidationException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.BAD_REQUEST.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(ConnectorNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ResponseEntity<ApiErrorResponse> handleConnectorNotFound(ConnectorNotFoundException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.NOT_FOUND.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(ConnectorConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ResponseEntity<ApiErrorResponse> handleConnectorConflict(ConnectorConflictException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.CONFLICT.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(ConnectorValidationException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseEntity<ApiErrorResponse> handleConnectorValidation(ConnectorValidationException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.BAD_REQUEST.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(ConnectorUnauthorizedException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public ResponseEntity<ApiErrorResponse> handleConnectorUnauthorized(ConnectorUnauthorizedException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.UNAUTHORIZED.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(WebhookTriggerNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ResponseEntity<ApiErrorResponse> handleWebhookNotFound(WebhookTriggerNotFoundException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.NOT_FOUND.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(WebhookTriggerConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ResponseEntity<ApiErrorResponse> handleWebhookConflict(WebhookTriggerConflictException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.CONFLICT.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(WebhookUnauthorizedException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public ResponseEntity<ApiErrorResponse> handleWebhookUnauthorized(WebhookUnauthorizedException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.UNAUTHORIZED.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(WebhookValidationException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseEntity<ApiErrorResponse> handleWebhookValidation(WebhookValidationException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.BAD_REQUEST.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(FormTriggerNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ResponseEntity<ApiErrorResponse> handleFormNotFound(FormTriggerNotFoundException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.NOT_FOUND.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(FormTriggerConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ResponseEntity<ApiErrorResponse> handleFormConflict(FormTriggerConflictException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.CONFLICT.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(FormValidationException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseEntity<ApiErrorResponse> handleFormValidation(FormValidationException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.BAD_REQUEST.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(HumanWaitNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ResponseEntity<ApiErrorResponse> handleHumanWaitNotFound(HumanWaitNotFoundException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.NOT_FOUND.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(HumanWaitConflictException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ResponseEntity<ApiErrorResponse> handleHumanWaitConflict(HumanWaitConflictException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.CONFLICT.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(HumanWaitValidationException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseEntity<ApiErrorResponse> handleHumanWaitValidation(HumanWaitValidationException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.BAD_REQUEST.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseEntity<ApiErrorResponse> handleValidation(MethodArgumentNotValidException ex, HttpServletRequest request) {
        String msg = ex.getBindingResult().getFieldErrors().stream()
                .map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
                .findFirst()
                .orElse("Invalid request payload");
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.BAD_REQUEST.value())
                        .error(msg)
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    @ResponseStatus(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
    public ResponseEntity<ApiErrorResponse> handleUnsupportedMediaType(
            HttpMediaTypeNotSupportedException ex,
            HttpServletRequest request
    ) {
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.UNSUPPORTED_MEDIA_TYPE.value())
                        .error("Unsupported Content-Type; expected application/json")
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    @ResponseStatus(HttpStatus.METHOD_NOT_ALLOWED)
    public ResponseEntity<ApiErrorResponse> handleMethodNotAllowed(
            HttpRequestMethodNotSupportedException ex,
            HttpServletRequest request
    ) {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.METHOD_NOT_ALLOWED.value())
                        .error("HTTP method not allowed for this endpoint")
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    @ResponseStatus(HttpStatus.NOT_ACCEPTABLE)
    public ResponseEntity<ApiErrorResponse> handleNotAcceptable(
            HttpMediaTypeNotAcceptableException ex,
            HttpServletRequest request
    ) {
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.NOT_ACCEPTABLE.value())
                        .error("Requested response media type is not acceptable")
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseEntity<ApiErrorResponse> handleMalformedRequest(Exception ex, HttpServletRequest request) {
        String message = ex instanceof MethodArgumentTypeMismatchException mismatch
                ? "Invalid parameter value for '" + mismatch.getName() + "'"
                : "Malformed request body";
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.BAD_REQUEST.value())
                        .error(message)
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler({IllegalStateException.class, IllegalArgumentException.class, PropertyReferenceException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseEntity<ApiErrorResponse> handleBadRequest(RuntimeException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.BAD_REQUEST.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(NoResourceFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ResponseEntity<ApiErrorResponse> handleNoResourceFound(NoResourceFoundException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.NOT_FOUND.value())
                        .error("Resource not found")
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler({ObjectOptimisticLockingFailureException.class, OptimisticLockException.class})
    @ResponseStatus(HttpStatus.CONFLICT)
    public ResponseEntity<ApiErrorResponse> handleOptimisticLock(Exception ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.CONFLICT.value())
                        .error("Concurrent modification conflict; please refresh and retry")
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseEntity<ApiErrorResponse> handleDataIntegrity(DataIntegrityViolationException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.BAD_REQUEST.value())
                        .error("Request violates data integrity or length constraints")
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(ScheduleAccessDeniedException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    public ResponseEntity<ApiErrorResponse> handleAccessDenied(ScheduleAccessDeniedException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.FORBIDDEN.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }

    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public ResponseEntity<ApiErrorResponse> handleException(Exception ex, HttpServletRequest request){
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(
                ApiErrorResponse.builder()
                        .timestamp(Instant.now().toString())
                        .status(HttpStatus.INTERNAL_SERVER_ERROR.value())
                        .error(ex.getMessage())
                        .path(request.getRequestURI())
                        .requestId(request.getHeader("X-Request-ID"))
                        .build()
        );
    }
}
