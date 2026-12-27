package com.dh.gateway.security;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;

import com.dh.gateway.error.GatewayErrorHtmlRenderer;
import com.dh.gateway.filter.CorrelationIdFilter;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import reactor.core.publisher.Mono;

/**
 * 게이트웨이는 여러 도메인(wordpress, tool, keycloak, minio, redmine, architecture,
 * 쇼핑몰 프론트 등)을 프록시하는 공용 진입점이라 기본적으로 모든 요청을 통과시킨다.
 * {@link GatewaySecurityProperties#getProtectedHosts()}에 명시된 호스트(로그인/정적 리소스
 * 제외한 요청)만 ACCESS_TOKEN 쿠키의 JWT를 Keycloak(customer realm)의 공개키로 검증한다.
 * 검증 성공 시 토큰의 sub/email/name 클레임을 X-User-Id/X-User-Email/X-User-Name 헤더로 주입한다.
 * 검증 실패 시 {@link GatewaySecurityProperties#getLoginUrl()}로 리다이렉트하되, 원래 가려던 경로를
 * redirect_uri 쿼리파라미터로 실어서 로그인 성공 후 그 경로로 바로 돌아갈 수 있게 한다.
 * {@link GatewaySecurityProperties#getOptionalAuthHosts()}는 로그인을 강제하지 않되, 쿠키가
 * 있으면 검증해서 헤더를 주입한다 — 비로그인 사용자도 상품/장바구니는 그대로 쓰되, 로그인된 경우에만
 * 주문에 계정을 연결하기 위함.
 *
 * 호스트/issuer 값은 전부 {@link GatewaySecurityProperties}(application*.yml의
 * gateway.security.*)에서 온다 — 쇼핑몰이 다른 도메인으로 옮기거나 보호 대상 도메인이 늘어나도
 * 이 클래스는 건드릴 필요 없이 설정만 바꾸면 된다.
 */
@Component
public class JwtAuthenticationFilter implements GlobalFilter, Ordered {

