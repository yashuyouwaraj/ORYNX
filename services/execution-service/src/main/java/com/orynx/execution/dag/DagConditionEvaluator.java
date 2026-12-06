package com.orynx.execution.dag;

import java.math.BigDecimal;
import java.util.*;

/**
 * Deterministic, strict-typed `when` condition evaluator for conditional DAG branching.
 *
 * Supported combinators: ALL, ANY (max depth 3, max predicates 16).
 * Supported operators: EQ, NEQ, GT, GTE, LT, LTE, CONTAINS, IN, EXISTS, NOT_EXISTS.
 *
 * Security & correctness invariants:
 * - Zero implicit type coercion (e.g., "200" EQ 200 is false; "200" GT 100 throws).
 * - Missing values (MissingValue.INSTANCE) are distinct from JSON null.
 * - Secret placeholders are strictly rejected.
 */
public final class DagConditionEvaluator {

    public static final int MAX_CONDITION_DEPTH = 3;
    public static final int MAX_CONDITION_PREDICATES = 16;
    public static final int MAX_IN_LIST_SIZE = 128;

    public static final class ConditionEvaluationException extends RuntimeException {
        public ConditionEvaluationException(String message) {
            super(message);
        }
    }

    private DagConditionEvaluator() {}

    public static boolean evaluate(
            Map<String, Object> condition,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey
    ) {
        return evaluate(condition, allowedAncestors, outputsByTaskKey, Collections.emptyMap());
    }

    public static boolean evaluate(
            Map<String, Object> condition,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Map<String, Object> executionInput
    ) {
        return evaluate(condition, allowedAncestors, outputsByTaskKey, executionInput, Collections.emptyMap());
    }

    public static boolean evaluate(
            Map<String, Object> condition,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Map<String, Object> executionInput,
            Map<String, Object> executionMemory
    ) {
        return evaluate(condition, allowedAncestors, outputsByTaskKey, executionInput, executionMemory, Collections.emptyMap(), Collections.emptyMap());
    }

    public static boolean evaluate(
            Map<String, Object> condition,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Map<String, Object> executionInput,
            Map<String, Object> executionMemory,
            Map<String, Object> agentProfile,
            Map<String, Object> agentMemory
    ) {
        if (condition == null || condition.isEmpty()) {
            return true;
        }
        int[] predicateCount = new int[]{0};
        return evalNode(condition, allowedAncestors, outputsByTaskKey, executionInput, executionMemory, agentProfile, agentMemory, 1, predicateCount);
    }

