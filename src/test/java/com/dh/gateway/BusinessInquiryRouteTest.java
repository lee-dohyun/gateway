package com.dh.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.filter.FilterDefinition;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteDefinition;
import org.springframework.cloud.gateway.route.RouteDefinitionLocator;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import reactor.core.publisher.Mono;

/**
 * 비로그인 입점·광고 문의 접수 라우트(gateway#412). www 의 쓰기 차단 규칙은 그대로 두고 이 경로의 POST 만 연다.
 * 순서가 뒤집히면 폼 제출이 전부 403 이 되고, 한도가 풀리면 누구나 DB 에 무제한으로 쓸 수 있다.
 */
@SpringBootTest
@Testcontainers
class BusinessInquiryRouteTest {

    private static final String ROUTE_ID = "auth-api-business-inquiries-home";

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void pointRedisAtContainer(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @Autowired
    private RouteLocator routeLocator;
    @Autowired
    private RouteDefinitionLocator routeDefinitionLocator;
    @Autowired
    private RedisRateLimiter rateLimiter;

    @ParameterizedTest(name = "{0} {1}{2} -> {3}")
    @CsvSource({
            "POST,   www.posselect.com,  /api/business-inquiries,   auth-api-business-inquiries-home",
            "POST,   home.posselect.com, /api/business-inquiries,   auth-api-business-inquiries-home",
            // 나머지 쓰기는 계속 막힌다
            "DELETE, www.posselect.com,  /api/business-inquiries,   store-front-block-write",
            "POST,   www.posselect.com,  /api/business-inquiries/x, store-front-block-write",
            "POST,   www.posselect.com,  /api/admin/business-inquiries, store-front-block-write",
            "POST,   www.posselect.com,  /partners,                 store-front-block-write",
    })
    void 접수_POST_만_열리고_나머지_쓰기는_차단된다(String method, String host, String path, String expectedRoute) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(HttpMethod.valueOf(method), URI.create("https://" + host + path))
                        .header(HttpHeaders.HOST, host));

        String matched = routeLocator.getRoutes()
                .filterWhen(route -> Mono.from(route.getPredicate().apply(exchange)))
                .map(Route::getId)
                .blockFirst();

        assertThat(matched).isEqualTo(expectedRoute);
    }

    @Test
    void auth_api_로_가고_IP_레이트리밋과_서킷브레이커가_붙어_있다() {
        RouteDefinition definition = routeDefinitionLocator.getRouteDefinitions()
                .filter(d -> ROUTE_ID.equals(d.getId()))
                .blockFirst();

        assertThat(definition).isNotNull();
        assertThat(definition.getUri()).hasToString("http://auth-api.customer.svc.cluster.local:8080");
        List<FilterDefinition> filters = definition.getFilters();
        assertThat(filters).extracting(FilterDefinition::getName)
                .containsExactly("RequestRateLimiter", "CircuitBreaker");
        assertThat(filters.get(0).getArgs()).containsEntry("key-resolver", "#{@ipKeyResolver}");
    }

    @Test
    void 같은_클라이언트는_연속_5회까지_접수되고_6번째는_거부된다() {
        routeLocator.getRoutes().collectList().block();
        String client = "client-" + UUID.randomUUID();

        for (int i = 1; i <= 5; i++) {
            assertThat(rateLimiter.isAllowed(ROUTE_ID, client).block().isAllowed()).as("%d번째", i).isTrue();
        }
        assertThat(rateLimiter.isAllowed(ROUTE_ID, client).block().isAllowed()).as("6번째").isFalse();
    }
}
