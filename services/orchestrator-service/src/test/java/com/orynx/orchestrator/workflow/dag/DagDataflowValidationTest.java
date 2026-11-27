package com.orynx.orchestrator.workflow.dag;

import com.orynx.orchestrator.workflow.dto.CreateWorkflowTaskRequest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 30 Phase 1: Orchestrator DagValidator contract tests for dataflow expressions,
 * ancestor-only references, `when` condition schema/bounds, `joinPolicy`, and secret boundaries.
 */
class DagDataflowValidationTest {

    private final DagValidator validator = new DagValidator();

    @Test
    void acceptsValidDataflowAncestorsWhenConditionsAndJoinPolicies() {
        List<CreateWorkflowTaskRequest> tasks = List.of(
                CreateWorkflowTaskRequest.builder()
                        .taskKey("fetch").name("Fetch").taskType("HTTP_CALL")
                        .dependsOn(List.of())
                        .config(Map.of("method", "GET", "url", "https://api.example.com/orders"))
                        .build(),
                CreateWorkflowTaskRequest.builder()
                        .taskKey("branchA").name("Branch A").taskType("HTTP_CALL")
                        .dependsOn(List.of("fetch"))
                        .when(Map.of(
                                "all", List.of(
                                        Map.of("left", "{{tasks.fetch.output.statusCode}}", "operator", "EQ", "right", 200),
                                        Map.of("left", "{{tasks.fetch.output.json.items[0].id}}", "operator", "EXISTS")
                                )
                        ))
                        .config(Map.of(
                                "method", "POST",
                                "url", "https://api.example.com/orders/{{tasks.fetch.output.json.items[0].id}}/charge",
                                "headers", Map.of("Authorization", "Bearer {{secret:API_TOKEN}}"),
                                "body", "{\"id\":\"{{tasks.fetch.output.json.items[0].id}}\"}"
                        ))
                        .build(),
                CreateWorkflowTaskRequest.builder()
                        .taskKey("branchB").name("Branch B").taskType("ECHO")
                        .dependsOn(List.of("fetch"))
                        .when(Map.of("left", "{{tasks.fetch.output.statusCode}}", "operator", "NEQ", "right", 200))
                        .config(Map.of("message", "skipped"))
                        .build(),
                CreateWorkflowTaskRequest.builder()
                        .taskKey("join").name("Join").taskType("TRANSFORM")
                        .dependsOn(List.of("branchA", "branchB"))
                        .joinPolicy("ANY_SUCCESS")
                        .config(Map.of(
                                "operation", "JSON_EXTRACT",
                                "source", "{{tasks.fetch.output.body}}",
                                "path", "customer.id"
                        ))
                        .build()
        );

        DagValidator.ValidatedDag dag = validator.validateAndNormalize(tasks);
        assertThat(dag.topologicalTasks()).hasSize(4);
        assertThat(dag.topologicalTasks().stream().filter(t -> t.taskKey().equals("join")).findFirst().orElseThrow().joinPolicy())
                .isEqualTo("ANY_SUCCESS");
        assertThat(dag.topologicalTasks().stream().filter(t -> t.taskKey().equals("fetch")).findFirst().orElseThrow().joinPolicy())
                .isEqualTo("ALL_SUCCESS");
    }

    @Test
    void rejectsSelfFutureSiblingAndMalformedDataflowExpressions() {
        // Self-reference
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder()
                        .taskKey("a").name("A").taskType("ECHO")
                        .dependsOn(List.of())
                        .config(Map.of("msg", "{{tasks.a.output.val}}"))
                        .build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cannot reference its own output");

        // Parallel sibling reference (not an ancestor)
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder().taskKey("b").name("B").taskType("ECHO").dependsOn(List.of())
                        .config(Map.of("msg", "{{tasks.a.output.val}}")).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("non-ancestor");

        // Malformed expression (arbitrary scripting / unsupported prefix)
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder().taskKey("b").name("B").taskType("ECHO").dependsOn(List.of("a"))
                        .config(Map.of("msg", "{{T(java.lang.Runtime).getRuntime()}}")).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unsupported expression");

        // Path depth > 8
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder().taskKey("b").name("B").taskType("ECHO").dependsOn(List.of("a"))
                        .config(Map.of("msg", "{{tasks.a.output.p1.p2.p3.p4.p5.p6.p7.p8.p9}}")).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maximum depth");
    }

