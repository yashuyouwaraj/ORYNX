package com.orynx.execution.handler;

import com.orynx.execution.dag.DagConditionEvaluator;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Deterministic IF / ELSE conditional evaluation node.
 * Reuses DagConditionEvaluator (strict typed operators, zero arbitrary code evaluation)
 * and persists the selected branch ("true" or "false") in execution output.
 */
@Component
public class IfElseTaskHandler implements TaskHandler {

    @Override
    public String getTaskType() {
        return "IF_ELSE";
    }

    @Override
    @SuppressWarnings("unchecked")
    public TaskHandlerResult execute(TaskHandlerContext context) {
        Map<String, Object> cfg = context.getConfig() != null ? context.getConfig() : Map.of();
        Object rawCondition = cfg.get("condition");
        if (!(rawCondition instanceof Map<?, ?> condMap) || condMap.isEmpty()) {
            return TaskHandlerResult.nonRetryableFailed("IF_ELSE requires a non-empty 'condition' object");
        }

        String trueBranch = stringOrDefault(cfg.get("trueBranch"), "true");
        String falseBranch = stringOrDefault(cfg.get("falseBranch"), "false");

        try {
            boolean result = DagConditionEvaluator.evaluate(
                    (Map<String, Object>) condMap,
                    context.getAncestorKeys(),
                    context.getUpstreamOutputs(),
                    context.getExecutionInput(),
                    context.getExecutionMemory(),
                    context.getAgentProfile(),
                    context.getAgentMemory()
            );

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("result", result);
            out.put("branch", result ? "true" : "false");
            out.put("selectedLabel", result ? trueBranch : falseBranch);
            out.put("trueBranch", trueBranch);
            out.put("falseBranch", falseBranch);
            return TaskHandlerResult.ok(out);
        } catch (DagConditionEvaluator.ConditionEvaluationException ex) {
            return TaskHandlerResult.nonRetryableFailed("IF_ELSE condition evaluation failed: " + ex.getMessage());
        }
    }

    private static String stringOrDefault(Object val, String def) {
        if (val == null) return def;
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? def : s;
    }
}
