package com.dh.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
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
 * 고객 인증 브루트포스 방지 라우트 순서·한도 및 레거시 {@code shop-*-redirect} 301 경로 보존 구성을 검증한다
 * (gateway#460).
 *
 * <p>일반 {@code auth-api}/{@code auth-api-home} 의 {@code /api/auth/**} 보다 앞에 있어야 로그인·재설정·아이디 찾기·
 * 회원가입·휴대폰 OTP 요청이 좁은 IP 한도를 탄다. 또한 {@code auth-api-email-otp} 와
 * {@code auth-api-business-inquiries-home} 을 가리지 않는지 함께 확인한다.
 *
 * @author lee-dohyun
 * @since 2026-12-25
 * @see <a href="https://github.com/lee-dohyun/gateway/issues/460">gateway#460</a>
 */
@SpringBootTest
class CustomerAuthRateLimitRouteTest {

    private static final List<String> TIGHT_AUTH_ROUTES = List.of(
            "auth-api-login",
            "auth-api-forgot-password",
            "auth-api-find-id",
            "auth-api-signup",
            "auth-api-phone-otp");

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

    static Stream<Arguments> protectedPostPaths() {
        return Stream.of("customer.posselect.com", "home.posselect.com", "www.posselect.com")
                .flatMap(host -> Stream.of(
                        Arguments.of(host, "/api/auth/login", "auth-api-login"),
                        Arguments.of(host, "/api/auth/forgot-password", "auth-api-forgot-password"),
                        Arguments.of(host, "/api/auth/find-id", "auth-api-find-id"),
                        Arguments.of(host, "/api/auth/signup", "auth-api-signup"),
                        Arguments.of(host, "/api/auth/phone/send-otp", "auth-api-phone-otp"),
                        // 기존 이메일 OTP 라우트도 가리지 않아야 한다
                        Arguments.of(host, "/api/auth/email/send-otp", "auth-api-email-otp")));
    }

    @ParameterizedTest(name = "POST {0}{1} -> {2}")
    @MethodSource("protectedPostPaths")
    void 고객_인증_POST는_좁은_한도_라우트가_먼저_잡는다(String host, String path, String expectedRoute) {
        assertThat(firstMatchingRouteId(HttpMethod.POST, host, path))
                .as("POST %s%s", host, path)
                .isEqualTo(expectedRoute);
    }

    @ParameterizedTest(name = "{0} {1}{2} -> {3}")
    @CsvSource({
            "GET,  customer.posselect.com, /api/auth/login,          auth-api",
            "GET,  www.posselect.com,      /api/auth/login,          auth-api-home",
            "POST, customer.posselect.com, /api/auth/refresh,        auth-api",
            "POST, www.posselect.com,      /api/auth/logout,         auth-api-home",
            "POST, customer.posselect.com, /api/auth/phone/verify-otp, auth-api",
            "POST, www.posselect.com,      /api/business-inquiries,  auth-api-business-inquiries-home",
            "POST, home.posselect.com,     /api/business-inquiries,  auth-api-business-inquiries-home",
    })
    void 대상_외_메서드와_경로는_기존_라우트가_그대로_잡는다(String method, String host, String path, String expectedRoute) {
        assertThat(firstMatchingRouteId(HttpMethod.valueOf(method), host, path))
                .isEqualTo(expectedRoute);
    }

    @Test
    void 모든_고객_인증_한도_라우트는_auth_api와_auth_api_home보다_앞에_있다() {
        List<String> ids = routeLocator.getRoutes().map(Route::getId).collectList().block();
        assertThat(ids).containsAll(TIGHT_AUTH_ROUTES);
        assertThat(ids).contains("auth-api", "auth-api-home", "auth-api-email-otp");

        int authApiIdx = ids.indexOf("auth-api");
        int authApiHomeIdx = ids.indexOf("auth-api-home");
        for (String routeId : TIGHT_AUTH_ROUTES) {
            int idx = ids.indexOf(routeId);
            assertThat(idx).as("%s 는 auth-api 보다 앞이어야 한다", routeId).isLessThan(authApiIdx);
            assertThat(idx).as("%s 는 auth-api-home 보다 앞이어야 한다", routeId).isLessThan(authApiHomeIdx);
        }
    }

    @ParameterizedTest(name = "{0} burst={1} reqTokens={2}")
    @CsvSource({
            "auth-api-login,           100, 10",
            "auth-api-forgot-password, 100, 20",
            "auth-api-find-id,         100, 20",
            "auth-api-signup,          100, 20",
            "auth-api-phone-otp,       100, 20",
    })
    void 한도_설정과_백엔드_대상_서킷브레이커가_고정되어_있다(
            String routeId, String expectedBurst, String expectedRequestedTokens) {
        RouteDefinition def = definition(routeId);
        assertThat(def).isNotNull();
        assertThat(def.getUri()).hasToString("http://auth-api.customer.svc.cluster.local:8080");

        List<FilterDefinition> filters = def.getFilters();
        assertThat(filters).extracting(FilterDefinition::getName)
                .containsExactly("RequestRateLimiter", "CircuitBreaker");

        Map<String, String> rlArgs = filters.get(0).getArgs();
        assertThat(rlArgs)
                .containsEntry("redis-rate-limiter.replenishRate", "1")
                .containsEntry("redis-rate-limiter.requestedTokens", expectedRequestedTokens)
                .containsEntry("redis-rate-limiter.burstCapacity", expectedBurst)
                .containsEntry("key-resolver", "#{@ipKeyResolver}");

        Map<String, String> cbArgs = filters.get(1).getArgs();
        assertThat(cbArgs)
                .containsEntry("name", "authCircuitBreaker")
                .containsEntry("fallbackUri", "forward:/fallback");
    }

    @ParameterizedTest(name = "{0} -> CanonicalHostRedirect 301 {1}")
    @CsvSource({
            "shop-root-redirect,     www.posselect.com",
            "shop-customer-redirect, customer.posselect.com",
            "shop-home-redirect,     www.posselect.com",
            "shop-product-redirect,  product.posselect.com",
            "shop-admin-redirect,    admin.posselect.com",
            "shop-keycloak-redirect, keycloak.posselect.com",
    })
    void 레거시_쇼핑몰_리다이렉트는_경로와_쿼리를_보존하는_CanonicalHostRedirect_301을_사용한다(
            String routeId, String expectedHost) {
        RouteDefinition def = definition(routeId);
        assertThat(def).isNotNull();
        assertThat(def.getUri()).hasToString("no://op");

        FilterDefinition filter = def.getFilters().stream()
                .filter(f -> "CanonicalHostRedirect".equals(f.getName()))
                .findFirst()
                .orElseThrow(() -> new AssertionError(routeId + " 에 CanonicalHostRedirect 필터가 없다"));
        assertThat(filter.getArgs().values()).containsExactly("301", expectedHost);
    }
}
