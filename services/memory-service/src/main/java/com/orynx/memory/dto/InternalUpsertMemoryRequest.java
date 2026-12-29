package com.orynx.memory.dto;

import com.orynx.memory.domain.MemoryScope;
import lombok.*;

import java.util.List;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class InternalUpsertMemoryRequest {

    private Long userId;
    private String orgKey;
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
