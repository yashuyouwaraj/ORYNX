package com.orynx.planning.service;


import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.orynx.planning.dto.AiWorkflowResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;


@Service
@RequiredArgsConstructor
@Slf4j
public class AiPlannerService {

    @Value("${nvidia.api.url}")
    private String apiUrl;

    @Value("${nvidia.api.key}")
    private String apiKey;

    @Value("${nvidia.api.model:nvidia/nemotron-3.5-lightning-30b-a3b}")
    private String model;

    @Value("${nvidia.api.max-tokens:1024}")
    private int maxTokens;

    @Value("${nvidia.api.enable-thinking:false}")
    private boolean enableThinking;

    private final ObjectMapper objectMapper =
            new ObjectMapper();
    private final WebClient.Builder webclientBuilder;

    public AiWorkflowResponse
    generateWorkflowPlan(
            String goal
    ) {

        try {

            WebClient client =
                    webclientBuilder
                            .baseUrl(apiUrl)
                            .defaultHeader(
                                    HttpHeaders.AUTHORIZATION,
                                    "Bearer " + apiKey
                            )
                            .codecs(configurer ->
                                    configurer.defaultCodecs()
                                            .maxInMemorySize(
                                                    10 * 1024 * 1024
                                            )
                            )
                            .build();

            String prompt = """
                Generate a concise orchestration workflow for this goal:
                %s

                Return only valid JSON, with no Markdown or explanation, in exactly this shape:
                {"workflowName":"short descriptive name","tasks":["task 1","task 2","task 3","task 4","task 5"]}

                The tasks must be five distinct, actionable execution steps.
                """.formatted(goal);

            Map<String, Object> requestBody =
                    Map.of(
                            "model",
                            model,

                            "messages",
                            List.of(
                                    Map.of(
                                            "role",
                                            "user",
                                            "content",
                                            prompt
                                    )
                            ),

                            "temperature",
                            0.2,

                            "max_tokens",
                            maxTokens,

                            "chat_template_kwargs",
                            Map.of("enable_thinking", enableThinking)
                    );

            String response =
                    client.post()
                            .contentType(
                                    MediaType.APPLICATION_JSON
                            )
                            .bodyValue(requestBody)
                            .retrieve()
                            .bodyToMono(String.class)
                            .block();

            JsonNode root =
                    objectMapper.readTree(response);

            String content =
                    root.path("choices")
                            .get(0)
                            .path("message")
                            .path("content")
                            .asText();

            log.info(
                    "AI Response: {}",
                    content
            );

            return parseWorkflowPlan(content);

        } catch (Exception e) {

            log.error(
                    "AI Planner Error",
                    e
            );

            throw new RuntimeException(
                    e.getMessage()
            );
        }
    }

    AiWorkflowResponse parseWorkflowPlan(String content) throws Exception {
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("AI response content is empty");
        }
        String json = content.trim()
                .replaceFirst("(?is)^```(?:json)?\\s*", "")
                .replaceFirst("(?is)\\s*```$", "");
        JsonNode plan = objectMapper.readTree(json);

        String workflowName = plan.path("workflowName").asText().trim();
        List<String> tasks = new ArrayList<>();
        for (JsonNode task : plan.path("tasks")) {
            String taskName = task.asText().trim();
            if (!taskName.isBlank()) {
                tasks.add(taskName);
            }
        }

        if (workflowName.isBlank() || tasks.size() != 5) {
            throw new IllegalArgumentException("AI response must contain a workflow name and exactly five tasks");
        }

        List<String> successCriteria = readStringList(plan.path("successCriteria"), 12);
        List<String> departments = readStringList(plan.path("departments"), 8);
        List<String> requiredConnectors = readStringList(plan.path("requiredConnectors"), 8);
        List<AiWorkflowResponse.StructuredTask> structuredTasks = readStructuredTasks(plan.path("structuredTasks"));

        return AiWorkflowResponse.builder()
                .workflowName(workflowName)
                .tasks(tasks)
                .objective(textOrNull(plan.path("objective")))
                .expectedOutcome(textOrNull(plan.path("expectedOutcome")))
                .successCriteria(successCriteria.isEmpty() ? null : successCriteria)
                .complexity(textOrNull(plan.path("complexity")))
                .riskLevel(textOrNull(plan.path("riskLevel")))
                .departments(departments.isEmpty() ? null : departments)
                .requiredConnectors(requiredConnectors.isEmpty() ? null : requiredConnectors)
                .structuredTasks(structuredTasks.isEmpty() ? null : structuredTasks)
                .build();
    }

    private String textOrNull(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        String t = node.asText().trim();
        return t.isBlank() ? null : t;
    }

    private List<String> readStringList(JsonNode arrayNode, int limit) {
        List<String> out = new ArrayList<>();
        if (arrayNode == null || !arrayNode.isArray()) return out;
        for (JsonNode item : arrayNode) {
            if (out.size() >= limit) break;
            String t = item.asText().trim();
            if (!t.isBlank()) out.add(t);
        }
        return out;
    }

    private List<AiWorkflowResponse.StructuredTask> readStructuredTasks(JsonNode arrayNode) {
        List<AiWorkflowResponse.StructuredTask> out = new ArrayList<>();
        if (arrayNode == null || !arrayNode.isArray()) return out;
        for (JsonNode node : arrayNode) {
            if (out.size() >= 16) break;
            String taskKey = textOrNull(node.path("taskKey"));
            String name = textOrNull(node.path("name"));
            if (taskKey == null || name == null) {
                throw new IllegalArgumentException("Each structuredTask must include taskKey and name");
            }
            out.add(AiWorkflowResponse.StructuredTask.builder()
                    .taskKey(taskKey)
                    .name(name)
                    .department(textOrNull(node.path("department")))
                    .role(textOrNull(node.path("role")))
                    .dependsOn(readStringList(node.path("dependsOn"), 16))
                    .capabilities(readStringList(node.path("capabilities"), 8))
                    .acceptanceCriteria(readStringList(node.path("acceptanceCriteria"), 12))
                    .requiresApproval(node.has("requiresApproval") ? node.path("requiresApproval").asBoolean() : null)
                    .approvalCategory(textOrNull(node.path("approvalCategory")))
                    .maxRetries(node.has("maxRetries") && node.path("maxRetries").isInt() ? node.path("maxRetries").asInt() : null)
                    .timeoutMs(node.has("timeoutMs") && node.path("timeoutMs").isNumber() ? node.path("timeoutMs").asLong() : null)
                    .build());
        }
        return out;
    }

}
