package com.orynx.orchestrator.hitl.dto;

import com.orynx.orchestrator.hitl.ApprovalDecision;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RespondHumanWaitRequest {

    /**
     * Optional explicit executionId guard; if supplied, must match the wait's owning executionId.
     */
    private Long executionId;

    /**
     * Required when waitType == APPROVAL.
     */
    private ApprovalDecision decision;

    /**
     * Required when waitType == SIGNAL; must match expectedSignalName.
     */
    @Size(max = 64, message = "signalName must not exceed 64 characters")
    private String signalName;

    @Size(max = 1000, message = "comment must not exceed 1000 characters")
    private String comment;

    /**
     * Optional structured signal/approval payload (validated via ExecutionInputValidator).
     */
    private Map<String, Object> payload;
}
