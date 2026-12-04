package com.orynx.memory.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Enforces JWT/JWKS + Redis revocation authentication on user-facing {@code /api/v1/memory/**}
 * endpoints and fail-closed constant-time {@code X-Service-Auth} authentication on
 * {@code /api/v1/memory/internal/**} endpoints.
 */
@Component
@Slf4j
public class MemoryAuthFilter extends OncePerRequestFilter {

    public static final String SERVICE_AUTH_HEADER = "X-Service-Auth";
    public static final String INTERNAL_PREFIX = "/api/v1/memory/internal/";

    private final MemoryJwtService jwtService;
    private final String serviceAuthToken;

    public MemoryAuthFilter(
            MemoryJwtService jwtService,
            @Value("${orynx.internal.service-auth-token:}") String serviceAuthToken
    ) {
        this.jwtService = jwtService;
        this.serviceAuthToken = serviceAuthToken != null ? serviceAuthToken.trim() : "";
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return "/actuator/health".equals(path) || path.startsWith("/actuator/health/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String path = request.getRequestURI();
        if (path.startsWith(INTERNAL_PREFIX)) {
            String provided = request.getHeader(SERVICE_AUTH_HEADER);
            if (!isValidServiceToken(provided)) {
                writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized internal service request");
                return;
            }
            filterChain.doFilter(request, response);
            return;
        }

        String authHeader = request.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, "Missing or invalid Authorization header");
            return;
        }

        String token = authHeader.substring(7).trim();
        if (token.isEmpty()) {
            writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, "Empty bearer token");
            return;
        }

        try {
            Claims claims = jwtService.parseAndValidateToken(token);
            Long userId = MemoryJwtService.extractUserId(claims);
            MemoryUserContext.set(userId, token);
            filterChain.doFilter(request, response);
        } catch (MemoryJwtService.RevocationUnavailableException ex) {
            log.warn("Rejecting memory request: revocation store unavailable");
            writeJsonError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Authentication service temporarily unavailable");
        } catch (JwtException | IllegalArgumentException ex) {
            log.warn("Rejecting memory request due to invalid JWT: {}", ex.getMessage());
            writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, "Invalid or expired token");
        } finally {
            MemoryUserContext.clear();
        }
    }

    private boolean isValidServiceToken(String provided) {
        if (serviceAuthToken.isEmpty() || provided == null || provided.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                serviceAuthToken.getBytes(StandardCharsets.UTF_8),
                provided.trim().getBytes(StandardCharsets.UTF_8)
        );
    }

    private void writeJsonError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"status\":" + status + ",\"message\":\"" + message + "\"}");
    }
}
