package com.orynx.orchestrator.enterprise;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpActionCanonicalizerTest {

    private static HttpActionCanonicalizer.HttpActionInput base() {
        return new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, 3L, 50L, 100L, "call-api",
                "POST", "https://Api.Example.COM:443/v1/jobs?a=1&b=2",
                "{\"ok\":true}", List.of("B_KEY", "A_KEY"), 2L
        );
    }

    @Test
    void producesDeterministicHashAndNormalizesCaseDefaultPortAndSecretRefOrder() {
        var c1 = HttpActionCanonicalizer.canonicalize(base());
        var c2 = HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, 3L, 50L, 100L, "call-api",
                "post", "HTTPS://api.example.com./v1/jobs?a=1&b=2",
                "{\"ok\":true}", List.of("A_KEY", "B_KEY"), 2L
        ));
        assertThat(c1.actionHash()).isEqualTo(c2.actionHash()).hasSize(64);
        assertThat(c1.sortedSecretRefs()).containsExactly("A_KEY", "B_KEY");
        assertThat(c1.normalizedHost()).isEqualTo("api.example.com");
        assertThat(c1.effectivePort()).isEqualTo(443);

        // Query parameter order is preserved (not silently reordered)
        var reordered = HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, 3L, 50L, 100L, "call-api",
                "POST", "https://api.example.com/v1/jobs?b=2&a=1",
                "{\"ok\":true}", List.of("A_KEY", "B_KEY"), 2L
        ));
        assertThat(reordered.actionHash()).isNotEqualTo(c1.actionHash());
    }

    @Test
    void distinguishesEveryBoundFieldAndAbsentVsEmptyValues() {
        String h0 = HttpActionCanonicalizer.canonicalize(base()).actionHash();

        assertThat(HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                11L, 7L, 3L, 50L, 100L, "call-api", "POST", "https://api.example.com/v1/jobs?a=1&b=2", "{\"ok\":true}", List.of("A_KEY", "B_KEY"), 2L)).actionHash()).isNotEqualTo(h0);
        assertThat(HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 8L, 3L, 50L, 100L, "call-api", "POST", "https://api.example.com/v1/jobs?a=1&b=2", "{\"ok\":true}", List.of("A_KEY", "B_KEY"), 2L)).actionHash()).isNotEqualTo(h0);
        assertThat(HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, 4L, 50L, 100L, "call-api", "POST", "https://api.example.com/v1/jobs?a=1&b=2", "{\"ok\":true}", List.of("A_KEY", "B_KEY"), 2L)).actionHash()).isNotEqualTo(h0);
        assertThat(HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, 3L, 51L, 100L, "call-api", "POST", "https://api.example.com/v1/jobs?a=1&b=2", "{\"ok\":true}", List.of("A_KEY", "B_KEY"), 2L)).actionHash()).isNotEqualTo(h0);
        assertThat(HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, 3L, 50L, 101L, "call-api", "POST", "https://api.example.com/v1/jobs?a=1&b=2", "{\"ok\":true}", List.of("A_KEY", "B_KEY"), 2L)).actionHash()).isNotEqualTo(h0);
        assertThat(HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, 3L, 50L, 100L, "other-task", "POST", "https://api.example.com/v1/jobs?a=1&b=2", "{\"ok\":true}", List.of("A_KEY", "B_KEY"), 2L)).actionHash()).isNotEqualTo(h0);
        assertThat(HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, 3L, 50L, 100L, "call-api", "PUT", "https://api.example.com/v1/jobs?a=1&b=2", "{\"ok\":true}", List.of("A_KEY", "B_KEY"), 2L)).actionHash()).isNotEqualTo(h0);
        assertThat(HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, 3L, 50L, 100L, "call-api", "POST", "https://other.example.com/v1/jobs?a=1&b=2", "{\"ok\":true}", List.of("A_KEY", "B_KEY"), 2L)).actionHash()).isNotEqualTo(h0);
        assertThat(HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, 3L, 50L, 100L, "call-api", "POST", "https://api.example.com:8443/v1/jobs?a=1&b=2", "{\"ok\":true}", List.of("A_KEY", "B_KEY"), 2L)).actionHash()).isNotEqualTo(h0);
        assertThat(HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, 3L, 50L, 100L, "call-api", "POST", "https://api.example.com/v1/jobs?a=1&b=2", "{\"ok\":false}", List.of("A_KEY", "B_KEY"), 2L)).actionHash()).isNotEqualTo(h0);
        assertThat(HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, 3L, 50L, 100L, "call-api", "POST", "https://api.example.com/v1/jobs?a=1&b=2", "{\"ok\":true}", List.of("A_KEY"), 2L)).actionHash()).isNotEqualTo(h0);
        assertThat(HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, 3L, 50L, 100L, "call-api", "POST", "https://api.example.com/v1/jobs?a=1&b=2", "{\"ok\":true}", List.of("A_KEY", "B_KEY"), 3L)).actionHash()).isNotEqualTo(h0);

        // Absent vs empty query and body
        String noQuery = HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, null, 50L, 100L, "t", "GET", "https://api.example.com/v1", null, List.of(), 1L)).actionHash();
        String emptyQuery = HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, null, 50L, 100L, "t", "GET", "https://api.example.com/v1?", null, List.of(), 1L)).actionHash();
        String emptyBody = HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, null, 50L, 100L, "t", "GET", "https://api.example.com/v1", "", List.of(), 1L)).actionHash();
        assertThat(noQuery).isNotEqualTo(emptyQuery).isNotEqualTo(emptyBody);
    }

    @Test
    void rejectsAmbiguousUrlsAndProducesSafeSummaryWithoutQueryOrBody() {
        String[] badUrls = {
                "file:///etc/passwd",
                "https://user:pass@api.example.com/",
                "https://api.example.com/a%2e%2eb",
                "https://api.example.com/a%2fb",
                "https://api.example.com/a\\b",
                "https://api.example.com/a%00b",
                "https://api.example.com:080/",
                "https://api.example.com:99999/"
        };
        for (String url : badUrls) {
            assertThatThrownBy(() -> HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                    1L, 1L, 1L, 1L, 1L, "t", "GET", url, null, List.of(), 1L)))
                    .as("Expected rejection for %s", url)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        var action = HttpActionCanonicalizer.canonicalize(new HttpActionCanonicalizer.HttpActionInput(
                10L, 7L, 3L, 50L, 100L, "call-api",
                "POST", "https://api.example.com/v1/jobs?secret_query=hidden123",
                "{\"token\":\"body-secret-456\"}", List.of("API_TOKEN"), 2L
        ));
        String summary = HttpActionCanonicalizer.buildSafeSummary(action, 50L, "call-api");
        assertThat(summary)
                .contains("POST")
                .contains("api.example.com")
                .contains("API_TOKEN")
                .doesNotContain("hidden123")
                .doesNotContain("body-secret-456");
    }
}