    @Test
    void rejectsDeferredAllSettledJoinPolicyInvalidWhenAndSecretsOutsideHttpCall() {
        // ALL_SETTLED explicitly deferred from Step 30
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder().taskKey("b").name("B").taskType("NOOP").dependsOn(List.of("a"))
                        .joinPolicy("ALL_SETTLED").build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unsupported joinPolicy");

        // Secret placeholder inside `when` condition is forbidden
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of()).build(),
                CreateWorkflowTaskRequest.builder().taskKey("b").name("B").taskType("NOOP").dependsOn(List.of("a"))
                        .when(Map.of("left", "{{secret:API_TOKEN}}", "operator", "EQ", "right", "x")).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must not reference secrets");

        // Secret placeholder inside ECHO/TRANSFORM config is forbidden
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("ECHO").dependsOn(List.of())
                        .config(Map.of("msg", "{{secret:API_TOKEN}}")).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("only HTTP_CALL tasks may resolve secrets");

        // Condition nesting depth > 3 rejected
        Map<String, Object> leaf = Map.of("left", 1, "operator", "EQ", "right", 1);
        Map<String, Object> d3 = Map.of("all", List.of(leaf));
        Map<String, Object> d2 = Map.of("any", List.of(d3));
        Map<String, Object> d1 = Map.of("all", List.of(d2));
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of())
                        .when(d1).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maximum nesting depth");
    }

    @Test
    void s30m02_rejectsMalformedSecretTokensInWhenNonHttpTasksAndHttpCall() {
        // Malformed secret token in `when`
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of())
                        .when(Map.of("left", "{{secret:bad key}}", "operator", "EQ", "right", "x")).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must not reference secrets");

        // Malformed secret token in ECHO, TRANSFORM, NOOP, SIMULATED
        for (String taskType : List.of("ECHO", "TRANSFORM", "NOOP", "SIMULATED")) {
            assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                    CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType(taskType).dependsOn(List.of())
                            .config(Map.of("val", "{{secret:bad key}}")).build()
            ))).as("Task type %s must reject malformed secret token", taskType)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("only HTTP_CALL tasks may resolve secrets");
        }

        // Malformed & unclosed secret token in HTTP_CALL
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("h").name("H").taskType("HTTP_CALL").dependsOn(List.of())
                        .config(Map.of(
                                "method", "GET",
                                "url", "https://api.example.com/test",
                                "headers", Map.of("Authorization", "Bearer {{secret:bad key}}")
                        )).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("malformed secret placeholder");

        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("h").name("H").taskType("HTTP_CALL").dependsOn(List.of())
                        .config(Map.of(
                                "method", "GET",
                                "url", "https://api.example.com/test",
                                "headers", Map.of("Authorization", "Bearer {{secret:UNCLOSED")
                        )).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unclosed secret placeholder");

        // Valid HTTP_CALL secret reference still accepted
        DagValidator.ValidatedDag valid = validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("h").name("H").taskType("HTTP_CALL").dependsOn(List.of())
                        .config(Map.of(
                                "method", "GET",
                                "url", "https://api.example.com/test",
                                "headers", Map.of("Authorization", "Bearer {{secret:API_TOKEN}}")
                        )).build()
        ));
        assertThat(valid.topologicalTasks()).hasSize(1);
    }

    @Test
    void step31_validatesRetryPolicyBoundsAndRejectsInvalidPolicies() {
        // Valid retryPolicy accepted
        DagValidator.ValidatedDag valid = validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder()
                        .taskKey("fetch").name("Fetch").taskType("HTTP_CALL")
                        .dependsOn(List.of())
                        .config(Map.of("method", "GET", "url", "https://api.example.com/items"))
                        .maxRetries(3)
                        .retryPolicy(Map.of(
                                "initialBackoffMs", 250,
                                "maxBackoffMs", 5000,
                                "backoffMultiplier", 2.0,
                                "jitter", true
                        ))
                        .build()
        ));
        assertThat(valid.topologicalTasks().get(0).retryPolicy())
                .containsEntry("initialBackoffMs", 250L)
                .containsEntry("maxBackoffMs", 5000L)
                .containsEntry("backoffMultiplier", 2.0)
                .containsEntry("jitter", true);

        // Negative backoff rejected
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of())
                        .retryPolicy(Map.of("initialBackoffMs", -1)).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("between 0 and 60000");

        // > 60_000ms rejected
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of())
                        .retryPolicy(Map.of("maxBackoffMs", 60_001)).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("between 0 and 60000");

        // maxBackoffMs < initialBackoffMs rejected
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of())
                        .retryPolicy(Map.of("initialBackoffMs", 2000, "maxBackoffMs", 1000)).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must be >=");

        // Multiplier out of [1.0, 10.0] rejected
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of())
                        .retryPolicy(Map.of("backoffMultiplier", 0.5)).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("backoffMultiplier");

        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of())
                        .retryPolicy(Map.of("backoffMultiplier", 12.0)).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("backoffMultiplier");

        // Non-boolean jitter rejected
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of())
                        .retryPolicy(Map.of("jitter", "yes")).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must be a boolean");

        // Unknown key rejected
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of())
                        .retryPolicy(Map.of("unknownField", 123)).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("unsupported key");
    }

    @Test
    void s31m02_rejectsBigIntegerOverflowBigDecimalAndFloatTruncations() {
        // 2^64 BigInteger (previously silently wrapped to 0L via longValue())
        java.math.BigInteger twoTo64 = java.math.BigInteger.ONE.shiftLeft(64);
        assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of())
                        .retryPolicy(Map.of("initialBackoffMs", twoTo64)).build()
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("between 0 and 60000");

        // Long.MAX_VALUE + 1 and Long.MIN_VALUE - 1
        java.math.BigInteger maxPlusOne = java.math.BigInteger.valueOf(Long.MAX_VALUE).add(java.math.BigInteger.ONE);
        java.math.BigInteger minMinusOne = java.math.BigInteger.valueOf(Long.MIN_VALUE).subtract(java.math.BigInteger.ONE);
        for (Object invalid : List.of(
                maxPlusOne,
                minMinusOne,
                new java.math.BigDecimal("100.5"),
                new java.math.BigDecimal("18446744073709551616"),
                100.5d,
                100.5f,
                Double.NaN,
                Double.POSITIVE_INFINITY,
                Double.NEGATIVE_INFINITY,
                70_000.0d,
                -1.0d
        )) {
            assertThatThrownBy(() -> validator.validateAndNormalize(List.of(
                    CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of())
                            .retryPolicy(Map.of("initialBackoffMs", invalid)).build()
            ))).as("Must reject invalid numeric backoff value: %s (%s)", invalid, invalid.getClass().getSimpleName())
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // Valid integral types at boundaries: Byte, Short, Integer, Long, BigInteger, BigDecimal
        for (Object validVal : List.of(
                (byte) 0,
                (short) 500,
                1000,
                60_000L,
                java.math.BigInteger.valueOf(250),
                new java.math.BigDecimal("5000")
        )) {
            DagValidator.ValidatedDag ok = validator.validateAndNormalize(List.of(
                    CreateWorkflowTaskRequest.builder().taskKey("a").name("A").taskType("NOOP").dependsOn(List.of())
                            .retryPolicy(Map.of("maxBackoffMs", validVal)).build()
            ));
            assertThat(ok.topologicalTasks()).hasSize(1);
        }
    }
}