    private static boolean evalNode(
            Map<String, Object> node,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Map<String, Object> executionInput,
            Map<String, Object> executionMemory,
            Map<String, Object> agentProfile,
            Map<String, Object> agentMemory,
            int depth,
            int[] predicateCount
    ) {
        if (depth > MAX_CONDITION_DEPTH) {
            throw new ConditionEvaluationException("Condition exceeds maximum nesting depth of " + MAX_CONDITION_DEPTH);
        }

        boolean hasAll = node.containsKey("all");
        boolean hasAny = node.containsKey("any");
        boolean hasOp = node.containsKey("operator");

        int forms = (hasAll ? 1 : 0) + (hasAny ? 1 : 0) + (hasOp ? 1 : 0);
        if (forms != 1) {
            throw new ConditionEvaluationException("Condition node must specify exactly one of 'all', 'any', or 'operator'");
        }

        if (hasAll || hasAny) {
            Object rawChildren = hasAll ? node.get("all") : node.get("any");
            if (!(rawChildren instanceof List<?> children) || children.isEmpty()) {
                throw new ConditionEvaluationException("Condition combinator requires a non-empty list");
            }
            for (Object child : children) {
                if (!(child instanceof Map<?, ?> rawMap)) {
                    throw new ConditionEvaluationException("Condition combinator entry must be an object");
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> childMap = (Map<String, Object>) rawMap;
                boolean res = evalNode(childMap, allowedAncestors, outputsByTaskKey, executionInput, executionMemory, agentProfile, agentMemory, depth + 1, predicateCount);
                if (hasAll && !res) {
                    return false;
                }
                if (hasAny && res) {
                    return true;
                }
            }
            return hasAll;
        }

        if (++predicateCount[0] > MAX_CONDITION_PREDICATES) {
            throw new ConditionEvaluationException("Condition exceeds maximum predicate count of " + MAX_CONDITION_PREDICATES);
        }

        Object rawOp = node.get("operator");
        if (!(rawOp instanceof String opStr) || opStr.isBlank()) {
            throw new ConditionEvaluationException("Condition predicate requires a non-blank 'operator'");
        }
        String op = opStr.trim().toUpperCase(Locale.ROOT);
        if (!node.containsKey("left")) {
            throw new ConditionEvaluationException("Condition predicate requires 'left' operand");
        }

        Object left = resolveOperandSafe(node.get("left"), allowedAncestors, outputsByTaskKey, executionInput, executionMemory, agentProfile, agentMemory);
        if ("EXISTS".equals(op)) {
            if (node.containsKey("right")) {
                throw new ConditionEvaluationException("EXISTS operator must not specify 'right'");
            }
            return left != DagDataflowResolver.MissingValue.INSTANCE;
        }
        if ("NOT_EXISTS".equals(op)) {
            if (node.containsKey("right")) {
                throw new ConditionEvaluationException("NOT_EXISTS operator must not specify 'right'");
            }
            return left == DagDataflowResolver.MissingValue.INSTANCE;
        }

        if (!node.containsKey("right")) {
            throw new ConditionEvaluationException("Operator '" + op + "' requires 'right' operand");
        }
        Object right = resolveOperandSafe(node.get("right"), allowedAncestors, outputsByTaskKey, executionInput, executionMemory, agentProfile, agentMemory);

        try {
            return switch (op) {
                case "EQ" -> evalEq(left, right);
                case "NEQ" -> evalNeq(left, right);
                case "GT" -> evalNumericCompare(left, right) > 0;
                case "GTE" -> evalNumericCompare(left, right) >= 0;
                case "LT" -> evalNumericCompare(left, right) < 0;
                case "LTE" -> evalNumericCompare(left, right) <= 0;
                case "CONTAINS" -> evalContains(left, right);
                case "IN" -> evalIn(left, right);
                default -> throw new ConditionEvaluationException("Unsupported condition operator: " + op);
            };
        } catch (MissingOrNullComparisonSignal ignored) {
            return false;
        }
    }

    private static Object resolveOperandSafe(
            Object operand,
            Set<String> allowedAncestors,
            Map<String, Map<String, Object>> outputsByTaskKey,
            Map<String, Object> executionInput,
            Map<String, Object> executionMemory,
            Map<String, Object> agentProfile,
            Map<String, Object> agentMemory
    ) {
        try {
            return DagDataflowResolver.resolveConditionOperand(operand, allowedAncestors, outputsByTaskKey, executionInput, executionMemory, agentProfile, agentMemory);
        } catch (DagDataflowResolver.DataflowResolutionException dre) {
            throw new ConditionEvaluationException(dre.getMessage());
        }
    }

    private static boolean evalEq(Object left, Object right) {
        if (left == DagDataflowResolver.MissingValue.INSTANCE || right == DagDataflowResolver.MissingValue.INSTANCE) {
            return false;
        }
        if (left == null && right == null) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        if (left instanceof Number ln && right instanceof Number rn) {
            return toBigDecimal(ln).compareTo(toBigDecimal(rn)) == 0;
        }
        if (left instanceof String ls && right instanceof String rs) {
            return ls.equals(rs);
        }
        if (left instanceof Boolean lb && right instanceof Boolean rb) {
            return lb.equals(rb);
        }
        return false;
    }

    private static boolean evalNeq(Object left, Object right) {
        if (left == DagDataflowResolver.MissingValue.INSTANCE || right == DagDataflowResolver.MissingValue.INSTANCE) {
            return false;
        }
        return !evalEq(left, right);
    }

    private static int evalNumericCompare(Object left, Object right) {
        if (left == DagDataflowResolver.MissingValue.INSTANCE || right == DagDataflowResolver.MissingValue.INSTANCE) {
            // Return sentinel handled via wrapper? Better: throw vs false.
            // Per contract: missing or null numeric comparison evaluates to false, not exception!
            throw new MissingOrNullComparisonSignal();
        }
        if (left == null || right == null) {
            throw new MissingOrNullComparisonSignal();
        }
        if (!(left instanceof Number ln) || !(right instanceof Number rn)) {
            throw new ConditionEvaluationException(
                    "Numeric comparison operator requires numeric operands (no implicit type coercion)"
            );
        }
        return toBigDecimal(ln).compareTo(toBigDecimal(rn));
    }

    private static boolean evalContains(Object left, Object right) {
        if (left == DagDataflowResolver.MissingValue.INSTANCE || right == DagDataflowResolver.MissingValue.INSTANCE
                || left == null || right == null) {
            return false;
        }
        if (left instanceof String ls) {
            if (!(right instanceof String rs)) {
                throw new ConditionEvaluationException("CONTAINS on String requires String right operand");
            }
            return ls.contains(rs);
        }
        if (left instanceof List<?> list) {
            for (Object item : list) {
                if (evalEq(item, right)) {
                    return true;
                }
            }
            return false;
        }
        if (left instanceof Map<?, ?> map) {
            if (!(right instanceof String key)) {
                throw new ConditionEvaluationException("CONTAINS on Map requires String key operand");
            }
            return map.containsKey(key);
        }
        throw new ConditionEvaluationException("CONTAINS requires String, List, or Map left operand");
    }

    private static boolean evalIn(Object left, Object right) {
        if (right == DagDataflowResolver.MissingValue.INSTANCE || right == null) {
            return false;
        }
        if (!(right instanceof List<?> list)) {
            throw new ConditionEvaluationException("IN operator requires a List right operand");
        }
        if (list.size() > MAX_IN_LIST_SIZE) {
            throw new ConditionEvaluationException("IN operator list exceeds maximum size of " + MAX_IN_LIST_SIZE);
        }
        if (left == DagDataflowResolver.MissingValue.INSTANCE) {
            return false;
        }
        for (Object item : list) {
            if (evalEq(left, item)) {
                return true;
            }
        }
        return false;
    }

    private static BigDecimal toBigDecimal(Number n) {
        if (n instanceof BigDecimal bd) {
            return bd;
        }
        if (n instanceof Integer || n instanceof Long || n instanceof Short || n instanceof Byte) {
            return BigDecimal.valueOf(n.longValue());
        }
        double d = n.doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            throw new ConditionEvaluationException("Non-finite numeric value is not supported in conditions");
        }
        return BigDecimal.valueOf(d);
    }

    private static final class MissingOrNullComparisonSignal extends RuntimeException {}
}
