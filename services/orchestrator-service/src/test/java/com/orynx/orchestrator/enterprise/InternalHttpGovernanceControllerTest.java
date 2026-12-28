package com.orynx.orchestrator.enterprise;

import com.orynx.orchestrator.common.security.OrchestratorJwtService;
import com.orynx.orchestrator.common.security.UserContextFilter;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.workflow.Workflow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class InternalHttpGovernanceControllerTest {

    private static final String SERVICE_TOKEN = "unit-test-internal-service-token-ws3r";
    private static final String ENDPOINT = "/api/v1/internal/http-governance/authorize";

    private HttpCallGovernanceService governanceService;
    private WorkflowExecutionRepository executionRepository;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        governanceService = mock(HttpCallGovernanceService.class);
        executionRepository = mock(WorkflowExecutionRepository.class);
        OrchestratorJwtService jwtService = mock(OrchestratorJwtService.class);
        UserContextFilter filter = new UserContextFilter(jwtService, SERVICE_TOKEN);
        InternalHttpGovernanceController controller =
                new InternalHttpGovernanceController(governanceService, executionRepository);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilters(filter)
                .build();
    }

    private WorkflowExecution ownedExecution(Long wfId, Long execId, Long ownerUserId, Long gen) {
        Workflow wf = Workflow.builder().id(wfId).name("wf").userId(ownerUserId).build();
        return WorkflowExecution.builder()
                .id(execId)
                .workflow(wf)
                .userId(ownerUserId)
                .executionGeneration(gen)
                .build();
    }

    private String baseJson(String extra) {
        return """
                {
                  "orgKey": "acme",
                  "missionId": 5,
                  "workflowId": 50,
                  "executionId": 100,
                  "taskKey": "call-1",
                  "expectedGeneration": 2,
                  "method": "POST",
                  "url": "https://api.trusted.com/v1/orders",
                  "body": "{\\"k\\":\\"{{secret:API_KEY}}\\"}"
                  %s
                }
                """.formatted(extra);
    }

    @Test
    void rejectsMissingOrInvalidServiceAuthAndMissingUserId() throws Exception {
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-User-Id", "7")
                        .content(baseJson("")))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", "wrong-token")
                        .header("X-User-Id", "7")
                        .content(baseJson("")))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .content(baseJson("")))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(governanceService, executionRepository);
    }

    @Test
    void deniesCrossUserAndWrongWorkflowOwnership() throws Exception {
        when(executionRepository.findById(100L)).thenReturn(Optional.of(ownedExecution(50L, 100L, 999L, 2L)));

        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(baseJson("")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.authorized").value(false))
                .andExpect(jsonPath("$.decision").value("DENY_WORKFLOW_OWNERSHIP"));

        when(executionRepository.findById(100L)).thenReturn(Optional.of(ownedExecution(51L, 100L, 7L, 2L)));

        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(baseJson("")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.decision").value("DENY_WORKFLOW_OWNERSHIP"));

        verifyNoInteractions(governanceService);
    }

    @Test
    void returnsAcceptedApprovalRequiredAndUsesAuthoritativeDbGeneration() throws Exception {
        // DB has generation=9 even though caller sent expectedGeneration=2
        when(executionRepository.findById(100L)).thenReturn(Optional.of(ownedExecution(50L, 100L, 7L, 9L)));
        when(governanceService.prepareOrRequestApproval(any()))
                .thenReturn(new HttpCallGovernanceService.GovernancePreparationResult(
                        false, true, "APPROVAL_REQUIRED", "hash-abc", 3L, "POST https://api.trusted.com/v1/orders"
                ));

        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(baseJson("")))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.authorized").value(false))
                .andExpect(jsonPath("$.approvalRequired").value(true))
                .andExpect(jsonPath("$.decision").value("APPROVAL_REQUIRED"))
                .andExpect(jsonPath("$.actionHash").value("hash-abc"))
                .andExpect(jsonPath("$.policyVersion").value(3));

        ArgumentCaptor<HttpCallGovernanceService.HttpGovernanceContext> captor =
                ArgumentCaptor.forClass(HttpCallGovernanceService.HttpGovernanceContext.class);
        verify(governanceService).prepareOrRequestApproval(captor.capture());
        assertThat(captor.getValue().userId()).isEqualTo(7L);
        assertThat(captor.getValue().expectedGeneration()).isEqualTo(2L);
        assertThat(captor.getValue().currentGeneration()).isEqualTo(9L);
    }

    @Test
    void returnsAuthorizedWhenApprovalWaitIdIsConsumed() throws Exception {
        when(executionRepository.findById(100L)).thenReturn(Optional.of(ownedExecution(50L, 100L, 7L, 2L)));
        when(governanceService.authorizeAndConsumeForExecution(any(), eq(77L)))
                .thenReturn(new HttpCallGovernanceService.GovernanceAuthorizationResult(true, "hash-ok", 3L, 77L));

        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(baseJson(", \"approvalWaitId\": 77")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authorized").value(true))
                .andExpect(jsonPath("$.approvalRequired").value(false))
                .andExpect(jsonPath("$.decision").value("AUTHORIZED"))
                .andExpect(jsonPath("$.actionHash").value("hash-ok"))
                .andExpect(jsonPath("$.consumedWaitId").value(77));
    }

    @Test
    void mapsReplayHashMismatchPolicyChangeAndStaleGenToConflictAndErrorsTo503() throws Exception {
        when(executionRepository.findById(100L)).thenReturn(Optional.of(ownedExecution(50L, 100L, 7L, 2L)));

        for (String code : new String[]{
                "DENY_APPROVAL_ALREADY_CONSUMED",
                "DENY_ACTION_HASH_MISMATCH",
                "DENY_POLICY_VERSION_CHANGED",
                "DENY_STALE_GENERATION",
                "DENY_APPROVAL_CONCURRENT_CONSUME"
        }) {
            when(governanceService.authorizeAndConsumeForExecution(any(), eq(77L)))
                    .thenThrow(new HttpGovernanceException(code, "blocked"));

            mockMvc.perform(post(ENDPOINT)
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Service-Auth", SERVICE_TOKEN)
                            .header("X-User-Id", "7")
                            .content(baseJson(", \"approvalWaitId\": 77")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.authorized").value(false))
                    .andExpect(jsonPath("$.decision").value(code));
        }

        when(governanceService.authorizeAndConsumeForExecution(any(), eq(77L)))
                .thenThrow(new HttpGovernanceException("DENY_DOMAIN_BLOCKED", "denied"));
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(baseJson(", \"approvalWaitId\": 77")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.decision").value("DENY_DOMAIN_BLOCKED"));

        when(governanceService.authorizeAndConsumeForExecution(any(), eq(77L)))
                .thenThrow(new RuntimeException("db down"));
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content(baseJson(", \"approvalWaitId\": 77")))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.authorized").value(false))
                .andExpect(jsonPath("$.decision").value("DENY_GOVERNANCE_ERROR"));
    }

    @Test
    void rejectsMalformedRequestWithoutInvokingGovernance() throws Exception {
        mockMvc.perform(post(ENDPOINT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Service-Auth", SERVICE_TOKEN)
                        .header("X-User-Id", "7")
                        .content("{\"orgKey\":\"acme\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.decision").value("DENY_INVALID_REQUEST"));

        verifyNoInteractions(governanceService);
    }
}
