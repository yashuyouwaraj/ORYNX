package com.orynx.orchestrator.form;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface FormSubmissionRepository extends JpaRepository<FormSubmission, Long> {
    Optional<FormSubmission> findByFormTriggerIdAndSubmissionKey(Long formTriggerId, String submissionKey);

    Page<FormSubmission> findByFormTriggerIdOrderBySubmittedAtDescIdDesc(Long formTriggerId, Pageable pageable);
}