    private static final Logger logger = LoggerFactory.getLogger(JwtAuthenticationFilter.class);
    private static final String ACCESS_TOKEN_COOKIE = "ACCESS_TOKEN";
    /** application.yml 의 API 스펙 차단 라우트. 백엔드로 가지 않고 404 만 낸다. */
    private static final String API_DOCS_BLOCK_ROUTE_ID = "api-docs-block";
    private static final String HOME_AUTH_ME_PATH = "/api/auth/me";
    private static final String HOME_WISHLIST_PATH = "/api/wishlists";
    /**
     * 백엔드(auth.api 등)가 신원 증명으로 신뢰하는 헤더들. 클라이언트가 이 이름 그대로 헤더를 실어
     * 보내면 JWT 검증 없이 신원을 위조할 수 있으므로, 아래 어떤 분기를 타든(공개 경로 통과, optional-auth
     * 미인증 통과, JWT 검증 성공) 항상 먼저 제거한 뒤에만 라우팅한다. 검증 성공 시에만 이 이름으로 새로
     * 다시 채워 넣는다.
     */
    private static final List<String> USER_IDENTITY_HEADERS =
            List.of("X-User-Id", "X-User-Email", "X-User-Role", "X-User-Name");
    private static final List<String> PUBLIC_EXACT_PATHS =
            List.of("/api/auth/login", "/api/auth/signup", "/api/auth/logout",
                    "/api/auth/verify-email", "/api/auth/resend-verification",
                    "/api/auth/refresh", "/api/auth/find-id", "/api/auth/callback",
                    "/api/auth/forgot-password", "/api/auth/reset-password",
                    "/api/auth/phone/send-otp", "/api/auth/phone/verify-otp",
                    // 회원가입 이메일 인증번호 발송·확인(gateway#437) — 가입 전이라 로그인 상태가 있을 수 없다.
                    "/api/auth/email/send-otp", "/api/auth/email/verify-otp",
                    "/verify",
                    // /api/agreements: customer.front의 Next.js route handler(app/api/agreements/route.ts)로,
                    // 클러스터 내부 auth-api의 GET /api/auth/agreements를 프록시해 이용약관/개인정보처리방침
                    // 본문만 돌려준다(사용자 데이터 없음, home.posselect.com 경유로는 이미 비인증 공개).
                    // 회원가입 폼의 약관 모달이 로그인 전에 브라우저에서 직접 호출하므로 공개가 필요하다.
                    "/api/agreements",
                    // /robots.txt: 비공개 호스트의 검색 크롤러 차단 지시(gateway#370).
                    // 필터 순서 변경이 있더라도 로그인 리다이렉트(302)에 걸리지 않도록 공개 경로로 고정한다.
                    "/robots.txt",
                    // /api/csp-report: 전 도메인 브라우저의 CSP 위반 리포트 수집(gateway#355).
                    // 비인증 브라우저에서도 302 리다이렉트 없이 204로 수신할 수 있도록 공개 경로로 고정한다.
                    "/api/csp-report",
                    // /api/business-inquiries: 비로그인 입점·광고 문의 접수(gateway#412). 폼은 www 에 있지만
                    // 이 호스트가 protected-hosts 에 들어가더라도 접수가 302 로 유실되지 않게 고정한다.
                    "/api/business-inquiries",
                    // /api/notices, /api/faqs: 로그인 전 공지사항·FAQ 공개 조회(gateway#417). 개인정보가 없다.
                    "/api/notices", "/api/faqs",
                    // /auth/error: 소셜 로그인 콜백·인증 실패 시 customer.front가 렌더링하는 사용자용 에러 화면(gateway#398).
                    // 미인증 상태로 리다이렉트되므로 /login으로 302 루프에 빠지지 않도록 공개 경로로 고정한다.
                    "/auth/error");
    private static final List<String> PUBLIC_PATH_PREFIXES =
            // /icon.svg: Next.js App Router의 파일 기반 favicon 라우트(app/icon.svg) — 로그인 전
            // 페이지(/login 등)도 <link rel="icon">으로 이걸 참조하는데 빠져 있어서 비로그인 사용자는
            // 파비콘 요청 자체가 홈으로 리다이렉트되어 파비콘이 안 뜨는 문제가 있었음.
            // /find-id, /reset-password: 아이디/비밀번호 찾기 페이지 — 로그인 전 접근이 목적이라
            // /login, /signup과 동일하게 공개 처리해야 한다(안 하면 비로그인 사용자가 접근 시 홈으로
            // 302 리다이렉트되는, gateway/CLAUDE.md에 기록된 것과 동일한 함정).
            // /terms, /privacy: 이용약관/개인정보처리방침 페이지 — 가입 전에 읽는 것이 목적이고,
            // 두 페이지 모두 SSR에서 자기 호스트(https://customer.posselect.com/api/agreements)로
            // 다시 나갔다 들어오므로 페이지 경로와 위 /api/agreements가 둘 다 공개여야 동작한다.
            List.of("/login", "/signup", "/find-id", "/find-password", "/reset-password",
                    "/terms", "/privacy",
                    "/_next/", "/favicon.ico", "/icon.svg");

    static final Duration DEFAULT_MIN_REFETCH_INTERVAL = Duration.ofSeconds(30);
    static final Duration DEFAULT_MIN_FAILURE_RETRY_INTERVAL = Duration.ofSeconds(1);

    private final GatewaySecurityProperties properties;
    private final WebClient keycloakClient;
    private final Duration minRefetchInterval;
    private final Duration minFailureRetryInterval;
    private final Supplier<Instant> clock;
    private final Map<String, RSAKey> keyCache = new ConcurrentHashMap<>();
    private final Object jwksLock = new Object();
    private volatile Instant nextAllowedFetch = Instant.MIN;
    private Mono<Map<String, RSAKey>> inFlightFetch;

    @Autowired
    public JwtAuthenticationFilter(WebClient.Builder builder, GatewaySecurityProperties properties) {
        this(builder, properties, DEFAULT_MIN_REFETCH_INTERVAL, DEFAULT_MIN_FAILURE_RETRY_INTERVAL, Instant::now);
    }

    /** 테스트용 생성자: 재조회 최소 간격과 시계를 주입해 쿨다운·키 회전 동작을 검증한다(gateway#443). */
    JwtAuthenticationFilter(
            WebClient.Builder builder,
            GatewaySecurityProperties properties,
            Duration minRefetchInterval,
            Supplier<Instant> clock) {
        this(builder, properties, minRefetchInterval, DEFAULT_MIN_FAILURE_RETRY_INTERVAL, clock);
    }

