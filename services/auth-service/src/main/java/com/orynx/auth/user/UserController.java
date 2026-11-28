package com.orynx.auth.user;

import com.orynx.auth.auth.JwtService;
import com.orynx.auth.common.constants.ApiConstants;
import com.orynx.auth.common.response.ApiResponse;
import com.orynx.auth.security.TokenRevocationService;
import com.orynx.auth.user.dto.LoginRequest;
import com.orynx.auth.user.dto.RegisterRequest;
import io.jsonwebtoken.Claims;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.Date;

@RestController
@RequestMapping(ApiConstants.USERS)
@RequiredArgsConstructor
public class UserController {

    private final UserService userService;
    private final JwtService jwtService;
    private final TokenRevocationService tokenRevocationService;

    @PostMapping("/register")
    public ApiResponse<UserResponse> register(
            @Valid @RequestBody RegisterRequest request
    ) {
        User user = userService.register(request);

        return ApiResponse.<UserResponse>builder()
                .success(true)
                .message("User registered successfully")
                .data(UserResponse.from(user))
                .build();
    }

    @PostMapping("/login")
    public ApiResponse<String> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest
    ) {
        String clientIp = httpRequest != null ? httpRequest.getRemoteAddr() : null;
        String token = userService.login(request, clientIp);

        return ApiResponse.<String>builder()
                .success(true)
                .message("Login successful")
                .data(token)
                .build();
    }

    @PostMapping("/logout")
    public ApiResponse<String> logout(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorizationHeader
    ) {
        if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ")) {
            throw new IllegalArgumentException("Missing Bearer token for logout");
        }
        String token = authorizationHeader.substring(7).trim();
        Claims claims = jwtService.parseAndValidateClaims(token);
        String jti = claims.getId();
        Long userId = JwtService.extractUserIdFromClaims(claims);
        Date exp = claims.getExpiration();
        Instant expiresAt = exp != null ? exp.toInstant() : Instant.now().plusSeconds(3600);
        if (jti != null && !jti.isBlank()) {
            tokenRevocationService.revokeSingleToken(jti, userId, expiresAt, "USER_LOGOUT");
        } else if (userId != null) {
            tokenRevocationService.revokeAllUserTokens(userId, "user:" + userId, "USER_LOGOUT_NO_JTI");
        } else {
            throw new IllegalArgumentException("Token missing jti and userId cannot be revoked");
        }
        return ApiResponse.<String>builder()
                .success(true)
                .message("Logout successful")
                .data("Token revoked")
                .build();
    }

    @GetMapping("/profile")
    public ApiResponse<String> profile() {
        return ApiResponse.<String>builder()
                .success(true)
                .message("Protected route accessed")
                .data("Welcome to protected profile")
                .build();
    }

    @GetMapping("/admin")
    @PreAuthorize("hasRole('ADMIN')")
    public ApiResponse<String> adminRoute() {
        return ApiResponse.<String>builder()
                .success(true)
                .message("Admin route accessed")
                .data("Welcome Admin")
                .build();
    }

    @Getter
    @Builder
    @AllArgsConstructor
    public static class UserResponse {
        private final Long id;
        private final String email;
        private final String role;

        public static UserResponse from(User user) {
            return UserResponse.builder()
                    .id(user.getId())
                    .email(user.getEmail())
                    .role(user.getRole())
                    .build();
        }
    }
}
