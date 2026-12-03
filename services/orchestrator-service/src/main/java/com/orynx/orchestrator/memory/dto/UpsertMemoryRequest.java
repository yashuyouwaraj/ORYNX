package com.orynx.orchestrator.memory.dto;

import com.orynx.orchestrator.memory.MemoryScope;
import lombok.*;

import java.util.List;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UpsertMemoryRequest {

    private MemoryScope scope;

    private String scopeKey;

    private String memoryKey;

    private Object value;

    private List<String> tags;

    private String sourceAgentKey;

    private Long sourceExecutionId;

    private Long ttlSeconds;

    private Long expiresAt;

    private Long expectedVersion;
}
