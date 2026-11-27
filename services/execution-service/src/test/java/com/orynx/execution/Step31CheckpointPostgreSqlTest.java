package com.orynx.execution;

import com.orynx.execution.checkpoint.TaskCheckpointService;
import com.orynx.execution.checkpoint.TaskCheckpointStatus;
import com.orynx.execution.checkpoint.TaskSkipReason;
import com.orynx.execution.checkpoint.WorkflowTaskCheckpoint;
import com.orynx.execution.checkpoint.WorkflowTaskCheckpointRepository;
import com.orynx.execution.coordination.StaleWorkerExecutionException;
import com.orynx.execution.secrets.AesGcmSecretCipher;
import com.orynx.execution.secrets.DatabaseSecretResolver;
import com.orynx.execution.secrets.ExecutionUserSecret;
import com.orynx.execution.secrets.ExecutionUserSecretRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 31: Real PostgreSQL 17 integration tests for TaskCheckpointService
 * (skip_reason persistence, atomic SKIPPED/FAILED immutability under FOR UPDATE row locks,
 * generation fencing) and ExecutionUserSecretRepository cross-service decryption.
 */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.show-sql=false"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(TaskCheckpointService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers(disabledWithoutDocker = true)
class Step31CheckpointPostgreSqlTest {

    static {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_exec_test")
            .withUsername("orynx")
            .withPassword("orynx_test_pass");

    @DynamicPropertySource
    static void registerDataSource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private TaskCheckpointService checkpointService;

    @Autowired
    private WorkflowTaskCheckpointRepository checkpointRepository;

    @Autowired
    private ExecutionUserSecretRepository secretRepository;

    @Test
    void enforcesSkipReasonPersistenceImmutabilityAndGenerationFencingOnPostgres17() {
        long wfId = 7001L;

        // 1. Mark task SKIPPED with BRANCH_SKIPPED
        checkpointService.markTaskTerminal(
                wfId, "branch-a", "Branch A", "NOOP", 2, "[\"fetch\"]",
                TaskCheckpointStatus.SKIPPED, 2L, "worker-1", 0, null,
                "Skipped because when condition evaluated to false",
                TaskSkipReason.BRANCH_SKIPPED
        );

        WorkflowTaskCheckpoint skipped = checkpointRepository.findByWorkflowIdAndTaskKey(wfId, "branch-a").orElseThrow();
        assertThat(skipped.getStatus()).isEqualTo(TaskCheckpointStatus.SKIPPED);
        assertThat(skipped.getSkipReason()).isEqualTo(TaskSkipReason.BRANCH_SKIPPED);

        // 2. Atomic SKIPPED immutability under PostgreSQL FOR UPDATE
        boolean acquired = checkpointService.markTaskRunning(
                wfId, "branch-a", "Branch A", "NOOP", 2, "[\"fetch\"]",
                2L, "worker-2", 1
        );
        assertThat(acquired).isFalse();

        checkpointService.markTaskTerminal(
                wfId, "branch-a", "Branch A", "NOOP", 2, "[\"fetch\"]",
                TaskCheckpointStatus.COMPLETED, 2L, "worker-2", 1, "{\"ok\":true}", null
        );
        WorkflowTaskCheckpoint stillSkipped = checkpointRepository.findByWorkflowIdAndTaskKey(wfId, "branch-a").orElseThrow();
        assertThat(stillSkipped.getStatus()).isEqualTo(TaskCheckpointStatus.SKIPPED);
        assertThat(stillSkipped.getSkipReason()).isEqualTo(TaskSkipReason.BRANCH_SKIPPED);

        // 3. Stale generation 1 fenced against generation 2
        assertThatThrownBy(() -> checkpointService.markTaskRunning(
                wfId, "branch-a", "Branch A", "NOOP", 2, "[\"fetch\"]",
                1L, "stale-worker", 1
        )).isInstanceOf(StaleWorkerExecutionException.class);

        // 4. Atomic FAILED immutability
        checkpointService.markTaskTerminal(
                wfId, "failed-task", "Failed Task", "HTTP_CALL", 3, "[]",
                TaskCheckpointStatus.FAILED, 2L, "worker-1", 3, null, "Upstream 400"
        );
        boolean restartedFailed = checkpointService.markTaskRunning(
                wfId, "failed-task", "Failed Task", "HTTP_CALL", 3, "[]",
                2L, "worker-2", 4
        );
        assertThat(restartedFailed).isFalse();
    }

    @Test
    void readsAndDecryptsUserSecretsTableOnPostgres17() throws Exception {
        byte[] keyBytes = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        String masterKeyB64 = Base64.getEncoder().encodeToString(keyBytes);
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);

        Cipher enc = Cipher.getInstance("AES/GCM/NoPadding");
        enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new GCMParameterSpec(128, iv));
        String plaintext = "orynx_pg_verified_bearer_token";
        byte[] ciphertext = enc.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));

        secretRepository.saveAndFlush(ExecutionUserSecret.builder()
                .userId(42L)
                .secretKey("API_KEY")
                .encryptedValue(Base64.getEncoder().encodeToString(ciphertext))
                .iv(Base64.getEncoder().encodeToString(iv))
                .keyVersion(1)
                .build());

        DatabaseSecretResolver resolver = new DatabaseSecretResolver(
                secretRepository,
                new AesGcmSecretCipher(masterKeyB64)
        );

        assertThat(resolver.resolve(42L, "API_KEY")).isEqualTo(Optional.of(plaintext));
        assertThat(resolver.resolve(99L, "API_KEY")).isEmpty();
    }
}
