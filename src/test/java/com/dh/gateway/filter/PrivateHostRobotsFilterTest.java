package com.dh.gateway.filter;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import com.dh.gateway.security.GatewaySecurityProperties;

import reactor.core.publisher.Mono;

/**
 * 비공개 호스트 색인 차단 필터(gateway#370) 단위 테스트.
 *
 * <p>{@code gateway.security.noindex-hosts} 에 속한 호스트는 모든 응답에
 * {@code X-Robots-Tag: noindex, nofollow} 를 붙이고, {@code GET/HEAD /robots.txt} 는
 * 백엔드/인증으로 넘기지 않고 {@code Disallow: /} 를 200 으로 응답해야 한다.
 * 공개 호스트({@code www/home/product} 등)는 절대 건드리지 않는다.
 */
class PrivateHostRobotsFilterTest {

    private static final String EXPECTED_BODY = "User-agent: *\nDisallow: /\n";
    private static final List<String> NOINDEX_HOSTS = List.of(
            "customer.posselect.com",
            "partner.posselect.com",
            "admin.posselect.com",
            "monitoring.posselect.com",
            "keycloak.posselect.com",
            "minio.posselect.com",
            "minio.leedohyun.com");

    private PrivateHostRobotsFilter filter;

    @BeforeEach
    void setUp() {
        GatewaySecurityProperties properties = new GatewaySecurityProperties();
        properties.setNoindexHosts(NOINDEX_HOSTS);
        filter = new PrivateHostRobotsFilter(properties);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "customer.posselect.com",
            "partner.posselect.com",
            "admin.posselect.com",
            "monitoring.posselect.com",
            "keycloak.posselect.com",
            "minio.posselect.com",
            "minio.leedohyun.com",
            "CUSTOMER.POSSELECT.COM"
    })
    void 비공개_호스트의_GET_robots_txt는_체인_호출_없이_200_Disallow를_응답한다(String host) {
        AtomicBoolean forwarded = new AtomicBoolean(false);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("https://" + host + "/robots.txt"));

        filter.filter(exchange, e -> {
            forwarded.set(true);
            return Mono.empty();
        }).block();

        assertThat(forwarded).isFalse();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange.getResponse().getHeaders().getContentType())
                .isEqualTo(new MediaType("text", "plain", StandardCharsets.UTF_8));
        assertThat(exchange.getResponse().getHeaders().getFirst("X-Robots-Tag"))
                .isEqualTo("noindex, nofollow");
        assertThat(exchange.getResponse().getBodyAsString().block()).isEqualTo(EXPECTED_BODY);
    }

    @Test
    void 비공개_호스트의_HEAD_robots_txt는_본문_없이_200과_Content_Length를_응답한다() {
        AtomicBoolean forwarded = new AtomicBoolean(false);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.head("https://customer.posselect.com/robots.txt"));

        filter.filter(exchange, e -> {
            forwarded.set(true);
            return Mono.empty();
        }).block();

        assertThat(forwarded).isFalse();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange.getResponse().getHeaders().getContentLength())
                .isEqualTo(EXPECTED_BODY.getBytes(StandardCharsets.UTF_8).length);
        assertThat(exchange.getResponse().getHeaders().getFirst("X-Robots-Tag"))
                .isEqualTo("noindex, nofollow");
    }

    @Test
    void 비공개_호스트의_POST_robots_txt는_가로채지_않고_체인으로_넘긴다() {
        AtomicBoolean forwarded = new AtomicBoolean(false);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("https://customer.posselect.com/robots.txt"));

        filter.filter(exchange, e -> {
            forwarded.set(true);
            e.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
            return e.getResponse().setComplete();
        }).block();

        assertThat(forwarded).isTrue();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange.getResponse().getHeaders().getFirst("X-Robots-Tag"))
                .isEqualTo("noindex, nofollow");
    }

    @ParameterizedTest
    @ValueSource(strings = { "customer.posselect.com", "partner.posselect.com", "admin.posselect.com" })
    void 비공개_호스트의_일반_요청은_통과시키되_응답에_X_Robots_Tag를_붙인다(String host) {
        AtomicBoolean forwarded = new AtomicBoolean(false);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("https://" + host + "/login"));

        filter.filter(exchange, e -> {
            forwarded.set(true);
            e.getResponse().setStatusCode(HttpStatus.FOUND);
            return e.getResponse().setComplete();
        }).block();

        assertThat(forwarded).isTrue();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FOUND);
        assertThat(exchange.getResponse().getHeaders().getFirst("X-Robots-Tag"))
                .isEqualTo("noindex, nofollow");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "www.posselect.com",
            "home.posselect.com",
            "product.posselect.com",
            "tool.posselect.com",
            "storybook.posselect.com",
            "ui.posselect.com"
    })
    void 공개_호스트는_robots_txt와_일반_경로_모두_건드리지_않는다(String host) {
        for (String path : List.of("/robots.txt", "/")) {
            AtomicBoolean forwarded = new AtomicBoolean(false);
            MockServerWebExchange exchange = MockServerWebExchange.from(
                    MockServerHttpRequest.get("https://" + host + path));

            filter.filter(exchange, e -> {
                forwarded.set(true);
                e.getResponse().setStatusCode(HttpStatus.OK);
                return e.getResponse().setComplete();
            }).block();

            assertThat(forwarded).isTrue();
            assertThat(exchange.getResponse().getHeaders().getFirst("X-Robots-Tag")).isNull();
        }
    }
}
