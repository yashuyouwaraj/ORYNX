package com.orynx.memory.metrics;

import com.orynx.memory.domain.MemoryEntry;
import com.orynx.memory.domain.MemoryScope;
import com.orynx.memory.dto.ExecutionMemoryBundleResponse;
import com.orynx.memory.dto.ExecutionSnapshotRequest;
import com.orynx.memory.dto.InternalUpsertMemoryRequest;
import com.orynx.memory.dto.UpsertMemoryRequest;
import com.orynx.memory.dto.UpsertMemoryResult;
import com.orynx.memory.exception.MemoryNotFoundException;
import com.orynx.memory.repository.MemoryEntryRepository;
import com.orynx.memory.security.MemoryUserContext;
import com.orynx.memory.security.ScopeOwnershipVerifier;
import com.orynx.memory.service.MemoryService;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MemoryMetricsTest {

    @Mock
    private MemoryEntryRepository memoryRepository;

    @Mock
    private ScopeOwnershipVerifier ownershipVerifier;

    @AfterEach
    void tearDown() {
        MemoryUserContext.clear();
    }

    @Test
    void recordsBoundedCardinalityMetricsForCrudAndSnapshotOperations() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MemoryMetrics metrics = new MemoryMetrics(registry);
        MemoryService service = new MemoryService(memoryRepository, ownershipVerifier, metrics);

        MemoryUserContext.set(101L, "Bearer test-token");

        when(memoryRepository.findByUserIdAndScopeAndScopeKeyAndMemoryKey(
                101L, MemoryScope.ORG, "default", "pref_key"
        )).thenReturn(Optional.empty());
        when(memoryRepository.saveAndFlush(any(MemoryEntry.class))).thenAnswer(inv -> {
            MemoryEntry e = inv.getArgument(0);
            e.setId(55L);
            e.setVersion(0L);
            return e;
        });

        UpsertMemoryRequest upsertReq = new UpsertMemoryRequest();
        upsertReq.setScope(MemoryScope.ORG);
        upsertReq.setMemoryKey("pref_key");
        upsertReq.setValue("hello");
        UpsertMemoryResult result = service.upsert(upsertReq);
        assertThat(result.created()).isTrue();

        when(memoryRepository.findByIdAndUserId(999L, 101L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.getById(999L)).isInstanceOf(MemoryNotFoundException.class);

        when(memoryRepository.findActiveForExecutionSnapshot(eq(101L), eq("77"), anyLong()))
                .thenReturn(List.of(MemoryEntry.builder()
                        .id(1L)
                        .userId(101L)
                        .scope(MemoryScope.WORKFLOW)
                        .scopeKey("77")
                        .memoryKey("wf_var")
                        .valueJson("\"v1\"")
                        .version(0L)
                        .createdAt(1000L)
                        .updatedAt(1000L)
                        .build()));

        ExecutionSnapshotRequest snapReq = new ExecutionSnapshotRequest();
        snapReq.setUserId(101L);
        snapReq.setWorkflowId(77L);
        ExecutionMemoryBundleResponse bundle = service.buildExecutionMemoryBundle(snapReq, null);
        assertThat(bundle.memory()).containsEntry("wf_var", "v1");

        assertThat(registry.get("orynx.memory.operations.total")
                .tag("operation", "upsert").tag("outcome", "created").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("orynx.memory.operations.total")
                .tag("operation", "get").tag("outcome", "not_found").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("orynx.memory.operations.total")
                .tag("operation", "snapshot").tag("outcome", "success").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("orynx.memory.operation.duration")
                .tag("operation", "upsert").timer().count()).isEqualTo(1L);
        assertThat(registry.get("orynx.memory.snapshot.entries").summary().totalAmount()).isEqualTo(1.0);

        // Internal upsert path records metrics with bounded tags as well
        when(memoryRepository.findByUserIdAndScopeAndScopeKeyAndMemoryKey(
                101L, MemoryScope.EXECUTION, "777", "internal_key"
        )).thenReturn(Optional.empty());
        when(ownershipVerifier.ownsExecution(101L, 777L, null, null)).thenReturn(true);
        InternalUpsertMemoryRequest internalReq = InternalUpsertMemoryRequest.builder()
                .userId(101L)
                .scope(MemoryScope.EXECUTION)
                .scopeKey("777")
                .memoryKey("internal_key")
                .value("ok")
                .build();
        UpsertMemoryResult internalRes = service.upsertInternal(internalReq, null);
        assertThat(internalRes.created()).isTrue();
        assertThat(registry.get("orynx.memory.operations.total")
                .tag("operation", "upsert").tag("outcome", "created").counter().count()).isEqualTo(2.0);
        assertThat(registry.get("orynx.memory.operation.duration")
                .tag("operation", "upsert").timer().count()).isEqualTo(2L);

        Set<String> forbiddenTags = Set.of("userId", "workflowId", "executionId", "taskId", "requestId", "scopeKey", "memoryKey");
        for (Meter meter : registry.getMeters()) {
            meter.getId().getTags().forEach(tag ->
                    assertThat(forbiddenTags).doesNotContain(tag.getKey())
            );
        }
    }

    @Test
    void exportsExpectedPrometheusSeriesNamesForGrafanaDashboards() {
        PrometheusMeterRegistry prometheusRegistry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MemoryMetrics metrics = new MemoryMetrics(prometheusRegistry);

        metrics.recordOperation("upsert", "created", 1_000_000L);
        metrics.recordSnapshotEntries(3);

        String scrape = prometheusRegistry.scrape();
        assertThat(scrape).contains("orynx_memory_operations_total{operation=\"upsert\",outcome=\"created\"} 1.0");
        assertThat(scrape).contains("orynx_memory_operation_duration_seconds_sum{operation=\"upsert\"}");
        assertThat(scrape).contains("orynx_memory_operation_duration_seconds_count{operation=\"upsert\"} 1");
        assertThat(scrape).contains("orynx_memory_operation_duration_seconds_max{operation=\"upsert\"}");
    }
}
