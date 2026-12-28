package com.orynx.execution.http;

import com.orynx.execution.handler.TaskHandlerContext;
import com.orynx.execution.handler.TaskHandlerResult;
import com.orynx.execution.secrets.SecretResolver;

import java.net.InetAddress;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * WS-3R.3 lightweight separate-JVM driver executing the REAL compiled execution-service
 * HttpCallTaskHandler + OrchestratorHttpGovernanceClient + HttpExecutionProperties
 * against a live orchestrator-service HTTP endpoint over TCP loopback.
 * Zero production code changes. Zero external internet calls.
 */
public final class Ws3r3ExecProcessDriver {

    private static final String SECRET_PLAINTEXT = "ws3r3-secret-never-sent-to-orchestrator";

    private Ws3r3ExecProcessDriver() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 9) {
            System.err.println("Usage: <orchBaseUrl> <serviceToken> <userId> <wfId> <execId> <gen> <taskKey> <method> <url> [body] [timeoutMs] [orgKey] [approvalWaitId]");
            System.exit(2);
        }
        String orchBaseUrl = args[0];
        String serviceToken = "BLANK".equals(args[1]) ? "" : args[1];
        Long userId = Long.parseLong(args[2]);
        Long wfId = Long.parseLong(args[3]);
        Long execId = Long.parseLong(args[4]);
        Long gen = Long.parseLong(args[5]);
        String taskKey = args[6];
        String method = args[7];
        String url = args[8];
        String body = (args.length > 9 && !"NULL".equals(args[9])) ? args[9] : null;
        int timeoutMs = args.length > 10 ? Integer.parseInt(args[10]) : 5000;
        String orgKey = (args.length > 11 && !"NULL".equals(args[11])) ? args[11] : null;
        Long approvalWaitId = (args.length > 12 && !"NULL".equals(args[12])) ? Long.parseLong(args[12]) : null;

        HttpExecutionProperties props = new HttpExecutionProperties();
        props.setGovernanceEnabled(true);
        props.setGovernanceTimeoutMs(timeoutMs);
        props.setAllowedPorts("1-65535");
        props.setConnectTimeoutMs(3000);
        props.setReadTimeoutMs(3000);

        // Allow loopback only for the isolated local mock provider in this test driver;
        // production SsrfProtectionValidator remains completely untouched.
        SsrfProtectionValidator localTestValidator = new SsrfProtectionValidator(props) {
            @Override
            public ValidatedTarget validateUrl(String rawUrl) {
                URI u = URI.create(rawUrl);
                int port = u.getPort() > 0 ? u.getPort() : ("https".equalsIgnoreCase(u.getScheme()) ? 443 : 80);
                return new ValidatedTarget(u, u.getHost(), port,
                        InetAddress.getLoopbackAddress(), "https".equalsIgnoreCase(u.getScheme()));
            }
        };

        AtomicInteger secretLookups = new AtomicInteger();
        SecretResolver resolver = (uid, key) -> {
            secretLookups.incrementAndGet();
            return "API_KEY".equals(key) ? Optional.of(SECRET_PLAINTEXT) : Optional.empty();
        };

        OrchestratorHttpGovernanceClient govClient =
                new OrchestratorHttpGovernanceClient(orchBaseUrl, serviceToken, props);
        HttpCallTaskHandler handler = new HttpCallTaskHandler(localTestValidator, props, resolver);
        handler.setGovernanceClient(govClient);

        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("url", url);
        cfg.put("method", method);
        cfg.put("headers", Map.of("X-Api-Token", "{{secret:API_KEY}}"));
        if (body != null) {
            cfg.put("body", body);
        }
        if (orgKey != null) {
            cfg.put("orgKey", orgKey);
        }
        if (approvalWaitId != null) {
            cfg.put("approvalWaitId", approvalWaitId);
        }

        TaskHandlerContext ctx = TaskHandlerContext.builder()
                .workflowId(wfId)
                .runExecutionId(execId)
                .userId(userId)
                .generation(gen)
                .taskKey(taskKey)
                .taskType("HTTP_CALL")
                .timeoutMs(5000L)
                .config(cfg)
                .build();

        TaskHandlerResult res = handler.execute(ctx);
        String msg = res.getErrorMessage() != null ? res.getErrorMessage().replace("\n", " ").replace("\r", " ") : "";
        String waitType = res.getHumanWaitSpec() != null ? res.getHumanWaitSpec().getWaitType() : "";
        System.out.println("EXEC_PID=" + ProcessHandle.current().pid());
        System.out.println("RESULT_SUCCESS=" + res.isSuccess());
        System.out.println("RESULT_PAUSE=" + res.isPauseRequested());
        System.out.println("RESULT_RETRYABLE=" + res.isRetryable());
        System.out.println("RESULT_WAIT_TYPE=" + waitType);
        System.out.println("SECRET_LOOKUPS=" + secretLookups.get());
        System.out.println("RESULT_MSG=" + msg);
    }
}
