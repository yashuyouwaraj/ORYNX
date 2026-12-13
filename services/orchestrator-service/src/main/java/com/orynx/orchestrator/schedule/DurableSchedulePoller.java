package com.orynx.orchestrator.schedule;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "orynx.scheduler.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class DurableSchedulePoller {

    private final DurableScheduleDispatcher dispatcher;

    @Scheduled(fixedDelayString = "${orynx.scheduler.poll-interval-ms:5000}")
    public void poll() {
        long nowMs = System.currentTimeMillis();
        String workerId = "scheduler-recovery-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        try {
            dispatcher.pollAndDispatchDueSchedules(nowMs, workerId);
        } catch (Exception ex) {
            log.error("Durable schedule polling cycle failed: {}", ex.getMessage(), ex);
        }
        // Recovery pass - failures must not break normal poll
        try {
            int recovered = dispatcher.recoverOrphanedDispatches(nowMs, workerId);
            if (recovered > 0) {
                log.info("Recovered {} orphaned schedule dispatches", recovered);
            }
        } catch (Exception ex) {
            log.error("Schedule orphan recovery failed: {}", ex.getMessage(), ex);
        }
    }
}
