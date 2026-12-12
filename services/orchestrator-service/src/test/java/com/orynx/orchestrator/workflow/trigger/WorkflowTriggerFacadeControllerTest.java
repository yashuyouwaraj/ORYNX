package com.orynx.orchestrator.workflow.trigger;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class WorkflowTriggerFacadeControllerTest {

    private final WorkflowTriggerFacadeService facadeService = mock(WorkflowTriggerFacadeService.class);
    private final WorkflowTriggerFacadeController controller = new WorkflowTriggerFacadeController(facadeService);

    @Test
    void boundsPageAndUsesSharedDeterministicIdSort() {
        controller.getWorkflowTriggers(7L, 0, 1000);

        ArgumentCaptor<Pageable> captor = ArgumentCaptor.forClass(Pageable.class);
        verify(facadeService).getWorkflowTriggers(eq(7L), captor.capture());
        Pageable pageable = captor.getValue();
        assertThat(pageable.getPageNumber()).isZero();
        assertThat(pageable.getPageSize()).isEqualTo(100);
        assertThat(pageable.getSort().getOrderFor("id")).isNotNull();
        assertThat(pageable.getSort().getOrderFor("id").getDirection()).isEqualTo(Sort.Direction.DESC);
    }

    @Test
    void normalizesNegativePageAndNonPositiveSize() {
        controller.getWorkflowTriggers(7L, -5, 0);

        ArgumentCaptor<Pageable> captor = ArgumentCaptor.forClass(Pageable.class);
        verify(facadeService).getWorkflowTriggers(eq(7L), captor.capture());
        assertThat(captor.getValue().getPageNumber()).isZero();
        assertThat(captor.getValue().getPageSize()).isEqualTo(1);
    }
}