    /**
     * 테스트용 생성자: 성공/실패 시 재조회 최소 간격과 시계를 주입한다.
     *
     * @author antigravity
     * @since 2026-12-27
     * @see <a href="https://github.com/lee-dohyun/gateway/issues/456">gateway#456</a>
     */
    JwtAuthenticationFilter(
            WebClient.Builder builder,
            GatewaySecurityProperties properties,
            Duration minRefetchInterval,
            Duration minFailureRetryInterval,
            Supplier<Instant> clock) {
        this.properties = properties;
        this.minRefetchInterval = minRefetchInterval;
        this.minFailureRetryInterval = minFailureRetryInterval;
        this.clock = clock;
        this.keycloakClient = builder
                .baseUrl(properties.getKeycloakRealmUrl())
                .build();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange rawExchange, GatewayFilterChain chain) {
        rawExchange.getAttributes().remove(CorrelationIdFilter.ATTR_USER_ID);
        ServerWebExchange exchange =
                rawExchange.mutate().request(stripUserIdentityHeaders(rawExchange.getRequest())).build();
        ServerHttpRequest request = exchange.getRequest();
        String host = request.getURI().getHost();
        String path = request.getURI().getPath();

        // 보호 호스트에서도 401/로그인 이동 대신 차단 라우트의 404 가 나가게 한다(gateway#442).
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        if (route != null && API_DOCS_BLOCK_ROUTE_ID.equals(route.getId())) {
            return chain.filter(exchange);
        }

        if (isOptionalAuthPath(host, path) || properties.getOptionalAuthHosts().contains(host)) {
            return attachUserHeadersIfPresent(exchange, chain);
        }

        if (!requiresAuth(host, path)) {
            return chain.filter(exchange);
        }

        HttpCookie cookie = request.getCookies().getFirst(ACCESS_TOKEN_COOKIE);
        if (cookie == null) {
            return rejectUnauthenticated(exchange);
        }

        return verify(cookie.getValue())
                .flatMap(claims -> chain.filter(withVerifiedUser(exchange, request, claims, cookie.getValue())))
                .onErrorResume(e -> {
                    logger.debug("JWT 검증 실패: {}", e.getMessage());
                    return rejectUnauthenticated(exchange);
                });
    }

    /**
     * 로그인 상태 조회(/api/auth/me)는 어느 호스트에서 호출되든 로그인을 강제하지 않는다.
     * 쿠키가 있으면 검증해서 사용자 헤더를 주입하고, 없거나 유효하지 않으면 헤더 없이 그대로 통과시켜
     * auth-api가 401(비로그인)을 응답하게 둔다. customer.posselect.com은 protected-hosts라 기본은
     * 강제 로그인이지만, 공유 Header 컴포넌트가 로그인 여부를 확인하려고 모든 페이지(로그인 전 상태의
     * /login, /signup 포함)에서 이 경로를 호출하므로 이 경로만 예외로 둔다 — 다른 경로(마이페이지 등)의
     * 보호는 그대로 유지된다.
     */
    private boolean isOptionalAuthPath(String host, String path) {
        if (HOME_AUTH_ME_PATH.equals(path)) {
            return properties.getHomeHosts().contains(host) || properties.getProtectedHosts().contains(host);
        }
        return isHomeWishlistPath(host, path);
    }

    /**
     * 메인 페이지 상품 카드의 찜 하트(gateway#304). home 호스트는 protected host 가 아니라 기본은 검증 없이
     * 통과인데, product.api 의 WishlistController 는 X-User-Id 를 필수로 요구한다. 호스트 전체를
     * optional-auth-hosts 에 넣으면 Next.js 로 가는 모든 페이지 요청에까지 사용자 헤더가 실리므로
     * 이 경로만 연다. 비로그인이면 헤더 없이 통과하고 product.api 가 400 을 돌려준다 — 프론트는 그걸
     * "로그인 안 됨"으로 읽는다.
     */
    private boolean isHomeWishlistPath(String host, String path) {
        if (!properties.getHomeHosts().contains(host)) {
            return false;
        }
        return HOME_WISHLIST_PATH.equals(path) || path.startsWith(HOME_WISHLIST_PATH + "/");
    }

    private Mono<Void> attachUserHeadersIfPresent(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        HttpCookie cookie = request.getCookies().getFirst(ACCESS_TOKEN_COOKIE);
        if (cookie == null) {
            return chain.filter(exchange);
        }
        return verify(cookie.getValue())
                .flatMap(claims -> chain.filter(withVerifiedUser(exchange, request, claims, cookie.getValue())))
                .onErrorResume(e -> chain.filter(exchange));
    }

    private ServerHttpRequest stripUserIdentityHeaders(ServerHttpRequest request) {
        return request.mutate()
                .headers(httpHeaders -> USER_IDENTITY_HEADERS.forEach(httpHeaders::remove))
                .build();
    }

