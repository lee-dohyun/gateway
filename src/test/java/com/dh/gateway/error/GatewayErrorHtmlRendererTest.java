package com.dh.gateway.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

class GatewayErrorHtmlRendererTest {

    @Test
    void wantsHtml_returnsTrueForBrowserHtmlAcceptOnPagePath() {
        MockServerHttpRequest request = MockServerHttpRequest.get("https://www.posselect.com/missing")
                .header(HttpHeaders.ACCEPT, "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .build();

        assertThat(GatewayErrorHtmlRenderer.wantsHtml(request)).isTrue();
    }

    @Test
    void wantsHtml_returnsFalseWhenAcceptHeaderIsMissingOrWildcardOrJson() {
        MockServerHttpRequest noAccept = MockServerHttpRequest.get("https://www.posselect.com/missing").build();
        MockServerHttpRequest wildcard = MockServerHttpRequest.get("https://www.posselect.com/missing")
                .header(HttpHeaders.ACCEPT, "*/*")
                .build();
        MockServerHttpRequest json = MockServerHttpRequest.get("https://www.posselect.com/missing")
                .header(HttpHeaders.ACCEPT, "application/json")
                .build();
        MockServerHttpRequest zeroQualityHtml = MockServerHttpRequest.get("https://www.posselect.com/missing")
                .header(HttpHeaders.ACCEPT, "text/html;q=0, application/json")
                .build();

        assertThat(GatewayErrorHtmlRenderer.wantsHtml(noAccept)).isFalse();
        assertThat(GatewayErrorHtmlRenderer.wantsHtml(wildcard)).isFalse();
        assertThat(GatewayErrorHtmlRenderer.wantsHtml(json)).isFalse();
        assertThat(GatewayErrorHtmlRenderer.wantsHtml(zeroQualityHtml)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/api/products",
            "/api/auth/login",
            "/api",
            "/robots.txt",
            "/sitemap.xml",
            "/actuator/health",
            "/actuator/prometheus",
            "/health",
            "/health/liveness"
    })
    void wantsHtml_returnsFalseForExcludedPathsEvenWithHtmlAccept(String path) {
        MockServerHttpRequest request = MockServerHttpRequest.get("https://www.posselect.com" + path)
                .header(HttpHeaders.ACCEPT, "text/html,application/xhtml+xml")
                .build();

        assertThat(GatewayErrorHtmlRenderer.wantsHtml(request)).isFalse();
    }

    @Test
    void wantsHtml_returnsFalseWhenOriginalForwardedGatewayUriWasApiPath() {
        MockServerHttpRequest forwarded = MockServerHttpRequest.get("https://product.posselect.com/fallback")
                .header(HttpHeaders.ACCEPT, "text/html,application/xhtml+xml")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(forwarded);
        Set<URI> originalUrls = new LinkedHashSet<>();
        originalUrls.add(URI.create("https://product.posselect.com/api/products/1"));
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ORIGINAL_REQUEST_URL_ATTR, originalUrls);

        assertThat(GatewayErrorHtmlRenderer.wantsHtml(exchange)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 404, 429, 500, 502, 503, 504})
    void render_producesBrandedPosSelectHtmlForAllSupportedStatuses(int status) {
        String html = GatewayErrorHtmlRenderer.render(status);

        assertThat(html)
                .contains("<!DOCTYPE html>")
                .contains("<html lang=\"ko\">")
                .contains("PosSelect")
                .contains(String.valueOf(status))
                .contains("#f2f2f3")
                .contains("#1d1f20")
                .contains("#234e95")
                .contains("이전 페이지")
                .contains("홈으로 이동")
                .contains("https://www.posselect.com")
                .doesNotContain("Exception")
                .doesNotContain("svc.cluster.local");
    }

    @Test
    void renderJson_producesSanitizedJsonWithoutInternalDetails() {
        String json = GatewayErrorHtmlRenderer.renderJson(502);

        assertThat(json)
                .contains("\"status\":502")
                .contains("\"error\":\"Bad Gateway\"")
                .contains("\"message\":")
                .doesNotContain("Exception")
                .doesNotContain("svc.cluster.local");
    }
}
