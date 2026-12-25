package com.dh.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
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

import reactor.core.publisher.Mono;

/**
 * 보조 호스트 인증 API 라우트 레이트리밋과 정적 오브젝트 스토리지 프록시 메서드 제한을 고정한다
 * (gateway#382).
 *
 * <p>1) {@code auth-api-home}(home/www.posselect.com) 및 {@code auth-api-addresses-product}
 * (product.posselect.com) 도 메인 {@code auth-api}(customer.posselect.com) 와 동일한
 * {@code RequestRateLimiter}·{@code CircuitBreaker} 를 가져야 보조 호스트 경유 레이트리밋 우회를 막는다.
 *
 * <p>2) {@code static.leedohyun.com}·{@code static.posselect.com} 은 읽기 전용 정적 자산 프록시이므로
 * {@code GET}/{@code HEAD} 만 MinIO 로 전달하고 쓰기 메서드는 게이트웨이에서 405 로 차단한다.
 */
@SpringBootTest
class SecurityRouteHardeningTest {

    @Autowired
    private RouteLocator routeLocator;

    @Autowired
    private RouteDefinitionLocator routeDefinitionLocator;

    private String firstMatchingRouteId(HttpMethod method, String host, String rawPath) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(method, URI.create("https://" + host + rawPath))
                        .header(HttpHeaders.HOST, host));
        return routeLocator.getRoutes()
                .filterWhen(route -> Mono.from(route.getPredicate().apply(exchange)))
                .map(Route::getId)
                .blockFirst();
    }

    private RouteDefinition definition(String id) {
        return routeDefinitionLocator.getRouteDefinitions()
                .filter(d -> id.equals(d.getId()))
                .blockFirst();
    }

    static Stream<String> authApiRouteIds() {
        return Stream.of("auth-api", "auth-api-home", "auth-api-addresses-product");
    }

    @ParameterizedTest(name = "{0} has RequestRateLimiter & CircuitBreaker")
    @MethodSource("authApiRouteIds")
    void 모든_auth_api_라우트에_레이트리밋과_서킷브레이커가_적용되어_있다(String routeId) {
        RouteDefinition def = definition(routeId);
        assertThat(def).as("route %s must exist", routeId).isNotNull();

        Map<String, String> rlArgs = def.getFilters().stream()
                .filter(f -> "RequestRateLimiter".equals(f.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError(routeId + " 에 RequestRateLimiter 필터가 없다"))
                .getArgs();

        assertThat(rlArgs).containsEntry("redis-rate-limiter.replenishRate", "10");
        assertThat(rlArgs).containsEntry("redis-rate-limiter.burstCapacity", "20");
        assertThat(rlArgs).containsEntry("key-resolver", "#{@ipKeyResolver}");

        Map<String, String> cbArgs = def.getFilters().stream()
                .filter(f -> "CircuitBreaker".equals(f.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError(routeId + " 에 CircuitBreaker 필터가 없다"))
                .getArgs();

        assertThat(cbArgs).containsEntry("name", "authCircuitBreaker");
        assertThat(cbArgs).containsEntry("fallbackUri", "forward:/fallback");
    }

    @Test
    void auth_api_home_라우트는_store_front_block_write_보다_앞에_있다() {
        List<String> ids = routeLocator.getRoutes().map(Route::getId).collectList().block();
        assertThat(ids).contains("auth-api-home", "store-front-block-write", "store-front");
        assertThat(ids.indexOf("auth-api-home")).isLessThan(ids.indexOf("store-front-block-write"));
    }

    @Test
    void product_호스트의_auth_refresh_와_me_는_차단_라우트보다_앞에서_auth_api_로_라우팅된다() {
        List<String> ids = routeLocator.getRoutes().map(Route::getId).collectList().block();
        assertThat(ids).contains("auth-api-addresses-product", "product-front-block-write", "product-front");
        assertThat(ids.indexOf("auth-api-addresses-product")).isLessThan(ids.indexOf("product-front-block-write"));

        assertThat(firstMatchingRouteId(HttpMethod.POST, "product.posselect.com", "/api/auth/refresh"))
                .isEqualTo("auth-api-addresses-product");
        assertThat(firstMatchingRouteId(HttpMethod.GET, "product.posselect.com", "/api/auth/me"))
                .isEqualTo("auth-api-addresses-product");
        assertThat(firstMatchingRouteId(HttpMethod.GET, "product.posselect.com", "/api/auth/me/grade"))
                .isEqualTo("auth-api-addresses-product");
        assertThat(firstMatchingRouteId(HttpMethod.GET, "product.posselect.com", "/api/auth/addresses"))
                .isEqualTo("auth-api-addresses-product");
    }

    static Stream<Arguments> staticReadRequests() {
        return Stream.of(
                Arguments.of(HttpMethod.GET, "static.leedohyun.com", "/image/sample.png", "minio-api"),
                Arguments.of(HttpMethod.HEAD, "static.leedohyun.com", "/image/sample.png", "minio-api"),
                Arguments.of(HttpMethod.GET, "static.posselect.com", "/shop-static/logo.png", "shop-static-assets"),
                Arguments.of(HttpMethod.HEAD, "static.posselect.com", "/shop-static/logo.png", "shop-static-assets"));
    }

    static Stream<Arguments> staticWriteRequests() {
        return Stream.of(
                Arguments.of(HttpMethod.PUT, "static.leedohyun.com", "/image/evil.html", "minio-api-block-write"),
                Arguments.of(HttpMethod.POST, "static.leedohyun.com", "/image/evil.html", "minio-api-block-write"),
                Arguments.of(HttpMethod.DELETE, "static.leedohyun.com", "/image/sample.png", "minio-api-block-write"),
                Arguments.of(HttpMethod.PATCH, "static.leedohyun.com", "/image/sample.png", "minio-api-block-write"),
                Arguments.of(HttpMethod.PUT, "static.posselect.com", "/shop-static/evil.html", "shop-static-assets-block-write"),
                Arguments.of(HttpMethod.POST, "static.posselect.com", "/shop-static/evil.html", "shop-static-assets-block-write"),
                Arguments.of(HttpMethod.DELETE, "static.posselect.com", "/shop-static/logo.png", "shop-static-assets-block-write"),
                Arguments.of(HttpMethod.PATCH, "static.posselect.com", "/shop-static/logo.png", "shop-static-assets-block-write"));
    }

    @ParameterizedTest(name = "{0} {1}{2} -> {3}")
    @MethodSource("staticReadRequests")
    void 정적_프록시는_GET_HEAD_만_MinIO로_전달한다(HttpMethod method, String host, String path, String expectedRoute) {
        assertThat(firstMatchingRouteId(method, host, path)).isEqualTo(expectedRoute);
    }

    @ParameterizedTest(name = "{0} {1}{2} -> {3} (405)")
    @MethodSource("staticWriteRequests")
    void 정적_프록시_쓰기_메서드는_405_차단_라우트가_잡는다(HttpMethod method, String host, String path, String expectedRoute) {
        assertThat(firstMatchingRouteId(method, host, path)).isEqualTo(expectedRoute);

        RouteDefinition def = definition(expectedRoute);
        assertThat(def).isNotNull();
        assertThat(def.getUri()).hasToString("no://op");
        FilterDefinition statusFilter = def.getFilters().stream()
                .filter(f -> "SetStatus".equals(f.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError(expectedRoute + " 에 SetStatus 필터가 없다"));
        assertThat(statusFilter.getArgs().values()).contains("405");
    }

    static Stream<Arguments> customerProductApiRoutes() {
        return Stream.of(
                Arguments.of("product-api-cart-customer", "/api/cart/items"),
                Arguments.of("product-api-questions-customer", "/api/questions/me"),
                Arguments.of("product-api-restock-alerts-customer", "/api/restock-alerts/products/1"));
    }

    @ParameterizedTest(name = "{0} ({1}) before customer-front-block-write")
    @MethodSource("customerProductApiRoutes")
    void customer_호스트의_장바구니_QNA_재입고알림_라우트는_차단_라우트보다_앞에_있고_RL_CB가_적용되어_있다(
            String routeId, String samplePath) {
        List<String> ids = routeLocator.getRoutes().map(Route::getId).collectList().block();
        assertThat(ids).contains(routeId, "customer-front-block-write", "customer-front");
        assertThat(ids.indexOf(routeId)).isLessThan(ids.indexOf("customer-front-block-write"));

        assertThat(firstMatchingRouteId(HttpMethod.GET, "customer.posselect.com", samplePath)).isEqualTo(routeId);
        assertThat(firstMatchingRouteId(HttpMethod.POST, "customer.posselect.com", samplePath)).isEqualTo(routeId);
        assertThat(firstMatchingRouteId(HttpMethod.DELETE, "customer.posselect.com", samplePath)).isEqualTo(routeId);

        RouteDefinition def = definition(routeId);
        assertThat(def).as("route %s must exist", routeId).isNotNull();
        assertThat(def.getUri()).hasToString("http://product-api.customer.svc.cluster.local:8080");

        Map<String, String> rlArgs = def.getFilters().stream()
                .filter(f -> "RequestRateLimiter".equals(f.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError(routeId + " 에 RequestRateLimiter 필터가 없다"))
                .getArgs();

        assertThat(rlArgs).containsEntry("redis-rate-limiter.replenishRate", "20");
        assertThat(rlArgs).containsEntry("redis-rate-limiter.burstCapacity", "50");
        assertThat(rlArgs).containsEntry("key-resolver", "#{@userKeyResolver}");

        Map<String, String> cbArgs = def.getFilters().stream()
                .filter(f -> "CircuitBreaker".equals(f.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError(routeId + " 에 CircuitBreaker 필터가 없다"))
                .getArgs();

        assertThat(cbArgs).containsEntry("name", "productCircuitBreaker");
        assertThat(cbArgs).containsEntry("fallbackUri", "forward:/fallback");
    }

    @Test
    void product_호스트의_product_api_라우트는_questions와_restock_alerts를_포함한다() {
        List<String> ids = routeLocator.getRoutes().map(Route::getId).collectList().block();
        assertThat(ids).contains("product-api", "product-front-block-write");
        assertThat(ids.indexOf("product-api")).isLessThan(ids.indexOf("product-front-block-write"));

        RouteDefinition def = definition("product-api");
        assertThat(def).isNotNull();
        assertThat(def.getPredicates().stream()
                .filter(p -> "Path".equals(p.getName()))
                .flatMap(p -> p.getArgs().values().stream())
                .toList())
                .contains("/api/questions/**", "/api/restock-alerts/**");

        assertThat(firstMatchingRouteId(HttpMethod.GET, "product.posselect.com", "/api/questions/me"))
                .isEqualTo("product-api");
        assertThat(firstMatchingRouteId(HttpMethod.POST, "product.posselect.com", "/api/questions/1/answers"))
                .isEqualTo("product-api");
        assertThat(firstMatchingRouteId(HttpMethod.GET, "product.posselect.com", "/api/restock-alerts/products/1"))
                .isEqualTo("product-api");
        assertThat(firstMatchingRouteId(HttpMethod.POST, "product.posselect.com", "/api/restock-alerts/products/1"))
                .isEqualTo("product-api");
    }
}
