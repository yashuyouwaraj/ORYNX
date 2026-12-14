package com.orynx.orchestrator.chain;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.orchestrator.common.security.UserContext;
import com.orynx.orchestrator.execution.ExecutionEventConsumer;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.execution.dto.WorkflowExecutionResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.table=flyway_schema_history_orchestrator",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.flyway.validate-on-migrate=true",
        "orynx.schema.verify-invariants=true",
        "orynx.legacy-migrations.enabled=false",
        "orynx.admission.enabled=false",
        "orynx.outbox.write-enabled=true",
        "orynx.outbox.relay.enabled=false",
        "spring.kafka.listener.auto-startup=false",
        "orynx.scheduler.enabled=false",
        "orynx.chain.poller.enabled=false",
        "orynx.chain.after-commit-wakeup=false",
        "orynx.chain.max-depth=3",
        "orynx.secrets.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@Testcontainers(disabledWithoutDocker = true)
class WorkflowExecutionChildrenPostgreSqlTest {

    private static TimeZone previousTimeZone;

    @BeforeAll
    static void setUtcTimeZoneForPostgres17() {
        previousTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }

    @AfterAll
    static void restoreTimeZone() {
        if (previousTimeZone != null) {
            TimeZone.setDefault(previousTimeZone);
        }
    }

    private static final KeyPair RSA_KEY_PAIR = generateRsaKeyPair();

