package com.orynx.orchestrator.memory;

import com.orynx.orchestrator.agent.Agent;
import com.orynx.orchestrator.agent.AgentController;
import com.orynx.orchestrator.agent.AgentRepository;
import com.orynx.orchestrator.agent.AgentService;
import com.orynx.orchestrator.agent.AgentStatus;
import com.orynx.orchestrator.common.exception.GlobalExceptionHandler;
import com.orynx.orchestrator.common.security.InternalOwnershipController;
import com.orynx.orchestrator.common.security.OrchestratorJwksKeyResolver;
import com.orynx.orchestrator.common.security.OrchestratorJwtService;
import com.orynx.orchestrator.common.security.UserContextFilter;
import com.orynx.orchestrator.execution.ExecutionOwnershipController;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class MemoryOwnershipContractsTest {

    private static final String INTERNAL_SECRET = "orch-internal-ownership-secret-32chars";
    private static final String KID = "orch-own-k1";
    private static RSAPrivateKey privateKey;
    private static String publicKeyPem;

    private WorkflowRepository workflowRepository;
    private WorkflowExecutionRepository workflowExecutionRepository;
    private AgentRepository agentRepository;
    private OrchestratorJwtService jwtService;
    private MockMvc mockMvc;

    @BeforeAll
    static void initKeys() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        privateKey = (RSAPrivateKey) kp.getPrivate();
        RSAPublicKey pub = (RSAPublicKey) kp.getPublic();
        publicKeyPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getEncoder().encodeToString(pub.getEncoded())
                + "\n-----END PUBLIC KEY-----";
    }

    @BeforeEach
    void setUp() {
        workflowRepository = mock(WorkflowRepository.class);
        workflowExecutionRepository = mock(WorkflowExecutionRepository.class);
        agentRepository = mock(AgentRepository.class);

        OrchestratorJwksKeyResolver resolver = new OrchestratorJwksKeyResolver(
                null, "localhost", 300, 10, publicKeyPem, KID, null
        );
        jwtService = new OrchestratorJwtService(resolver, null);

        AgentService agentService = new AgentService(
                agentRepository, null, null, null, workflowRepository, workflowExecutionRepository
        );
        AgentController agentController = new AgentController(agentService);
        ExecutionOwnershipController executionController = new ExecutionOwnershipController(workflowExecutionRepository);
        InternalOwnershipController internalController = new InternalOwnershipController(
                workflowRepository, workflowExecutionRepository, agentRepository
        );

        UserContextFilter filter = new UserContextFilter(jwtService, INTERNAL_SECRET);
        mockMvc = MockMvcBuilders.standaloneSetup(agentController, executionController, internalController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(filter)
                .build();
    }

    private String issueJwt(Long userId) {
        return Jwts.builder()
                .setHeaderParam("kid", KID)
                .setSubject("u" + userId + "@orynx.test")
                .setIssuer("orynx-auth")
                .setAudience("orynx-platform")
                .setId(UUID.randomUUID().toString())
                .claim("userId", userId)
                .setIssuedAt(Date.from(Instant.now().minusSeconds(5)))
                .setExpiration(Date.from(Instant.now().plusSeconds(300)))
                .signWith(privateKey, SignatureAlgorithm.RS256)
                .compact();
    }

    @Test
    void agentByKeyEnforcesTenantIsolationAndPreservesNumericIdEndpoint() throws Exception {
        Agent planner = Agent.builder()
                .id(12L).userId(101L).agentKey("planner").displayName("Planner")
                .role("PLANNER").status(AgentStatus.ACTIVE).createdAt(1000L).updatedAt(1000L).build();
        when(agentRepository.findByIdAndUserId(12L, 101L)).thenReturn(Optional.of(planner));
        when(agentRepository.findByUserIdAndAgentKey(101L, "planner")).thenReturn(Optional.of(planner));
        when(agentRepository.findByUserIdAndAgentKey(202L, "planner")).thenReturn(Optional.empty());

        // Existing numeric ID endpoint preserved
        mockMvc.perform(get("/api/v1/agents/12").header("Authorization", "Bearer " + issueJwt(101L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(12))
                .andExpect(jsonPath("$.agentKey").value("planner"));

        // New by-key endpoint returns owned agent
        mockMvc.perform(get("/api/v1/agents/by-key/planner").header("Authorization", "Bearer " + issueJwt(101L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentKey").value("planner"))
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        // Cross-tenant lookup returns 404 (cannot discover another tenant's agent)
        mockMvc.perform(get("/api/v1/agents/by-key/planner").header("Authorization", "Bearer " + issueJwt(202L)))
                .andExpect(status().isNotFound());

        // Unknown agent returns 404; invalid key returns 400
        mockMvc.perform(get("/api/v1/agents/by-key/missing-agent").header("Authorization", "Bearer " + issueJwt(101L)))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/agents/by-key/x").header("Authorization", "Bearer " + issueJwt(101L)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void executionOwnershipEndpointReturnsMinimalPayloadAndEnforcesTenantIsolation() throws Exception {
        Workflow wf = Workflow.builder().id(50L).userId(101L).name("WF").build();
        WorkflowExecution exec = WorkflowExecution.builder()
                .id(700L).workflow(wf).status(WorkflowStatus.RUNNING).build();
        when(workflowExecutionRepository.findById(700L)).thenReturn(Optional.of(exec));
        when(workflowExecutionRepository.findById(999L)).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/v1/executions/700").header("Authorization", "Bearer " + issueJwt(101L)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.executionId").value(700))
                .andExpect(jsonPath("$.workflowId").value(50))
                .andExpect(jsonPath("$.status").value("RUNNING"))
                .andExpect(jsonPath("$.userId").doesNotExist());

        // Cross-tenant & unknown -> 404
        mockMvc.perform(get("/api/v1/executions/700").header("Authorization", "Bearer " + issueJwt(202L)))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/executions/999").header("Authorization", "Bearer " + issueJwt(101L)))
                .andExpect(status().isNotFound());
    }

    @Test
    void internalOwnershipEndpointsEnforceServiceAuthTenantContextAndDoNotWeakenUserAuth() throws Exception {
        Workflow wf = Workflow.builder().id(50L).userId(101L).name("WF").build();
        WorkflowExecution exec = WorkflowExecution.builder()
                .id(700L).workflow(wf).status(WorkflowStatus.RUNNING).build();
        Agent activeAgent = Agent.builder()
                .id(1L).userId(101L).agentKey("planner").status(AgentStatus.ACTIVE).build();
        Agent disabledAgent = Agent.builder()
                .id(2L).userId(101L).agentKey("retired").status(AgentStatus.DISABLED).build();

        when(workflowRepository.findByIdAndUserId(50L, 101L)).thenReturn(Optional.of(wf));
        when(workflowRepository.findByIdAndUserId(50L, 202L)).thenReturn(Optional.empty());
        when(workflowExecutionRepository.findById(700L)).thenReturn(Optional.of(exec));
        when(agentRepository.findByUserIdAndAgentKey(101L, "planner")).thenReturn(Optional.of(activeAgent));
        when(agentRepository.findByUserIdAndAgentKey(101L, "retired")).thenReturn(Optional.of(disabledAgent));

        // Missing or wrong X-Service-Auth -> 401
        mockMvc.perform(get("/api/v1/internal/ownership/workflows/50").header("X-User-Id", "101"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/internal/ownership/workflows/50")
                        .header("X-Service-Auth", "wrong")
                        .header("X-User-Id", "101"))
                .andExpect(status().isUnauthorized());

        // User Bearer JWT alone cannot access internal endpoints -> 401
        mockMvc.perform(get("/api/v1/internal/ownership/workflows/50")
                        .header("Authorization", "Bearer " + issueJwt(101L)))
                .andExpect(status().isUnauthorized());

        // Missing or invalid X-User-Id -> 401
        mockMvc.perform(get("/api/v1/internal/ownership/workflows/50")
                        .header("X-Service-Auth", INTERNAL_SECRET))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/internal/ownership/workflows/50")
                        .header("X-Service-Auth", INTERNAL_SECRET)
                        .header("X-User-Id", "not-a-number"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/internal/ownership/workflows/50")
                        .header("X-Service-Auth", INTERNAL_SECRET)
                        .header("X-User-Id", "0"))
                .andExpect(status().isUnauthorized());

        // X-Service-Auth CANNOT bypass JWT on user-facing endpoints -> 401
        mockMvc.perform(get("/api/v1/agents/by-key/planner")
                        .header("X-Service-Auth", INTERNAL_SECRET)
                        .header("X-User-Id", "101"))
                .andExpect(status().isUnauthorized());

        // Valid internal checks: workflow, execution (with/without workflowId), active/disabled agents
        mockMvc.perform(get("/api/v1/internal/ownership/workflows/50")
                        .header("X-Service-Auth", INTERNAL_SECRET).header("X-User-Id", "101"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.owned").value(true));
        mockMvc.perform(get("/api/v1/internal/ownership/workflows/50")
                        .header("X-Service-Auth", INTERNAL_SECRET).header("X-User-Id", "202"))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/v1/internal/ownership/executions/700")
                        .param("workflowId", "50")
                        .header("X-Service-Auth", INTERNAL_SECRET).header("X-User-Id", "101"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.owned").value(true));
        mockMvc.perform(get("/api/v1/internal/ownership/executions/700")
                        .param("workflowId", "999")
                        .header("X-Service-Auth", INTERNAL_SECRET).header("X-User-Id", "101"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/internal/ownership/executions/700")
                        .header("X-Service-Auth", INTERNAL_SECRET).header("X-User-Id", "202"))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/v1/internal/ownership/agents/planner")
                        .param("requireActive", "true")
                        .header("X-Service-Auth", INTERNAL_SECRET).header("X-User-Id", "101"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        mockMvc.perform(get("/api/v1/internal/ownership/agents/retired")
                        .param("requireActive", "true")
                        .header("X-Service-Auth", INTERNAL_SECRET).header("X-User-Id", "101"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/internal/ownership/agents/retired")
                        .param("requireActive", "false")
                        .header("X-Service-Auth", INTERNAL_SECRET).header("X-User-Id", "101"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DISABLED"));

        // Unconfigured service token (1-arg UserContextFilter) fails closed -> 401
        MockMvc failClosedMvc = MockMvcBuilders.standaloneSetup(
                        new InternalOwnershipController(workflowRepository, workflowExecutionRepository, agentRepository))
                .addFilters(new UserContextFilter(jwtService))
                .build();
        failClosedMvc.perform(get("/api/v1/internal/ownership/workflows/50")
                        .header("X-Service-Auth", INTERNAL_SECRET).header("X-User-Id", "101"))
                .andExpect(status().isUnauthorized());
    }
}
