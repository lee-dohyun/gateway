package com.dh.gateway.controller;

import java.util.HashMap;
import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

import com.dh.gateway.error.GatewayErrorHtmlRenderer;

import reactor.core.publisher.Mono;

/**
 * 서킷브레이커 폴백 엔드포인트({@code forward:/fallback}).
 *
 * <p>브라우저 HTML 요청에는 PosSelect 브랜드 503 에러 페이지를, API/JSON 요청에는 기존 503 JSON
 * 응답 계약을 그대로 반환한다(gateway#400).
 */
@RestController
public class CircuitBreakerFallbackController {

    @RequestMapping("/fallback")
    public Mono<ResponseEntity<Object>> fallback(ServerWebExchange exchange) {
        if (GatewayErrorHtmlRenderer.wantsHtml(exchange)) {
            return Mono.just(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .contentType(GatewayErrorHtmlRenderer.TEXT_HTML_UTF8)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .body(GatewayErrorHtmlRenderer.render(HttpStatus.SERVICE_UNAVAILABLE.value())));
        }

        Map<String, Object> response = new HashMap<>();
        response.put("status", HttpStatus.SERVICE_UNAVAILABLE.value());
        response.put("error", HttpStatus.SERVICE_UNAVAILABLE.getReasonPhrase());
        response.put("message", "일시적인 장애가 발생했습니다. (Service Unavailable)");

        return Mono.just(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(response));
    }
}
