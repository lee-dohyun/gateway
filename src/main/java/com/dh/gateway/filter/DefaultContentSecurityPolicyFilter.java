package com.dh.gateway.filter;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;

/**
 * 백엔드가 자체 CSP 를 보내지 않는 응답에만 기본 {@code Content-Security-Policy}(강제)를 붙인다(gateway#355).
 *
 * <p>왜 Traefik 미들웨어가 아니라 여기인가: Traefik {@code customResponseHeaders} 는 같은 이름 헤더를
 * <b>덮어쓴다</b>. 2026-12-18 미들웨어로 강제 전환했을 때 keycloak·minio·imgproxy 가 보내던 더 엄격한
 * 자체 CSP(예: imgproxy {@code default-src 'none' ... sandbox})가 느슨한 기본 정책으로 바뀌었다(즉시 원복).
 * 조건부("없을 때만") 추가는 응답을 보는 게이트웨이에서만 할 수 있다. 모든 도메인이 이 게이트웨이를 거친다.
 *
 * <p>{@code beforeCommit} 에서 판정하므로 업스트림 헤더가 복사된 뒤이고, 게이트웨이가 직접 만든 응답
 * (로그인 리다이렉트·쓰기 차단 403·오류 페이지)에도 붙는다. 정책은 {@code gateway.security.content-security-policy},
 * 비우면 필터가 아무것도 하지 않는다(긴급 해제용 — 이미지 재배포 없이 env {@code SHOP_CONTENT_SECURITY_POLICY=} 로).
 */
@Component
public class DefaultContentSecurityPolicyFilter implements GlobalFilter, Ordered {

    static final String CSP_HEADER = "Content-Security-Policy";

    private final String policy;

    public DefaultContentSecurityPolicyFilter(
            @Value("${gateway.security.content-security-policy:}") String policy) {
        this.policy = StringUtils.hasText(policy) ? policy.trim() : null;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        if (policy != null) {
            ServerHttpResponse response = exchange.getResponse();
            response.beforeCommit(() -> {
                HttpHeaders headers = response.getHeaders();
                if (!headers.containsHeader(CSP_HEADER)) {
                    headers.set(CSP_HEADER, policy);
                }
                return Mono.empty();
            });
        }
        return chain.filter(exchange);
    }

    @Override
    public int getOrder() {
        // 인증 필터(HIGHEST_PRECEDENCE + 10)가 체인을 끊고 리다이렉트하는 응답에도 걸리도록 그보다 앞에 둔다.
        return Ordered.HIGHEST_PRECEDENCE + 4;
    }
}
