package com.orynx.memory.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;

class PrometheusMetricsServerTest {

    @Configuration
    static class TestMetricsConfig {
        @Bean
        PrometheusMeterRegistry prometheusMeterRegistry() {
            return new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        }
    }

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(TestMetricsConfig.class, PrometheusMetricsServer.class);

    @Test
    void disabledByDefaultDoesNotRegisterBean() {
        contextRunner.run(context -> assertThat(context).doesNotHaveBean(PrometheusMetricsServer.class));

        contextRunner
                .withPropertyValues("orynx.observability.metrics.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(PrometheusMetricsServer.class));
    }

    @Test
    void enabledStartsInternalListenerAndServesPrometheusMetrics() throws Exception {
        contextRunner
                .withPropertyValues(
                        "orynx.observability.metrics.enabled=true",
                        "orynx.observability.metrics.port=0",
                        "orynx.observability.metrics.bind-address=127.0.0.1"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(PrometheusMetricsServer.class);
                    PrometheusMetricsServer server = context.getBean(PrometheusMetricsServer.class);
                    PrometheusMeterRegistry registry = context.getBean(PrometheusMeterRegistry.class);
                    Counter.builder("orynx_memory_test_requests")
                            .description("Test counter for Prometheus scrape")
                            .register(registry)
                            .increment();

                    int port = server.getBoundPort();
                    assertThat(port).isPositive();

                    HttpClient client = HttpClient.newHttpClient();
                    HttpResponse<String> getResp = client.send(
                            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/metrics")).GET().build(),
                            HttpResponse.BodyHandlers.ofString()
                    );
                    assertThat(getResp.statusCode()).isEqualTo(200);
                    assertThat(getResp.headers().firstValue("Content-Type"))
                            .isPresent()
                            .get()
                            .asString()
                            .contains("text/plain; version=0.0.4");
                    assertThat(getResp.body()).contains("orynx_memory_test_requests_total");

                    HttpResponse<String> postResp = client.send(
                            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/metrics"))
                                    .POST(HttpRequest.BodyPublishers.noBody())
                                    .build(),
                            HttpResponse.BodyHandlers.ofString()
                    );
                    assertThat(postResp.statusCode()).isEqualTo(405);
                });
    }

    @Test
    void networkPrefixEnforcesClientBoundary() {
        contextRunner
                .withPropertyValues(
                        "orynx.observability.metrics.enabled=true",
                        "orynx.observability.metrics.port=0",
                        "orynx.observability.metrics.bind-address=127.0.0.1",
                        "orynx.observability.metrics.network-prefix=172.29.22."
                )
                .run(context -> {
                    PrometheusMetricsServer server = context.getBean(PrometheusMetricsServer.class);
                    assertThat(server.isAllowedAddress(InetAddress.getByName("127.0.0.1"))).isTrue();
                    assertThat(server.isAllowedAddress(InetAddress.getByName("172.29.22.15"))).isTrue();
                    assertThat(server.isAllowedAddress(InetAddress.getByName("10.0.0.5"))).isFalse();
                });
    }
}
