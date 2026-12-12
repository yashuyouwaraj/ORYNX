package com.orynx.orchestrator.form;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface FormTriggerRepository extends JpaRepository<FormTrigger, Long> {
    boolean existsByFormKey(String formKey);

    Optional<FormTrigger> findByFormKey(String formKey);

    Page<FormTrigger> findByUserId(Long userId, Pageable pageable);

    Page<FormTrigger> findByWorkflowIdAndUserId(Long workflowId, Long userId, Pageable pageable);

    Optional<FormTrigger> findByIdAndUserId(Long id, Long userId);
}
