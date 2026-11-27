package com.orynx.orchestrator;

import com.orynx.orchestrator.secrets.AesGcmSecretCipher;
import com.orynx.orchestrator.secrets.CreateSecretRequest;
import com.orynx.orchestrator.secrets.SecretMetadataResponse;
import com.orynx.orchestrator.secrets.SecretNotFoundException;
import com.orynx.orchestrator.secrets.SecretService;
import com.orynx.orchestrator.secrets.UserSecret;
import com.orynx.orchestrator.secrets.UserSecretRepository;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.task.TaskStatus;
import com.orynx.orchestrator.workflow.task.WorkflowTask;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 31: Real PostgreSQL 17 persistence integration tests for Step 29 encrypted secrets vault
 * (user_secrets DDL, AES-256-GCM at rest, user isolation, unique constraints) and Step 30/31
 * workflow_tasks columns (when_json, join_policy, retry_policy_json).
 */
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.flyway.enabled=false",
        "orynx.schema.verify-invariants=false",
        "spring.jpa.show-sql=false"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
class Step31PostgreSqlPersistenceTest {

    private static TimeZone previousTimeZone;

    @BeforeAll
    static void setUtcTimeZoneForPostgres17() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void restorePreviousTimeZone() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_test")
            .withUsername("orynx")
            .withPassword("orynx_test_pass");

    @DynamicPropertySource
    static void registerDataSource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private UserSecretRepository userSecretRepository;

    @Autowired
    private WorkflowRepository workflowRepository;

    @Autowired
    private WorkflowTaskRepository workflowTaskRepository;

    @Test
    void persistsEncryptedUserSecretsWithUserIsolationAndUniqueConstraintOnPostgres17() {
        String masterKey = Base64.getEncoder().encodeToString(
                "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)
        );
        AesGcmSecretCipher cipher = new AesGcmSecretCipher(masterKey, 1);
        SecretService secretService = new SecretService(userSecretRepository, cipher);

        String plaintext = "sk_live_super_secret_token_999";
        SecretMetadataResponse created = secretService.createOrUpdateSecret(
                CreateSecretRequest.builder().secretKey("STRIPE_KEY").value(plaintext).build(),
                101L
        );

        assertThat(created.getId()).isNotNull();
        assertThat(created.getSecretKey()).isEqualTo("STRIPE_KEY");
        assertThat(created.getKeyVersion()).isEqualTo(1);

        UserSecret stored = userSecretRepository.findByUserIdAndSecretKey(101L, "STRIPE_KEY").orElseThrow();
        assertThat(stored.getEncryptedValue()).doesNotContain(plaintext);
        assertThat(stored.getIv()).isNotBlank();
        assertThat(cipher.decrypt(stored.getEncryptedValue(), stored.getIv(), stored.getKeyVersion()))
                .isEqualTo(plaintext);

        // User 202 cannot see or delete User 101's secret
        assertThat(secretService.existsForUser(202L, "STRIPE_KEY")).isFalse();
        assertThat(secretService.listSecrets(202L)).isEmpty();
        assertThatThrownBy(() -> secretService.deleteSecret(created.getId(), 202L))
                .isInstanceOf(SecretNotFoundException.class);

        // Same key name allowed for distinct user 202
        secretService.createOrUpdateSecret(
                CreateSecretRequest.builder().secretKey("STRIPE_KEY").value("other-user-token").build(),
                202L
        );
        assertThat(secretService.existsForUser(202L, "STRIPE_KEY")).isTrue();

        // Duplicate (user_id, secret_key) enforced by PostgreSQL uk_user_secrets_user_key
        Instant now = Instant.now();
        UserSecret duplicate = UserSecret.builder()
                .userId(101L)
                .secretKey("STRIPE_KEY")
                .encryptedValue("dup")
                .iv("dupiv")
                .keyVersion(1)
                .createdAt(now)
                .updatedAt(now)
                .build();
        assertThatThrownBy(() -> userSecretRepository.saveAndFlush(duplicate))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void persistsStep30AndStep31WorkflowTaskColumnsOnPostgres17() {
        Workflow wf = workflowRepository.saveAndFlush(Workflow.builder()
                .name("step31-pg-wf")
                .goal("Verify PostgreSQL DDL for when_json, join_policy, retry_policy_json")
                .status(WorkflowStatus.CREATED)
                .userId(101L)
                .build());

        WorkflowTask task = WorkflowTask.builder()
                .taskKey("charge")
                .name("Charge Customer")
                .taskType("HTTP_CALL")
                .status(TaskStatus.PENDING)
                .executionOrder(1)
                .dependsOnJson("[\"fetch\"]")
                .configJson("{\"method\":\"POST\",\"url\":\"https://api.example.com/charge\"}")
                .whenJson("{\"left\":\"{{tasks.fetch.output.statusCode}}\",\"operator\":\"EQ\",\"right\":200}")
                .joinPolicy("ANY_SUCCESS")
                .retryPolicyJson("{\"initialBackoffMs\":250,\"maxBackoffMs\":5000,\"backoffMultiplier\":2.0,\"jitter\":true}")
                .timeoutMs(15_000L)
                .maxRetries(3)
                .workflow(wf)
                .build();

        workflowTaskRepository.saveAndFlush(task);

        List<WorkflowTask> loaded = workflowTaskRepository.findByWorkflowIdOrderByExecutionOrder(wf.getId());
        assertThat(loaded).hasSize(1);
        WorkflowTask persisted = loaded.get(0);
        assertThat(persisted.getWhenJson()).contains("tasks.fetch.output.statusCode");
        assertThat(persisted.getJoinPolicy()).isEqualTo("ANY_SUCCESS");
        assertThat(persisted.getRetryPolicyJson()).contains("\"initialBackoffMs\":250");
        assertThat(persisted.getRetryPolicyJson()).contains("\"maxBackoffMs\":5000");
        assertThat(persisted.getDependsOn()).containsExactly("fetch");
    }
}
