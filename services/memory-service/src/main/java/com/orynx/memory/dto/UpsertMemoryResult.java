package com.orynx.memory.dto;

public record UpsertMemoryResult(MemoryEntryResponse entry, boolean created) {
}
