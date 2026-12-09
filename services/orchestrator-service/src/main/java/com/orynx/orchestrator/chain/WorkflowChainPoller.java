package com.orynx.orchestrator.chain;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "orynx.chain.poller.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class WorkflowChainPoller {

    private final WorkflowChainDispatcher dispatcher;

    @Scheduled(fixedDelayString = "${orynx.chain.poll-interval-ms:2000}")
    public void poll() {
        try {
            dispatcher.pollAndDispatchOnce();
        } catch (Exception ex) {
            log.error("Workflow chain dispatch polling cycle failed: {}", ex.getMessage(), ex);
        }
    }
}
