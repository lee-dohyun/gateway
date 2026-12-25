package com.dh.gateway.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import reactor.core.publisher.Flux;
import tools.jackson.databind.ObjectMapper;

/**
 * {@link CspReportController} 단위 테스트 (gateway#355).
 *
 * <p>레거시 {@code application/csp-report}·Reporting API {@code application/reports+json} 파싱,
 * 로그 인젝션(개행·제어문자) 제거, 16KB 초과 요청 413 차단, 잘못된 JSON 400 응답을 검증한다.
 */
class CspReportControllerTest {

    private CspReportController controller;
    private ListAppender<ILoggingEvent> logAppender;
    private Logger controllerLogger;

    @BeforeEach
    void setUp() {
        controller = new CspReportController(new ObjectMapper());
        controllerLogger = (Logger) LoggerFactory.getLogger(CspReportController.class);
        logAppender = new ListAppender<>();
        logAppender.start();
        controllerLogger.addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        controllerLogger.detachAppender(logAppender);
    }

    @Test
    void 레거시_csp_report_페이로드를_수신하면_204와_구조화_WARN_로그를_남긴다() {
        String payload = """
                {
                  "csp-report": {
                    "document-uri": "https://www.posselect.com/products/1",
                    "violated-directive": "script-src",
                    "effective-directive": "script-src",
                    "blocked-uri": "http://evil.example/a.js",
                    "source-file": "https://www.posselect.com/app.js",
                    "line-number": 42,
                    "disposition": "report"
                  }
                }
                """;
        MockServerHttpRequest request = MockServerHttpRequest
                .post("https://www.posselect.com/api/csp-report")
                .header(HttpHeaders.HOST, "www.posselect.com")
                .header(HttpHeaders.CONTENT_TYPE, "application/csp-report")
                .body(payload);

        ResponseEntity<Void> response = controller.collect(request).block();

        assertThat(response).isNotNull();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(logAppender.list).hasSize(1);
        ILoggingEvent event = logAppender.list.get(0);
        assertThat(event.getLevel()).isEqualTo(Level.WARN);
        assertThat(event.getFormattedMessage())
                .contains("CSP_VIOLATION")
                .contains("host=www.posselect.com")
                .contains("document-uri=https://www.posselect.com/products/1")
                .contains("violated-directive=script-src")
                .contains("effective-directive=script-src")
                .contains("blocked-uri=http://evil.example/a.js")
                .contains("source-file=https://www.posselect.com/app.js")
                .contains("line-number=42")
                .contains("disposition=report");
    }

    @Test
    void Reporting_API_배열_페이로드를_수신하면_204와_각_위반_로그를_남긴다() {
        String payload = """
                [
                  {
                    "type": "csp-violation",
                    "url": "https://customer.posselect.com/mypage",
                    "body": {
                      "documentURL": "https://customer.posselect.com/mypage",
                      "violatedDirective": "img-src",
                      "effectiveDirective": "img-src",
                      "blockedURL": "http://cdn.insecure/img.png",
                      "sourceFile": "https://customer.posselect.com/bundle.js",
                      "lineNumber": 17,
                      "disposition": "report"
                    }
                  }
                ]
                """;
        MockServerHttpRequest request = MockServerHttpRequest
                .post("https://customer.posselect.com/api/csp-report")
                .header(HttpHeaders.HOST, "customer.posselect.com")
                .header(HttpHeaders.CONTENT_TYPE, "application/reports+json")
                .body(payload);

        ResponseEntity<Void> response = controller.collect(request).block();

        assertThat(response).isNotNull();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(logAppender.list).hasSize(1);
        assertThat(logAppender.list.get(0).getFormattedMessage())
                .contains("CSP_VIOLATION")
                .contains("host=customer.posselect.com")
                .contains("document-uri=https://customer.posselect.com/mypage")
                .contains("effective-directive=img-src")
                .contains("blocked-uri=http://cdn.insecure/img.png")
                .contains("line-number=17");
    }

    @Test
    void 개행과_제어문자가_포함된_필드는_로그_인젝션을_막기_위해_치환된다() {
        String payload = """
                {
                  "csp-report": {
                    "document-uri": "https://www.posselect.com/a\\r\\nFAKE_LOG level=ERROR",
                    "violated-directive": "script-src\\t\\u0007",
                    "effective-directive": "script-src",
                    "blocked-uri": "http://evil.example/x\\ninjected"
                  }
                }
                """;
        MockServerHttpRequest request = MockServerHttpRequest
                .post("https://www.posselect.com/api/csp-report")
                .header(HttpHeaders.HOST, "www.posselect.com")
                .header(HttpHeaders.CONTENT_TYPE, "application/csp-report")
                .body(payload);

        ResponseEntity<Void> response = controller.collect(request).block();

        assertThat(response).isNotNull();
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(logAppender.list).hasSize(1);
        String msg = logAppender.list.get(0).getFormattedMessage();
        assertThat(msg).doesNotContain("\n").doesNotContain("\r").doesNotContain("\t").doesNotContain("\u0007");
    }

