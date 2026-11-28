package com.orynx.auth.auth;

import com.orynx.auth.security.AuthSecurityExceptions;
import com.orynx.auth.security.AuthSecurityMetrics;
import com.orynx.auth.security.TokenRevocationService;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;

@Component
@Slf4j
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtService jwtService;
    private final CustomUserDetailsService customUserDetailsService;
    private final TokenRevocationService tokenRevocationService;
    private final AuthSecurityMetrics metrics;

    @Autowired
    public JwtAuthenticationFilter(
            JwtService jwtService,
            CustomUserDetailsService customUserDetailsService,
            @Autowired(required = false) TokenRevocationService tokenRevocationService,
            @Autowired(required = false) AuthSecurityMetrics metrics
    ) {
        this.jwtService = jwtService;
        this.customUserDetailsService = customUserDetailsService;
        this.tokenRevocationService = tokenRevocationService;
        this.metrics = metrics;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String authHeader = request.getHeader("Authorization");

        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            filterChain.doFilter(request, response);
            return;
        }

        String token = authHeader.substring(7).trim();
        if (token.isEmpty()) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Invalid or expired token");
            return;
        }

        try {
            Claims claims = jwtService.parseAndValidateClaims(token);
            String email = claims.getSubject();
            Long userId = JwtService.extractUserIdFromClaims(claims);
            String jti = claims.getId();
            Date iatDate = claims.getIssuedAt();
            Instant issuedAt = iatDate != null ? iatDate.toInstant() : null;

            if (tokenRevocationService != null && tokenRevocationService.isTokenRevoked(jti, userId, email, issuedAt)) {
                if (metrics != null) {
                    metrics.recordAuthorizationFailure("revoked_token");
                }
                writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Token has been revoked");
                return;
            }

            if (email != null && SecurityContextHolder.getContext().getAuthentication() == null) {
                UserDetails userDetails = customUserDetailsService.loadUserByUsername(email);
                if (!userDetails.isEnabled()) {
                    if (metrics != null) {
                        metrics.recordAuthorizationFailure("invalid_token");
                    }
                    writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Invalid or expired token");
                    return;
                }
                UsernamePasswordAuthenticationToken authToken = new UsernamePasswordAuthenticationToken(
                        userDetails, null, userDetails.getAuthorities()
                );
                authToken.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
                SecurityContextHolder.getContext().setAuthentication(authToken);
            }
        } catch (AuthSecurityExceptions.AuthInfrastructureUnavailableException ex) {
            writeError(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Authentication service temporarily unavailable");
            return;
        } catch (JwtException | IllegalArgumentException | UsernameNotFoundException ex) {
            if (metrics != null) {
                metrics.recordAuthorizationFailure("invalid_token");
            }
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "Invalid or expired token");
            return;
        }

        filterChain.doFilter(request, response);
    }

    private void writeError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(
                "{\"success\":false,\"message\":\"" + message + "\",\"data\":null}"
        );
    }
}
