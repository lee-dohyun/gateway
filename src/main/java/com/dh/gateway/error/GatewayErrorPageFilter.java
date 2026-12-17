package com.dh.gateway.error;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

import org.reactivestreams.Publisher;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;

/**
 * 게이트웨이 필터가 본문 없이 종료하는 에러 응답(예: {@code *-block-write} 의 {@code SetStatus=403},
 * {@code RequestRateLimiter} 의 {@code 429})에 브라우저 HTML 요청 한정으로 PosSelect 브랜드 에러 페이지를
 * 렌더링한다(gateway#400).
 *
 * <p>실제 업스트림(Next.js {@code not-found.tsx} 등)으로 프록시된 응답은
 * {@link ServerWebExchangeUtils#isAlreadyRouted(ServerWebExchange)} 가 {@code true} 이므로 절대 덮어쓰지 않는다.
 * {@code PrivateHostRobotsFilter}(+5), {@code JwtAuthenticationFilter}(+10) 뒤인 {@code +20} 에서 실행해
 * 비공개 호스트의 {@code X-Robots-Tag} 훅과 로그인 리다이렉트(302)를 그대로 보존한다.
 */
@Component
public class GatewayErrorPageFilter implements GlobalFilter, Ordered {

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (!GatewayErrorHtmlRenderer.wantsHtml(exchange)) {
            return chain.filter(exchange);
        }

        AtomicBoolean bodyWritten = new AtomicBoolean(false);
        ServerHttpResponse originalResponse = exchange.getResponse();

        ServerHttpResponseDecorator decoratedResponse = new ServerHttpResponseDecorator(originalResponse) {
            @Override
            public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
                bodyWritten.set(true);
                return super.writeWith(body);
            }

            @Override
            public Mono<Void> writeAndFlushWith(Publisher<? extends Publisher<? extends DataBuffer>> body) {
                bodyWritten.set(true);
                return super.writeAndFlushWith(body);
            }

            @Override
            public Mono<Void> setComplete() {
                if (shouldRenderErrorPage(exchange, getDelegate(), bodyWritten.get())) {
                    bodyWritten.set(true);
                    return writeErrorHtml(exchange, getDelegate());
                }
                return super.setComplete();
            }
        };

        ServerWebExchange decoratedExchange = exchange.mutate().response(decoratedResponse).build();
        return chain.filter(decoratedExchange)
                .then(Mono.defer(() -> {
                    if (!originalResponse.isCommitted()
                            && shouldRenderErrorPage(decoratedExchange, originalResponse, bodyWritten.get())) {
                        bodyWritten.set(true);
                        return writeErrorHtml(decoratedExchange, originalResponse);
                    }
                    return Mono.empty();
                }));
    }

    private boolean shouldRenderErrorPage(
            ServerWebExchange exchange,
            ServerHttpResponse response,
            boolean bodyWritten) {
        if (bodyWritten || ServerWebExchangeUtils.isAlreadyRouted(exchange)) {
            return false;
        }
        HttpStatusCode status = response.getStatusCode();
        if (status == null || !GatewayErrorHtmlRenderer.isRenderableErrorStatus(status.value())) {
            return false;
        }
        return response.getHeaders().getContentType() == null;
    }

    private Mono<Void> writeErrorHtml(ServerWebExchange exchange, ServerHttpResponse response) {
        HttpStatusCode status = response.getStatusCode();
        int statusCode = status != null ? status.value() : 500;
        byte[] body = GatewayErrorHtmlRenderer.render(statusCode).getBytes(StandardCharsets.UTF_8);

        response.getHeaders().setContentType(GatewayErrorHtmlRenderer.TEXT_HTML_UTF8);
        response.getHeaders().setContentLength(body.length);
        response.getHeaders().set(HttpHeaders.CACHE_CONTROL, "no-store");

        if (HttpMethod.HEAD.equals(exchange.getRequest().getMethod())) {
            return response.setComplete();
        }
        DataBuffer buffer = response.bufferFactory().wrap(body);
        return response.writeWith(Mono.just(buffer));
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 20;
    }
}
