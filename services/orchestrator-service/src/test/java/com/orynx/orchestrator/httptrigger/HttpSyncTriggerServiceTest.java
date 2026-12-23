package com.orynx.orchestrator.httptrigger;

import com.orynx.orchestrator.common.security.OrchestratorJwtService;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.execution.WorkflowExecutionTask;
import com.orynx.orchestrator.execution.WorkflowExecutionTaskRepository;
import com.orynx.orchestrator.secrets.SecretCipher;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class HttpSyncTriggerServiceTest {

    @Mock private HttpSyncTriggerRepository triggerRepository;
    @Mock private WorkflowService workflowService;
    @Mock private WorkflowExecutionRepository executionRepository;
    @Mock private WorkflowExecutionTaskRepository executionTaskRepository;
    @Mock private SecretCipher secretCipher;
    @Mock private OrchestratorJwtService jwtService;

    private HttpTriggerExecutionWaiter waiter;
    private HttpSyncTriggerService service;

    @BeforeEach
    void setUp() {
        waiter = new HttpTriggerExecutionWaiter(10);
        service = new HttpSyncTriggerService(
                triggerRepository, workflowService, executionRepository,
                executionTaskRepository, secretCipher, jwtService, waiter
        );
        UserContext.set(42L, "owner@orynx.local");
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void register_createsApiKeyTriggerAndEncryptsKey() {
        when(triggerRepository.existsByTriggerKey("orders-sync")).thenReturn(false);
        when(secretCipher.encrypt(anyString())).thenReturn(new SecretCipher.EncryptedPayload("ct", "iv", 1));
        when(triggerRepository.saveAndFlush(any(HttpSyncTrigger.class))).thenAnswer(inv -> {
            HttpSyncTrigger e = inv.getArgument(0);
            e.setId(7L);
            return e;
        });

        var req = new HttpSyncTriggerDtos.CreateHttpTriggerRequest(
                10L, "orders-sync", "Orders Sync",
                HttpSyncTrigger.HttpTriggerMethod.POST,
                HttpSyncTrigger.AuthMode.API_KEY,
                null, 201, 5000, 5,
                Map.of("X-Custom", "ok", "Set-Cookie", "evil=1"),
                "step1.result",
                List.of("orderId")
        );

        var resp = service.register(req);

        assertThat(resp.id()).isEqualTo(7L);
        assertThat(resp.apiKey()).isNotBlank().startsWith("orynx_ht_");
        assertThat(resp.responseStatus()).isEqualTo(201);
        assertThat(resp.responseHeaders()).containsEntry("X-Custom", "ok").doesNotContainKey("Set-Cookie");
        assertThat(resp.invokePath()).isEqualTo("/api/v1/http-triggers/invoke/orders-sync");
    }

    @Test
    void invoke_rejectsWrongMethodAndCrossTenantJwt() {
        HttpSyncTrigger trigger = HttpSyncTrigger.builder()
                .id(1L).userId(42L).workflowId(10L).triggerKey("t1")
                .httpMethod(HttpSyncTrigger.HttpTriggerMethod.POST)
                .authMode(HttpSyncTrigger.AuthMode.JWT)
                .responseStatus(200).responseTimeoutMs(2000).maxConcurrent(5).enabled(true)
                .build();
        when(triggerRepository.findByTriggerKey("t1")).thenReturn(Optional.of(trigger));

        Claims otherUser = mock(Claims.class);
        when(otherUser.get("userId")).thenReturn(99L);
        when(jwtService.parseAndValidateToken("tok-other")).thenReturn(otherUser);

        assertThatThrownBy(() -> service.invoke("t1", "POST", Map.of("authorization", "Bearer tok-other"), Map.of(), null))
                .isInstanceOf(HttpTriggerException.class)
                .extracting("status").isEqualTo(HttpStatus.FORBIDDEN);

        Claims owner = mock(Claims.class);
        when(owner.get("userId")).thenReturn(42L);
        when(jwtService.parseAndValidateToken("tok-owner")).thenReturn(owner);

        assertThatThrownBy(() -> service.invoke("t1", "GET", Map.of("authorization", "Bearer tok-owner"), Map.of(), null))
                .isInstanceOf(HttpTriggerException.class)
                .extracting("status").isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
    }

    @Test
    void invoke_completesAndMapsConfiguredFieldPath() {
        HttpSyncTrigger trigger = HttpSyncTrigger.builder()
                .id(2L).userId(42L).workflowId(10L).triggerKey("calc")
                .httpMethod(HttpSyncTrigger.HttpTriggerMethod.POST)
                .authMode(HttpSyncTrigger.AuthMode.API_KEY)
                .encryptedApiKey("ct").apiKeyIv("iv").apiKeyKeyVersion(1)
                .responseStatus(200).responseTimeoutMs(3000).maxConcurrent(5)
                .responseFieldPath("step1.sum")
                .requiredFieldsJson("[\"a\"]")
                .enabled(true)
                .build();
        when(triggerRepository.findByTriggerKey("calc")).thenReturn(Optional.of(trigger));
        when(secretCipher.decrypt("ct", "iv", 1)).thenReturn("super-secret-api-key-1234");
        when(workflowService.startTriggeredExecution(eq(10L), any(), eq(42L), eq(false), eq("http-sync:2:idem-1"), eq("HTTP_SYNC")))
                .thenReturn(WorkflowExecutionResponse.builder().id(500L).build());

        WorkflowExecution running = new WorkflowExecution();
        running.setId(500L);
        running.setStatus(WorkflowStatus.RUNNING);
        when(executionRepository.findById(500L)).thenReturn(Optional.of(running));

        WorkflowExecutionTask task = new WorkflowExecutionTask();
        task.setTaskKey("step1");
        task.setExecutionOrder(0);
        task.setOutputJson("{\"sum\":42}");
        when(executionTaskRepository.findByExecutionIdOrderByExecutionOrderAscIdAsc(500L))
                .thenReturn(List.of(task));

        var exec = Executors.newSingleThreadScheduledExecutor();
        try {
            exec.schedule(() -> waiter.notifyCompleted(500L, WorkflowStatus.COMPLETED), 80, TimeUnit.MILLISECONDS);
            ResponseEntity<Map<String, Object>> resp = service.invoke(
                    "calc", "POST",
                    Map.of("x-trigger-key", "super-secret-api-key-1234", "idempotency-key", "idem-1"),
                    Map.of(),
                    "{\"a\":1}".getBytes(StandardCharsets.UTF_8)
            );
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(resp.getHeaders().getFirst("X-OrynX-Execution-Id")).isEqualTo("500");
            assertThat(resp.getBody()).containsEntry("status", "COMPLETED").containsEntry("output", 42);
        } finally {
            exec.shutdownNow();
        }
    }

    @Test
    void invoke_timeoutReturns504AndPreservesExecution() {
        HttpSyncTrigger trigger = HttpSyncTrigger.builder()
                .id(3L).userId(42L).workflowId(10L).triggerKey("slow")
                .httpMethod(HttpSyncTrigger.HttpTriggerMethod.POST)
                .authMode(HttpSyncTrigger.AuthMode.API_KEY)
                .encryptedApiKey("ct").apiKeyIv("iv").apiKeyKeyVersion(1)
                .responseStatus(200).responseTimeoutMs(150).maxConcurrent(5).enabled(true)
                .build();
        when(triggerRepository.findByTriggerKey("slow")).thenReturn(Optional.of(trigger));
        when(secretCipher.decrypt("ct", "iv", 1)).thenReturn("super-secret-api-key-1234");
        when(workflowService.startTriggeredExecution(eq(10L), any(), eq(42L), eq(false), isNull(), eq("HTTP_SYNC")))
                .thenReturn(WorkflowExecutionResponse.builder().id(600L).build());

        WorkflowExecution running = new WorkflowExecution();
        running.setId(600L);
        running.setStatus(WorkflowStatus.RUNNING);
        when(executionRepository.findById(600L)).thenReturn(Optional.of(running));

        ResponseEntity<Map<String, Object>> resp = service.invoke(
                "slow", "POST",
                Map.of("x-trigger-key", "super-secret-api-key-1234"),
                Map.of(),
                "{}".getBytes(StandardCharsets.UTF_8)
        );
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
        assertThat(resp.getBody()).containsEntry("status", "TIMEOUT").containsEntry("executionId", 600L);
        assertThat(waiter.getActiveWaiterCount()).isZero();
    }

    @Test
    void invoke_failedWorkflowReturns502() {
        HttpSyncTrigger trigger = HttpSyncTrigger.builder()
                .id(4L).userId(42L).workflowId(10L).triggerKey("fail")
                .httpMethod(HttpSyncTrigger.HttpTriggerMethod.POST)
                .authMode(HttpSyncTrigger.AuthMode.API_KEY)
                .encryptedApiKey("ct").apiKeyIv("iv").apiKeyKeyVersion(1)
                .responseStatus(200).responseTimeoutMs(2000).maxConcurrent(5).enabled(true)
                .build();
        when(triggerRepository.findByTriggerKey("fail")).thenReturn(Optional.of(trigger));
        when(secretCipher.decrypt("ct", "iv", 1)).thenReturn("super-secret-api-key-1234");
        when(workflowService.startTriggeredExecution(eq(10L), any(), eq(42L), eq(false), isNull(), eq("HTTP_SYNC")))
                .thenReturn(WorkflowExecutionResponse.builder().id(700L).build());

        WorkflowExecution failed = new WorkflowExecution();
        failed.setId(700L);
        failed.setStatus(WorkflowStatus.FAILED);
        when(executionRepository.findById(700L)).thenReturn(Optional.of(failed));
        when(executionTaskRepository.findByExecutionIdOrderByExecutionOrderAscIdAsc(700L))
                .thenReturn(List.of());

        ResponseEntity<Map<String, Object>> resp = service.invoke(
                "fail", "POST",
                Map.of("x-trigger-key", "super-secret-api-key-1234"),
                Map.of(),
                "{}".getBytes(StandardCharsets.UTF_8)
        );
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(resp.getBody()).containsEntry("status", "FAILED").containsEntry("executionId", 700L);
    }

    @Test
    void waiter_rejectsWhenGlobalCapacityFull() {
        HttpTriggerExecutionWaiter tiny = new HttpTriggerExecutionWaiter(10);
        for (long i = 1; i <= 10; i++) {
            assertThat(tiny.register(i)).isNotNull();
        }
        assertThat(tiny.register(11L)).isNull();
        tiny.notifyCompleted(1L, WorkflowStatus.COMPLETED);
        CompletableFuture<HttpTriggerExecutionWaiter.CompletionSignal> f11 = tiny.register(11L);
        assertThat(f11).isNotNull();
    }
}
