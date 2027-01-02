package com.orynx.orchestrator.common.security;

import com.orynx.orchestrator.agent.AgentRepository;
import com.orynx.orchestrator.agent.AgentValidationException;
import com.orynx.orchestrator.common.exception.GlobalExceptionHandler;
import com.orynx.orchestrator.common.exception.UnauthorizedException;
import com.orynx.orchestrator.enterprise.EnterpriseService;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class InternalOwnershipOrgResolveControllerTest {

    private static final String SERVICE_TOKEN = "unit-test-internal-service-token-p32";
    private static final String ENDPOINT = "/api/v1/internal/ownership/orgs/resolve";

    private EnterpriseService enterpriseService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        enterpriseService = mock(EnterpriseService.class);
        InternalOwnershipController controller = new InternalOwnershipController(
                mock(WorkflowRepository.class),
                mock(WorkflowExecutionRepository.class),
                mock(AgentRepository.class),
                null
        );
        ReflectionTestUtils.setField(controller, "enterpriseService", enterpriseService);

        UserContextFilter filter = new UserContextFilter(mock(OrchestratorJwtService.class), SERVICE_TOKEN);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(filter)
                .build();
    }

    @Test
    void rejectsMissingAuthInvalidTokenAndMissingUserId() throws Exception {
        mockMvc.perform(get(ENDPOINT).param("orgKey", "acme").header("X-User-Id", "7"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get(ENDPOINT).param("orgKey", "acme")
                        .header("X-Service-Auth", "wrong-token").header("X-User-Id", "7"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get(ENDPOINT).param("orgKey", "acme")
                        .header("X-Service-Auth", SERVICE_TOKEN))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(enterpriseService);
    }

    @Test
    void resolvesValidOrgKeyOrgRefIdAndMatchingPair() throws Exception {
        when(enterpriseService.resolveOrgForCreate(7L, "acme")).thenReturn(10L);

        mockMvc.perform(get(ENDPOINT).param("orgKey", "acme")
                        .header("X-Service-Auth", SERVICE_TOKEN).header("X-User-Id", "7"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authorized").value(true))
                .andExpect(jsonPath("$.orgRefId").value(10));

        mockMvc.perform(get(ENDPOINT).param("orgRefId", "10")
                        .header("X-Service-Auth", SERVICE_TOKEN).header("X-User-Id", "7"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authorized").value(true))
                .andExpect(jsonPath("$.orgRefId").value(10));
        verify(enterpriseService).verifyOrgAccess(7L, 10L, true);

        mockMvc.perform(get(ENDPOINT).param("orgKey", "acme").param("orgRefId", "10")
                        .header("X-Service-Auth", SERVICE_TOKEN).header("X-User-Id", "7"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authorized").value(true))
                .andExpect(jsonPath("$.orgRefId").value(10));
    }

    @Test
    void rejectsConflictingOrgKeyAndOrgRefIdAndUnauthorizedOrgs() throws Exception {
        // Conflicting orgKey ("acme" -> 10) vs orgRefId (20)
        when(enterpriseService.resolveOrgForCreate(7L, "acme")).thenReturn(10L);
        mockMvc.perform(get(ENDPOINT).param("orgKey", "acme").param("orgRefId", "20")
                        .header("X-Service-Auth", SERVICE_TOKEN).header("X-User-Id", "7"))
                .andExpect(status().isUnauthorized());

        // Unknown org
        when(enterpriseService.resolveOrgForCreate(7L, "unknown"))
                .thenThrow(new AgentValidationException("Organization not found: unknown"));
        mockMvc.perform(get(ENDPOINT).param("orgKey", "unknown")
                        .header("X-Service-Auth", SERVICE_TOKEN).header("X-User-Id", "7"))
                .andExpect(status().isBadRequest());

        // Suspended org
        when(enterpriseService.resolveOrgForCreate(7L, "susp"))
                .thenThrow(new UnauthorizedException("Organization is suspended: susp"));
        mockMvc.perform(get(ENDPOINT).param("orgKey", "susp")
                        .header("X-Service-Auth", SERVICE_TOKEN).header("X-User-Id", "7"))
                .andExpect(status().isUnauthorized());

        // Revoked / inactive / missing membership by orgRefId
        doThrow(new UnauthorizedException("User is not an active member"))
                .when(enterpriseService).verifyOrgAccess(8L, 20L, true);
        mockMvc.perform(get(ENDPOINT).param("orgRefId", "20")
                        .header("X-Service-Auth", SERVICE_TOKEN).header("X-User-Id", "8"))
                .andExpect(status().isUnauthorized());

        // No membership / multi-org omitted orgKey
        when(enterpriseService.resolveOrgForCreate(9L, null))
                .thenThrow(new AgentValidationException("orgKey is required when user belongs to multiple active organizations"));
        mockMvc.perform(get(ENDPOINT)
                        .header("X-Service-Auth", SERVICE_TOKEN).header("X-User-Id", "9"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void authorizeBatchFiltersSuspendedRevokedAndUnauthorizedOrgsAndRequiresAuth() throws Exception {
        String batchUrl = "/api/v1/internal/ownership/orgs/authorize-batch";
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(batchUrl)
                        .contentType("application/json")
                        .content("{\"orgRefIds\":[10,20,30]}"))
                .andExpect(status().isUnauthorized());

        doNothing().when(enterpriseService).verifyOrgAccess(7L, 10L, true);
        doThrow(new UnauthorizedException("suspended")).when(enterpriseService).verifyOrgAccess(7L, 20L, true);
        doThrow(new UnauthorizedException("revoked")).when(enterpriseService).verifyOrgAccess(7L, 30L, true);

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(batchUrl)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .contentType("application/json")
                        .content("{\"orgRefIds\":[10,20,30,10,-1]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authorizedOrgRefIds[0]").value(10))
                .andExpect(jsonPath("$.authorizedOrgRefIds.length()").value(1));
        verify(enterpriseService, times(1)).verifyOrgAccess(7L, 10L, true);
    }
}
