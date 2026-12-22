package com.orynx.orchestrator.common.exception;

import com.orynx.orchestrator.common.response.ApiErrorResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class GlobalExceptionHandlerMediaTypeTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    private MockHttpServletRequest request() {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/workflows/1/executions");
        req.addHeader("X-Request-ID", "req-test-415");
        return req;
    }

    @Test
    void unsupportedMediaTypeReturns415() {
        var ex = new HttpMediaTypeNotSupportedException(MediaType.TEXT_PLAIN, List.of(MediaType.APPLICATION_JSON));
        ResponseEntity<ApiErrorResponse> res = handler.handleUnsupportedMediaType(ex, request());
        assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, res.getStatusCode());
        assertNotNull(res.getBody());
        assertEquals(415, res.getBody().getStatus());
        assertEquals("/api/v1/workflows/1/executions", res.getBody().getPath());
        assertEquals("req-test-415", res.getBody().getRequestId());
    }

    @Test
    void missingContentTypeReturns415() {
        var ex = new HttpMediaTypeNotSupportedException("Content-Type is not supported");
        ResponseEntity<ApiErrorResponse> res = handler.handleUnsupportedMediaType(ex, request());
        assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, res.getStatusCode());
        assertNotNull(res.getBody());
        assertEquals(415, res.getBody().getStatus());
    }

    @Test
    void methodNotAllowedReturns405() {
        var ex = new HttpRequestMethodNotSupportedException("DELETE", List.of("GET", "POST"));
        ResponseEntity<ApiErrorResponse> res = handler.handleMethodNotAllowed(ex, request());
        assertEquals(HttpStatus.METHOD_NOT_ALLOWED, res.getStatusCode());
        assertNotNull(res.getBody());
        assertEquals(405, res.getBody().getStatus());
    }

    @Test
    void notAcceptableReturns406() {
        var ex = new HttpMediaTypeNotAcceptableException(List.of(MediaType.APPLICATION_JSON));
        ResponseEntity<ApiErrorResponse> res = handler.handleNotAcceptable(ex, request());
        assertEquals(HttpStatus.NOT_ACCEPTABLE, res.getStatusCode());
        assertNotNull(res.getBody());
        assertEquals(406, res.getBody().getStatus());
    }
}
