package com.orynx.orchestrator.workflow.dag;

import com.orynx.orchestrator.execution.WorkflowExecutionRepository;
import com.orynx.orchestrator.kafka.*;
import com.orynx.orchestrator.workflow.*;
import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import com.orynx.orchestrator.workflow.event.WorkflowExecutionRequestEvent;
import com.orynx.orchestrator.workflow.task.TaskStatus;
import com.orynx.orchestrator.workflow.task.WorkflowExecutionEngine;
import com.orynx.orchestrator.workflow.task.WorkflowTask;
import com.orynx.orchestrator.workflow.task.WorkflowTaskRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class HttpCallDagValidationTest {

    private final DagValidator validator = new DagValidator();

    @Test
    void validatesHttpCallConfigAndExtractsSecretReferences() {
        DagValidator.ValidatedDag dag = validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder()
                        .taskKey("fetch").name("Fetch API").taskType("HTTP_CALL").dependsOn(List.of())
                        .config(Map.of(
                                "method", "POST",
                                "url", "https://api.example.com/v1/jobs",
                                "headers", Map.of("Authorization", "Bearer {{secret:API_KEY}}")
                        ))
                        .build()
        ));

        assertThat(dag.topologicalTasks()).hasSize(1);
        assertThat(dag.topologicalTasks().get(0).taskType()).isEqualTo("HTTP_CALL");
        Set<String> refs = DagValidator.extractSecretReferences(dag.topologicalTasks().get(0).config());
        assertThat(refs).containsExactly("API_KEY");
    }

    @Test
    void rejectsInvalidHttpCallSchemesMethodsMissingUrlAndUserInfo() {
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("h1").name("BadScheme").taskType("HTTP_CALL")
                        .dependsOn(List.of()).config(Map.of("url", "file:///etc/passwd")).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("http or https");

        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("h2").name("BadMethod").taskType("HTTP_CALL")
                        .dependsOn(List.of()).config(Map.of("url", "https://api.example.com", "method", "TRACE")).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unsupported method");

        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("h3").name("UserInfo").taskType("HTTP_CALL")
                        .dependsOn(List.of()).config(Map.of("url", "https://user:pass@api.example.com")).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("userInfo");
    }

    @Test
    void rejectsSecretPlaceholdersInUrlIncludingEncodedAndMalformedVariants() {
        String[] badUrls = {
                "https://{{secret:API_HOST}}/v1/items",
                "https://api.example.com/v1/{{secret:API_KEY}}",
                "https://api.example.com/v1/items?token={{secret:API_KEY}}",
                "https://api.example.com/v1/items?token=%7B%7Bsecret%3AAPI_KEY%7D%7D",
                "https://api.example.com/v1/items?token=%7b%7BSeCrEt:API_KEY%7d%7D",
                "https://api.example.com/v1/items?token=%257b%257bsecret%253aAPI_KEY%257d%257d",
                "https://api.example.com/v1/items?token={{secret:API_KEY",
                "https://api.example.com/v1/items?token={{secret:bad key!}}"
        };
        for (String url : badUrls) {
            assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                    CreateWorkflowTaskRequest.builder().taskKey("hs").name("SecretUrl").taskType("HTTP_CALL")
                            .dependsOn(List.of()).config(Map.of("url", url)).build()
            )))
                    .as("Expected URL secret placeholder rejection for %s", url)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("URL must not contain secret placeholders");
        }
    }

    @Test
    void startWorkflowPropagatesUserIdWithoutPlaintextSecrets() {
        WorkflowRepository wfRepo = mock(WorkflowRepository.class);
        WorkflowTaskRepository taskRepo = mock(WorkflowTaskRepository.class);
        WorkflowExecutionRepository execRepo = mock(WorkflowExecutionRepository.class);
        ExecutionRequestProducer producer = mock(ExecutionRequestProducer.class);

        WorkflowService service = new WorkflowService(
                wfRepo, mock(KafkaProducer.class), mock(WorkflowEventPublisher.class),
                taskRepo, mock(WorkflowExecutionEngine.class), producer, execRepo,
                mock(WorkflowCancellationProducer.class), mock(WorkflowPauseProducer.class),
                mock(WorkflowResumeProducer.class)
        );

        Workflow wf = Workflow.builder().id(88L).name("HTTP-WF").status(WorkflowStatus.CREATED).userId(77L).build();
        WorkflowTask t = WorkflowTask.builder()
                .id(1L).taskKey("call").name("Call").taskType("HTTP_CALL").executionOrder(1)
                .dependsOnJson("[]").configJson("{\"url\":\"https://api.example.com\",\"headers\":{\"Authorization\":\"Bearer {{secret:MY_KEY}}\"}}")
                .status(TaskStatus.PENDING).workflow(wf).build();

        when(wfRepo.findByIdAndUserId(88L, 77L)).thenReturn(Optional.of(wf));
        when(wfRepo.save(any(Workflow.class))).thenAnswer(inv -> inv.getArgument(0));
        when(taskRepo.findByWorkflowIdOrderByExecutionOrder(88L)).thenReturn(List.of(t));

        service.startWorkflow(88L, 77L);

        ArgumentCaptor<WorkflowExecutionRequestEvent> cap = ArgumentCaptor.forClass(WorkflowExecutionRequestEvent.class);
        verify(producer).publishExecutionRequest(cap.capture());
        assertThat(cap.getValue().getUserId()).isEqualTo(77L);
        assertThat(String.valueOf(cap.getValue().getTasks().get(0).getConfig())).contains("{{secret:MY_KEY}}");
    }
}
