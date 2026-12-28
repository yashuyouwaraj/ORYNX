package com.orynx.orchestrator.secrets;

import com.orynx.orchestrator.common.security.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * S29-m-03 regression tests: HTTP error status mapping and zero-leakage guarantees on SecretController.
 */
class SecretControllerTest {

    private SecretService secretService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        secretService = mock(SecretService.class);
        SecretController controller = new SecretController(secretService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
        UserContext.set(7L, "user7@orynx.io");
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void createListAndDeleteReturnExpectedStatusesAndNeverExposeSecretValues() throws Exception {
        SecretMetadataResponse meta = SecretMetadataResponse.builder()
                .id(10L)
                .secretKey("STRIPE_KEY")
                .keyVersion(1)
                .createdAt(Instant.parse("2026-01-01T00:00:00Z"))
                .updatedAt(Instant.parse("2026-01-01T00:00:00Z"))
                .build();

        when(secretService.createOrUpdateSecret(any(CreateSecretRequest.class), eq(7L))).thenReturn(meta);
        when(secretService.listSecrets(7L)).thenReturn(List.of(meta));

        MvcResult created = mockMvc.perform(post("/api/v1/secrets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"secretKey\":\"STRIPE_KEY\",\"value\":\"sk-live-never-leak-me\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(10))
                .andExpect(jsonPath("$.secretKey").value("STRIPE_KEY"))
                .andReturn();
        assertThat(created.getResponse().getContentAsString()).doesNotContain("sk-live-never-leak-me");

        mockMvc.perform(get("/api/v1/secrets"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].secretKey").value("STRIPE_KEY"));

        mockMvc.perform(delete("/api/v1/secrets/10"))
                .andExpect(status().isNoContent());
        verify(secretService).deleteSecret(10L, 7L);
    }

    @Test
    void deleteMissingOrOtherUsersSecretReturnsIdentical404WithoutLeakage() throws Exception {
        doThrow(new SecretNotFoundException("Secret not found"))
                .when(secretService).deleteSecret(999L, 7L);
        doThrow(new SecretNotFoundException("Secret not found"))
                .when(secretService).deleteSecret(42L, 7L);

        MvcResult missing = mockMvc.perform(delete("/api/v1/secrets/999"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.error").value("Not Found"))
                .andExpect(jsonPath("$.message").value("Secret not found"))
                .andReturn();

        MvcResult crossUser = mockMvc.perform(delete("/api/v1/secrets/42"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.error").value("Not Found"))
                .andExpect(jsonPath("$.message").value("Secret not found"))
                .andReturn();

        // Identical response prevents cross-user secret ID enumeration
        assertThat(missing.getResponse().getContentAsString())
                .isEqualTo(crossUser.getResponse().getContentAsString());
    }

    @Test
    void invalidSecretInputReturns400BadRequest() throws Exception {
        when(secretService.createOrUpdateSecret(any(CreateSecretRequest.class), eq(7L)))
                .thenThrow(new IllegalArgumentException("secretKey must match [A-Za-z0-9._-]{1,64}"));

        mockMvc.perform(post("/api/v1/secrets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"secretKey\":\"bad key!\",\"value\":\"val\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"));
    }

    @Test
    void unconfiguredVaultMasterKeyReturns503ServiceUnavailableWithoutSensitiveDetails() throws Exception {
        when(secretService.createOrUpdateSecret(any(CreateSecretRequest.class), eq(7L)))
                .thenThrow(new SecretVaultConfigurationException("ORYNX_SECRETS_MASTER_KEY is missing or weak"));

        MvcResult res = mockMvc.perform(post("/api/v1/secrets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"secretKey\":\"API_TOKEN\",\"value\":\"super-secret-value\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("Service Unavailable"))
                .andExpect(jsonPath("$.message").value("Secrets vault is unavailable or not configured"))
                .andReturn();

        String body = res.getResponse().getContentAsString();
        assertThat(body).doesNotContain("super-secret-value");
        assertThat(body).doesNotContain("ORYNX_SECRETS_MASTER_KEY");
    }

    @Test
    void unexpectedInternalStateErrorReturns500WithGenericMessage() throws Exception {
        when(secretService.createOrUpdateSecret(any(CreateSecretRequest.class), eq(7L)))
                .thenThrow(new IllegalStateException("crypto failure details"));

        MvcResult res = mockMvc.perform(post("/api/v1/secrets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"secretKey\":\"API_TOKEN\",\"value\":\"super-secret-value\"}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(jsonPath("$.error").value("Internal Server Error"))
                .andExpect(jsonPath("$.message").value("Secret operation failed"))
                .andReturn();

        String body = res.getResponse().getContentAsString();
        assertThat(body).doesNotContain("super-secret-value");
        assertThat(body).doesNotContain("crypto failure details");
    }

    @Test
    void revokeEndpointAndOrgScopeAccessDeniedReturnExpectedStatusesWithoutLeakage() throws Exception {
        SecretMetadataResponse revoked = SecretMetadataResponse.builder()
                .id(10L)
                .secretKey("STRIPE_KEY")
                .keyVersion(1)
                .active(false)
                .revokedAt(Instant.parse("2026-12-28T12:00:00Z"))
                .createdAt(Instant.parse("2026-01-01T00:00:00Z"))
                .updatedAt(Instant.parse("2026-12-28T12:00:00Z"))
                .build();

        when(secretService.revokeSecret(10L, 7L)).thenReturn(revoked);
        MvcResult revRes = mockMvc.perform(post("/api/v1/secrets/10/revoke"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(10))
                .andExpect(jsonPath("$.active").value(false))
                .andExpect(jsonPath("$.revokedAt").exists())
                .andReturn();
        assertThat(revRes.getResponse().getContentAsString())
                .doesNotContain("encryptedValue")
                .doesNotContain("\"iv\"");

        when(secretService.revokeSecret(42L, 7L)).thenThrow(new SecretNotFoundException("Secret not found"));
        mockMvc.perform(post("/api/v1/secrets/42/revoke"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Secret not found"));

        when(secretService.listSecrets(7L, 99L)).thenThrow(new SecretAccessDeniedException("Access denied"));
        mockMvc.perform(get("/api/v1/secrets").param("orgId", "99"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.message").value("Access denied for organization scope"));
    }
}
