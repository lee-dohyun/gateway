package com.dh.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import reactor.core.publisher.Mono;

/** 공개 Grafana 호스트의 /metrics 만 막고 나머지 화면·API 는 그대로 통과하는지 고정한다(gateway#469). */
@SpringBootTest
class MonitoringMetricsRouteTest {

    private static final String HOST = "monitoring.posselect.com";

    @Autowired
    private RouteLocator routeLocator;

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({
            "/metrics, monitoring-metrics-block",
            "/metrics/, monitoring-metrics-block",
            "/%6Detrics, monitoring-metrics-block",
            "/, monitoring",
            "/login, monitoring",
            "/api/health, monitoring",
            "/d/posselect-service-red/red, monitoring",
            "/explore/metrics, monitoring"
    })
    void 지표_경로만_차단_라우트가_잡는다(String path, String expectedRouteId) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(HttpMethod.GET, URI.create("https://" + HOST + path))
                        .header(HttpHeaders.HOST, HOST));

        String id = routeLocator.getRoutes()
                .filterWhen(route -> Mono.from(route.getPredicate().apply(exchange)))
                .map(Route::getId)
                .blockFirst();

        assertThat(id).isEqualTo(expectedRouteId);
    }
}
