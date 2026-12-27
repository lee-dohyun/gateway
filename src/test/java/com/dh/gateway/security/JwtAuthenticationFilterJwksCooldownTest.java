package com.dh.gateway.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/**
 * gateway#443 - 미등록 kid 반복 요청이 Keycloak JWKS 엔드포인트를 무제한 두드리지 못하게
 * 30초 재조회 제한·전체 JWKSet 캐시·kid 누락 가드를 검증한다.
 */
class JwtAuthenticationFilterJwksCooldownTest {

    private static final String PROTECTED_HOST = "customer.posselect.com";
    private static final String ISSUER = "https://keycloak.posselect.com/realms/customer";
    private static RSAKey keyA;
    private static RSAKey keyB;

    @BeforeAll
    static void initKeys() throws Exception {
        keyA = new RSAKeyGenerator(2048).keyID("kid-a").generate();
        keyB = new RSAKeyGenerator(2048).keyID("kid-b").generate();
    }

    private static String signToken(RSAKey key, boolean includeKid) throws Exception {
        JWSHeader.Builder header = new JWSHeader.Builder(JWSAlgorithm.RS256);
        if (includeKid) {
            header.keyID(key.getKeyID());
        }
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject("sub-1")
                .issuer(ISSUER)
                .expirationTime(new Date(System.currentTimeMillis() + 60_000))
                .claim("email", "user@posselect.com")
                .claim("name", "tester")
                .build();
        SignedJWT jwt = new SignedJWT(header.build(), claims);
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    private JwtAuthenticationFilter newFilter(
            AtomicReference<JWKSet> currentSet,
            AtomicInteger fetches,
            AtomicReference<Instant> clock) {
        WebClient.Builder builder = WebClient.builder().exchangeFunction(req -> {
            fetches.incrementAndGet();
            String body = currentSet.get().toString();
            return Mono.just(ClientResponse.create(HttpStatus.OK)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body(body)
                    .build());
        });
        GatewaySecurityProperties props = new GatewaySecurityProperties();
        props.setProtectedHosts(List.of(PROTECTED_HOST));
        props.setLoginUrl("https://" + PROTECTED_HOST + "/login");
        props.setKeycloakRealmUrl("http://keycloak.local/realms/customer");
        props.setKeycloakIssuer(ISSUER);
        return new JwtAuthenticationFilter(builder, props, Duration.ofSeconds(30), clock::get);
    }

    private MockServerWebExchange exchangeWithToken(String token) {
        return MockServerWebExchange.from(
                MockServerHttpRequest.get("https://" + PROTECTED_HOST + "/mypage")
                        .header(HttpHeaders.ACCEPT, "text/html,application/xhtml+xml")
                        .cookie(new HttpCookie("ACCESS_TOKEN", token)));
    }

    @Test
    void 동일_kid_반복_요청과_쿨다운_내_미등록_kid_폭주는_재조회하지_않는다() throws Exception {
        AtomicReference<JWKSet> jwks = new AtomicReference<>(new JWKSet(keyA.toPublicJWK()));
        AtomicInteger fetches = new AtomicInteger();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-24T00:00:00Z"));
        JwtAuthenticationFilter filter = newFilter(jwks, fetches, now);
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        when(chain.filter(any())).thenReturn(Mono.empty());

        String validToken = signToken(keyA, true);
        StepVerifier.create(filter.filter(exchangeWithToken(validToken), chain)).verifyComplete();
        StepVerifier.create(filter.filter(exchangeWithToken(validToken), chain)).verifyComplete();
        assertThat(fetches.get()).isEqualTo(1);
        verify(chain, times(2)).filter(any());

        for (int i = 0; i < 50; i++) {
            RSAKey forgedKey = new RSAKeyGenerator(2048).keyID("forged-" + i).generate();
            MockServerWebExchange forgedExchange = exchangeWithToken(signToken(forgedKey, true));
            StepVerifier.create(filter.filter(forgedExchange, chain)).verifyComplete();
            assertThat(forgedExchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FOUND);
        }
        assertThat(fetches.get()).isEqualTo(1);
    }

    @Test
    void 쿨다운_경과_후_회전된_kid_요청은_1회_재조회하여_통과한다() throws Exception {
        AtomicReference<JWKSet> jwks = new AtomicReference<>(new JWKSet(keyA.toPublicJWK()));
        AtomicInteger fetches = new AtomicInteger();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-24T00:00:00Z"));
        JwtAuthenticationFilter filter = newFilter(jwks, fetches, now);
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        when(chain.filter(any())).thenReturn(Mono.empty());

        StepVerifier.create(filter.filter(exchangeWithToken(signToken(keyA, true)), chain)).verifyComplete();
        assertThat(fetches.get()).isEqualTo(1);

        jwks.set(new JWKSet(List.of(keyA.toPublicJWK(), keyB.toPublicJWK())));
        now.set(now.get().plusSeconds(31));

        MockServerWebExchange rotated = exchangeWithToken(signToken(keyB, true));
        StepVerifier.create(filter.filter(rotated, chain)).verifyComplete();
        assertThat(fetches.get()).isEqualTo(2);
        verify(chain, times(2)).filter(any());
    }

    @Test
    void kid_없는_토큰은_JWKS_조회_없이_302_리다이렉트된다() throws Exception {
        AtomicReference<JWKSet> jwks = new AtomicReference<>(new JWKSet(keyA.toPublicJWK()));
        AtomicInteger fetches = new AtomicInteger();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-24T00:00:00Z"));
        JwtAuthenticationFilter filter = newFilter(jwks, fetches, now);
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        when(chain.filter(any())).thenReturn(Mono.empty());

        MockServerWebExchange noKid = exchangeWithToken(signToken(keyA, false));
        StepVerifier.create(filter.filter(noKid, chain)).verifyComplete();
        assertThat(noKid.getResponse().getStatusCode()).isEqualTo(HttpStatus.FOUND);
        assertThat(fetches.get()).isEqualTo(0);
    }

    @Test
    void 첫_조회가_실패하면_0_5초_안에는_재조회하지_않고_1초_뒤_재조회해_키를_돌려준다() throws Exception {
        AtomicInteger fetches = new AtomicInteger();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-27T00:00:00Z"));
        String validBody = new JWKSet(keyA.toPublicJWK()).toString();
        WebClient.Builder builder = WebClient.builder().exchangeFunction(req -> {
            if (fetches.incrementAndGet() == 1) {
                return Mono.error(new RuntimeException("keycloak unreachable"));
            }
            return Mono.just(ClientResponse.create(HttpStatus.OK)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body(validBody)
                    .build());
        });
        GatewaySecurityProperties props = new GatewaySecurityProperties();
        props.setProtectedHosts(List.of(PROTECTED_HOST));
        props.setLoginUrl("https://" + PROTECTED_HOST + "/login");
        props.setKeycloakRealmUrl("http://keycloak.local/realms/customer");
        props.setKeycloakIssuer(ISSUER);
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(builder, props, Duration.ofSeconds(30), now::get);
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        when(chain.filter(any())).thenReturn(Mono.empty());
        String token = signToken(keyA, true);

        // 1차: 실패 → 302
        MockServerWebExchange first = exchangeWithToken(token);
        StepVerifier.create(filter.filter(first, chain)).verifyComplete();
        assertThat(first.getResponse().getStatusCode()).isEqualTo(HttpStatus.FOUND);
        assertThat(fetches.get()).isEqualTo(1);

        // 0.5초 뒤: 짧은 실패 백오프 구간 → 재조회 없이 거부
        now.set(now.get().plusMillis(500));
        MockServerWebExchange tooSoon = exchangeWithToken(token);
        StepVerifier.create(filter.filter(tooSoon, chain)).verifyComplete();
        assertThat(tooSoon.getResponse().getStatusCode()).isEqualTo(HttpStatus.FOUND);
        assertThat(fetches.get()).isEqualTo(1);

        // 실패 시점 기준 1초 뒤: 재조회 성공 → 체인 통과
        now.set(now.get().plusMillis(500));
        MockServerWebExchange retry = exchangeWithToken(token);
        StepVerifier.create(filter.filter(retry, chain)).verifyComplete();
        assertThat(fetches.get()).isEqualTo(2);
        verify(chain, times(1)).filter(any());
    }

    @Test
    void 첫_조회가_파싱_오류로_실패해도_1초_뒤_재조회한다() throws Exception {
        AtomicInteger fetches = new AtomicInteger();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-27T00:00:00Z"));
        String validBody = new JWKSet(keyA.toPublicJWK()).toString();
        WebClient.Builder builder = WebClient.builder().exchangeFunction(req -> {
            String body = fetches.incrementAndGet() == 1 ? "not-json" : validBody;
            return Mono.just(ClientResponse.create(HttpStatus.OK)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body(body)
                    .build());
        });
        GatewaySecurityProperties props = new GatewaySecurityProperties();
        props.setProtectedHosts(List.of(PROTECTED_HOST));
        props.setLoginUrl("https://" + PROTECTED_HOST + "/login");
        props.setKeycloakRealmUrl("http://keycloak.local/realms/customer");
        props.setKeycloakIssuer(ISSUER);
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(builder, props, Duration.ofSeconds(30), now::get);
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        when(chain.filter(any())).thenReturn(Mono.empty());
        String token = signToken(keyA, true);

        MockServerWebExchange first = exchangeWithToken(token);
        StepVerifier.create(filter.filter(first, chain)).verifyComplete();
        assertThat(first.getResponse().getStatusCode()).isEqualTo(HttpStatus.FOUND);
        assertThat(fetches.get()).isEqualTo(1);

        now.set(now.get().plusSeconds(1));
        MockServerWebExchange retry = exchangeWithToken(token);
        StepVerifier.create(filter.filter(retry, chain)).verifyComplete();
        assertThat(fetches.get()).isEqualTo(2);
        verify(chain, times(1)).filter(any());
    }

    @Test
    void 첫_조회가_빈_응답이면_1초_뒤_재조회한다() throws Exception {
        AtomicInteger fetches = new AtomicInteger();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-27T00:00:00Z"));
        String validBody = new JWKSet(keyA.toPublicJWK()).toString();
        WebClient.Builder builder = WebClient.builder().exchangeFunction(req -> {
            if (fetches.incrementAndGet() == 1) {
                return Mono.just(ClientResponse.create(HttpStatus.OK)
                        .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .build());
            }
            return Mono.just(ClientResponse.create(HttpStatus.OK)
                    .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .body(validBody)
                    .build());
        });
        GatewaySecurityProperties props = new GatewaySecurityProperties();
        props.setProtectedHosts(List.of(PROTECTED_HOST));
        props.setLoginUrl("https://" + PROTECTED_HOST + "/login");
        props.setKeycloakRealmUrl("http://keycloak.local/realms/customer");
        props.setKeycloakIssuer(ISSUER);
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(builder, props, Duration.ofSeconds(30), now::get);
        GatewayFilterChain chain = mock(GatewayFilterChain.class);
        when(chain.filter(any())).thenReturn(Mono.empty());
        String token = signToken(keyA, true);

        MockServerWebExchange first = exchangeWithToken(token);
        StepVerifier.create(filter.filter(first, chain)).verifyComplete();
        assertThat(first.getResponse().getStatusCode()).isEqualTo(HttpStatus.FOUND);
        assertThat(fetches.get()).isEqualTo(1);

        now.set(now.get().plusSeconds(1));
        MockServerWebExchange retry = exchangeWithToken(token);
        StepVerifier.create(filter.filter(retry, chain)).verifyComplete();
        assertThat(fetches.get()).isEqualTo(2);
        verify(chain, times(1)).filter(any());
    }
}
