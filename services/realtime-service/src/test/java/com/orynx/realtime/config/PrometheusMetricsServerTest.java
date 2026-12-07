package com.orynx.realtime.config;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class PrometheusMetricsServerTest {

    @Test
    void servesPrometheusMetricsOnConfiguredLoopbackPortAndEnforcesMethodAndPrefix() throws Exception {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        registry.counter("orynx.realtime.test.counter").increment();

        PrometheusMetricsServer server = new PrometheusMetricsServer(registry);
        ReflectionTestUtils.setField(server, "metricsPort", 0);
        ReflectionTestUtils.setField(server, "bindAddress", "127.0.0.1");
        ReflectionTestUtils.setField(server, "networkPrefix", "");

        server.start();
        try {
            int port = server.getBoundPort();
            assertThat(port).isPositive();

            HttpURLConnection getConn = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/metrics").toURL().openConnection();
            getConn.setRequestMethod("GET");
            assertThat(getConn.getResponseCode()).isEqualTo(200);
            assertThat(getConn.getContentType()).contains("text/plain");
            String body = new String(getConn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(body).contains("orynx_realtime_test_counter_total");
            getConn.disconnect();

            HttpURLConnection postConn = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/metrics").toURL().openConnection();
            postConn.setRequestMethod("POST");
            assertThat(postConn.getResponseCode()).isEqualTo(405);
            postConn.disconnect();

            ReflectionTestUtils.setField(server, "networkPrefix", "172.29.22.");
            assertThat(server.isAllowedAddress(InetAddress.getByName("127.0.0.1"))).isTrue();
            assertThat(server.isAllowedAddress(InetAddress.getByName("172.29.22.10"))).isTrue();
            assertThat(server.isAllowedAddress(InetAddress.getByName("10.0.0.5"))).isFalse();
        } finally {
            server.stop();
        }
    }
}
