package com.dh.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.filter.FilterDefinition;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteDefinition;
import org.springframework.cloud.gateway.route.RouteDefinitionLocator;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import com.dh.gateway.security.GatewaySecurityProperties;

import reactor.core.publisher.Mono;

/** bulk-review.posselect.com 라우트의 순서와 조건을 고정한다(gateway#423). */
@SpringBootTest
class BulkReviewRouteTest {

    private static final String HOST = "bulk-review.posselect.com";

    @Autowired
    private RouteLocator routeLocator;

    @Autowired
    private RouteDefinitionLocator definitions;

    @Autowired
    private GatewaySecurityProperties security;

    @ParameterizedTest
    @CsvSource({
            "GET,/,bulk-review,8000",
            "GET,/share,bulk-review,8000",
            "GET,/my,bulk-review,8000",
            "GET,/administrator,bulk-review,8000",
            "POST,/share,bulk-review-upload,8000",
            "GET,/admin,bulk-review-admin,8001",
            "GET,/admin/review,bulk-review-admin,8001",
            "POST,/admin/upload,bulk-review-admin,8001",
            "POST,/,bulk-review-block-write,-1",
            "DELETE,/share,bulk-review-block-write,-1"
    })
    void requestGoesToTheExpectedRoute(String method, String path, String id, int port) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(HttpMethod.valueOf(method), URI.create("https://" + HOST + path))
                        .header(HttpHeaders.HOST, HOST));
        Route route = routeLocator.getRoutes()
                .filterWhen(r -> Mono.from(r.getPredicate().apply(exchange)))
                .blockFirst();

        assertThat(route).isNotNull();
        assertThat(route.getId()).isEqualTo(id);
        assertThat(route.getUri().getPort()).isEqualTo(port);
    }

    @Test
    void loginIsOptionalNotRequired() {
        assertThat(security.getOptionalAuthHosts()).contains(HOST, "product.posselect.com");
        assertThat(security.getProtectedHosts()).doesNotContain(HOST);
    }

    @Test
    void proxiedRoutesKeepTheHostHeaderAndUploadIsLimited() {
        for (String id : new String[] {"bulk-review", "bulk-review-upload", "bulk-review-admin"}) {
            assertThat(definition(id).getFilters()).extracting(FilterDefinition::getName).contains("PreserveHostHeader");
        }
        Map<String, String> limit = definition("bulk-review-upload").getFilters().stream()
                .filter(f -> "RequestRateLimiter".equals(f.getName()))
                .findFirst().orElseThrow().getArgs();
        assertThat(limit)
                .containsEntry("redis-rate-limiter.replenishRate", "1")
                .containsEntry("redis-rate-limiter.requestedTokens", "10")
                .containsEntry("redis-rate-limiter.burstCapacity", "50")
                .containsEntry("key-resolver", "#{@ipKeyResolver}");
    }

    private RouteDefinition definition(String id) {
        return definitions.getRouteDefinitions().filter(d -> id.equals(d.getId())).blockFirst();
    }
}
