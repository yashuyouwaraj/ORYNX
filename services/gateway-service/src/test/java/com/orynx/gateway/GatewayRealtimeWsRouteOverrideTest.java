package com.orynx.gateway;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "jwt.secret=testSecretKeyForJwtSigning1234567890!@#$",
        "REALTIME_WS_SERVICE_URL=http://realtime-service:8085"
})
class GatewayRealtimeWsRouteOverrideTest {

    @Autowired
    private RouteLocator routeLocator;

    @Test
    @DisplayName("Should route orchestrator-websocket to REALTIME_WS_SERVICE_URL when overridden")
    void shouldRouteWebsocketToRealtimeServiceWhenOverridden() {
        List<Route> routes = routeLocator.getRoutes().collectList().block();
        assertThat(routes).isNotNull();

        Route wsRoute = routes.stream()
                .filter(r -> "orchestrator-websocket".equals(r.getId()))
                .findFirst()
                .orElseThrow();
        assertThat(wsRoute.getUri().toString()).isEqualTo("http://realtime-service:8085");
    }
}
