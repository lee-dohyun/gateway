package com.dh.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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
 * 가입 신청 경로의 레이트리밋을 고정한다(gateway#433, gateway#434). 로그인 전에 아무나 메일 발송을 일으킬 수 있는 경로라,
 * {@code /api/**} 를 통째로 받는 라우트 뒤로 밀리면 한도가 조용히 사라진다.
 */
@SpringBootTest
@Testcontainers
class SignupRateLimitRouteTest {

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

    @BeforeEach
    void buildRoutesSoTheLimiterKnowsEachRoutesConfig() {
        routeLocator.getRoutes().collectList().block();
    }

    @ParameterizedTest(name = "{0} {1}{2} -> {3}")
    @CsvSource({
            "POST, partner.posselect.com, /api/signup/send-otp, partner-front-signup-otp",
            "POST, partner.posselect.com, /api/signup/send-otp/, partner-front-signup-otp",
            "POST, partner.posselect.com, /api/signup/send%2Dotp, partner-front-signup-otp",
            "POST, partner.posselect.com, /api/signup/verify-otp, partner-front-signup",
            "POST, partner.posselect.com, /api/signup/verify-otp/, partner-front-signup",
            "POST, partner.posselect.com, /api/signup, partner-front-signup",
            "POST, partner.posselect.com, /api/signup/, partner-front-signup",
            "GET, partner.posselect.com, /api/signup, partner-front-api",
            "GET, partner.posselect.com, /signup, partner-front",
            "POST, partner.posselect.com, /signup, partner-front-block-write",
            "POST, partner.posselect.com, /api/login, partner-front-login",
            "POST, partner.posselect.com, /api/partner/products, partner-front-api",
            "POST, admin.posselect.com, /api/signup/send-otp, admin-front-signup-otp",
            "POST, admin.posselect.com, /api/signup/send-otp/, admin-front-signup-otp",
            "POST, admin.posselect.com, /api/signup/send%2Dotp, admin-front-signup-otp",
            "POST, admin.posselect.com, /api/signup/verify-otp, admin-front-signup",
            "POST, admin.posselect.com, /api/signup/verify-otp/, admin-front-signup",
            "POST, admin.posselect.com, /api/signup, admin-front-signup",
            "POST, admin.posselect.com, /api/signup/, admin-front-signup",
            "GET, admin.posselect.com, /api/signup, admin-front-api",
            "GET, admin.posselect.com, /signup, admin-front",
            "POST, admin.posselect.com, /signup, admin-front-block-write",
            "POST, admin.posselect.com, /api/login, admin-front-login",
            "POST, admin.posselect.com, /api/admin/products, admin-front-api",
    })
    void 가입_신청_POST_만_한도_라우트가_먼저_잡는다(String method, String host, String path, String expected) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(HttpMethod.valueOf(method), URI.create("https://" + host + path))
                        .header(HttpHeaders.HOST, host));
        assertThat(routeLocator.getRoutes()
                .filterWhen(route -> Mono.from(route.getPredicate().apply(exchange)))
                .map(Route::getId)
                .blockFirst()).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0}: 연속 {2}회")
    @CsvSource({
            "partner-front-signup-otp, partner-front-api, 5, 20",
            "admin-front-signup-otp, admin-front-api, 5, 20",
            "partner-front-signup, partner-front-api, 10, 10",
            "admin-front-signup, admin-front-api, 10, 10",
    })
    void 한도는_클라이언트_주소_기준이고_실제_Redis_에서_정한_횟수만_허용한다(
            String routeId, String apiRouteId, int burst, String requestedTokens) {
        RouteDefinition route = definition(routeId);
        Map<String, String> args = route.getFilters().stream()
                .filter(f -> "RequestRateLimiter".equals(f.getName())).findFirst().orElseThrow().getArgs();
        assertThat(args)
                .containsEntry("key-resolver", "#{@ipKeyResolver}")
                .containsEntry("redis-rate-limiter.replenishRate", "1")
                .containsEntry("redis-rate-limiter.requestedTokens", requestedTokens);
        assertThat(route.getUri()).isEqualTo(definition(apiRouteId).getUri());

        String client = "client-" + UUID.randomUUID();
        for (int i = 1; i <= burst; i++) {
            assertThat(allowed(routeId, client)).as("%d번째 요청", i).isTrue();
        }
        assertThat(allowed(routeId, client)).as("한도를 넘긴 요청").isFalse();
        assertThat(allowed(routeId, "client-" + UUID.randomUUID())).as("다른 클라이언트").isTrue();
    }

    @Test
    void 발송_한도를_다_써도_확인과_제출은_막히지_않는다() {
        String client = "client-" + UUID.randomUUID();
        while (allowed("partner-front-signup-otp", client)) {
            // 발송 한도를 소진한다
        }
        assertThat(allowed("partner-front-signup", client)).isTrue();
    }

    private boolean allowed(String routeId, String client) {
        return rateLimiter.isAllowed(routeId, client).block().isAllowed();
    }

    private RouteDefinition definition(String id) {
        return routeDefinitionLocator.getRouteDefinitions().filter(d -> id.equals(d.getId())).blockFirst();
    }
}
