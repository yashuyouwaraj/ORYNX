package com.orynx.orchestrator.memory.dto;

public record UpsertMemoryResult(MemoryEntryResponse entry, boolean created) {
}
