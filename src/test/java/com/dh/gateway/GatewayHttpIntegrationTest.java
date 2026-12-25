package com.dh.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.UriComponentsBuilder;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import reactor.netty.http.server.HttpServer;

/**
 * 게이트웨이를 실제 포트로 띄우고 HTTP 요청을 끝까지 흘려 보는 테스트 (gateway#310, architecture#14).
 *
 * <p>{@code JwtAuthenticationFilter*Test} 는 필터 하나를 목 체인으로 부르고, {@code *RouteTest} 는 라우트
 * 정의의 순서만 본다. 여기서는 그 둘이 못 보는 것 - <b>백엔드에 실제로 무엇이 도착하는가</b> - 를 본다.
 * 위조 신원 헤더 통과(msa #87), 화이트리스트 누락, 쓰기 차단 라우트 순서 사고가 전부 이 층에서 났다.
 *
 * <p>application.yml 의 라우트는 그대로 쓴다. 백엔드 주소(클러스터 DNS)만 테스트용 필터가 로컬 스텁으로
 * 바꾸고, 원래 가려던 호스트는 {@code X-Test-Upstream} 헤더로 스텁에 알려 준다. 스텁은 받은 요청을
 * JSON 으로 되돌려 주고 Keycloak JWKS 엔드포인트도 겸한다.
 *
 * <p>Redis 는 띄우지 않는다. 닫힌 포트로 돌려 레이트리밋이 즉시 실패-허용되게 한다 - 레이트리밋 자체는
 * 이 테스트의 대상이 아니다.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                // 8081 고정이면 같은 머신에서 동시에 도는 다른 테스트 JVM 과 포트가 부딪친다.
                "management.server.port=0",
                "spring.data.redis.host=localhost",
                "spring.data.redis.port=1",
                // 운영 값은 Traefik 파드 대역이다. 테스트 클라이언트는 루프백에서 붙으므로 그 주소를 더한다.
                "spring.cloud.gateway.server.webflux.trusted-proxies=127\\.0\\.0\\.1|0:0:0:0:0:0:0:1|::1",
                // 운영은 K8s 다. Spring Boot 는 KUBERNETES_SERVICE_HOST 를 보면 클라우드 플랫폼을 kubernetes 로
                // 판정하고, forward-headers-strategy 가 비어 있으면 NATIVE 로 켠다(gateway#355). 이 줄이 없으면
                // 테스트만 그 경로를 피해 가서, 운영에서만 X-Forwarded-* 가 사라지는 회귀를 놓친다.
                "spring.main.cloud-platform=kubernetes"
        })
// Boot 4 부터 @SpringBootTest 만으로는 WebTestClient 빈이 생기지 않는다(gateway#348).
@AutoConfigureWebTestClient
class GatewayHttpIntegrationTest {

    private static final String ISSUER = "https://keycloak.posselect.com/realms/customer";
    private static final String KEY_ID = "test-key";
    private static final String CUSTOMER = "customer.posselect.com";
    private static final String PRODUCT = "product.posselect.com";
    private static final String HOME = "home.posselect.com";
    private static final String WWW = "www.posselect.com";
    private static final String ADMIN = "admin.posselect.com";
    private static final String PARTNER = "partner.posselect.com";
    private static final String BULK_REVIEW = "bulk-review.posselect.com";
    private static final String UPSTREAM_HEADER = "X-Test-Upstream";

    private static final ObjectMapper JSON = new ObjectMapper();
    /** 스텁 백엔드에 도착한 요청의 "원래 호스트 + 경로" 기록. JWKS 조회는 넣지 않는다. */
    private static final List<String> ARRIVED = new CopyOnWriteArrayList<>();
    private static final RSAKey SIGNING_KEY = newKey();
    private static final DisposableServer STUB = startStub();

    @Autowired
    private WebTestClient client;

    @Autowired
    private CircuitBreakerRegistry circuitBreakers;

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void pointKeycloakAtStub(DynamicPropertyRegistry registry) {
        registry.add("gateway.security.keycloak-realm-url",
                () -> "http://localhost:" + STUB.port() + "/realms/customer");
    }

    @AfterAll
    static void stopStub() {
        STUB.disposeNow();
    }

    @BeforeEach
    void forgetArrivals() {
        ARRIVED.clear();
    }

    /** 서킷은 컨텍스트가 공유한다. 앞 테스트가 만든 실패가 다음 테스트를 막지 않게 한다. */
    @BeforeEach
    void closeCircuits() {
        circuitBreakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
    }

    /** application.yml 이 가리키는 클러스터 주소를 스텁으로 바꾼다. 라우트 선택·필터는 운영 그대로 탄다. */
    @TestConfiguration
    static class RouteUpstreamsToStub {
        @Bean
        GlobalFilter upstreamToStubFilter() {
            return new UpstreamToStubFilter();
        }
    }

    static class UpstreamToStubFilter implements GlobalFilter, Ordered {
        @Override
        public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
            URI upstream = exchange.getAttribute(GATEWAY_REQUEST_URL_ATTR);
            if (upstream == null || !"http".equals(upstream.getScheme())) {
                return chain.filter(exchange); // no://op (리다이렉트·차단), forward:/fallback
            }
            if (exchange.getRequest().getURI().getPath().endsWith("/simulate-connect-refused")) {
                URI closed = UriComponentsBuilder.fromUri(upstream)
                        .host("127.0.0.1").port(1).build(true).toUri();
                exchange.getAttributes().put(GATEWAY_REQUEST_URL_ATTR, closed);
                return chain.filter(exchange);
            }
            URI stub = UriComponentsBuilder.fromUri(upstream)
                    .host("localhost").port(STUB.port()).build(true).toUri();
            exchange.getAttributes().put(GATEWAY_REQUEST_URL_ATTR, stub);
            return chain.filter(exchange.mutate()
                    .request(exchange.getRequest().mutate().header(UPSTREAM_HEADER, upstream.getHost()).build())
                    .build());
        }

        @Override
        public int getOrder() {
            return RouteToRequestUrlFilter.ROUTE_TO_URL_FILTER_ORDER + 1;
        }
    }

    private static DisposableServer startStub() {
        return HttpServer.create().port(0).handle((request, response) -> {
            if ("/upstream-own-csp".equals(request.uri())) {
                response.header("Content-Security-Policy", "default-src 'none'; sandbox");
                return response.sendString(Mono.just("own"));
            }
            if ("/upstream-html-404".equals(request.uri())) {
                response.status(404);
                response.header("Content-Type", "text/html;charset=UTF-8");
                return response.sendString(Mono.just("<!DOCTYPE html><html><body>Next.js custom not-found.tsx</body></html>"));
            }
            if (request.uri().endsWith("/large-json")) {
                response.header("Content-Type", "application/json");
                String payload = "{\"data\":\"" + "a".repeat(2048) + "\"}";
                return response.sendString(Mono.just(payload));
            }
            if (request.uri().endsWith("/slow-1s")) {
                return response.sendString(Mono.just("ok").delayElement(Duration.ofSeconds(1)));
            }
            if (request.uri().endsWith("/slow-4s")) {
                return response.sendString(Mono.just("late").delayElement(Duration.ofSeconds(4)));
            }
            response.header("Content-Type", "application/json");
            if (request.uri().endsWith("/protocol/openid-connect/certs")) {
                return response.sendString(Mono.just(new JWKSet(SIGNING_KEY.toPublicJWK()).toString()));
            }
            Map<String, String> headers = new TreeMap<>();
            request.requestHeaders().forEach(h -> headers.put(h.getKey().toLowerCase(), h.getValue()));
            ARRIVED.add(headers.get(UPSTREAM_HEADER.toLowerCase()) + request.uri());
            return response.sendString(Mono.fromCallable(() -> JSON.writeValueAsString(
                    Map.of("method", request.method().name(), "path", request.uri(), "headers", headers))));
        }).bindNow();
    }

    private static RSAKey newKey() {
        try {
            return new RSAKeyGenerator(2048).keyID(KEY_ID).generate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String token(RSAKey key, String issuer, Instant expiresAt) {
        try {
            SignedJWT jwt = new SignedJWT(
                    new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KEY_ID).build(),
                    new JWTClaimsSet.Builder()
                            .subject("user-sub-1")
                            .issuer(issuer)
                            .expirationTime(Date.from(expiresAt))
                            .claim("email", "buyer@example.com")
                            .claim("name", "홍길동")
                            .build());
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String validToken() {
        return token(SIGNING_KEY, ISSUER, Instant.now().plusSeconds(300));
    }

    private void assertRedirectedToLogin(String cookie) {
        client.get().uri("/mypage").header("Host", CUSTOMER)
                .header("Accept", "text/html,application/xhtml+xml")
                .header("Cookie", "ACCESS_TOKEN=" + cookie)
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.FOUND)
                .expectHeader().valueEquals("Location",
                        "https://customer.posselect.com/login?redirect_uri=https%3A%2F%2Fcustomer.posselect.com%2Fmypage");
        assertThat(ARRIVED).isEmpty();
    }

    /** 게이트웨이가 먼저 끊으면 고객은 실패로 보는데 order.api 는 결제를 끝낸다(gateway#410). */
    @Test
    void 주문_경로는_4초_걸려도_실제_응답을_돌려준다() {
        slowClient().post().uri("/api/orders/1/slow-4s").header("Host", PRODUCT).exchange()
                .expectStatus().isOk().expectBody(String.class).isEqualTo("late");
    }

    @Test
    void 주문이_아닌_경로는_3초에_끊는다() {
        slowClient().get().uri("/api/products/slow-4s").header("Host", PRODUCT).exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    /** 상품 경로에 GET 을 동시에 count 건 보내고 상태 코드를 모은다. */
    private List<Integer> concurrentStatuses(int count, String path) {
        ConnectionProvider connections = ConnectionProvider.create("burst", count);
        try {
            HttpClient http = HttpClient.create(connections).baseUrl("http://localhost:" + port);
            return Flux.range(0, count)
                    .flatMap(i -> http.headers(h -> h.set("Host", PRODUCT)).get().uri(path)
                            .responseSingle((response, body) -> body.asString().defaultIfEmpty("")
                                    .thenReturn(response.status().code())), count)
                    .collectList().block(Duration.ofSeconds(20));
        } finally {
            connections.dispose();
        }
    }

    /** 벌크헤드 기본값(동시 25건)이면 정상 백엔드 앞에서 26번째 요청부터 503 이 난다(gateway#408). */
    @Test
    void 백엔드가_정상이면_동시_60건도_막지_않는다() {
        assertThat(concurrentStatuses(60, "/api/products/slow-1s")).hasSize(60).containsOnly(200);
    }

    /** 게이트웨이 쪽 동시 한도 초과는 백엔드 고장이 아니다. 서킷까지 열면 10초간 전부 막힌다(gateway#408). */
    @Test
    void 동시_한도를_넘긴_요청만_503이고_서킷은_열리지_않는다() {
        assertThat(concurrentStatuses(160, "/api/products/slow-1s")).contains(200, 503);

        assertThat(productCircuit().getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        client.get().uri("/api/products/1").header("Host", PRODUCT).exchange().expectStatus().isOk();
    }

    @Test
    void 백엔드가_멈추면_서킷이_열려_이후_요청은_백엔드에_보내지_않는다() {
        for (int i = 0; i < 5; i++) {
            client.get().uri("/api/products/simulate-connect-refused").header("Host", PRODUCT).exchange()
                    .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        }

        assertThat(productCircuit().getState()).isEqualTo(CircuitBreaker.State.OPEN);
        client.get().uri("/api/products/1").header("Host", PRODUCT).exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(ARRIVED).isEmpty();
    }

    private CircuitBreaker productCircuit() {
        return circuitBreakers.circuitBreaker("productCircuitBreaker");
    }

    private WebTestClient slowClient() {
        return client.mutate().responseTimeout(Duration.ofSeconds(15)).build();
    }

    @Test
    void 보호_호스트는_쿠키가_없으면_백엔드에_닿지_않고_로그인으로_302된다() {
        client.get().uri("/mypage?tab=orders").header("Host", CUSTOMER)
                .header("Accept", "text/html,application/xhtml+xml")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.FOUND)
                .expectHeader().valueEquals("Location", "https://customer.posselect.com/login?redirect_uri="
                        + "https%3A%2F%2Fcustomer.posselect.com%2Fmypage%3Ftab%3Dorders");

        assertThat(ARRIVED).isEmpty();
    }

    @Test
    void 유효한_토큰이면_신원_헤더를_게이트웨이가_채우고_클라이언트가_보낸_값은_버린다() {
        String token = validToken();

        client.get().uri("/mypage").header("Host", CUSTOMER)
                .header("Cookie", "ACCESS_TOKEN=" + token)
                .header("X-User-Id", "attacker")
                .header("X-User-Email", "attacker@example.com")
                .header("X-User-Role", "SYSTEM_ADMIN")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("customer-front.customer.svc.cluster.local")
                .jsonPath("$.headers['x-user-id']").isEqualTo("user-sub-1")
                .jsonPath("$.headers['x-user-email']").isEqualTo("buyer@example.com")
                .jsonPath("$.headers['x-user-name']").isEqualTo("%ED%99%8D%EA%B8%B8%EB%8F%99")
                .jsonPath("$.headers['x-user-role']").doesNotExist()
                .jsonPath("$.headers['authorization']").isEqualTo("Bearer " + token);
    }

    @Test
    void 만료된_토큰은_거부된다() {
        assertRedirectedToLogin(token(SIGNING_KEY, ISSUER, Instant.now().minusSeconds(60)));
    }

    @Test
    void 다른_realm_이_발급한_토큰은_거부된다() {
        assertRedirectedToLogin(token(SIGNING_KEY,
                "https://keycloak.posselect.com/realms/staff", Instant.now().plusSeconds(300)));
    }

    @Test
    void 같은_kid_를_달았어도_다른_키로_서명한_토큰은_거부된다() {
        assertRedirectedToLogin(token(newKey(), ISSUER, Instant.now().plusSeconds(300)));
    }

    @Test
    void 로그인_전_공개_경로는_쿠키_없이_auth_api_에_닿고_위조_신원_헤더는_제거된다() {
        client.post().uri("/api/auth/login").header("Host", CUSTOMER)
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.method").isEqualTo("POST")
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("auth-api.customer.svc.cluster.local")
                .jsonPath("$.headers['x-user-id']").doesNotExist();
    }

    @Test
    void 로그인_상태_조회는_보호_호스트에서도_302_없이_헤더_없는_채로_auth_api_에_닿는다() {
        client.get().uri("/api/auth/me").header("Host", CUSTOMER)
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("auth-api.customer.svc.cluster.local")
                .jsonPath("$.headers['x-user-id']").doesNotExist();
    }

    @Test
    void 선택_인증_호스트는_쿠키가_없어도_통과하되_위조_신원_헤더는_제거된다() {
        client.get().uri("/api/orders/1").header("Host", PRODUCT)
                .header("X-User-Id", "attacker")
                .header("X-User-Email", "attacker@example.com")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("order-api.customer.svc.cluster.local")
                .jsonPath("$.headers['x-user-id']").doesNotExist()
                .jsonPath("$.headers['x-user-email']").doesNotExist();
    }

    @Test
    void 선택_인증_호스트는_유효한_토큰이_있으면_신원_헤더를_채운다() {
        client.get().uri("/api/orders/1").header("Host", PRODUCT)
                .header("Cookie", "ACCESS_TOKEN=" + validToken())
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.headers['x-user-id']").isEqualTo("user-sub-1");
    }

    /** 이 백엔드의 운영자 화면은 X-User-Id 와 Host 만 보고 판단한다(gateway#423) — 둘 다 운영 그대로 도착해야 한다. */
    @Test
    void bulk_review_운영자_화면에는_검증된_신원과_원래_Host_만_도착한다() {
        client.post().uri("/admin/upload").header("Host", BULK_REVIEW)
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("bulk-review.bulk-review.svc.cluster.local")
                .jsonPath("$.path").isEqualTo("/admin/upload")
                .jsonPath("$.headers['host']").isEqualTo(BULK_REVIEW)
                .jsonPath("$.headers['x-user-id']").doesNotExist();

        client.get().uri("/admin/").header("Host", BULK_REVIEW)
                .header("Cookie", "ACCESS_TOKEN=" + validToken())
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.headers['x-user-id']").isEqualTo("user-sub-1");
    }

    @Test
    void 인증을_요구하지_않는_호스트에서도_위조_신원_헤더는_제거된다() {
        // home 의 페이지 GET 은 www 로 301 된다(gateway#369) — 같은 store-front 를 대표 호스트로 본다.
        client.get().uri("/").header("Host", WWW)
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("store-front.customer.svc.cluster.local")
                .jsonPath("$.headers['x-user-id']").doesNotExist();
    }

    @Test
    void 프론트_호스트로_들어온_쓰기_요청은_백엔드에_닿지_않고_403이다() {
        for (String host : List.of(HOME, CUSTOMER, PRODUCT, ADMIN)) {
            client.post().uri("/some/page").header("Host", host)
                    .header("Cookie", "ACCESS_TOKEN=" + validToken())
                    .exchange()
                    .expectStatus().isForbidden();
        }

        assertThat(ARRIVED).isEmpty();
    }

    @Test
    void 메인_페이지의_찜_쓰기는_쓰기_차단보다_먼저_잡혀_product_api_에_닿는다() {
        client.post().uri("/api/wishlists/42").header("Host", HOME)
                .header("Cookie", "ACCESS_TOKEN=" + validToken())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.method").isEqualTo("POST")
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("product-api.customer.svc.cluster.local")
                .jsonPath("$.headers['x-user-id']").isEqualTo("user-sub-1");
    }

    @Test
    void 백엔드가_CSP를_안_보내면_기본_CSP가_강제로_붙고_자체_CSP는_그대로_둔다() {
        // gateway#355: Traefik 미들웨어는 같은 이름 헤더를 덮어써 imgproxy·keycloak 의 엄격한 CSP 를 지웠다.
        client.get().uri("/").header("Host", WWW)
                .exchange()
                .expectHeader().valueMatches("Content-Security-Policy", "^default-src https: .*report-uri /api/csp-report$");

        client.get().uri("/upstream-own-csp").header("Host", WWW)
                .exchange()
                .expectHeader().valueEquals("Content-Security-Policy", "default-src 'none'; sandbox");
    }

    @Test
    void 프록시가_붙인_전달_헤더는_백엔드까지_전해진다() {
        // Keycloak·WordPress·auth-api 는 이 헤더로 자기 바깥 주소를 만든다. Spring Cloud Gateway 4.3+ 는
        // trusted-proxies 가 비거나(gateway#247) forward-headers-strategy 가 remoteAddress 를 먼저
        // 덮어쓰면(gateway#395) X-Forwarded-* 를 전부 떼어 버린다.
        client.get().uri("/realms/customer/.well-known/openid-configuration")
                .header("Host", "keycloak.posselect.com")
                .header("X-Forwarded-Proto", "https")
                .header("X-Forwarded-For", "198.51.100.42")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("keycloak-service.keycloak.svc.cluster.local")
                .jsonPath("$.headers['x-forwarded-host']").isEqualTo("keycloak.posselect.com")
                .jsonPath("$.headers['x-forwarded-proto']").value(org.hamcrest.Matchers.startsWith("https"));

        client.get().uri("/api/auth/callback?code=c&state=s")
                .header("Host", CUSTOMER)
                .header("X-Forwarded-Proto", "https")
                .header("X-Forwarded-Host", CUSTOMER)
                .header("X-Forwarded-Port", "443")
                .header("X-Forwarded-For", "198.51.100.42")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("auth-api.customer.svc.cluster.local")
                .jsonPath("$.headers['x-forwarded-host']").isEqualTo(CUSTOMER)
                .jsonPath("$.headers['x-forwarded-proto']").isEqualTo("https")
                .jsonPath("$.headers['x-forwarded-port']").isEqualTo("443");
    }

    @Test
    void 관리자_호스트의_api_쓰기는_차단_규칙을_타지_않고_admin_front_에_닿는다() {
        client.post().uri("/api/products").header("Host", ADMIN)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("admin-front.customer.svc.cluster.local");
    }

    @Test
    void 비대표_호스트의_페이지는_경로와_쿼리를_유지한_채_www_로_301된다() {
        // gateway#369: 예전에는 posselect.com/faq 가 302 로 www 메인에 떨어지고, home 은 www 와 같은 HTML 을 냈다.
        for (String host : List.of(HOME, "posselect.com")) {
            client.get().uri("/notices/3?page=2").header("Host", host)
                    .exchange()
                    .expectStatus().isEqualTo(HttpStatus.MOVED_PERMANENTLY)
                    .expectHeader().valueEquals("Location", "https://www.posselect.com/notices/3?page=2");
        }

        assertThat(ARRIVED).isEmpty();
    }

    @Test
    void home_출처의_로그인_상태_조회는_리다이렉트되지_않고_auth_api_에_닿는다() {
        client.get().uri("/api/auth/me").header("Host", HOME)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("auth-api.customer.svc.cluster.local");
    }

    @Test
    void 대표_호스트는_리다이렉트_없이_store_front_에_닿는다() {
        client.get().uri("/faq").header("Host", WWW)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("store-front.customer.svc.cluster.local");
    }

    @Test
    void 비공개_호스트의_robots_txt는_인증_없이_200_Disallow를_응답하고_백엔드에_닿지_않는다() {
        for (String host : List.of(CUSTOMER, PARTNER, ADMIN,
                "monitoring.posselect.com", "keycloak.posselect.com",
                "minio.posselect.com", "minio.leedohyun.com")) {
            client.get().uri("/robots.txt").header("Host", host)
                    .exchange()
                    .expectStatus().isOk()
                    .expectHeader().contentTypeCompatibleWith("text/plain")
                    .expectHeader().valueEquals("X-Robots-Tag", "noindex, nofollow")
                    .expectBody(String.class).isEqualTo("User-agent: *\nDisallow: /\n");

            client.head().uri("/robots.txt").header("Host", host)
                    .exchange()
                    .expectStatus().isOk()
                    .expectHeader().contentTypeCompatibleWith("text/plain")
                    .expectHeader().valueEquals("X-Robots-Tag", "noindex, nofollow");
        }

        assertThat(ARRIVED).isEmpty();
    }

    @Test
    void 비공개_호스트의_일반_응답과_리다이렉트_모두_X_Robots_Tag가_붙는다() {
        client.get().uri("/").header("Host", CUSTOMER)
                .header("Accept", "text/html,application/xhtml+xml")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.FOUND)
                .expectHeader().valueEquals("X-Robots-Tag", "noindex, nofollow");

        client.get().uri("/login").header("Host", CUSTOMER)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Robots-Tag", "noindex, nofollow");

        for (String host : List.of(PARTNER, ADMIN)) {
            client.get().uri("/").header("Host", host)
                    .exchange()
                    .expectStatus().isOk()
                    .expectHeader().valueEquals("X-Robots-Tag", "noindex, nofollow");
        }
    }

    @Test
    void 공개_호스트는_robots_txt가_백엔드로_전달되고_X_Robots_Tag가_붙지_않는다() {
        for (String host : List.of(WWW, PRODUCT)) {
            client.get().uri("/robots.txt").header("Host", host)
                    .exchange()
                    .expectStatus().isOk()
                    .expectHeader().doesNotExist("X-Robots-Tag");

            client.get().uri("/").header("Host", host)
                    .exchange()
                    .expectStatus().isOk()
                    .expectHeader().doesNotExist("X-Robots-Tag");
        }

        assertThat(ARRIVED).contains(
                "store-front.customer.svc.cluster.local/robots.txt",
                "product-front.customer.svc.cluster.local/robots.txt");
    }

    @Test
    void 비공개_호스트의_POST_robots_txt는_쓰기_차단에_걸려_403이다() {
        client.post().uri("/robots.txt").header("Host", CUSTOMER)
                .header("Cookie", "ACCESS_TOKEN=" + validToken())
                .exchange()
                .expectStatus().isForbidden()
                .expectHeader().valueEquals("X-Robots-Tag", "noindex, nofollow");

        assertThat(ARRIVED).isEmpty();
    }

    @Test
    void 모든_호스트에서_비인증_CSP_위반_리포트는_204를_반환하고_백엔드에_닿지_않는다() {
        String report = """
                {"csp-report":{"document-uri":"https://www.posselect.com/","violated-directive":"script-src","blocked-uri":"http://evil.example/x.js"}}
                """;
        for (String host : List.of(WWW, CUSTOMER, PRODUCT, ADMIN, PARTNER, "keycloak.posselect.com")) {
            client.post().uri("/api/csp-report")
                    .header("Host", host)
                    .header("Content-Type", "application/csp-report")
                    .bodyValue(report)
                    .exchange()
                    .expectStatus().isNoContent();
        }

        assertThat(ARRIVED).isEmpty();
    }

    @Test
    void CSP_위반_리포트가_16KB를_초과하면_413이고_잘못된_JSON이면_400이다() {
        String oversized = "{\"csp-report\":{\"blocked-uri\":\"" + "x".repeat(17_000) + "\"}}";
        client.post().uri("/api/csp-report")
                .header("Host", WWW)
                .header("Content-Type", "application/csp-report")
                .bodyValue(oversized)
                .exchange()
                .expectStatus().isEqualTo(413);

        client.post().uri("/api/csp-report")
                .header("Host", WWW)
                .header("Content-Type", "application/csp-report")
                .bodyValue("not-json")
                .exchange()
                .expectStatus().isBadRequest();

        assertThat(ARRIVED).isEmpty();
    }

    @Test
    void 인증된_리뷰_API는_product와_customer_호스트_모두_쓰기_차단보다_먼저_product_api에_닿고_X_User_Id를_전달한다() {
        for (String host : List.of(PRODUCT, CUSTOMER)) {
            client.get().uri("/api/reviews/me").header("Host", host)
                    .header("Cookie", "ACCESS_TOKEN=" + validToken())
                    .header("X-User-Id", "attacker")
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.method").isEqualTo("GET")
                    .jsonPath("$.headers['x-test-upstream']").isEqualTo("product-api.customer.svc.cluster.local")
                    .jsonPath("$.headers['x-user-id']").isEqualTo("user-sub-1");

            client.post().uri("/api/reviews/1/report").header("Host", host)
                    .header("Cookie", "ACCESS_TOKEN=" + validToken())
                    .header("X-User-Id", "attacker")
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.method").isEqualTo("POST")
                    .jsonPath("$.headers['x-test-upstream']").isEqualTo("product-api.customer.svc.cluster.local")
                    .jsonPath("$.headers['x-user-id']").isEqualTo("user-sub-1");

            client.delete().uri("/api/reviews/1").header("Host", host)
                    .header("Cookie", "ACCESS_TOKEN=" + validToken())
                    .header("X-User-Id", "attacker")
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.method").isEqualTo("DELETE")
                    .jsonPath("$.headers['x-test-upstream']").isEqualTo("product-api.customer.svc.cluster.local")
                    .jsonPath("$.headers['x-user-id']").isEqualTo("user-sub-1");
        }
    }

    @Test
    void 비인증_리뷰_API는_customer에서는_401_JSON으로_차단되고_product에서는_신원헤더_없이_product_api로_전달된다() {
        client.get().uri("/api/reviews/me").header("Host", CUSTOMER)
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.UNAUTHORIZED)
                .expectHeader().contentTypeCompatibleWith("application/json")
                .expectHeader().valueEquals("Cache-Control", "no-store")
                .expectHeader().doesNotExist("Location")
                .expectBody()
                .jsonPath("$.status").isEqualTo(401)
                .jsonPath("$.error").isEqualTo("Unauthorized");

        client.post().uri("/api/reviews/1/report").header("Host", CUSTOMER)
                .header("Accept", "text/html")
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.UNAUTHORIZED)
                .expectHeader().contentTypeCompatibleWith("application/json")
                .expectHeader().valueEquals("Cache-Control", "no-store")
                .expectHeader().doesNotExist("Location");

        assertThat(ARRIVED).isEmpty();

        client.get().uri("/api/reviews/me").header("Host", PRODUCT)
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("product-api.customer.svc.cluster.local")
                .jsonPath("$.headers['x-user-id']").doesNotExist();

        client.post().uri("/api/reviews/1/report").header("Host", PRODUCT)
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.method").isEqualTo("POST")
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("product-api.customer.svc.cluster.local")
                .jsonPath("$.headers['x-user-id']").doesNotExist();
    }

    @Test
    void 인증된_1대1문의_API는_customer_호스트에서_쓰기_차단보다_먼저_auth_api에_닿고_신원헤더를_전달한다() {
        String token = validToken();
        client.get().uri("/api/inquiries/me").header("Host", CUSTOMER)
                .header("Cookie", "ACCESS_TOKEN=" + token)
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.method").isEqualTo("GET")
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("auth-api.customer.svc.cluster.local")
                .jsonPath("$.headers['x-user-id']").isEqualTo("user-sub-1")
                .jsonPath("$.headers['authorization']").isEqualTo("Bearer " + token);

        client.post().uri("/api/inquiries").header("Host", CUSTOMER)
                .header("Cookie", "ACCESS_TOKEN=" + token)
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.method").isEqualTo("POST")
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("auth-api.customer.svc.cluster.local")
                .jsonPath("$.headers['x-user-id']").isEqualTo("user-sub-1")
                .jsonPath("$.headers['authorization']").isEqualTo("Bearer " + token);
    }

    @Test
    void 비인증_1대1문의_API는_customer_호스트에서_401_JSON으로_차단된다() {
        client.get().uri("/api/inquiries/me").header("Host", CUSTOMER)
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.UNAUTHORIZED)
                .expectHeader().contentTypeCompatibleWith("application/json")
                .expectHeader().valueEquals("Cache-Control", "no-store")
                .expectHeader().doesNotExist("Location")
                .expectBody()
                .jsonPath("$.status").isEqualTo(401)
                .jsonPath("$.error").isEqualTo("Unauthorized");

        client.post().uri("/api/inquiries").header("Host", CUSTOMER)
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.UNAUTHORIZED)
                .expectHeader().contentTypeCompatibleWith("application/json")
                .expectHeader().valueEquals("Cache-Control", "no-store")
                .expectHeader().doesNotExist("Location");

        assertThat(ARRIVED).isEmpty();
    }

    @Test
    void 비인증_인증에러_페이지는_로그인_302_없이_customer_front에_닿고_위조_신원_헤더는_제거된다() {
        // gateway#398: 소셜 로그인 콜백 실패 시 /auth/error?reason=... 로 리다이렉트된 비인증 사용자가
        // 다시 /login으로 302 루프에 빠지지 않고 customer-front의 에러 화면을 볼 수 있어야 한다.
        client.get().uri("/auth/error?reason=token_exchange_failed").header("Host", CUSTOMER)
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.method").isEqualTo("GET")
                .jsonPath("$.path").isEqualTo("/auth/error?reason=token_exchange_failed")
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("customer-front.customer.svc.cluster.local")
                .jsonPath("$.headers['x-user-id']").doesNotExist();
    }

    @Test
    void 브라우저_HTML_요청의_서킷브레이커_폴백은_503_브랜드_HTML을_반환한다() {
        client.get().uri("/fallback")
                .header("Host", WWW)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectHeader().contentTypeCompatibleWith("text/html")
                .expectBody(String.class)
                .value(body -> assertThat(body)
                        .contains("PosSelect")
                        .contains("503")
                        .contains("#234e95")
                        .contains("홈으로 이동")
                        .doesNotContain("Exception")
                        .doesNotContain("svc.cluster.local"));
    }

    @Test
    void JSON_또는_기본_요청의_서킷브레이커_폴백은_기존_503_JSON을_유지한다() {
        client.get().uri("/fallback")
                .header("Host", WWW)
                .header("Accept", "application/json")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectHeader().contentTypeCompatibleWith("application/json")
                .expectBody()
                .jsonPath("$.status").isEqualTo(503)
                .jsonPath("$.error").isEqualTo("Service Unavailable")
                .jsonPath("$.message").isEqualTo("일시적인 장애가 발생했습니다. (Service Unavailable)");

        client.get().uri("/fallback")
                .header("Host", WWW)
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
                .expectHeader().contentTypeCompatibleWith("application/json")
                .expectBody()
                .jsonPath("$.status").isEqualTo(503);
    }

    @Test
    void 매칭되지_않는_호스트는_브라우저에_404_브랜드_HTML을_API에는_정제된_JSON을_반환한다() {
        client.get().uri("/missing-page")
                .header("Host", "unknown.posselect.com")
                .header("Accept", "text/html,application/xhtml+xml")
                .exchange()
                .expectStatus().isNotFound()
                .expectHeader().contentTypeCompatibleWith("text/html")
                .expectBody(String.class)
                .value(body -> assertThat(body)
                        .contains("PosSelect")
                        .contains("404")
                        .contains("페이지를 찾을 수 없습니다")
                        .doesNotContain("NoResourceFoundException")
                        .doesNotContain("ResponseStatusException"));

        client.get().uri("/api/missing")
                .header("Host", "unknown.posselect.com")
                .header("Accept", "text/html,application/json")
                .exchange()
                .expectStatus().isNotFound()
                .expectHeader().contentTypeCompatibleWith("application/json")
                .expectBody()
                .jsonPath("$.status").isEqualTo(404)
                .jsonPath("$.error").isEqualTo("Not Found")
                .jsonPath("$.message").isNotEmpty();
    }

    @Test
    void 업스트림_연결_실패시_브라우저에_502_브랜드_HTML을_반환하고_내부_호스트를_노출하지_않는다() {
        client.get().uri("/simulate-connect-refused")
                .header("Host", WWW)
                .header("Accept", "text/html")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.BAD_GATEWAY)
                .expectHeader().contentTypeCompatibleWith("text/html")
                .expectBody(String.class)
                .value(body -> assertThat(body)
                        .contains("PosSelect")
                        .contains("502")
                        .doesNotContain("127.0.0.1")
                        .doesNotContain("ConnectException")
                        .doesNotContain("svc.cluster.local"));
    }

    @Test
    void 게이트웨이_쓰기_차단_403은_브라우저_HTML_요청에_브랜드_에러_페이지를_반환한다() {
        client.post().uri("/some/page")
                .header("Host", WWW)
                .header("Accept", "text/html,application/xhtml+xml")
                .exchange()
                .expectStatus().isForbidden()
                .expectHeader().contentTypeCompatibleWith("text/html")
                .expectBody(String.class)
                .value(body -> assertThat(body)
                        .contains("PosSelect")
                        .contains("403")
                        .contains("접근 권한이 없습니다"));
    }

    @Test
    void 업스트림_프론트엔드의_HTML_404_응답은_덮어쓰지_않고_그대로_통과한다() {
        client.get().uri("/upstream-html-404")
                .header("Host", WWW)
                .header("Accept", "text/html,application/xhtml+xml")
                .exchange()
                .expectStatus().isNotFound()
                .expectHeader().contentTypeCompatibleWith("text/html")
                .expectBody(String.class)
                .isEqualTo("<!DOCTYPE html><html><body>Next.js custom not-found.tsx</body></html>");
    }

    @Test
    void 레거시_leedohyun_쇼핑몰_호스트는_경로와_쿼리를_유지한_채_301_리다이렉트된다() {
        Map<String, String> redirects = Map.of(
                "customer.leedohyun.com", "customer.posselect.com",
                "home.leedohyun.com", "www.posselect.com",
                "product.leedohyun.com", "product.posselect.com",
                "admin.leedohyun.com", "admin.posselect.com",
                "keycloak.leedohyun.com", "keycloak.posselect.com");

        redirects.forEach((legacyHost, canonicalHost) -> client.get()
                .uri("/some/path?foo=bar&baz=1")
                .header("Host", legacyHost)
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.MOVED_PERMANENTLY)
                .expectHeader().valueEquals("Location", "https://" + canonicalHost + "/some/path?foo=bar&baz=1"));

        assertThat(ARRIVED).isEmpty();
    }

    @Test
    void 큰_JSON_응답은_Accept_Encoding_gzip_요청에_gzip으로_압축된다() {
        ConnectionProvider connections = ConnectionProvider.create("gzip-test", 2);
        try {
            HttpClient http = HttpClient.create(connections).compress(false).baseUrl("http://localhost:" + port);
            String encoding = http.headers(h -> {
                        h.set("Host", PRODUCT);
                        h.set("Accept-Encoding", "gzip");
                    })
                    .get()
                    .uri("/api/products/large-json")
                    .responseSingle((response, body) -> body.asByteArray()
                            .thenReturn(response.responseHeaders().get("Content-Encoding")))
                    .block(Duration.ofSeconds(10));

            assertThat(encoding).isEqualTo("gzip");
        } finally {
            connections.dispose();
        }
    }

    @Test
    void 인증된_장바구니_담기는_customer_호스트에서_차단되지_않고_X_User_Id와_함께_product_api로_전달된다() {
        client.post().uri("/api/cart/items").header("Host", CUSTOMER)
                .header("Cookie", "ACCESS_TOKEN=" + validToken())
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.method").isEqualTo("POST")
                .jsonPath("$.path").isEqualTo("/api/cart/items")
                .jsonPath("$.headers['x-test-upstream']").isEqualTo("product-api.customer.svc.cluster.local")
                .jsonPath("$.headers['x-user-id']").isEqualTo("user-sub-1")
                .jsonPath("$.headers['x-channel']").isEqualTo("1");
    }

    @Test
    void 비인증_장바구니_담기는_customer_호스트에서_리다이렉트_없이_401_JSON을_반환한다() {
        client.post().uri("/api/cart/items").header("Host", CUSTOMER)
                .header("Accept", "text/html")
                .header("X-User-Id", "attacker")
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.UNAUTHORIZED)
                .expectHeader().contentTypeCompatibleWith("application/json")
                .expectHeader().valueEquals("Cache-Control", "no-store")
                .expectHeader().doesNotExist("Location")
                .expectBody()
                .jsonPath("$.status").isEqualTo(401)
                .jsonPath("$.error").isEqualTo("Unauthorized");

        assertThat(ARRIVED).isEmpty();
    }

    @Test
    void product_호스트의_상품_QNA와_재입고_알림_조회는_인증_여부와_관계없이_product_api로_라우팅된다() {
        String token = validToken();
        for (String path : List.of("/api/products/1/questions", "/api/questions/me", "/api/restock-alerts/products/1")) {
            client.get().uri(path).header("Host", PRODUCT)
                    .header("Cookie", "ACCESS_TOKEN=" + token)
                    .header("X-User-Id", "attacker")
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.method").isEqualTo("GET")
                    .jsonPath("$.path").isEqualTo(path)
                    .jsonPath("$.headers['x-test-upstream']").isEqualTo("product-api.customer.svc.cluster.local")
                    .jsonPath("$.headers['x-user-id']").isEqualTo("user-sub-1");

            client.get().uri(path).header("Host", PRODUCT)
                    .header("X-User-Id", "attacker")
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    .jsonPath("$.method").isEqualTo("GET")
                    .jsonPath("$.path").isEqualTo(path)
                    .jsonPath("$.headers['x-test-upstream']").isEqualTo("product-api.customer.svc.cluster.local")
                    .jsonPath("$.headers['x-user-id']").doesNotExist();
        }
    }
}