    @Test
    void Content_Length가_16KB를_초과하면_413을_반환하고_로그를_남기지_않는다() {
        String oversized = "{\"csp-report\":{\"blocked-uri\":\"" + "a".repeat(17_000) + "\"}}";
        byte[] bytes = oversized.getBytes(StandardCharsets.UTF_8);
        MockServerHttpRequest request = MockServerHttpRequest
                .post("https://www.posselect.com/api/csp-report")
                .header(HttpHeaders.HOST, "www.posselect.com")
                .header(HttpHeaders.CONTENT_TYPE, "application/csp-report")
                .header(HttpHeaders.CONTENT_LENGTH, String.valueOf(bytes.length))
                .body(oversized);

        ResponseEntity<Void> response = controller.collect(request).block();

        assertThat(response).isNotNull();
        assertThat(response.getStatusCode().value()).isEqualTo(413);
        assertThat(logAppender.list).isEmpty();
    }

    @Test
    void Content_Length_없이_청크로_16KB를_초과해도_413을_반환한다() {
        byte[] chunk = ("{\"csp-report\":{\"blocked-uri\":\"" + "b".repeat(17_000) + "\"}}")
                .getBytes(StandardCharsets.UTF_8);
        DataBuffer buf = DefaultDataBufferFactory.sharedInstance.wrap(chunk);
        MockServerHttpRequest request = MockServerHttpRequest
                .post("https://www.posselect.com/api/csp-report")
                .header(HttpHeaders.HOST, "www.posselect.com")
                .header(HttpHeaders.CONTENT_TYPE, "application/csp-report")
                .body(Flux.just(buf));

        ResponseEntity<Void> response = controller.collect(request).block();

        assertThat(response).isNotNull();
        assertThat(response.getStatusCode().value()).isEqualTo(413);
        assertThat(logAppender.list).isEmpty();
    }

