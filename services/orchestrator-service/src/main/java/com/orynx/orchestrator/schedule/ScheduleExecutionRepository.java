package com.orynx.orchestrator.schedule;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface ScheduleExecutionRepository extends JpaRepository<ScheduleExecution, Long> {

    Page<ScheduleExecution> findByScheduleIdOrderByScheduledFireAtDescIdDesc(Long scheduleId, Pageable pageable);

    boolean existsByLogicalDispatchKey(String logicalDispatchKey);

    Optional<ScheduleExecution> findByLogicalDispatchKey(String logicalDispatchKey);
}
