package com.orynx.memory.dto;

import lombok.*;

import java.util.List;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ExecutionSnapshotRequest {

    private Long userId;
    private Long workflowId;
    private Long executionId;
    private List<String> agentKeys;
}