    @Test
    void 잘못된_JSON이나_빈_본문은_5xx가_아니라_400을_반환한다() {
        for (String badBody : List.of("", "not-json", "{}", "[]", "{\"other\":1}")) {
            MockServerHttpRequest request = MockServerHttpRequest
                    .post("https://www.posselect.com/api/csp-report")
                    .header(HttpHeaders.HOST, "www.posselect.com")
                    .header(HttpHeaders.CONTENT_TYPE, "application/csp-report")
                    .body(badBody);

            ResponseEntity<Void> response = controller.collect(request).block();

            assertThat(response).isNotNull();
            assertThat(response.getStatusCode()).as("body=%s", badBody).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(logAppender.list).isEmpty();
    }

    private static final String SIMPLE_LEGACY_REPORT = """
            {"csp-report":{"document-uri":"https://www.posselect.com/","violated-directive":"script-src","blocked-uri":"http://evil.example/a.js"}}
            """;

    @Test
    void 동일_IP에서_분당_30건_초과_리포트는_204를_유지하고_WARN_로깅만_억제한다() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        CspReportController throttled = new CspReportController(new ObjectMapper(), clock::get);

        for (int i = 0; i < 35; i++) {
            MockServerHttpRequest request = MockServerHttpRequest
                    .post("https://www.posselect.com/api/csp-report")
                    .header(HttpHeaders.HOST, "www.posselect.com")
                    .header(HttpHeaders.CONTENT_TYPE, "application/csp-report")
                    .header("X-Forwarded-For", "198.51.100.10")
                    .body(SIMPLE_LEGACY_REPORT);

            ResponseEntity<Void> response = throttled.collect(request).block();
            assertThat(response).isNotNull();
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        }

        assertThat(logAppender.list).hasSize(CspReportController.MAX_LOGGED_REPORTS_PER_WINDOW);

        // 1분 경과 후 윈도우가 초기화되어 로깅이 재개되고 만료 엔트리가 정리된다.
        clock.addAndGet(CspReportController.RATE_LIMIT_WINDOW.toMillis());
        MockServerHttpRequest afterWindow = MockServerHttpRequest
                .post("https://www.posselect.com/api/csp-report")
                .header(HttpHeaders.HOST, "www.posselect.com")
                .header(HttpHeaders.CONTENT_TYPE, "application/csp-report")
                .header("X-Forwarded-For", "198.51.100.10")
                .body(SIMPLE_LEGACY_REPORT);

        assertThat(throttled.collect(afterWindow).block().getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(logAppender.list).hasSize(CspReportController.MAX_LOGGED_REPORTS_PER_WINDOW + 1);
    }

    @Test
    void X_Forwarded_For_앞부분을_위조해도_마지막_IP가_같으면_제한을_우회할_수_없다() {
        AtomicLong clock = new AtomicLong(2_000_000L);
        CspReportController throttled = new CspReportController(new ObjectMapper(), clock::get);

        for (int i = 0; i < 32; i++) {
            MockServerHttpRequest request = MockServerHttpRequest
                    .post("https://www.posselect.com/api/csp-report")
                    .header(HttpHeaders.HOST, "www.posselect.com")
                    .header(HttpHeaders.CONTENT_TYPE, "application/csp-report")
                    .header("X-Forwarded-For", "203.0.113." + i + ", 198.51.100.77")
                    .body(SIMPLE_LEGACY_REPORT);
            assertThat(throttled.collect(request).block().getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        }
        assertThat(logAppender.list).hasSize(CspReportController.MAX_LOGGED_REPORTS_PER_WINDOW);

        // 다른 마지막 IP 는 별도 버킷으로 정상 로깅된다.
        MockServerHttpRequest otherIp = MockServerHttpRequest
                .post("https://www.posselect.com/api/csp-report")
                .header(HttpHeaders.HOST, "www.posselect.com")
                .header(HttpHeaders.CONTENT_TYPE, "application/csp-report")
                .header("X-Forwarded-For", "198.51.100.88")
                .body(SIMPLE_LEGACY_REPORT);
        assertThat(throttled.collect(otherIp).block().getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(logAppender.list).hasSize(CspReportController.MAX_LOGGED_REPORTS_PER_WINDOW + 1);
    }

    @Test
    void remoteAddress가_null이거나_unresolved여도_예외_없이_처리한다() {
        AtomicLong clock = new AtomicLong(3_000_000L);
        CspReportController throttled = new CspReportController(new ObjectMapper(), clock::get);

        MockServerHttpRequest nullRemote = MockServerHttpRequest
                .post("https://www.posselect.com/api/csp-report")
                .header(HttpHeaders.HOST, "www.posselect.com")
                .header(HttpHeaders.CONTENT_TYPE, "application/csp-report")
                .body(SIMPLE_LEGACY_REPORT);
        assertThat(throttled.collect(nullRemote).block().getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        MockServerHttpRequest unresolvedRemote = MockServerHttpRequest
                .post("https://www.posselect.com/api/csp-report")
                .header(HttpHeaders.HOST, "www.posselect.com")
                .header(HttpHeaders.CONTENT_TYPE, "application/csp-report")
                .remoteAddress(InetSocketAddress.createUnresolved("proxy-host", 12345))
                .body(SIMPLE_LEGACY_REPORT);
        assertThat(throttled.collect(unresolvedRemote).block().getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(logAppender.list).hasSize(2);
    }

    @Test
    void Reporting_API_배치도_항목별로_분당_30건_한도를_적용한다() {
        AtomicLong clock = new AtomicLong(4_000_000L);
        CspReportController throttled = new CspReportController(new ObjectMapper(), clock::get);

        String entry = """
                {"type":"csp-violation","url":"https://www.posselect.com/","body":{"effectiveDirective":"script-src","blockedURL":"http://evil.example/a.js"}}""";
        String batch = "[" + String.join(",", java.util.Collections.nCopies(20, entry)) + "]";

        for (int i = 0; i < 2; i++) {
            MockServerHttpRequest request = MockServerHttpRequest
                    .post("https://www.posselect.com/api/csp-report")
                    .header(HttpHeaders.HOST, "www.posselect.com")
                    .header(HttpHeaders.CONTENT_TYPE, "application/reports+json")
                    .header("X-Forwarded-For", "198.51.100.99")
                    .body(batch);
            assertThat(throttled.collect(request).block().getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        }

        // 배치 20건 x 2회 = 40건 요청이지만 30건만 로깅된다.
        assertThat(logAppender.list).hasSize(CspReportController.MAX_LOGGED_REPORTS_PER_WINDOW);
    }
}
