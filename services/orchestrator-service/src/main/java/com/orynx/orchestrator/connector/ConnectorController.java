package com.orynx.orchestrator.connector;

import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.common.util.PaginationUtils;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
@RequestMapping("/api/v1/connectors")
@RequiredArgsConstructor
public class ConnectorController {

    private final ConnectorService connectorService;
    private final GoogleOAuthService googleOAuthService;
    private final MicrosoftOAuthService microsoftOAuthService;

    @GetMapping("/providers")
    public ResponseEntity<List<ConnectorDtos.ProviderDescriptorResponse>> listProviders() {
        return ResponseEntity.ok(connectorService.listProviders());
    }

    @GetMapping("/connections")
    public ResponseEntity<List<ConnectorDtos.ConnectionResponse>> listConnections(
            @RequestParam(value = "provider", required = false) ConnectorProviderType provider
    ) {
        return ResponseEntity.ok(connectorService.listConnections(UserContext.getUserId(), provider));
    }

    @PostMapping("/connections")
    public ResponseEntity<ConnectorDtos.ConnectionResponse> createConnection(
            @Valid @RequestBody ConnectorDtos.CreateConnectionRequest request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(connectorService.createConnection(UserContext.getUserId(), request));
    }

    @DeleteMapping("/connections/{id}")
    public ResponseEntity<Void> deleteConnection(@PathVariable("id") Long id) {
        connectorService.deleteConnection(UserContext.getUserId(), id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/oauth/google/status")
    public ResponseEntity<GoogleOAuthService.OAuthConfigStatus> googleOAuthStatus() {
        return ResponseEntity.ok(googleOAuthService.getOAuthConfigurationStatus());
    }

    @GetMapping("/oauth/microsoft/status")
    public ResponseEntity<MicrosoftOAuthService.OAuthConfigStatus> microsoftOAuthStatus() {
        return ResponseEntity.ok(microsoftOAuthService.getOAuthConfigurationStatus());
    }

    @GetMapping("/oauth/{provider}/authorize")
    public ResponseEntity<ConnectorDtos.OAuthAuthorizeResponse> authorizeOAuth(
            @PathVariable("provider") ConnectorProviderType provider
    ) {
        String url = provider == ConnectorProviderType.MICROSOFT_ONEDRIVE
                ? microsoftOAuthService.buildAuthorizationUrl(UserContext.getUserId())
                : googleOAuthService.buildAuthorizationUrl(UserContext.getUserId(), provider);
        return ResponseEntity.ok(new ConnectorDtos.OAuthAuthorizeResponse(provider, url));
    }

    @GetMapping("/oauth/{provider}/callback")
    public ResponseEntity<Void> oauthCallback(
            @PathVariable("provider") String provider,
            @RequestParam(value = "code", required = false) String code,
            @RequestParam(value = "state", required = false) String state,
            @RequestParam(value = "error", required = false) String error
    ) {
        boolean isMicrosoft = "microsoft".equalsIgnoreCase(provider)
                || "MICROSOFT_ONEDRIVE".equalsIgnoreCase(provider);
        String redirectBase = isMicrosoft
                ? microsoftOAuthService.getFrontendRedirectBase()
                : googleOAuthService.getFrontendRedirectBase();
        if (error != null && !error.isBlank()) {
            URI errUri = URI.create(redirectBase + "?oauthError=" + URLEncoder.encode(error, StandardCharsets.UTF_8));
            return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, errUri.toString()).build();
        }
        ConnectorDtos.ConnectionResponse conn = isMicrosoft
                ? connectorService.completeMicrosoftOAuthCallback(code, state)
                : connectorService.completeGoogleOAuthCallback(code, state);
        URI okUri = URI.create(redirectBase + "?connected=" + URLEncoder.encode(conn.provider().name(), StandardCharsets.UTF_8));
        return ResponseEntity.status(HttpStatus.FOUND).header(HttpHeaders.LOCATION, okUri.toString()).build();
    }

    @GetMapping("/subscriptions")
    public ResponseEntity<List<ConnectorDtos.SubscriptionResponse>> listSubscriptions(
            @RequestParam(value = "provider", required = false) ConnectorProviderType provider,
            @RequestParam(value = "workflowId", required = false) Long workflowId,
            @RequestParam(value = "connectionId", required = false) Long connectionId
    ) {
        return ResponseEntity.ok(connectorService.listSubscriptions(
                UserContext.getUserId(), provider, workflowId, connectionId));
    }

    @PostMapping("/subscriptions")
    public ResponseEntity<ConnectorDtos.SubscriptionResponse> createSubscription(
            @Valid @RequestBody ConnectorDtos.CreateSubscriptionRequest request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(connectorService.createSubscription(UserContext.getUserId(), request));
    }

    @PutMapping("/subscriptions/{id}")
    public ResponseEntity<ConnectorDtos.SubscriptionResponse> updateSubscription(
            @PathVariable("id") Long id,
            @Valid @RequestBody ConnectorDtos.UpdateSubscriptionRequest request
    ) {
        return ResponseEntity.ok(connectorService.updateSubscription(UserContext.getUserId(), id, request));
    }

    @PostMapping("/subscriptions/{id}/enable")
    public ResponseEntity<ConnectorDtos.SubscriptionResponse> enableSubscription(@PathVariable("id") Long id) {
        return ResponseEntity.ok(connectorService.setSubscriptionEnabled(UserContext.getUserId(), id, true));
    }

    @PostMapping("/subscriptions/{id}/disable")
    public ResponseEntity<ConnectorDtos.SubscriptionResponse> disableSubscription(@PathVariable("id") Long id) {
        return ResponseEntity.ok(connectorService.setSubscriptionEnabled(UserContext.getUserId(), id, false));
    }

    @PostMapping("/subscriptions/{id}/rotate-secret")
    public ResponseEntity<ConnectorDtos.SubscriptionResponse> rotateSubscriptionSecret(@PathVariable("id") Long id) {
        return ResponseEntity.ok(connectorService.rotateSubscriptionSecret(UserContext.getUserId(), id));
    }

    @DeleteMapping("/subscriptions/{id}")
    public ResponseEntity<Void> deleteSubscription(@PathVariable("id") Long id) {
        connectorService.deleteSubscription(UserContext.getUserId(), id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/subscriptions/{id}/test")
    public ResponseEntity<ConnectorDtos.TestSubscriptionResponse> testSubscription(
            @PathVariable("id") Long id,
            @RequestBody(required = false) ConnectorDtos.TestSubscriptionRequest request
    ) {
        return ResponseEntity.ok(connectorService.testSubscription(UserContext.getUserId(), id, request));
    }

    @GetMapping("/subscriptions/{id}/deliveries")
    public ResponseEntity<Page<ConnectorDtos.DeliveryResponse>> getDeliveries(
            @PathVariable("id") Long id,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size
    ) {
        Pageable pageable = PaginationUtils.normalize(
                PageRequest.of(page, size),
                Sort.by(Sort.Direction.DESC, "receivedAt", "id")
        );
        return ResponseEntity.ok(connectorService.getDeliveries(UserContext.getUserId(), id, pageable));
    }
}
