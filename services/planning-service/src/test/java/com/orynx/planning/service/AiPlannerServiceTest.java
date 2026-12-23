package com.orynx.planning.service;

import com.orynx.planning.dto.AiWorkflowResponse;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import static org.junit.jupiter.api.Assertions.*;

class AiPlannerServiceTest {

    private final AiPlannerService service = new AiPlannerService(WebClient.builder());

    @Test
    void parsesLegacyFlatFiveTaskResponse() throws Exception {
        String json = """
                {"workflowName":"Incident Triage","tasks":["Collect logs","Classify","Draft","Review","Notify"]}
                """;
        AiWorkflowResponse res = service.parseWorkflowPlan(json);
        assertEquals("Incident Triage", res.getWorkflowName());
        assertEquals(5, res.getTasks().size());
        assertNull(res.getStructuredTasks());
    }

    @Test
    void parsesExtendedStructuredMissionResponse() throws Exception {
        String json = """
                {
                  "workflowName":"Support Triage",
                  "objective":"Triage incoming email",
                  "expectedOutcome":"Drafted and approved reply",
                  "successCriteria":["reply_approved","audit_logged"],
                  "complexity":"STANDARD",
                  "riskLevel":"MEDIUM",
                  "departments":["OPERATIONS","COMMUNICATIONS","QUALITY_ASSURANCE"],
                  "requiredConnectors":["GMAIL"],
                  "tasks":["Intake","Analyze","Draft","Approve","Send"],
                  "structuredTasks":[
                    {"taskKey":"intake","name":"Intake","department":"OPERATIONS","role":"COORDINATOR","dependsOn":[],"capabilities":["workflow.orchestrate"],"acceptanceCriteria":["scope_defined"],"requiresApproval":false,"maxRetries":2,"timeoutMs":30000},
                    {"taskKey":"send","name":"Send","department":"COMMUNICATIONS","role":"EXECUTOR","dependsOn":["intake"],"capabilities":["connector.outbound"],"acceptanceCriteria":["recipient_verified"],"requiresApproval":true,"approvalCategory":"EXTERNAL_COMMUNICATION","maxRetries":1,"timeoutMs":60000}
                  ]
                }
                """;
        AiWorkflowResponse res = service.parseWorkflowPlan(json);
        assertEquals("Triage incoming email", res.getObjective());
        assertEquals("STANDARD", res.getComplexity());
        assertEquals("MEDIUM", res.getRiskLevel());
        assertEquals(2, res.getStructuredTasks().size());
        assertEquals("EXTERNAL_COMMUNICATION", res.getStructuredTasks().get(1).getApprovalCategory());
    }

    @Test
    void rejectsMalformedOrIncompleteResponses() {
        assertThrows(IllegalArgumentException.class, () -> service.parseWorkflowPlan(""));
        assertThrows(IllegalArgumentException.class, () -> service.parseWorkflowPlan(
                "{\"workflowName\":\"Bad\",\"tasks\":[\"only one\"]}"
        ));
        assertThrows(IllegalArgumentException.class, () -> service.parseWorkflowPlan(
                "{\"workflowName\":\"Bad\",\"tasks\":[\"1\",\"2\",\"3\",\"4\",\"5\"],\"structuredTasks\":[{\"name\":\"no-key\"}]}"
        ));
    }
}
