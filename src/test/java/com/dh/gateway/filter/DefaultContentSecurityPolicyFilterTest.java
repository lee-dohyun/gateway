package com.dh.gateway.filter;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import reactor.core.publisher.Mono;

/**
 * 기본 CSP 필터(gateway#355) 단위 테스트.
 *
 * <p>백엔드가 자체 CSP 를 보내지 않는 응답에만 기본 정책을 강제로 붙인다. 자체 CSP 를 보내는 백엔드
 * (keycloak·minio·imgproxy)는 그 값을 그대로 둬야 한다 — 2026-12-18 Traefik 미들웨어로 강제 전환했을 때
 * 같은 이름 헤더를 덮어써 imgproxy 의 {@code default-src 'none' ... sandbox} 가 느슨한 기본 정책으로
 * 바뀐 회귀가 실제로 있었다.
 */
class DefaultContentSecurityPolicyFilterTest {

    private static final String POLICY = "default-src https:; object-src 'none'; report-uri /api/csp-report";
    private static final String CSP = "Content-Security-Policy";

    private final DefaultContentSecurityPolicyFilter filter = new DefaultContentSecurityPolicyFilter(POLICY);

    @Test
    void 백엔드가_CSP를_안_보내면_기본_정책을_강제로_붙인다() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("https://www.posselect.com/"));

        filter.filter(exchange, e -> {
            e.getResponse().setStatusCode(HttpStatus.OK);
            return e.getResponse().setComplete();
        }).block();

        assertThat(exchange.getResponse().getHeaders().get(CSP)).containsExactly(POLICY);
    }

    @Test
    void 백엔드가_자체_CSP를_보내면_덮어쓰지도_추가하지도_않는다() {
        String own = "default-src 'none'; style-src 'unsafe-inline'; img-src data:; sandbox";
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("https://image.posselect.com/x.png"));

        filter.filter(exchange, e -> {
            e.getResponse().getHeaders().set(CSP, own);
            return e.getResponse().setComplete();
        }).block();

        assertThat(exchange.getResponse().getHeaders().get(CSP)).containsExactly(own);
    }

    @Test
    void 게이트웨이가_직접_만든_응답에도_붙는다() {
        // 401·403·리다이렉트·오류 페이지처럼 체인이 백엔드까지 가지 않는 응답
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("https://www.posselect.com/"));

        filter.filter(exchange, e -> {
            e.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
            return e.getResponse().setComplete();
        }).block();

        assertThat(exchange.getResponse().getHeaders().getFirst(CSP)).isEqualTo(POLICY);
    }

    @Test
    void 정책이_비어_있으면_아무것도_하지_않는다() {
        DefaultContentSecurityPolicyFilter disabled = new DefaultContentSecurityPolicyFilter("  ");
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("https://www.posselect.com/"));

        disabled.filter(exchange, e -> e.getResponse().setComplete()).block();

        assertThat(exchange.getResponse().getHeaders().containsHeader(CSP)).isFalse();
    }

    @Test
    void 체인이_실패해도_예외를_삼키지_않는다() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("https://www.posselect.com/"));

        Mono<Void> result = filter.filter(exchange, e -> Mono.error(new IllegalStateException("boom")));

        org.assertj.core.api.Assertions.assertThatThrownBy(result::block).hasMessageContaining("boom");
    }
}
