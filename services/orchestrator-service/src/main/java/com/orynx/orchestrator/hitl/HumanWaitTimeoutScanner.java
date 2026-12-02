package com.orynx.orchestrator.hitl;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically scans for expired PENDING human waits and transitions them to TIMED_OUT.
 */
@Component
@ConditionalOnProperty(name = "orynx.hitl.timeout-scanner.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class HumanWaitTimeoutScanner {

    private final HumanWaitService humanWaitService;

    @Value("${orynx.hitl.timeout-scanner.batch-size:25}")
    private int batchSize;

    @Scheduled(fixedDelayString = "${orynx.hitl.timeout-scanner.interval-ms:5000}")
    public void scanExpiredWaits() {
        try {
            int expired = humanWaitService.expireTimedOutWaits(System.currentTimeMillis(), Math.max(1, batchSize));
            if (expired > 0) {
                log.info("Expired {} timed-out human wait(s)", expired);
            }
        } catch (Exception ex) {
            log.warn("HumanWaitTimeoutScanner cycle failed: {}", ex.getMessage());
        }
    }
}
