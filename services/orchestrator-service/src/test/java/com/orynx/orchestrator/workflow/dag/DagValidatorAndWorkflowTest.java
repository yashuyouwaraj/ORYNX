package com.orynx.orchestrator.workflow.dag;

import com.orynx.orchestrator.execution.ExecutionEventConsumer;
import com.orynx.orchestrator.execution.WorkflowExecution;
import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.execution.event.TaskCompletedEvent;
import com.orynx.orchestrator.kafka.ExecutionRequestProducer;
import com.orynx.orchestrator.kafka.KafkaProducer;
import com.orynx.orchestrator.kafka.WorkflowCancellationProducer;
import com.orynx.orchestrator.kafka.WorkflowPauseProducer;
import com.orynx.orchestrator.kafka.WorkflowResumeProducer;
import com.orynx.orchestrator.workflow.Workflow;
import com.orynx.orchestrator.workflow.WorkflowEventPublisher;
import com.orynx.orchestrator.workflow.WorkflowRepository;
import com.orynx.orchestrator.workflow.WorkflowService;
import com.orynx.orchestrator.workflow.WorkflowStatus;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowRequest;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.task.TaskStatus;
import com.orynx.orchestrator.workflow.task.WorkflowExecutionEngine;
import com.orynx.orchestrator.workflow.task.WorkflowTask;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DagValidatorAndWorkflowTest {

    private final DagValidator validator = new DagValidator();

    @Test
    void validatesDiamondDagAndAssignsDeterministicTopologicalOrder() {
        List<CreateWorkflowTaskRequest> tasks = List.of(
                CreateWorkflowTaskRequest.builder().taskKey("D").name("Join").taskType("TRANSFORM").dependsOn(List.of("B", "C")).build(),
                CreateWorkflowTaskRequest.builder().taskKey("A").name("Root").taskType("NOOP").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder().taskKey("B").name("Left").taskType("ECHO").dependsOn(List.of("A")).build(),
                CreateWorkflowTaskRequest.builder().taskKey("C").name("Right").taskType("ECHO").dependsOn(List.of("A")).build()
        );

        DagValidator.ValidatedDag dag = validator.validateAndNormalize(tasks);

        assertThat(dag.edgeCount()).isEqualTo(4);
        assertThat(dag.maxDepth()).isEqualTo(3);
        List<String> keys = dag.topologicalTasks().stream().map(DagValidator.ValidatedTaskSpec::taskKey).toList();
        assertThat(keys.get(0)).isEqualTo("A");
        assertThat(keys.get(3)).isEqualTo("D");
        assertThat(keys.subList(1, 3)).containsExactlyInAnyOrder("B", "C");
    }

    @Test
    void rejectsCyclesSelfDependenciesDuplicateKeysMissingDepsAndBounds() {
        // 2-node cycle
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("A").name("A").dependsOn(List.of("B")).build(),
                CreateWorkflowTaskRequest.builder().taskKey("B").name("B").dependsOn(List.of("A")).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Cycle");

        // Self-dependency
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("A").name("A").dependsOn(List.of("A")).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Self-dependency");

        // Duplicate key
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("A").name("First").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder().taskKey("A").name("Second").dependsOn(List.of()).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Duplicate taskKey");

        // Missing dependency
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("A").name("A").dependsOn(List.of("MISSING")).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nonexistent");

        // Unsupported task type
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("A").name("A").taskType("SHELL_EXEC").dependsOn(List.of()).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Unsupported taskType");

        // Exceeds max nodes
        List<CreateWorkflowTaskRequest> tooMany = new ArrayList<>();
        for (int i = 0; i <= DagValidator.MAX_NODES; i++) {
            tooMany.add(CreateWorkflowTaskRequest.builder().taskKey("n" + i).name("N" + i).dependsOn(List.of()).build());
        }
        assertThatThrownBy(() -> validator.validateAndNormalize(tooMany))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maximum node limit");

        // Exceeds max depth
        List<CreateWorkflowTaskRequest> tooDeep = new ArrayList<>();
        for (int i = 0; i <= DagValidator.MAX_DEPTH; i++) {
            tooDeep.add(CreateWorkflowTaskRequest.builder()
                    .taskKey("d" + i)
                    .name("D" + i)
                    .dependsOn(i == 0 ? List.of() : List.of("d" + (i - 1)))
                    .build());
        }
        assertThatThrownBy(() -> validator.validateAndNormalize(tooDeep))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maximum depth");
    }

    @Test
    void supportsDisconnectedDagComponentsAndLegacyLinearFallback() {
        // Disconnected components: A -> B and C -> D
        DagValidator.ValidatedDag disconnected = validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("A").name("A").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder().taskKey("B").name("B").dependsOn(List.of("A")).build(),
                CreateWorkflowTaskRequest.builder().taskKey("C").name("C").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder().taskKey("D").name("D").dependsOn(List.of("C")).build()
        ));
        assertThat(disconnected.topologicalTasks()).hasSize(4);
        assertThat(disconnected.maxDepth()).isEqualTo(2);

        // Legacy linear tasks without dependsOn
        DagValidator.ValidatedDag linear = validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().name("Step 2").executionOrder(2).build(),
                CreateWorkflowTaskRequest.builder().name("Step 1").executionOrder(1).build()
        ));
        assertThat(linear.topologicalTasks().get(0).name()).isEqualTo("Step 1");
        assertThat(linear.topologicalTasks().get(0).dependsOn()).isEmpty();
        assertThat(linear.topologicalTasks().get(1).name()).isEqualTo("Step 2");
        assertThat(linear.topologicalTasks().get(1).dependsOn()).containsExactly("task-1");
    }

    @Test
    void workflowServiceRejectsCyclicDagBeforePersisting() {
        WorkflowRepository wfRepo = mock(WorkflowRepository.class);
        WorkflowService service = new WorkflowService(
                wfRepo, mock(KafkaProducer.class), mock(WorkflowEventPublisher.class),
                mock(WorkflowTaskRepository.class), mock(WorkflowExecutionEngine.class),
                mock(ExecutionRequestProducer.class), mock(WorkflowExecutionRepository.class),
                mock(WorkflowCancellationProducer.class), mock(WorkflowPauseProducer.class),
                mock(WorkflowResumeProducer.class)
        );

        CreateWorkflowRequest req = new CreateWorkflowRequest();
        req.setName("Cyclic-WF");
        req.setGoal("Must fail validation");
        req.setTasks(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("A").name("A").dependsOn(List.of("B")).build(),
                CreateWorkflowTaskRequest.builder().taskKey("B").name("B").dependsOn(List.of("A")).build()
        ));

        assertThatThrownBy(() -> service.createWorkflow(req, 1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cycle");
        verify(wfRepo, never()).save(any());
    }

    @Test
    void executionEventConsumerPersistsSkippedStatusOutputAndRedactedErrorByTaskKey() {
        WorkflowRepository wfRepo = mock(WorkflowRepository.class);
        WorkflowTaskRepository taskRepo = mock(WorkflowTaskRepository.class);
        WorkflowExecutionRepository execRepo = mock(WorkflowExecutionRepository.class);
        ExecutionEventConsumer consumer = new ExecutionEventConsumer(wfRepo, taskRepo, execRepo, mock(WorkflowEventPublisher.class));

        Workflow wf = Workflow.builder().id(10L).name("DAG-WF").status(WorkflowStatus.RUNNING).build();
        WorkflowTask task = WorkflowTask.builder().id(2L).taskKey("D").name("Join").executionOrder(4).status(TaskStatus.PENDING).workflow(wf).build();
        WorkflowExecution exec = WorkflowExecution.builder().id(50L).workflow(wf).status(WorkflowStatus.RUNNING).executionGeneration(1L).build();

        when(taskRepo.findByWorkflowIdAndTaskKey(10L, "D")).thenReturn(Optional.of(task));
        when(wfRepo.findById(10L)).thenReturn(Optional.of(wf));
        when(execRepo.findFirstByWorkflowIdOrderByStartedAtDesc(10L)).thenReturn(Optional.of(exec));

        consumer.consumeTaskCompleted(TaskCompletedEvent.builder()
                .workflowId(10L)
                .workflowName("DAG-WF")
                .taskKey("D")
                .taskName("Join")
                .executionOrder(4)
                .success(false)
                .skipped(true)
                .generation(1L)
                .errorMessage("Skipped due to failed upstream B password=secret123")
                .build());

        assertThat(task.getStatus()).isEqualTo(TaskStatus.SKIPPED);
        assertThat(task.getErrorMessage()).doesNotContain("secret123").contains("[REDACTED]");
    }

    @Test
    void dagValidatorValidatesMemoryWritesBoundsAndRejectsOrgOrMissingAgentKey() {
        DagValidator validator = new DagValidator();

        List<CreateWorkflowTaskRequest> valid = List.of(
                CreateWorkflowTaskRequest.builder()
                        .taskKey("research")
                        .name("Research")
                        .taskType("ECHO")
                        .agentKey("researcher")
                        .config(Map.of(
                                "message", "ok",
                                "memoryWrites", List.of(
                                        Map.of("scope", "EXECUTION", "memoryKey", "summary", "sourcePath", "output.summary", "ttlSeconds", 3600, "tags", List.of("phase2")),
                                        Map.of("scope", "AGENT", "memoryKey", "last_result", "sourcePath", "output")
                                )
                        ))
                        .build()
        );
        assertThat(validator.validateAndNormalize(valid).topologicalTasks()).hasSize(1);

        // ORG scope rejected
        List<CreateWorkflowTaskRequest> orgScope = List.of(
                CreateWorkflowTaskRequest.builder()
                        .taskKey("t1").name("T1").taskType("ECHO")
                        .config(Map.of("memoryWrites", List.of(
                                Map.of("scope", "ORG", "memoryKey", "k", "sourcePath", "output"))))
                        .build()
        );
        assertThatThrownBy(() -> validator.validateAndNormalize(orgScope))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ORG");

        // AGENT scope without agentKey rejected
        List<CreateWorkflowTaskRequest> missingAgent = List.of(
                CreateWorkflowTaskRequest.builder()
                        .taskKey("t1").name("T1").taskType("ECHO")
                        .config(Map.of("memoryWrites", List.of(
                                Map.of("scope", "AGENT", "memoryKey", "k", "sourcePath", "output"))))
                        .build()
        );
        assertThatThrownBy(() -> validator.validateAndNormalize(missingAgent))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("agentKey");

        // Invalid sourcePath rejected
        List<CreateWorkflowTaskRequest> badPath = List.of(
                CreateWorkflowTaskRequest.builder()
                        .taskKey("t1").name("T1").taskType("ECHO")
                        .config(Map.of("memoryWrites", List.of(
                                Map.of("scope", "WORKFLOW", "memoryKey", "k", "sourcePath", "input.secret"))))
                        .build()
        );
        assertThatThrownBy(() -> validator.validateAndNormalize(badPath))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sourcePath");
    }

    @Test
    void dagValidatorAcceptsAgentAndAgentMemoryInConfigHttpAndWhenAndRequiresAgentKey() {
        DagValidator validator = new DagValidator();

        List<CreateWorkflowTaskRequest> valid = List.of(
                CreateWorkflowTaskRequest.builder()
                        .taskKey("notify")
                        .name("Notify")
                        .taskType("HTTP_CALL")
                        .agentKey("notifier-1")
                        .config(Map.of(
                                "url", "https://api.example.com/agents/{{agent.agentKey}}?mode={{agentMemory.mode}}",
                                "method", "POST",
                                "headers", Map.of("X-Agent-Role", "{{agent.role}}"),
                                "body", "{\"persona\":\"{{agentMemory.persona}}\"}"
                        ))
                        .when(Map.of("left", "{{agent.role}}", "operator", "EQ", "right", "NOTIFIER"))
                        .build()
        );
        assertThat(validator.validateAndNormalize(valid).topologicalTasks()).hasSize(1);

        // Missing agentKey with {{agent.*}} in config rejected
        List<CreateWorkflowTaskRequest> missingAgentConfig = List.of(
                CreateWorkflowTaskRequest.builder()
                        .taskKey("t1").name("T1").taskType("ECHO")
                        .config(Map.of("message", "{{agent.role}}"))
                        .build()
        );
        assertThatThrownBy(() -> validator.validateAndNormalize(missingAgentConfig))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("agentKey");

        // Missing agentKey with {{agentMemory.*}} in when rejected
        List<CreateWorkflowTaskRequest> missingAgentWhen = List.of(
                CreateWorkflowTaskRequest.builder()
                        .taskKey("t1").name("T1").taskType("ECHO")
                        .config(Map.of("message", "ok"))
                        .when(Map.of("left", "{{agentMemory.enabled}}", "operator", "EQ", "right", true))
                        .build()
        );
        assertThatThrownBy(() -> validator.validateAndNormalize(missingAgentWhen))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("agentKey");
    }

    @Test
    void validatesNormalizesAndDefaultsTaskPriority() {
        List<CreateWorkflowTaskRequest> tasks = List.of(
                CreateWorkflowTaskRequest.builder().taskKey("t-default").name("Default").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder().taskKey("t-blank").name("Blank").priority("   ").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder().taskKey("t-low").name("Low").priority(" low ").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder().taskKey("t-normal").name("Normal").priority("Normal").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder().taskKey("t-high").name("High").priority("high").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder().taskKey("t-crit").name("Critical").priority("CRITICAL").dependsOn(List.of()).build()
        );

        DagValidator.ValidatedDag dag = validator.validateAndNormalize(tasks);

        assertThat(dag.topologicalTasks())
                .extracting(DagValidator.ValidatedTaskSpec::taskKey, DagValidator.ValidatedTaskSpec::priority)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("t-default", "NORMAL"),
                        org.assertj.core.groups.Tuple.tuple("t-blank", "NORMAL"),
                        org.assertj.core.groups.Tuple.tuple("t-low", "LOW"),
                        org.assertj.core.groups.Tuple.tuple("t-normal", "NORMAL"),
                        org.assertj.core.groups.Tuple.tuple("t-high", "HIGH"),
                        org.assertj.core.groups.Tuple.tuple("t-crit", "CRITICAL")
                );

        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("bad").name("Bad").priority("URGENT").dependsOn(List.of()).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unsupported priority");
    }

    @Test
    void workflowServiceRoundTripsPriorityAcrossCreateUpdateVersionReadAndExecutionTasks() {
        WorkflowRepository wfRepo = mock(WorkflowRepository.class);
        WorkflowTaskRepository taskRepo = mock(WorkflowTaskRepository.class);
        WorkflowExecutionRepository execRepo = mock(WorkflowExecutionRepository.class);
        com.orynx.orchestrator.workflow.version.WorkflowVersionRepository versionRepo =
                mock(com.orynx.orchestrator.workflow.version.WorkflowVersionRepository.class);
        com.orynx.orchestrator.execution.WorkflowExecutionTaskRepository execTaskRepo =
                mock(com.orynx.orchestrator.execution.WorkflowExecutionTaskRepository.class);

        WorkflowService service = new WorkflowService(
                wfRepo, mock(KafkaProducer.class), mock(WorkflowEventPublisher.class),
                taskRepo, mock(WorkflowExecutionEngine.class),
                mock(ExecutionRequestProducer.class), execRepo,
                mock(WorkflowCancellationProducer.class), mock(WorkflowPauseProducer.class),
                mock(WorkflowResumeProducer.class)
        );
        service.setWorkflowVersionRepository(versionRepo);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "workflowExecutionTaskRepository", execTaskRepo);

        List<WorkflowTask> persistedTasks = new ArrayList<>();
        when(wfRepo.save(any(Workflow.class))).thenAnswer(inv -> {
            Workflow wf = inv.getArgument(0);
            if (wf.getId() == null) {
                wf.setId(42L);
            }
            return wf;
        });
        when(taskRepo.saveAll(any())).thenAnswer(inv -> {
            persistedTasks.clear();
            persistedTasks.addAll(inv.getArgument(0));
            return persistedTasks;
        });
        when(taskRepo.findByWorkflowIdOrderByExecutionOrder(42L)).thenAnswer(inv -> List.copyOf(persistedTasks));
        when(versionRepo.save(any())).thenAnswer(inv -> {
            com.orynx.orchestrator.workflow.version.WorkflowVersion v = inv.getArgument(0);
            if (v.getId() == null) {
                org.springframework.test.util.ReflectionTestUtils.setField(
                        v, "id", 100L + (v.getVersionNumber() != null ? v.getVersionNumber() : 1));
            }
            return v;
        });

        CreateWorkflowRequest createReq = new CreateWorkflowRequest();
        createReq.setName("Priority-WF");
        createReq.setGoal("Test priority round-trip");
        createReq.setTasks(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("crit").name("Crit").priority("critical").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder().taskKey("def").name("Def").dependsOn(List.of()).build()
        ));

        Workflow created = service.createWorkflow(createReq, 7L);
        assertThat(persistedTasks)
                .extracting(WorkflowTask::getTaskKey, WorkflowTask::getPriority)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("crit", "CRITICAL"),
                        org.assertj.core.groups.Tuple.tuple("def", "NORMAL")
                );

        // Legacy version JSON without a priority field normalizes to NORMAL on readback
        com.orynx.orchestrator.workflow.version.WorkflowVersion legacyVersion =
                com.orynx.orchestrator.workflow.version.WorkflowVersion.builder()
                        .id(101L)
                        .workflow(created)
                        .versionNumber(1)
                        .name("Priority-WF")
                        .goal("Test priority round-trip")
                        .definitionJson("{\"tasks\":[{\"taskKey\":\"legacy\",\"name\":\"Legacy\",\"taskType\":\"NOOP\",\"executionOrder\":1}]}")
                        .createdAt(1000L)
                        .createdByUserId(7L)
                        .build();
        when(wfRepo.findByIdAndUserId(42L, 7L)).thenReturn(Optional.of(created));
        when(versionRepo.findByWorkflowIdAndVersionNumber(42L, 1)).thenReturn(Optional.of(legacyVersion));

        var legacyDetail = service.getWorkflowVersion(42L, 1, 7L);
        assertThat(legacyDetail.getDefinition().getTasks()).hasSize(1);
        assertThat(legacyDetail.getDefinition().getTasks().get(0).getPriority()).isEqualTo("NORMAL");

        // updateWorkflow creates a new version with updated priorities
        com.orynx.orchestrator.workflow.dto.UpdateWorkflowRequest updateReq =
                new com.orynx.orchestrator.workflow.dto.UpdateWorkflowRequest();
        updateReq.setName("Priority-WF-v2");
        updateReq.setGoal("Updated priorities");
        updateReq.setExpectedVersion(1);
        updateReq.setTasks(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("crit").name("Crit").priority("LOW").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder().taskKey("def").name("Def").priority("HIGH").dependsOn(List.of()).build()
        ));

        var v2Detail = service.updateWorkflow(42L, updateReq, 7L);
        assertThat(v2Detail.getVersionNumber()).isEqualTo(2);
        assertThat(v2Detail.getDefinition().getTasks())
                .extracting(com.orynx.orchestrator.workflow.event.dto.TaskExecutionRequest::getTaskKey,
                        com.orynx.orchestrator.workflow.event.dto.TaskExecutionRequest::getPriority)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("crit", "LOW"),
                        org.assertj.core.groups.Tuple.tuple("def", "HIGH")
                );

        // Execution task readback preserves priority from WorkflowExecutionTask
        WorkflowExecution exec = WorkflowExecution.builder().id(555L).workflow(created).status(WorkflowStatus.RUNNING).build();
        when(execRepo.findByIdAndWorkflowId(555L, 42L)).thenReturn(Optional.of(exec));
        when(execTaskRepo.findByExecutionIdOrderByExecutionOrderAscIdAsc(555L)).thenReturn(List.of(
                com.orynx.orchestrator.execution.WorkflowExecutionTask.builder()
                        .id(901L).executionId(555L).workflowId(42L).taskKey("crit").name("Crit")
                        .taskType("NOOP").priority("HIGH").status(TaskStatus.PENDING).executionOrder(1).build()
        ));
        com.orynx.orchestrator.common.security.UserContext.set(7L, "test@orynx.local");
        try {
            List<WorkflowTask> execTasks = service.getExecutionTasks(42L, 555L);
            assertThat(execTasks).hasSize(1);
            assertThat(execTasks.get(0).getPriority()).isEqualTo("HIGH");
        } finally {
            com.orynx.orchestrator.common.security.UserContext.clear();
        }
    }
}
