package com.dh.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;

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

import reactor.core.publisher.Mono;

/** 공지사항·FAQ 공개 조회 라우트(gateway#417). 조회만 열리고 화면 주소와 쓰기 차단은 그대로여야 한다. */
@SpringBootTest
class NoticeFaqRouteTest {

    private static final String ROUTE_ID = "auth-api-notices-faqs-home";

    @Autowired
    private RouteLocator routeLocator;
    @Autowired
    private RouteDefinitionLocator routeDefinitionLocator;

    @ParameterizedTest(name = "{0} {1}{2} -> {3}")
    @CsvSource({
            "GET,    www.posselect.com,  /api/notices,       auth-api-notices-faqs-home",
            "GET,    home.posselect.com, /api/notices/9,     auth-api-notices-faqs-home",
            "GET,    www.posselect.com,  /api/faqs,          auth-api-notices-faqs-home",
            // 화면은 계속 store-front 가 낸다
            "GET,    www.posselect.com,  /notices/9,         store-front",
            "GET,    www.posselect.com,  /faq,               store-front",
            // 쓰기와 관리 API 는 열리지 않는다
            "POST,   www.posselect.com,  /api/notices,       store-front-block-write",
            "DELETE, www.posselect.com,  /api/notices/9,     store-front-block-write",
            "GET,    www.posselect.com,  /api/admin/notices, store-front",
    })
    void 공개_조회만_auth_api_로_간다(String method, String host, String path, String expectedRoute) {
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
        assertThat(definition.getFilters()).extracting(FilterDefinition::getName)
                .containsExactly("RequestRateLimiter", "CircuitBreaker");
        assertThat(definition.getFilters().get(0).getArgs()).containsEntry("key-resolver", "#{@ipKeyResolver}");
    }
}
