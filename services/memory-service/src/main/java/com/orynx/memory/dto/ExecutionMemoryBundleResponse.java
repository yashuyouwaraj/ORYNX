package com.orynx.memory.dto;

import java.util.Map;

public record ExecutionMemoryBundleResponse(
        Map<String, Object> memory,
        Map<String, Map<String, Object>> agentMemories
) {
}
