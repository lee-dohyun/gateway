package com.dh.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.web.reactive.server.WebTestClient;

import reactor.core.publisher.Mono;

/**
 * 공개 도메인에서 백엔드 API 스펙과 Swagger UI 가 열리지 않는 것을 고정한다(gateway#442).
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"management.server.port=0", "spring.data.redis.host=localhost", "spring.data.redis.port=1"})
@AutoConfigureWebTestClient
class ApiDocsBlockRouteTest {

    @Autowired
    private RouteLocator routeLocator;

    @Autowired
    private WebTestClient client;

    @LocalServerPort
    private int port;

    private String firstMatchingRouteId(String host, String path) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(HttpMethod.GET, URI.create("https://" + host + path))
                        .header(HttpHeaders.HOST, host));
        return routeLocator.getRoutes()
                .filterWhen(route -> Mono.from(route.getPredicate().apply(exchange)))
                .map(Route::getId)
                .blockFirst();
    }

    @ParameterizedTest(name = "{0}{1} -> 404")
    @CsvSource({
            "customer.posselect.com,/v3/api-docs",
            "customer.posselect.com,/v3/api-docs/swagger-config",
            "customer.posselect.com,/v3/api-docs.yaml",
            "customer.posselect.com,/swagger-ui.html",
            "customer.posselect.com,/swagger-ui/index.html",
            "product.posselect.com,/v3/api-docs",
            "product.posselect.com,/swagger-ui/index.html",
            "www.posselect.com,/v3/api-docs",
            "home.posselect.com,/v3/api-docs",
            "home.posselect.com,/swagger-ui/index.html",
            "admin.posselect.com,/v3/api-docs",
            "partner.posselect.com,/swagger-ui/index.html",
            "posselect.com,/v3/api-docs",
            // 인코딩으로 돌아가는 경로도 같은 라우트가 잡는다.
            "product.posselect.com,/v3/api%2Ddocs"})
    void 스펙과_Swagger_UI_는_쿠키가_없어도_404다(String host, String path) {
        assertThat(firstMatchingRouteId(host, path)).isEqualTo("api-docs-block");

        client.get().uri(URI.create("http://localhost:" + port + path)).header(HttpHeaders.HOST, host).exchange()
                .expectStatus().isNotFound()
                .expectHeader().doesNotExist(HttpHeaders.LOCATION);
    }

    /** 앞에 둔 차단 라우트가 이름이 비슷한 일반 경로까지 잡지 않는다. */
    @ParameterizedTest(name = "{0}{1} -> {2}")
    @CsvSource({
            "product.posselect.com,/api/products/1,product-api",
            "customer.posselect.com,/api/auth/me,auth-api",
            "product.posselect.com,/v3/other,product-front"})
    void 다른_경로는_원래_라우트로_간다(String host, String path, String routeId) {
        assertThat(firstMatchingRouteId(host, path)).isEqualTo(routeId);
    }
}
