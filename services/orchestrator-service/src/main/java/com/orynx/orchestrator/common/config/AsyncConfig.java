package com.orynx.orchestrator.common.config;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.Map;
import java.util.concurrent.Executor;

@Configuration
@EnableAsync
public class AsyncConfig {

    @Bean(name = "workflowExecutor")
    public Executor workflowExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(50);
        executor.setThreadNamePrefix("workflow-exec-");
        executor.setTaskDecorator(observabilityTaskDecorator());
        executor.initialize();
        return executor;
    }

    /**
     * Step 41: Propagates both OpenTelemetry Context and SLF4J MDC across async worker threads
     * and guarantees clean restoration in finally to prevent thread-pool context leakage.
     */
    @Bean
    public TaskDecorator observabilityTaskDecorator() {
        return runnable -> {
            Context capturedOtelContext = Context.current();
            Map<String, String> capturedMdc = MDC.getCopyOfContextMap();
            return () -> {
                Map<String, String> previousMdc = MDC.getCopyOfContextMap();
                try (Scope ignored = capturedOtelContext.makeCurrent()) {
                    if (capturedMdc != null) {
                        MDC.setContextMap(capturedMdc);
                    } else {
                        MDC.clear();
                    }
                    runnable.run();
                } finally {
                    if (previousMdc != null) {
                        MDC.setContextMap(previousMdc);
                    } else {
                        MDC.clear();
                    }
                }
            };
        };
    }
}
