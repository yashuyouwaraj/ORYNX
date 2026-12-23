package com.orynx.orchestrator.httptrigger;

import com.orynx.orchestrator.workflow.WorkflowStatus;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class HttpTriggerExecutionWaiterDistributedTest {

    @Test
    void replicaBPublishesAndReplicaAReceivesCompletion() throws Exception {
        StringRedisTemplate redisB = mock(StringRedisTemplate.class);
        HttpTriggerExecutionWaiter replicaA = new HttpTriggerExecutionWaiter(50, null, "test:ch");
        HttpTriggerExecutionWaiter replicaB = new HttpTriggerExecutionWaiter(50, redisB, "test:ch");

        when(redisB.convertAndSend(eq("test:ch"), anyString())).thenAnswer(inv -> {
            String msg = inv.getArgument(1);
            replicaA.onRemoteCompletionMessage(msg);
            return 1L;
        });

        CompletableFuture<HttpTriggerExecutionWaiter.CompletionSignal> waiter = replicaA.register(777L);
        assertThat(waiter).isNotNull();
        assertThat(replicaA.getActiveWaiterCount()).isEqualTo(1);

        replicaB.notifyCompleted(777L, WorkflowStatus.COMPLETED);

        HttpTriggerExecutionWaiter.CompletionSignal signal = waiter.get(1, TimeUnit.SECONDS);
        assertThat(signal.executionId()).isEqualTo(777L);
        assertThat(signal.status()).isEqualTo(WorkflowStatus.COMPLETED);
        assertThat(replicaA.getActiveWaiterCount()).isZero();
        verify(redisB).convertAndSend("test:ch", "777:COMPLETED");
    }

    @Test
    void ignoresMalformedRemoteMessagesAndDuplicateCompletions() {
        HttpTriggerExecutionWaiter waiter = new HttpTriggerExecutionWaiter(10);
        CompletableFuture<HttpTriggerExecutionWaiter.CompletionSignal> f = waiter.register(101L);

        waiter.onRemoteCompletionMessage("bad-payload");
        waiter.onRemoteCompletionMessage("101:NOT_A_STATUS");
        waiter.onRemoteCompletionMessage("abc:COMPLETED");
        assertThat(f.isDone()).isFalse();

        waiter.onRemoteCompletionMessage("101:FAILED");
        waiter.onRemoteCompletionMessage("101:COMPLETED");
        assertThat(f.isDone()).isTrue();
        assertThat(f.join().status()).isEqualTo(WorkflowStatus.FAILED);
        assertThat(waiter.getActiveWaiterCount()).isZero();
    }

    @Test
    void redisFailureStillCompletesLocalWaiter() throws Exception {
        StringRedisTemplate brokenRedis = mock(StringRedisTemplate.class);
        when(brokenRedis.convertAndSend(anyString(), anyString())).thenThrow(new RuntimeException("redis down"));

        HttpTriggerExecutionWaiter waiter = new HttpTriggerExecutionWaiter(10, brokenRedis, "test:ch");
        CompletableFuture<HttpTriggerExecutionWaiter.CompletionSignal> f = waiter.register(202L);

        waiter.notifyCompleted(202L, WorkflowStatus.COMPLETED);

        assertThat(f.get(1, TimeUnit.SECONDS).status()).isEqualTo(WorkflowStatus.COMPLETED);
        assertThat(waiter.getActiveWaiterCount()).isZero();
    }
}
