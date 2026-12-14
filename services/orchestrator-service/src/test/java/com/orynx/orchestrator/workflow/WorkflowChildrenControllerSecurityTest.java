package com.orynx.orchestrator.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.exception.GlobalExceptionHandler;
import com.orynx.orchestrator.common.exception.WorkflowNotFoundException;
import com.orynx.orchestrator.common.security.OrchestratorJwksKeyResolver;
import com.orynx.orchestrator.common.security.OrchestratorJwtService;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.common.security.UserContextFilter;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.web.PageableHandlerMethodArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class WorkflowChildrenControllerSecurityTest {

    private static final KeyPair TEST_SECRET = generateRsa();
    private static final KeyPair ATTACKER_SECRET = generateRsa();
    private static final Long USER_A_ID = 101L;
    private static final String USER_A_EMAIL = "userA@orynx.io";

    private static KeyPair generateRsa() {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            return kpg.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Mock
    private WorkflowService workflowService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        String pubPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getEncoder().encodeToString(TEST_SECRET.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        OrchestratorJwtService jwtService = new OrchestratorJwtService(
                new OrchestratorJwksKeyResolver(null, "localhost", 300, 10, pubPem, "orynx-key-1", null),
                null
        );
        WorkflowController controller = new WorkflowController(workflowService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setCustomArgumentResolvers(new PageableHandlerMethodArgumentResolver())
                .addFilters(new UserContextFilter(jwtService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    private String generateToken(String email, Long userId, long durationMs, KeyPair keyPair) {
        var builder = Jwts.builder()
                .setHeaderParam("kid", "orynx-key-1")
                .setId(UUID.randomUUID().toString())
                .setSubject(email)
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setIssuedAt(new Date())
                .setExpiration(new Date(System.currentTimeMillis() + durationMs));
        if (userId != null) {
            builder.claim("userId", userId);
        }
        return builder.signWith(keyPair.getPrivate(), SignatureAlgorithm.RS256).compact();
    }

    @Test
    @DisplayName("Children endpoint rejects anonymous request with 401")
    void childrenEndpoint_requiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/v1/workflows/10/executions/100/children"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("Unauthorized"));

        verifyNoInteractions(workflowService);
    }

    @Test
    @DisplayName("Children endpoint rejects invalid token with 401")
    void childrenEndpoint_rejectsInvalidToken() throws Exception {
        String token = generateToken(USER_A_EMAIL, USER_A_ID, 3600000L, ATTACKER_SECRET);
        mockMvc.perform(get("/api/v1/workflows/10/executions/100/children")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(workflowService);
    }

    @Test
    @DisplayName("Children endpoint returns owner-scoped children with contract fields")
    void childrenEndpoint_returnsChildrenForOwner() throws Exception {
        String token = generateToken(USER_A_EMAIL, USER_A_ID, 3600000L, TEST_SECRET);
        WorkflowExecutionResponse child = WorkflowExecutionResponse.builder()
                .id(200L)
                .workflowId(20L)
                .parentExecutionId(100L)
                .parentWorkflowId(10L)
                .triggerSource("WORKFLOW_CHAIN")
                .chainDepth(1)
                .build();
        when(workflowService.getChildExecutions(10L, 100L)).thenReturn(List.of(child));

        mockMvc.perform(get("/api/v1/workflows/10/executions/100/children")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(200))
                .andExpect(jsonPath("$[0].workflowId").value(20))
                .andExpect(jsonPath("$[0].parentExecutionId").value(100))
                .andExpect(jsonPath("$[0].parentWorkflowId").value(10))
                .andExpect(jsonPath("$[0].triggerSource").value("WORKFLOW_CHAIN"))
                .andExpect(jsonPath("$[0].chainDepth").value(1));

        verify(workflowService).getChildExecutions(10L, 100L);
    }

    @Test
    @DisplayName("Children endpoint maps ownership/missing to 404 (no existence leak)")
    void childrenEndpoint_missingOrInaccessible_returns404() throws Exception {
        String token = generateToken(USER_A_EMAIL, USER_A_ID, 3600000L, TEST_SECRET);
        when(workflowService.getChildExecutions(10L, 100L))
                .thenThrow(new WorkflowNotFoundException("Workflow not found: 10"));

        mockMvc.perform(get("/api/v1/workflows/10/executions/100/children")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isNotFound());

        verify(workflowService).getChildExecutions(10L, 100L);
    }
}
