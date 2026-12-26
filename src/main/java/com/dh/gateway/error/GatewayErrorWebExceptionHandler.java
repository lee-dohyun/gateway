package com.dh.gateway.error;

import java.net.ConnectException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.webflux.error.ErrorWebExceptionHandler;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.ErrorResponse;
import org.springframework.web.server.ServerWebExchange;

import io.netty.channel.ConnectTimeoutException;
import io.netty.channel.unix.Errors.NativeIoException;
import reactor.core.publisher.Mono;
import reactor.netty.channel.AbortedException;
import reactor.netty.http.client.PrematureCloseException;

/**
 * Spring Boot 기본 {@code DefaultErrorWebExceptionHandler}(order -1) 보다 먼저 실행되는
 * 게이트웨이 전역 예외 처리기(gateway#400).
 *
 * <p>라우트 미매칭(404), 업스트림 연결 실패(502), 타임아웃(504), 기타 미처리 예외(500) 발생 시
 * 브라우저 HTML 요청에는 PosSelect 브랜드 에러 페이지를, API/JSON 요청에는 스택 트레이스·내부 호스트명이
 * 제거된 정제 JSON({@code status}, {@code error}, {@code message})을 반환한다.
 */
@Component
@Order(-2)
public class GatewayErrorWebExceptionHandler implements ErrorWebExceptionHandler, Ordered {

    private static final Logger logger = LoggerFactory.getLogger(GatewayErrorWebExceptionHandler.class);

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
        ServerHttpResponse response = exchange.getResponse();
        if (response.isCommitted()) {
            return Mono.error(ex);
        }

        HttpStatusCode status = resolveStatus(ex);
        int statusCode = status.value();
        if (status.is5xxServerError()) {
            logger.warn("Gateway unhandled error [{} {}] -> {}: {}",
                    exchange.getRequest().getMethod(),
                    exchange.getRequest().getURI().getPath(),
                    statusCode,
                    ex.getMessage());
        } else {
            logger.debug("Gateway error [{} {}] -> {}: {}",
                    exchange.getRequest().getMethod(),
                    exchange.getRequest().getURI().getPath(),
                    statusCode,
                    ex.getMessage());
        }

        response.setStatusCode(status);
        response.getHeaders().set(HttpHeaders.CACHE_CONTROL, "no-store");

        boolean html = GatewayErrorHtmlRenderer.wantsHtml(exchange);
        byte[] body = (html
                ? GatewayErrorHtmlRenderer.render(statusCode)
                : GatewayErrorHtmlRenderer.renderJson(statusCode))
                .getBytes(StandardCharsets.UTF_8);

        response.getHeaders().setContentType(html
                ? GatewayErrorHtmlRenderer.TEXT_HTML_UTF8
                : GatewayErrorHtmlRenderer.APPLICATION_JSON_UTF8);
        response.getHeaders().setContentLength(body.length);

        if (HttpMethod.HEAD.equals(exchange.getRequest().getMethod())) {
            return response.setComplete();
        }
        DataBuffer buffer = response.bufferFactory().wrap(body);
        return response.writeWith(Mono.just(buffer));
    }

    private HttpStatusCode resolveStatus(Throwable ex) {
        if (ex instanceof ErrorResponse errorResponse) {
            return errorResponse.getStatusCode();
        }
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof ErrorResponse errorResponse) {
                return errorResponse.getStatusCode();
            }
            if (cursor instanceof TimeoutException
                    || cursor instanceof io.netty.handler.timeout.TimeoutException) {
                return HttpStatus.GATEWAY_TIMEOUT;
            }
            if (cursor instanceof ConnectException
                    || cursor instanceof ConnectTimeoutException
                    || cursor instanceof UnknownHostException
                    || cursor instanceof SocketException
                    || cursor instanceof ClosedChannelException
                    || cursor instanceof PrematureCloseException
                    || cursor instanceof AbortedException
                    || cursor instanceof NativeIoException) {
                return HttpStatus.BAD_GATEWAY;
            }
            cursor = cursor.getCause();
        }
        return HttpStatus.INTERNAL_SERVER_ERROR;
    }

    @Override
    public int getOrder() {
        return -2;
    }
}