    private static KeyPair generateRsaKeyPair() {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            return gen.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17")
            .withDatabaseName("orynx_orch_children_test")
            .withUsername("orynx")
            .withPassword("orynx_test_pass");

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        String publicPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(RSA_KEY_PAIR.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
        registry.add("orynx.jwt.public-key-pem", () -> publicPem);
        registry.add("orynx.jwt.revocation.enabled", () -> "false");
    }

    @Autowired
    private WorkflowService workflowService;

    @Autowired
    private WorkflowRepository workflowRepository;

    @Autowired
    private WorkflowExecutionRepository workflowExecutionRepository;

    @Autowired
    private ExecutionEventConsumer executionEventConsumer;

    @MockBean
    private com.orynx.orchestrator.kafka.KafkaProducer kafkaProducer;

    @BeforeEach
    void clearUserContext() {
        UserContext.clear();
    }

    private CreateWorkflowTaskRequest echoTask(String key) {
        CreateWorkflowTaskRequest task = new CreateWorkflowTaskRequest();
        task.setTaskKey(key);
        task.setName("Task " + key);
        task.setTaskType("ECHO");
        task.setExecutionOrder(0);
        task.setConfig(Map.of("message", "hello"));
        return task;
    }

    private Workflow createWorkflow(long userId, String name, Long dependsOnId, boolean autoTrigger) {
        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName(name);
        req.setGoal("Children test");
        req.setDependsOnWorkflowId(dependsOnId);
        req.setAutoTriggerOnDependency(autoTrigger ? Boolean.TRUE : Boolean.FALSE);
        req.setTasks(List.of(echoTask("echo")));
        return workflowService.createWorkflow(req, userId);
    }

    @Test
    void getChildExecutions_returnsChildrenWithCorrectFields_andParentWorkflowId() {
        long userId = 9001L;
        Workflow parent = createWorkflow(userId, "Parent", null, false);
        Workflow child = createWorkflow(userId, "Child", parent.getId(), true);

        // start a parent execution
        UserContext.set(userId, "u9001@test.local");
        WorkflowExecutionResponse parentExec = workflowService.startTriggeredExecution(
                parent.getId(), null, userId, false, "parent-idem-1", "MANUAL");
        assertThat(parentExec.getWorkflowId()).isEqualTo(parent.getId());

        // start chained child execution (simulating chain)
        WorkflowExecutionResponse childExec = workflowService.startChainedExecution(
                child.getId(), null, userId, "child-idem-1", parentExec.getId(), 1);
        assertThat(childExec.getParentExecutionId()).isEqualTo(parentExec.getId());
        assertThat(childExec.getParentWorkflowId()).isEqualTo(parent.getId());
        assertThat(childExec.getWorkflowId()).isEqualTo(child.getId());
        assertThat(childExec.getTriggerSource()).isEqualTo("WORKFLOW_CHAIN");
        assertThat(childExec.getChainDepth()).isEqualTo(1);

        // fetch children via service method
        List<WorkflowExecutionResponse> children = workflowService.getChildExecutions(parent.getId(), parentExec.getId());
        assertThat(children).hasSize(1);
        WorkflowExecutionResponse c = children.get(0);
        assertThat(c.getId()).isEqualTo(childExec.getId());
        assertThat(c.getWorkflowId()).isEqualTo(child.getId());
        assertThat(c.getParentExecutionId()).isEqualTo(parentExec.getId());
        assertThat(c.getParentWorkflowId()).isEqualTo(parent.getId());
        assertThat(c.getTriggerSource()).isEqualTo("WORKFLOW_CHAIN");
        assertThat(c.getChainDepth()).isEqualTo(1);
        UserContext.clear();
    }

    @Test
    void getChildExecutions_emptyWhenNoChildren() {
        long userId = 9002L;
        Workflow parent = createWorkflow(userId, "Parent2", null, false);
        UserContext.set(userId, "u9002@test.local");
        WorkflowExecutionResponse parentExec = workflowService.startTriggeredExecution(
                parent.getId(), null, userId, false, "parent-idem-2", "MANUAL");
        List<WorkflowExecutionResponse> children = workflowService.getChildExecutions(parent.getId(), parentExec.getId());
        assertThat(children).isEmpty();
        UserContext.clear();
    }

    @Test
    void getChildExecutions_ownerIsolation_deniedForOtherUser() {
        long userId = 9003L;
        long otherUserId = 9004L;
        Workflow parent = createWorkflow(userId, "Parent3", null, false);
        Workflow child = createWorkflow(userId, "Child3", parent.getId(), true);
        UserContext.set(userId, "u9003@test.local");
        WorkflowExecutionResponse parentExec = workflowService.startTriggeredExecution(
                parent.getId(), null, userId, false, "parent-idem-3", "MANUAL");
        workflowService.startChainedExecution(child.getId(), null, userId, "child-idem-3", parentExec.getId(), 1);
        UserContext.clear();

        // other user tries to access
        UserContext.set(otherUserId, "u9004@test.local");
        assertThatThrownBy(() -> workflowService.getChildExecutions(parent.getId(), parentExec.getId()))
                .isInstanceOf(com.orynx.orchestrator.common.exception.WorkflowNotFoundException.class);
        UserContext.clear();
    }

    @Test
    void getChildExecutions_deterministicOrdering_andCrossWorkflowRelationship() {
        long userId = 9010L;
        Workflow parent = createWorkflow(userId, "ParentOrd", null, false);
        Workflow childA = createWorkflow(userId, "ChildOrdA", parent.getId(), true);
        Workflow childB = createWorkflow(userId, "ChildOrdB", parent.getId(), true);

        UserContext.set(userId, "u9010@test.local");
        WorkflowExecutionResponse parentExec = workflowService.startTriggeredExecution(
                parent.getId(), null, userId, false, "parent-ord-1", "MANUAL");

        // Two children from different child workflows, same parent execution (cross-workflow relationship)
        WorkflowExecutionResponse c1 = workflowService.startChainedExecution(
                childA.getId(), null, userId, "child-ord-1", parentExec.getId(), 1);
        WorkflowExecutionResponse c2 = workflowService.startChainedExecution(
                childB.getId(), null, userId, "child-ord-2", parentExec.getId(), 1);

        List<WorkflowExecutionResponse> children = workflowService.getChildExecutions(parent.getId(), parentExec.getId());
        assertThat(children).hasSize(2);

        // Correct fields and cross-workflow parent-child relationship
        assertThat(children).allSatisfy(c -> {
            assertThat(c.getParentExecutionId()).isEqualTo(parentExec.getId());
            assertThat(c.getParentWorkflowId()).isEqualTo(parent.getId());
            assertThat(c.getTriggerSource()).isEqualTo("WORKFLOW_CHAIN");
            assertThat(c.getChainDepth()).isEqualTo(1);
        });
        assertThat(children).extracting(WorkflowExecutionResponse::getWorkflowId)
                .containsExactlyInAnyOrder(childA.getId(), childB.getId());
        assertThat(children).extracting(WorkflowExecutionResponse::getId)
                .containsExactlyInAnyOrder(c1.getId(), c2.getId());

        // Deterministic ordering: startedAt desc, id desc (as defined by repository query)
        for (int i = 0; i < children.size() - 1; i++) {
            WorkflowExecutionResponse a = children.get(i);
            WorkflowExecutionResponse b = children.get(i + 1);
            long aStarted = a.getStartedAt() != null ? a.getStartedAt() : Long.MIN_VALUE;
            long bStarted = b.getStartedAt() != null ? b.getStartedAt() : Long.MIN_VALUE;
            boolean ordered = aStarted > bStarted
                    || (aStarted == bStarted && a.getId() != null && b.getId() != null && a.getId() > b.getId());
            assertThat(ordered)
                    .as("children should be ordered by startedAt desc, id desc")
                    .isTrue();
        }
        UserContext.clear();
    }

    @Test
    void getChildExecutions_missingOrInaccessibleParent_throws() {
        long userId = 9020L;
        long otherUserId = 9021L;
        Workflow parent = createWorkflow(userId, "ParentMiss", null, false);
        UserContext.set(userId, "u9020@test.local");
        WorkflowExecutionResponse parentExec = workflowService.startTriggeredExecution(
                parent.getId(), null, userId, false, "parent-miss-1", "MANUAL");
        UserContext.clear();

        // Missing workflow
        UserContext.set(userId, "u9020@test.local");
        assertThatThrownBy(() -> workflowService.getChildExecutions(999999999L, parentExec.getId()))
                .isInstanceOf(com.orynx.orchestrator.common.exception.WorkflowNotFoundException.class);

        // Missing execution under existing workflow
        assertThatThrownBy(() -> workflowService.getChildExecutions(parent.getId(), 999999999L))
                .isInstanceOf(com.orynx.orchestrator.common.exception.WorkflowNotFoundException.class);

        // Execution exists but belongs to a different workflow
        Workflow otherParent = createWorkflow(userId, "OtherParentMiss", null, false);
        WorkflowExecutionResponse otherExec = workflowService.startTriggeredExecution(
                otherParent.getId(), null, userId, false, "other-parent-miss-1", "MANUAL");
        assertThatThrownBy(() -> workflowService.getChildExecutions(parent.getId(), otherExec.getId()))
                .isInstanceOf(com.orynx.orchestrator.common.exception.WorkflowNotFoundException.class);
        UserContext.clear();

        // Inaccessible workflow (other user)
        UserContext.set(otherUserId, "u9021@test.local");
        assertThatThrownBy(() -> workflowService.getChildExecutions(parent.getId(), parentExec.getId()))
                .isInstanceOf(com.orynx.orchestrator.common.exception.WorkflowNotFoundException.class);
        UserContext.clear();
    }

    @Test
    void executionDetailAndHistory_includeParentWorkflowIdForChainedExecution() {
        long userId = 9030L;
        Workflow parent = createWorkflow(userId, "ParentHist", null, false);
        Workflow child = createWorkflow(userId, "ChildHist", parent.getId(), true);

        UserContext.set(userId, "u9030@test.local");
        WorkflowExecutionResponse parentExec = workflowService.startTriggeredExecution(
                parent.getId(), null, userId, false, "parent-hist-1", "MANUAL");
        WorkflowExecutionResponse childExec = workflowService.startChainedExecution(
                child.getId(), null, userId, "child-hist-1", parentExec.getId(), 1);

        // Detail mapping
        WorkflowExecutionResponse detail = workflowService.getExecutionById(child.getId(), childExec.getId());
        assertThat(detail.getId()).isEqualTo(childExec.getId());
        assertThat(detail.getWorkflowId()).isEqualTo(child.getId());
        assertThat(detail.getParentExecutionId()).isEqualTo(parentExec.getId());
        assertThat(detail.getParentWorkflowId()).isEqualTo(parent.getId());
        assertThat(detail.getTriggerSource()).isEqualTo("WORKFLOW_CHAIN");

        // History mapping (child workflow history contains chained execution with parentWorkflowId)
        List<WorkflowExecutionResponse> history = workflowService.getWorkflowExecutionHistory(child.getId());
        assertThat(history).isNotEmpty();
        WorkflowExecutionResponse histRow = history.stream()
                .filter(e -> e.getId().equals(childExec.getId()))
                .findFirst()
                .orElseThrow();
        assertThat(histRow.getWorkflowId()).isEqualTo(child.getId());
        assertThat(histRow.getParentExecutionId()).isEqualTo(parentExec.getId());
        assertThat(histRow.getParentWorkflowId()).isEqualTo(parent.getId());

        // Parent detail/history should have no parent linkage
        WorkflowExecutionResponse parentDetail = workflowService.getExecutionById(parent.getId(), parentExec.getId());
        assertThat(parentDetail.getParentExecutionId()).isNull();
        assertThat(parentDetail.getParentWorkflowId()).isNull();
        UserContext.clear();
    }

    @Test
    void pagedExecutionHistory_andDetail_includeAllChainFields() {
        long userId = 9040L;
        Workflow parent = createWorkflow(userId, "ParentPaged", null, false);
        Workflow child = createWorkflow(userId, "ChildPaged", parent.getId(), true);

        UserContext.set(userId, "u9040@test.local");
        WorkflowExecutionResponse parentExec = workflowService.startTriggeredExecution(
                parent.getId(), null, userId, false, "parent-paged-1", "MANUAL");
        WorkflowExecutionResponse childExec = workflowService.startChainedExecution(
                child.getId(), null, userId, "child-paged-1", parentExec.getId(), 1);

        // Detail: full chain metadata present
        WorkflowExecutionResponse detail = workflowService.getExecutionById(child.getId(), childExec.getId());
        assertThat(detail.getWorkflowId()).isEqualTo(child.getId());
        assertThat(detail.getTriggerSource()).isEqualTo("WORKFLOW_CHAIN");
        assertThat(detail.getChainDepth()).isEqualTo(1);

        // Paged history (the endpoint backing the UI execution history panel)
        org.springframework.data.domain.Page<WorkflowExecutionResponse> page =
                workflowService.getWorkflowExecutionHistory(
                        child.getId(), org.springframework.data.domain.PageRequest.of(0, 10), userId);
        WorkflowExecutionResponse row = page.getContent().stream()
                .filter(e -> e.getId().equals(childExec.getId()))
                .findFirst()
                .orElseThrow();
        assertThat(row.getWorkflowId()).isEqualTo(child.getId());
        assertThat(row.getParentExecutionId()).isEqualTo(parentExec.getId());
        assertThat(row.getParentWorkflowId()).isEqualTo(parent.getId());
        assertThat(row.getTriggerSource()).isEqualTo("WORKFLOW_CHAIN");
        assertThat(row.getChainDepth()).isEqualTo(1);
        UserContext.clear();
    }
}