package com.orynx.execution.dag;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 30 Phase 2: Unit tests for DagConditionEvaluator covering all 10 operators,
 * strict no-coercion typing, null vs MISSING distinction, ALL/ANY combinators, and bounds.
 */
class DagConditionEvaluatorTest {

    @Test
    void evaluatesAllTenOperatorsWithStrictTypesAndNullVsMissingDistinction() {
        Map<String, Object> json = new HashMap<>();
        json.put("tier", "gold");
        json.put("score", 95);
        json.put("active", true);
        json.put("tags", List.of("vip", "eu"));
        json.put("optionalNote", null);

        Map<String, Map<String, Object>> outputs = Map.of(
                "fetch", Map.of("statusCode", 200, "json", json)
        );
        Set<String> anc = Set.of("fetch");

        // EQ / NEQ
        assertThat(DagConditionEvaluator.evaluate(Map.of("left", "{{tasks.fetch.output.statusCode}}", "operator", "EQ", "right", 200), anc, outputs)).isTrue();
        assertThat(DagConditionEvaluator.evaluate(Map.of("left", "{{tasks.fetch.output.statusCode}}", "operator", "EQ", "right", "200"), anc, outputs)).isFalse(); // no coercion!
        assertThat(DagConditionEvaluator.evaluate(Map.of("left", "{{tasks.fetch.output.json.tier}}", "operator", "NEQ", "right", "silver"), anc, outputs)).isTrue();

        // GT / GTE / LT / LTE
        assertThat(DagConditionEvaluator.evaluate(Map.of("left", "{{tasks.fetch.output.json.score}}", "operator", "GT", "right", 90), anc, outputs)).isTrue();
        assertThat(DagConditionEvaluator.evaluate(Map.of("left", "{{tasks.fetch.output.json.score}}", "operator", "GTE", "right", 95), anc, outputs)).isTrue();
        assertThat(DagConditionEvaluator.evaluate(Map.of("left", "{{tasks.fetch.output.json.score}}", "operator", "LT", "right", 100), anc, outputs)).isTrue();
        assertThat(DagConditionEvaluator.evaluate(Map.of("left", "{{tasks.fetch.output.json.score}}", "operator", "LTE", "right", 94), anc, outputs)).isFalse();

        // CONTAINS / IN
        assertThat(DagConditionEvaluator.evaluate(Map.of("left", "{{tasks.fetch.output.json.tier}}", "operator", "CONTAINS", "right", "ol"), anc, outputs)).isTrue();
        assertThat(DagConditionEvaluator.evaluate(Map.of("left", "{{tasks.fetch.output.json.tags}}", "operator", "CONTAINS", "right", "vip"), anc, outputs)).isTrue();
        assertThat(DagConditionEvaluator.evaluate(Map.of("left", "{{tasks.fetch.output.json.tier}}", "operator", "IN", "right", List.of("gold", "platinum")), anc, outputs)).isTrue();

        // EXISTS / NOT_EXISTS: JSON null EXISTS, absent path NOT_EXISTS
        assertThat(DagConditionEvaluator.evaluate(Map.of("left", "{{tasks.fetch.output.json.optionalNote}}", "operator", "EXISTS"), anc, outputs)).isTrue();
        assertThat(DagConditionEvaluator.evaluate(Map.of("left", "{{tasks.fetch.output.json.optionalNote}}", "operator", "NOT_EXISTS"), anc, outputs)).isFalse();
        assertThat(DagConditionEvaluator.evaluate(Map.of("left", "{{tasks.fetch.output.json.absent}}", "operator", "EXISTS"), anc, outputs)).isFalse();
        assertThat(DagConditionEvaluator.evaluate(Map.of("left", "{{tasks.fetch.output.json.absent}}", "operator", "NOT_EXISTS"), anc, outputs)).isTrue();

        // Missing value on numeric comparison evaluates to false (does not crash)
        assertThat(DagConditionEvaluator.evaluate(Map.of("left", "{{tasks.fetch.output.json.absent}}", "operator", "GT", "right", 10), anc, outputs)).isFalse();

        // ALL / ANY combinators
        Map<String, Object> combo = Map.of(
                "all", List.of(
                        Map.of("left", "{{tasks.fetch.output.statusCode}}", "operator", "EQ", "right", 200),
                        Map.of("any", List.of(
                                Map.of("left", "{{tasks.fetch.output.json.tier}}", "operator", "EQ", "right", "bronze"),
                                Map.of("left", "{{tasks.fetch.output.json.active}}", "operator", "EQ", "right", true)
                        ))
                )
        );
        assertThat(DagConditionEvaluator.evaluate(combo, anc, outputs)).isTrue();
    }

    @Test
    void rejectsInvalidOperandTypesSecretsAndExcessiveDepth() {
        Map<String, Map<String, Object>> outputs = Map.of("a", Map.of("text", "200"));
        Set<String> anc = Set.of("a");

        // String vs Number on GT -> strict error (no implicit coercion)
        assertThatThrownBy(() -> DagConditionEvaluator.evaluate(
                Map.of("left", "{{tasks.a.output.text}}", "operator", "GT", "right", 100), anc, outputs))
                .isInstanceOf(DagConditionEvaluator.ConditionEvaluationException.class)
                .hasMessageContaining("numeric operands");

        // Secret placeholder rejected
        assertThatThrownBy(() -> DagConditionEvaluator.evaluate(
                Map.of("left", "{{secret:API_TOKEN}}", "operator", "EQ", "right", "x"), anc, outputs))
                .isInstanceOf(DagConditionEvaluator.ConditionEvaluationException.class)
                .hasMessageContaining("Secret placeholders are not permitted");

        // Depth > 3 rejected
        Map<String, Object> leaf = Map.of("left", 1, "operator", "EQ", "right", 1);
        Map<String, Object> d1 = Map.of("all", List.of(Map.of("any", List.of(Map.of("all", List.of(leaf))))));
        assertThatThrownBy(() -> DagConditionEvaluator.evaluate(d1, anc, outputs))
                .isInstanceOf(DagConditionEvaluator.ConditionEvaluationException.class)
                .hasMessageContaining("maximum nesting depth");
    }
}
