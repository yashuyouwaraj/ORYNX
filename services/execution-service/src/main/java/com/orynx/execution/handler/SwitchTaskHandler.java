package com.orynx.execution.handler;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.*;

/**
 * Deterministic Switch node.
 * Evaluates a resolved input `value` against ordered `cases: [{ name, equals }]`
 * and falls back to `defaultBranch` (default "default") when no case matches.
 */
@Component
public class SwitchTaskHandler implements TaskHandler {

    @Override
    public String getTaskType() {
        return "SWITCH";
    }

    @Override
    public TaskHandlerResult execute(TaskHandlerContext context) {
        Map<String, Object> cfg = context.getConfig() != null ? context.getConfig() : Map.of();
        Object value = cfg.get("value");
        Object rawCases = cfg.get("cases");
        if (!(rawCases instanceof List<?> cases) || cases.isEmpty()) {
            return TaskHandlerResult.nonRetryableFailed("SWITCH requires a non-empty 'cases' list");
        }

        String defaultBranch = cfg.get("defaultBranch") != null && !String.valueOf(cfg.get("defaultBranch")).isBlank()
                ? String.valueOf(cfg.get("defaultBranch")).trim()
                : "default";

        String matchedBranch = defaultBranch;
        String matchedCase = null;
        boolean matched = false;

        for (Object item : cases) {
            if (!(item instanceof Map<?, ?> caseMap)) {
                return TaskHandlerResult.nonRetryableFailed("SWITCH case entry must be an object with 'name' and 'equals'");
            }
            Object nameObj = caseMap.get("name");
            if (nameObj == null || String.valueOf(nameObj).isBlank()) {
                return TaskHandlerResult.nonRetryableFailed("SWITCH case requires non-blank 'name'");
            }
            String caseName = String.valueOf(nameObj).trim();
            Object expected = caseMap.get("equals");
            if (strictEquals(value, expected)) {
                matched = true;
                matchedCase = caseName;
                matchedBranch = caseName;
                break;
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("matched", matched);
        out.put("branch", matchedBranch);
        out.put("matchedCase", matchedCase);
        out.put("defaultBranch", defaultBranch);
        out.put("input", value);
        return TaskHandlerResult.ok(out);
    }

    private static boolean strictEquals(Object a, Object b) {
        if (a == null && b == null) return true;
        if (a == null || b == null) return false;
        if (a instanceof Number na && b instanceof Number nb) {
            return new BigDecimal(na.toString()).compareTo(new BigDecimal(nb.toString())) == 0;
        }
        return Objects.equals(a, b);
    }
}
