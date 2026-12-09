package com.orynx.orchestrator.form;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "orynx.forms.poller.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class FormSubmissionPoller {

    private final FormSubmissionDispatcher dispatcher;

    @Scheduled(fixedDelayString = "${orynx.forms.poll-interval-ms:2000}")
    public void poll() {
        try {
            dispatcher.pollAndDispatchOnce();
        } catch (Exception ex) {
            log.error("Form submission recovery polling cycle failed: {}", ex.getMessage(), ex);
        }
    }
}