    /**
     * X-User-Id는 Keycloak의 sub(불변 UUID)다. 이메일은 사용자가 바꿀 수 있어서(auth.api의
     * PUT /api/auth/me) 하위 서비스가 이메일을 소유자 키로 저장하면 변경 시점에 데이터가 주인을
     * 잃는다 — 소유자 저장/조회는 X-User-Id를, 표시나 통지는 X-User-Email을 쓸 것.
     */
    private ServerWebExchange withVerifiedUser(
            ServerWebExchange exchange, ServerHttpRequest request, JWTClaimsSet claims, String token) {
        String sub = safeString(claims.getSubject());
        if (!sub.isBlank()) {
            exchange.getAttributes().put(CorrelationIdFilter.ATTR_USER_ID, sub);
        }
        return exchange.mutate().request(withUserHeaders(request, claims, token)).build();
    }

    private ServerHttpRequest withUserHeaders(ServerHttpRequest request, JWTClaimsSet claims, String token) {
        return request.mutate()
                .header("X-User-Id", safeString(claims.getSubject()))
                .header("X-User-Email", safeString(claims.getClaim("email")))
                .header("X-User-Name", urlEncode(safeString(claims.getClaim("name"))))
                .header("Authorization", "Bearer " + token)
                .build();
    }

    private boolean requiresAuth(String host, String path) {
        if (host == null || !properties.getProtectedHosts().contains(host)) {
            return false;
        }
        if (PUBLIC_EXACT_PATHS.contains(path)) {
            return false;
        }
        return PUBLIC_PATH_PREFIXES.stream().noneMatch(path::startsWith);
    }

    private Mono<JWTClaimsSet> verify(String token) {
        return Mono.fromCallable(() -> SignedJWT.parse(token))
                .flatMap(signedJwt -> resolveKey(signedJwt.getHeader().getKeyID())
                        .flatMap(rsaKey -> Mono.fromCallable(() -> {
                            boolean valid = signedJwt.verify(new RSASSAVerifier(rsaKey.toRSAPublicKey()));
                            if (!valid) {
                                throw new IllegalStateException("서명이 유효하지 않음");
                            }
                            JWTClaimsSet claims = signedJwt.getJWTClaimsSet();
                            if (claims.getExpirationTime() == null
                                    || claims.getExpirationTime().before(new java.util.Date())) {
                                throw new IllegalStateException("토큰 만료");
                            }
                            if (!properties.getKeycloakIssuer().equals(claims.getIssuer())) {
                                throw new IllegalStateException("알 수 없는 issuer: " + claims.getIssuer());
                            }
                            return claims;
                        })));
    }

    /**
     * Keycloak JWKS 공개키를 논블로킹으로 조회·캐시한다(gateway#443, product.api#78 패턴 전파).
     *
     * <p>조회에 성공한 경우에만 {@code minRefetchInterval}(기본 30초) 동안 재조회를 제한해
     * 미등록 kid 폭주를 막고, 조회·파싱 실패·빈 응답 시에는 짧은 {@code minFailureRetryInterval}(기본 1초)
     * 백오프를 적용해 요청 폭주를 막으면서도 Keycloak 복구 직후 정상 로그인을 허용한다.
     * 동시 요청은 하나의 {@code inFlightFetch} 로 합친다.
     *
     * @author antigravity
     * @since 2026-12-27
     * @see <a href="https://github.com/lee-dohyun/gateway/issues/456">gateway#456</a>
     */
    private Mono<RSAKey> resolveKey(String kid) {
        if (kid == null || kid.isBlank()) {
            return Mono.error(new IllegalStateException("kid 누락"));
        }
        RSAKey cached = keyCache.get(kid);
        if (cached != null) {
            return Mono.just(cached);
        }
        Mono<Map<String, RSAKey>> fetchMono;
        synchronized (jwksLock) {
            cached = keyCache.get(kid);
            if (cached != null) {
                return Mono.just(cached);
            }
            if (inFlightFetch != null) {
                fetchMono = inFlightFetch;
            } else {
                Instant now = clock.get();
                if (now.isBefore(nextAllowedFetch)) {
                    return Mono.error(new IllegalStateException("JWKS 재조회 제한 중: " + kid));
                }
                @SuppressWarnings("unchecked")
                Mono<Map<String, RSAKey>>[] ref = new Mono[1];
                fetchMono = keycloakClient.get()
                        .uri("/protocol/openid-connect/certs")
                        .retrieve()
                        .bodyToMono(String.class)
                        .timeout(Duration.ofSeconds(3))
                        .switchIfEmpty(Mono.error(new IllegalStateException("JWKS 응답이 비어 있음")))
                        .flatMap(body -> Mono.fromCallable(() -> parseAndCacheJwkSet(body)))
                        .doOnSuccess(keys -> {
                            synchronized (jwksLock) {
                                nextAllowedFetch = clock.get().plus(minRefetchInterval);
                            }
                        })
                        .doOnError(err -> {
                            synchronized (jwksLock) {
                                nextAllowedFetch = clock.get().plus(minFailureRetryInterval);
                            }
                        })
                        .doFinally(sig -> {
                            synchronized (jwksLock) {
                                if (inFlightFetch == ref[0]) {
                                    inFlightFetch = null;
                                }
                            }
                        })
                        .cache();
                ref[0] = fetchMono;
                inFlightFetch = fetchMono;
            }
        }
        return fetchMono.flatMap(keys -> {
            RSAKey key = keys.getOrDefault(kid, keyCache.get(kid));
            if (key == null) {
                return Mono.error(new IllegalStateException("일치하는 kid를 JWKS에서 찾을 수 없음: " + kid));
            }
            return Mono.just(key);
        });
    }

