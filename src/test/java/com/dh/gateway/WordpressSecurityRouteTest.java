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
 * 공개 블로그(WordPress) 사용자명 열거 차단과 로그인 레이트리밋 라우트를 고정한다 (gateway#386).
 */
@SpringBootTest
class WordpressSecurityRouteTest {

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

    static Stream<Arguments> blockedInfoPaths() {
        return Stream.of(
                Arguments.of("blog.leedohyun.com", "/wp-json/wp/v2/users"),
                Arguments.of("blog.leedohyun.com", "/wp-json/wp/v2/users/"),
                Arguments.of("blog.leedohyun.com", "/wp-json/wp/v2/users/1"),
                Arguments.of("blog.leedohyun.com", "/readme.html"),
                Arguments.of("wordpress.leedohyun.com", "/wp-json/wp/v2/users"),
                Arguments.of("wordpress.leedohyun.com", "/readme.html"));
    }

    @ParameterizedTest(name = "GET {0}{1} -> wordpress-block-info-leak (404)")
    @MethodSource("blockedInfoPaths")
    void 사용자_목록과_readme는_404로_차단된다(String host, String path) {
        assertThat(firstMatchingRouteId(HttpMethod.GET, host, path)).isEqualTo("wordpress-block-info-leak");
        RouteDefinition def = definition("wordpress-block-info-leak");
        assertThat(def.getUri()).hasToString("no://op");
        FilterDefinition statusFilter = def.getFilters().stream()
                .filter(f -> "SetStatus".equals(f.getName()))
                .findFirst()
                .orElseThrow();
        assertThat(statusFilter.getArgs().values()).contains("404");
    }

    @Test
    void rest_route_쿼리_우회도_404로_차단된다() {
        assertThat(firstMatchingRouteId(HttpMethod.GET, "blog.leedohyun.com", "/?rest_route=/wp/v2/users"))
                .isEqualTo("wordpress-block-rest-route-users");
        assertThat(firstMatchingRouteId(HttpMethod.GET, "blog.leedohyun.com", "/?rest_route=/wp/v2/posts"))
                .isEqualTo("wordpress");
    }

    @Test
    void 로그인_POST는_레이트리밋_라우트가_잡고_나머지_블로그_경로는_유지된다() {
        assertThat(firstMatchingRouteId(HttpMethod.POST, "blog.leedohyun.com", "/wp-login.php"))
                .isEqualTo("wordpress-login-ratelimit");
        assertThat(firstMatchingRouteId(HttpMethod.POST, "blog.leedohyun.com", "/wp-login.php/"))
                .isEqualTo("wordpress-login-ratelimit");
        assertThat(firstMatchingRouteId(HttpMethod.POST, "wordpress.leedohyun.com", "/wp-login.php"))
                .isEqualTo("wordpress-login-ratelimit");

        assertThat(firstMatchingRouteId(HttpMethod.GET, "blog.leedohyun.com", "/wp-login.php"))
                .isEqualTo("wordpress");
        assertThat(firstMatchingRouteId(HttpMethod.GET, "blog.leedohyun.com", "/"))
                .isEqualTo("wordpress");
        assertThat(firstMatchingRouteId(HttpMethod.GET, "blog.leedohyun.com", "/wp-json/wp/v2/posts"))
                .isEqualTo("wordpress");

        Map<String, String> rlArgs = definition("wordpress-login-ratelimit").getFilters().stream()
                .filter(f -> "RequestRateLimiter".equals(f.getName()))
                .findFirst()
                .orElseThrow()
                .getArgs();
        assertThat(rlArgs).containsEntry("redis-rate-limiter.replenishRate", "1");
        assertThat(rlArgs).containsEntry("redis-rate-limiter.requestedTokens", "10");
        assertThat(rlArgs).containsEntry("redis-rate-limiter.burstCapacity", "50");
        assertThat(rlArgs).containsEntry("key-resolver", "#{@ipKeyResolver}");
    }

    @Test
    void 보안_라우트가_wordpress_기본_라우트보다_앞에_있다() {
        List<String> ids = routeLocator.getRoutes().map(Route::getId).collectList().block();
        assertThat(ids.indexOf("wordpress-block-info-leak")).isLessThan(ids.indexOf("wordpress"));
        assertThat(ids.indexOf("wordpress-login-ratelimit")).isLessThan(ids.indexOf("wordpress"));
    }
}
