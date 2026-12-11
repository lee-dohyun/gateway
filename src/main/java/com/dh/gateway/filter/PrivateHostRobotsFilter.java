package com.dh.gateway.filter;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import com.dh.gateway.security.GatewaySecurityProperties;

import reactor.core.publisher.Mono;

/**
 * 비공개·관리 호스트의 검색엔진 색인을 게이트웨이 한 곳에서 차단한다(gateway#370).
 *
 * <p>{@link GatewaySecurityProperties#getNoindexHosts()} 에 등록된 호스트에 한해:
 * <ol>
 *   <li>모든 응답(302 로그인 리다이렉트·403 쓰기 차단·프록시 응답 포함)에 {@code X-Robots-Tag: noindex, nofollow} 를 붙인다.</li>
 *   <li>{@code GET/HEAD /robots.txt} 는 인증이나 백엔드 프록시 없이 {@code Disallow: /} 를 200 {@code text/plain} 으로 직접 응답한다.</li>
 * </ol>
 *
 * <p>{@code JwtAuthenticationFilter}({@code HIGHEST_PRECEDENCE + 10})보다 앞에 두어(order {@code +5}),
 * 보호 호스트의 미인증 302 리다이렉트 응답에도 {@code X-Robots-Tag} 가 빠지지 않게 한다.
 * {@code noindex-hosts} 에 없는 공개 호스트({@code www/home/product} 등)는 전혀 건드리지 않는다.
 */
@Component
public class PrivateHostRobotsFilter implements GlobalFilter, Ordered {

    static final String X_ROBOTS_TAG_HEADER = "X-Robots-Tag";
    static final String X_ROBOTS_TAG_VALUE = "noindex, nofollow";
    private static final String ROBOTS_PATH = "/robots.txt";
    private static final byte[] ROBOTS_BODY = "User-agent: *\nDisallow: /\n".getBytes(StandardCharsets.UTF_8);
    private static final MediaType TEXT_PLAIN_UTF8 = new MediaType("text", "plain", StandardCharsets.UTF_8);

    private final GatewaySecurityProperties properties;

    public PrivateHostRobotsFilter(GatewaySecurityProperties properties) {
        this.properties = properties;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        if (!isNoindexHost(request.getURI().getHost())) {
            return chain.filter(exchange);
        }

        ServerHttpResponse response = exchange.getResponse();
        response.beforeCommit(() -> {
            response.getHeaders().set(X_ROBOTS_TAG_HEADER, X_ROBOTS_TAG_VALUE);
            return Mono.empty();
        });

        HttpMethod method = request.getMethod();
        if (ROBOTS_PATH.equals(request.getURI().getPath())
                && (HttpMethod.GET.equals(method) || HttpMethod.HEAD.equals(method))) {
            response.setStatusCode(HttpStatus.OK);
            response.getHeaders().setContentType(TEXT_PLAIN_UTF8);
            response.getHeaders().setContentLength(ROBOTS_BODY.length);
            if (HttpMethod.HEAD.equals(method)) {
                return response.setComplete();
            }
            DataBuffer buffer = response.bufferFactory().wrap(ROBOTS_BODY);
            return response.writeWith(Mono.just(buffer));
        }

        return chain.filter(exchange);
    }

    private boolean isNoindexHost(String host) {
        if (host == null) {
            return false;
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        return properties.getNoindexHosts().stream()
                .anyMatch(configured -> configured.equalsIgnoreCase(normalized));
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 5;
    }
}