    private Map<String, RSAKey> parseAndCacheJwkSet(String body) throws Exception {
        JWKSet jwkSet = JWKSet.parse(body);
        Map<String, RSAKey> parsed = new ConcurrentHashMap<>();
        for (JWK jwk : jwkSet.getKeys()) {
            if (jwk instanceof RSAKey rsa && rsa.getKeyID() != null) {
                parsed.put(rsa.getKeyID(), rsa);
                keyCache.put(rsa.getKeyID(), rsa);
            }
        }
        return parsed;
    }

    /**
     * 보호 호스트에서 미인증·만료 요청을 거절한다.
     *
     * <p>{@code /api/**} 또는 비-HTML 요청은 로그인 페이지 302 를 따라가면 {@code fetch} 가 200 HTML 을 받고
     * JSON 파싱에서 오동작하므로 401 JSON({@code Cache-Control: no-store})을 반환한다. 브라우저 페이지
     * 요청({@code Accept: text/html})만 기존처럼 로그인 화면으로 302 리다이렉트한다.
     *
     * @author lee-dohyun
     * @since 2026-12-25
     * @see <a href="https://github.com/lee-dohyun/gateway/issues/460">gateway#460</a>
     */
    private Mono<Void> rejectUnauthenticated(ServerWebExchange exchange) {
        String path = exchange.getRequest().getURI().getPath();
        if (path.startsWith("/api/") || !GatewayErrorHtmlRenderer.wantsHtml(exchange)) {
            return writeUnauthorizedJson(exchange);
        }
        return redirectToLogin(exchange);
    }

    private Mono<Void> writeUnauthorizedJson(ServerWebExchange exchange) {
        byte[] body = GatewayErrorHtmlRenderer.renderJson(HttpStatus.UNAUTHORIZED.value())
                .getBytes(StandardCharsets.UTF_8);
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        response.getHeaders().setContentType(GatewayErrorHtmlRenderer.APPLICATION_JSON_UTF8);
        response.getHeaders().set(HttpHeaders.CACHE_CONTROL, "no-store");
        response.getHeaders().setContentLength(body.length);
        if (HttpMethod.HEAD.equals(exchange.getRequest().getMethod())) {
            return response.setComplete();
        }
        DataBuffer buffer = response.bufferFactory().wrap(body);
        return response.writeWith(Mono.just(buffer));
    }

    private Mono<Void> redirectToLogin(ServerWebExchange exchange) {
        ServerHttpRequest request = exchange.getRequest();
        String originalUrl = "https://" + request.getURI().getHost() + request.getURI().getPath()
                + (request.getURI().getRawQuery() != null ? "?" + request.getURI().getRawQuery() : "");
        String target = properties.getLoginUrl() + "?redirect_uri="
                + URLEncoder.encode(originalUrl, StandardCharsets.UTF_8);

        exchange.getResponse().setStatusCode(HttpStatus.FOUND);
        exchange.getResponse().getHeaders().setLocation(URI.create(target));
        return exchange.getResponse().setComplete();
    }

    private String safeString(Object value) {
        return value == null ? "" : value.toString();
    }

    /** HTTP 헤더는 ISO-8859-1만 안전하므로, 한글 등 비-ASCII 값(name 클레임)은 URL 인코딩해서 넣는다. */
    private String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }
}
