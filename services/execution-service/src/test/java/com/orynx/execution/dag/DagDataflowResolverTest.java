package com.orynx.execution.dag;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 30 Phase 2: Unit tests for DagDataflowResolver covering nested objects, arrays,
 * native type preservation, missing/non-ancestor rejection, bounds, escaping, and
 * non-recursive second-order secret injection protection.
 */
class DagDataflowResolverTest {

    @Test
    void resolvesNestedObjectsArraysNativeTypesAndStringInterpolation() {
        Map<String, Map<String, Object>> outputs = Map.of(
                "fetch", Map.of(
                        "statusCode", 200,
                        "json", Map.of(
                                "customer", Map.of("id", "cust-42", "vip", true),
                                "items", List.of(Map.of("sku", "SKU-1", "qty", 3))
                        )
                )
        );
        Set<String> ancestors = Set.of("fetch");

        Map<String, Object> raw = Map.of(
                "status", "{{tasks.fetch.output.statusCode}}",
                "isVip", "{{tasks.fetch.output.json.customer.vip}}",
                "firstQty", "{{tasks.fetch.output.json.items[0].qty}}",
                "url", "https://api.example.com/customers/{{tasks.fetch.output.json.customer.id}}/items/{{tasks.fetch.output.json.items[0].sku}}",
                "escaped", "\\{{tasks.fetch.output.statusCode}}"
        );

        Map<String, Object> resolved = DagDataflowResolver.resolveConfig(raw, ancestors, outputs);
        assertThat(resolved.get("status")).isEqualTo(200);
        assertThat(resolved.get("isVip")).isEqualTo(true);
        assertThat(resolved.get("firstQty")).isEqualTo(3);
        assertThat(resolved.get("url")).isEqualTo("https://api.example.com/customers/cust-42/items/SKU-1");
        assertThat(resolved.get("escaped")).isEqualTo("{{tasks.fetch.output.statusCode}}");
    }

    @Test
    void preventsSecondOrderSecretInjectionInSinglePassTemplateResolution() {
        // Malicious upstream HTTP response returns literal "{{secret:API_TOKEN}}"
        Map<String, Map<String, Object>> outputs = Map.of(
                "untrusted", Map.of(
                        "json", Map.of("payload", "{{secret:API_TOKEN}}")
                )
        );

        String resolved = DagDataflowResolver.resolveTemplateString(
                "{\"upstream\":\"{{tasks.untrusted.output.json.payload}}\",\"auth\":\"{{secret:REAL_KEY}}\"}",
                Set.of("untrusted"),
                outputs,
                secretKey -> {
                    if ("REAL_KEY".equals(secretKey)) return "real-secret-xyz";
                    throw new AssertionError("Second-order secret lookup MUST NOT happen for " + secretKey);
                }
        );

        assertThat(resolved).isEqualTo("{\"upstream\":\"{{secret:API_TOKEN}}\",\"auth\":\"real-secret-xyz\"}");
    }

    @Test
    void rejectsNonAncestorMissingPathMalformedExpressionsAndNonScalarInterpolation() {
        Map<String, Map<String, Object>> outputs = Map.of(
                "a", Map.of("obj", Map.of("x", 1)),
                "sibling", Map.of("y", 2)
        );

        // Non-ancestor rejected
        assertThatThrownBy(() -> DagDataflowResolver.resolveConfig(
                Map.of("v", "{{tasks.sibling.output.y}}"), Set.of("a"), outputs))
                .isInstanceOf(DagDataflowResolver.DataflowResolutionException.class)
                .hasMessageContaining("non-ancestor");

        // Missing path rejected in config
        assertThatThrownBy(() -> DagDataflowResolver.resolveConfig(
                Map.of("v", "{{tasks.a.output.doesNotExist}}"), Set.of("a"), outputs))
                .isInstanceOf(DagDataflowResolver.DataflowResolutionException.class)
                .hasMessageContaining("not found");

        // Non-scalar embedded in string rejected
        assertThatThrownBy(() -> DagDataflowResolver.resolveConfig(
                Map.of("v", "prefix-{{tasks.a.output.obj}}"), Set.of("a"), outputs))
                .isInstanceOf(DagDataflowResolver.DataflowResolutionException.class)
                .hasMessageContaining("Non-scalar");

        // Secret placeholder rejected in non-HTTP config
        assertThatThrownBy(() -> DagDataflowResolver.resolveConfig(
                Map.of("v", "{{secret:API_TOKEN}}"), Set.of("a"), outputs))
                .isInstanceOf(DagDataflowResolver.DataflowResolutionException.class)
                .hasMessageContaining("Secret placeholders are not permitted");

        // Depth > 8 rejected
        assertThatThrownBy(() -> DagDataflowResolver.navigatePath(
                Map.of("a", 1), "p1.p2.p3.p4.p5.p6.p7.p8.p9"))
                .isInstanceOf(DagDataflowResolver.DataflowResolutionException.class)
                .hasMessageContaining("maximum depth");
    }
}
