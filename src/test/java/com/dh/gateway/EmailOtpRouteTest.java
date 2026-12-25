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
 * 이메일 인증번호 발송 라우트(gateway#437). 일반 /api/auth/** 라우트가 먼저 잡으면 초당 10회 한도로 풀려
 * 우리 메일 서버가 임의 주소로 메일을 쏟아 내는 통로가 된다.
 */
@SpringBootTest
@Testcontainers
class EmailOtpRouteTest {

    private static final String ROUTE_ID = "auth-api-email-otp";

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
            "POST, customer.posselect.com, /api/auth/email/send-otp,   auth-api-email-otp",
            "POST, www.posselect.com,      /api/auth/email/send-otp,   auth-api-email-otp",
            "POST, home.posselect.com,     /api/auth/email/send-otp,   auth-api-email-otp",
            // 확인은 일반 인증 라우트, 가입은 별도 가입 한도 라우트를 쓴다(gateway#460)
            "POST, customer.posselect.com, /api/auth/email/verify-otp, auth-api",
            "POST, customer.posselect.com, /api/auth/signup,           auth-api-signup",
    })
    void 발송만_좁은_한도의_라우트로_간다(String method, String host, String path, String expectedRoute) {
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
    void 같은_클라이언트는_연속_5회까지_보내고_6번째는_거부된다() {
        routeLocator.getRoutes().collectList().block();
        String client = "client-" + UUID.randomUUID();

        for (int i = 1; i <= 5; i++) {
            assertThat(rateLimiter.isAllowed(ROUTE_ID, client).block().isAllowed()).as("%d번째", i).isTrue();
        }
        assertThat(rateLimiter.isAllowed(ROUTE_ID, client).block().isAllowed()).as("6번째").isFalse();
    }
}
