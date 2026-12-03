package com.orynx.execution.dag;

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Step66MemoryDataflowUnitTest {

    @Test
    void resolvesMemoryExpressionsInConfigAndTemplates() {
        Map<String, Object> memory = Map.of(
                "env", Map.of("region", "eu-central-1", "retries", 3),
                "endpoints", java.util.List.of("https://a.example.com", "https://b.example.com")
        );

        Map<String, Object> config = Map.of(
                "region", "{{memory.env.region}}",
                "retries", "{{memory.env.retries}}",
                "endpoint", "{{memory.endpoints[1]}}/health"
        );

        Map<String, Object> resolved = DagDataflowResolver.resolveConfig(
                config, Set.of(), Map.of(), Collections.emptyMap(), memory
        );

        assertThat(resolved.get("region")).isEqualTo("eu-central-1");
        assertThat(resolved.get("retries")).isEqualTo(3);
        assertThat(resolved.get("endpoint")).isEqualTo("https://b.example.com/health");
    }

    @Test
    void evaluatesWhenConditionAgainstExecutionMemory() {
        Map<String, Object> memory = Map.of("feature", Map.of("enabled", true, "tier", 2));
        Map<String, Object> cond = Map.of(
                "all", java.util.List.of(
                        Map.of("operator", "EQ", "left", "{{memory.feature.enabled}}", "right", true),
                        Map.of("operator", "GTE", "left", "{{memory.feature.tier}}", "right", 2)
                )
        );

        assertThat(DagConditionEvaluator.evaluate(cond, Set.of(), Map.of(), Collections.emptyMap(), memory))
                .isTrue();
        assertThat(DagConditionEvaluator.evaluate(cond, Set.of(), Map.of(), Collections.emptyMap(), Collections.emptyMap()))
                .isFalse();
    }

    @Test
    void singlePassSubstitutionNeverReScansMemoryValuesForSecrets() {
        Map<String, Object> memory = Map.of("note", "{{secret:PROD_TOKEN}}");
        String resolved = DagDataflowResolver.resolveTemplateString(
                "val={{memory.note}}",
                Set.of(),
                Map.of(),
                Collections.emptyMap(),
                memory,
                key -> {
                    throw new AssertionError("secretLookup must not be invoked for memory value");
                }
        );
        assertThat(resolved).isEqualTo("val={{secret:PROD_TOKEN}}");
    }

    @Test
    void missingMemoryPathThrowsDuringConfigResolution() {
        assertThatThrownBy(() -> DagDataflowResolver.resolveConfig(
                Map.of("x", "{{memory.missing.key}}"),
                Set.of(),
                Map.of(),
                Collections.emptyMap(),
                Collections.emptyMap()
        )).isInstanceOf(DagDataflowResolver.DataflowResolutionException.class);
    }

    @Test
    void malformedAndOverBoundedMemoryPathsThrowDataflowResolutionException() {
        Map<String, Object> memory = Map.of("env", Map.of("region", "us-east-1"));
        for (String badExpr : java.util.List.of(
                "{{memory}}",
                "{{memory.bad$key}}",
                "{{memory.a.b.c.d.e.f.g.h.i}}",
                "{{memory.items[10000]}}"
        )) {
            assertThatThrownBy(() -> DagDataflowResolver.resolveConfig(
                    Map.of("x", badExpr),
                    Set.of(),
                    Map.of(),
                    Collections.emptyMap(),
                    memory
            )).isInstanceOf(DagDataflowResolver.DataflowResolutionException.class);
        }
    }

    @Test
    void resolvesMemoryAlongsideInputInTemplateString() {
        Map<String, Object> input = Map.of("tenant", "acme");
        Map<String, Object> memory = Map.of("env", Map.of("region", "eu-west-1"));
        String url = DagDataflowResolver.resolveTemplateString(
                "https://{{memory.env.region}}.api.example.com/{{input.tenant}}/jobs",
                Set.of(),
                Map.of(),
                input,
                memory,
                null
        );
        assertThat(url).isEqualTo("https://eu-west-1.api.example.com/acme/jobs");
    }
}
