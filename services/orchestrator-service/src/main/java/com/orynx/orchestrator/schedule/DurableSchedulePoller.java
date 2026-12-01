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
        try {
            dispatcher.pollAndDispatchDueSchedules();
        } catch (Exception ex) {
            log.error("Durable schedule polling cycle failed: {}", ex.getMessage(), ex);
        }
    }
}
