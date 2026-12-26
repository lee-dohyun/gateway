package com.dh.gateway.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ConnectException;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ResponseStatusException;

import reactor.netty.channel.AbortedException;

class GatewayErrorWebExceptionHandlerTest {

    private final GatewayErrorWebExceptionHandler handler = new GatewayErrorWebExceptionHandler();

    @Test
    void returnsBrandedHtmlForBrowser404WithoutLeakingExceptionDetails() {
        MockServerHttpRequest request = MockServerHttpRequest.get("https://unknown.posselect.com/missing")
                .header(HttpHeaders.ACCEPT, "text/html,application/xhtml+xml")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        handler.handle(exchange, new ResponseStatusException(HttpStatus.NOT_FOUND, "No static resource missing"))
                .block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(exchange.getResponse().getHeaders().getContentType())
                .isEqualTo(GatewayErrorHtmlRenderer.TEXT_HTML_UTF8);
        String body = exchange.getResponse().getBodyAsString().block();
        assertThat(body)
                .contains("404")
                .contains("PosSelect")
                .contains("페이지를 찾을 수 없습니다")
                .doesNotContain("No static resource")
                .doesNotContain("ResponseStatusException");
    }

    @Test
    void returns502BrandedHtmlOnDownstreamConnectExceptionWithoutLeakingInternalHostname() {
        MockServerHttpRequest request = MockServerHttpRequest.get("https://www.posselect.com/")
                .header(HttpHeaders.ACCEPT, "text/html")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        ConnectException ex = new ConnectException(
                "Connection refused: store-front.customer.svc.cluster.local/10.43.0.10:3000");

        handler.handle(exchange, ex).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(exchange.getResponse().getHeaders().getContentType())
                .isEqualTo(GatewayErrorHtmlRenderer.TEXT_HTML_UTF8);
        String body = exchange.getResponse().getBodyAsString().block();
        assertThat(body)
                .contains("502")
                .contains("PosSelect")
                .doesNotContain("store-front.customer.svc.cluster.local")
                .doesNotContain("10.43.0.10")
                .doesNotContain("ConnectException");
    }

    /** 요청을 보내기 전에 백엔드 연결이 닫힌 경우. 게이트웨이 내부 오류(500)가 아니라 백엔드 연결 실패다(gateway#459). */
    @Test
    void returns502WhenUpstreamConnectionClosedBeforeSend() {
        MockServerHttpRequest request = MockServerHttpRequest.get("https://www.posselect.com/")
                .header(HttpHeaders.ACCEPT, "text/html")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        handler.handle(exchange, AbortedException.beforeSend()).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
    }

    @Test
    void returns504OnTimeoutException() {
        MockServerHttpRequest request = MockServerHttpRequest.get("https://www.posselect.com/slow")
                .header(HttpHeaders.ACCEPT, "text/html")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        handler.handle(exchange, new TimeoutException("Read timed out from product-api.customer.svc.cluster.local"))
                .block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
        String body = exchange.getResponse().getBodyAsString().block();
        assertThat(body)
                .contains("504")
                .doesNotContain("product-api.customer.svc.cluster.local");
    }

    @Test
    void returnsSanitizedJsonForApiAndJsonRequests() {
        MockServerHttpRequest request = MockServerHttpRequest.get("https://www.posselect.com/api/products")
                .header(HttpHeaders.ACCEPT, "text/html,application/json")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        ConnectException ex = new ConnectException(
                "Connection refused: product-api.customer.svc.cluster.local/10.43.0.12:8080");

        handler.handle(exchange, ex).block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(exchange.getResponse().getHeaders().getContentType())
                .isEqualTo(GatewayErrorHtmlRenderer.APPLICATION_JSON_UTF8);
        String body = exchange.getResponse().getBodyAsString().block();
        assertThat(body)
                .contains("\"status\":502")
                .contains("\"error\":\"Bad Gateway\"")
                .doesNotContain("product-api.customer.svc.cluster.local")
                .doesNotContain("ConnectException");
    }
}
