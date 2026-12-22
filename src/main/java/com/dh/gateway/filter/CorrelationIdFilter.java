package com.dh.gateway.filter;

import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Mono;

/**
 * 모든 게이트웨이 진입 요청에 상관 ID({@code X-Request-Id})를 발급·전파하고,
 * 응답 헤더로 반사하며 구조화 JSON 요청 로그를 남긴다(posselect-shell#20).
 *
 * <p>유효한 클라이언트 {@code X-Request-Id}({@code [A-Za-z0-9._-]{1,64}})가 있으면 그대로
 * 유지하고, 없거나 형식에 어긋나면(로그 인젝션·비정상 길이 방지) 새 UUID를 발급한다.
 * {@link com.dh.gateway.security.JwtAuthenticationFilter}보다 먼저 실행되므로 인증 실패
 * 리다이렉트(302)나 쓰기 차단(403)처럼 백엔드에 닿지 않는 응답에도 동일한 {@code X-Request-Id}가 붙는다.
 *
 * <p>WebFlux 환경에서 OTel javaagent가 관리하는 {@code trace_id}/{@code span_id} MDC 키를
 * 지우지 않도록 {@code MDC.clear()} 대신 자신이 기록한 {@code requestId}/{@code userId}만
 * {@code finally}에서 제거한다.
 */
@Component
public class CorrelationIdFilter implements GlobalFilter, Ordered {

    public static final String REQUEST_ID_HEADER = "X-Request-Id";
    public static final String ATTR_REQUEST_ID = "gateway.requestId";
    public static final String ATTR_USER_ID = "gateway.userId";

    private static final Logger logger = LoggerFactory.getLogger(CorrelationIdFilter.class);
    private static final Pattern SAFE_REQUEST_ID = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        long startNanos = System.nanoTime();
        String requestId = resolveRequestId(exchange.getRequest().getHeaders().getFirst(REQUEST_ID_HEADER));
        exchange.getAttributes().put(ATTR_REQUEST_ID, requestId);

        ServerHttpRequest mutatedRequest = exchange.getRequest().mutate()
                .headers(headers -> headers.set(REQUEST_ID_HEADER, requestId))
                .build();
        ServerWebExchange mutatedExchange = exchange.mutate().request(mutatedRequest).build();

        AtomicBoolean logged = new AtomicBoolean(false);
        ServerHttpResponse response = mutatedExchange.getResponse();
        response.beforeCommit(() -> {
            response.getHeaders().set(REQUEST_ID_HEADER, requestId);
            if (logged.compareAndSet(false, true)) {
                HttpStatusCode status = response.getStatusCode();
                int statusCode = status != null ? status.value() : 200;
                logAccess(mutatedExchange, requestId, statusCode, startNanos, null);
            }
            return Mono.empty();
        });

        return chain.filter(mutatedExchange)
                .doOnError(error -> {
                    if (logged.compareAndSet(false, true)) {
                        logAccess(mutatedExchange, requestId, 500, startNanos, error);
                    }
                });
    }

    static String resolveRequestId(String incoming) {
        if (incoming != null) {
            String trimmed = incoming.trim();
            if (SAFE_REQUEST_ID.matcher(trimmed).matches()) {
                return trimmed;
            }
        }
        return UUID.randomUUID().toString();
    }

    private void logAccess(ServerWebExchange exchange, String requestId, int status, long startNanos, Throwable error) {
        ServerHttpRequest request = exchange.getRequest();
        String method = request.getMethod() != null ? request.getMethod().name() : "UNKNOWN";
        String host = request.getURI().getHost() != null ? request.getURI().getHost() : "-";
        String path = request.getURI().getRawPath() != null ? request.getURI().getRawPath() : "/";
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        String userId = exchange.getAttribute(ATTR_USER_ID);

        if (status < 400 && error == null && isQuietStaticPath(path)) {
            if (!logger.isTraceEnabled()) {
                return;
            }
        }

        String prevRequestId = MDC.get("requestId");
        String prevUserId = MDC.get("userId");
        MDC.put("requestId", requestId);
        if (userId != null && !userId.isBlank()) {
            MDC.put("userId", userId);
        }
        try {
            if (error != null) {
                logger.error("HTTP {} {}{} status={} durationMs={} error={}",
                        method, host, path, status, durationMs, error.getClass().getSimpleName());
            } else if (status >= 500) {
                logger.error("HTTP {} {}{} status={} durationMs={}", method, host, path, status, durationMs);
            } else if (status >= 400) {
                logger.warn("HTTP {} {}{} status={} durationMs={}", method, host, path, status, durationMs);
            } else if (isQuietStaticPath(path)) {
                logger.trace("HTTP {} {}{} status={} durationMs={}", method, host, path, status, durationMs);
            } else {
                logger.info("HTTP {} {}{} status={} durationMs={}", method, host, path, status, durationMs);
            }
        } finally {
            restoreMdc("requestId", prevRequestId);
            restoreMdc("userId", prevUserId);
        }
    }

    private static void restoreMdc(String key, String previous) {
        if (previous == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, previous);
        }
    }

    private static boolean isQuietStaticPath(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.startsWith("/_next/static/") || lower.startsWith("/wp-content/") || lower.startsWith("/wp-includes/")) {
            return true;
        }
        return lower.endsWith(".js") || lower.endsWith(".css") || lower.endsWith(".map")
                || lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".gif") || lower.endsWith(".webp") || lower.endsWith(".svg")
                || lower.endsWith(".ico") || lower.endsWith(".woff") || lower.endsWith(".woff2");
    }

    @Override
    public int getOrder() {
        // DefaultContentSecurityPolicyFilter(+4), PrivateHostRobotsFilter(+5),
        // JwtAuthenticationFilter(+10) 보다 먼저 실행해 모든 응답에 X-Request-Id 를 보장한다.
        return Ordered.HIGHEST_PRECEDENCE + 2;
    }
}
