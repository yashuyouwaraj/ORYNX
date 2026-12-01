package com.orynx.orchestrator.schedule;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Component
public class SchedulerMetrics {

    private final Counter pollsCounter;
    private final Counter claimsCounter;
    private final Counter reclaimsCounter;
    private final Counter dispatchesSuccessCounter;
    private final Counter dispatchesFailureCounter;
    private final Counter duplicatePreventedCounter;
    private final Counter missedCounter;
    private final Counter concurrencySkipCounter;
    private final Timer latenessTimer;

    public SchedulerMetrics(@Autowired(required = false) MeterRegistry registry) {
        if (registry == null) {
            this.pollsCounter = null;
            this.claimsCounter = null;
            this.reclaimsCounter = null;
            this.dispatchesSuccessCounter = null;
            this.dispatchesFailureCounter = null;
            this.duplicatePreventedCounter = null;
            this.missedCounter = null;
            this.concurrencySkipCounter = null;
            this.latenessTimer = null;
            return;
        }
        this.pollsCounter = Counter.builder("orynx.scheduler.polls").register(registry);
        this.claimsCounter = Counter.builder("orynx.scheduler.claims").register(registry);
        this.reclaimsCounter = Counter.builder("orynx.scheduler.reclaims").register(registry);
        this.dispatchesSuccessCounter = Counter.builder("orynx.scheduler.dispatches").tag("outcome", "success").register(registry);
        this.dispatchesFailureCounter = Counter.builder("orynx.scheduler.dispatches").tag("outcome", "failure").register(registry);
        this.duplicatePreventedCounter = Counter.builder("orynx.scheduler.duplicates_prevented").register(registry);
        this.missedCounter = Counter.builder("orynx.scheduler.missed_fires").register(registry);
        this.concurrencySkipCounter = Counter.builder("orynx.scheduler.concurrency_skips").register(registry);
        this.latenessTimer = Timer.builder("orynx.scheduler.lateness").register(registry);
    }

    public void recordPoll() { if (pollsCounter != null) pollsCounter.increment(); }
    public void recordClaim() { if (claimsCounter != null) claimsCounter.increment(); }
    public void recordReclaim() { if (reclaimsCounter != null) reclaimsCounter.increment(); }
    public void recordDispatchSuccess() { if (dispatchesSuccessCounter != null) dispatchesSuccessCounter.increment(); }
    public void recordDispatchFailure() { if (dispatchesFailureCounter != null) dispatchesFailureCounter.increment(); }
    public void recordDuplicatePrevented() { if (duplicatePreventedCounter != null) duplicatePreventedCounter.increment(); }
    public void recordMissedFire() { if (missedCounter != null) missedCounter.increment(); }
    public void recordConcurrencySkip() { if (concurrencySkipCounter != null) concurrencySkipCounter.increment(); }
    public void recordLatenessMs(long ms) {
        if (latenessTimer != null && ms >= 0) {
            latenessTimer.record(ms, TimeUnit.MILLISECONDS);
        }
    }
}
