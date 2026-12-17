package com.dh.gateway.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import reactor.core.publisher.Mono;

class GatewayErrorPageFilterTest {

    private final GatewayErrorPageFilter filter = new GatewayErrorPageFilter();

    @Test
    void rendersBrandedHtmlWhenRateLimiterCompletes429ForBrowserRequest() {
        MockServerHttpRequest request = MockServerHttpRequest.get("https://www.posselect.com/events")
                .header(HttpHeaders.ACCEPT, "text/html,application/xhtml+xml")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        GatewayFilterChain rateLimiterChain = ex -> {
            ex.getResponse().setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
            return ex.getResponse().setComplete();
        };

        filter.filter(exchange, rateLimiterChain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(exchange.getResponse().getHeaders().getContentType())
                .isEqualTo(GatewayErrorHtmlRenderer.TEXT_HTML_UTF8);
        String body = exchange.getResponse().getBodyAsString().block();
        assertThat(body).contains("429").contains("PosSelect").contains("요청이 너무 많습니다");
    }

    @Test
    void rendersBrandedHtmlWhenSetStatus403CompletesWithoutBodyForBrowserRequest() {
        MockServerHttpRequest request = MockServerHttpRequest.post("https://www.posselect.com/some/page")
                .header(HttpHeaders.ACCEPT, "text/html")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        GatewayFilterChain setStatusChain = ex -> {
            ex.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
            return Mono.empty();
        };

        filter.filter(exchange, setStatusChain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange.getResponse().getHeaders().getContentType())
                .isEqualTo(GatewayErrorHtmlRenderer.TEXT_HTML_UTF8);
        String body = exchange.getResponse().getBodyAsString().block();
        assertThat(body).contains("403").contains("PosSelect").contains("접근 권한이 없습니다");
    }

    @Test
    void doesNotOverwriteUpstreamHtml404Response() {
        MockServerHttpRequest request = MockServerHttpRequest.get("https://www.posselect.com/does-not-exist")
                .header(HttpHeaders.ACCEPT, "text/html")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        String upstreamHtml = "<!DOCTYPE html><html><body>Next.js custom not-found</body></html>";

        GatewayFilterChain upstreamChain = ex -> {
            ServerWebExchangeUtils.setAlreadyRouted(ex);
            ex.getResponse().setStatusCode(HttpStatus.NOT_FOUND);
            ex.getResponse().getHeaders().setContentType(MediaType.TEXT_HTML);
            DataBuffer buf = ex.getResponse().bufferFactory().wrap(upstreamHtml.getBytes(StandardCharsets.UTF_8));
            return ex.getResponse().writeWith(Mono.just(buf));
        };

        filter.filter(exchange, upstreamChain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange.getResponse().getBodyAsString().block()).isEqualTo(upstreamHtml);
    }

    @Test
    void leavesNonHtmlRequestsUntouched() {
        MockServerHttpRequest request = MockServerHttpRequest.post("https://www.posselect.com/some/page")
                .header(HttpHeaders.ACCEPT, "application/json")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        GatewayFilterChain setStatusChain = ex -> {
            ex.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
            return Mono.empty();
        };

        filter.filter(exchange, setStatusChain).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange.getResponse().getHeaders().getContentType()).isNull();
        assertThat(exchange.getResponse().isCommitted()).isFalse();
    }
}
