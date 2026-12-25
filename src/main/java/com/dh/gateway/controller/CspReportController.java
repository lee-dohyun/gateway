package com.dh.gateway.controller;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 전 도메인 공통 CSP 위반 리포트 수집 엔드포인트 (gateway#355).
 *
 * <p>{@code RequestMappingHandlerMapping}(order 0)이 {@code RoutePredicateHandlerMapping}(order 1)보다
 * 먼저 매칭되므로, 호스트별 쓰기 차단 라우트({@code *-block-write})나 리다이렉트·백엔드 프록시를 거치지 않고
 * 게이트웨이에서 직접 수신한다. 동일 출처 {@code report-uri /api/csp-report} 로 보낼 수 있어
 * CORS 프리플라이트 없이 모든 {@code *.posselect.com}·{@code *.leedohyun.com} 도메인의 위반을 모은다.
 *
 * <p>안전장치:
 * <ul>
 *   <li>요청 본문 최대 16KB 제한({@code Content-Length} 선검사 + {@link DataBufferUtils#join} 상한) — 초과 시 413.</li>
 *   <li>Reporting API 배열 배치는 요청당 최대 20건으로 제한해 단일 요청 로그 폭주를 막는다.</li>
 *   <li>IP 별 분당 30건 초과 시 {@code WARN CSP_VIOLATION} 로깅을 억제하고 204 는 유지한다(gateway#460).</li>
 *   <li>추적 맵은 최대 10,000 IP 로 제한하고 만료 엔트리를 정리해 메모리 무제한 증가를 방지한다.</li>
 *   <li>모든 로그 필드에서 개행·제어문자를 제거하고 길이를 512자로 잘라 로그 인젝션과 과대 로그를 방지한다.</li>
 *   <li>유효 리포트는 204, 잘못된 본문은 400을 반환하며 5xx를 노출하지 않는다.</li>
 * </ul>
 *
 * @author lee-dohyun
 * @since 2026-12-25
 * @see <a href="https://github.com/lee-dohyun/gateway/issues/460">gateway#460</a>
 */
@RestController
public class CspReportController {

    private static final Logger logger = LoggerFactory.getLogger(CspReportController.class);
    static final int MAX_BODY_BYTES = 16 * 1024;
    static final int MAX_LOGGED_REPORTS_PER_WINDOW = 30;
    static final Duration RATE_LIMIT_WINDOW = Duration.ofMinutes(1);
    static final int MAX_TRACKED_IPS = 10_000;
    private static final int MAX_FIELD_LENGTH = 512;
    private static final int MAX_REPORTS_PER_BATCH = 20;
    private static final String EMPTY_MARKER = "-";

    private static final class WindowCounter {
        long windowStartEpochMs;
        int count;

        WindowCounter(long windowStartEpochMs, int count) {
            this.windowStartEpochMs = windowStartEpochMs;
            this.count = count;
        }
    }

    private final ObjectMapper objectMapper;
    private final LongSupplier clockMillis;
    private final ConcurrentHashMap<String, WindowCounter> ipCounters = new ConcurrentHashMap<>();
    private final AtomicLong lastCleanupEpochMs = new AtomicLong(0);

    @Autowired
    public CspReportController(ObjectMapper objectMapper) {
        this(objectMapper, System::currentTimeMillis);
    }

    /** 테스트용 생성자: 시계를 주입해 분당 로깅 제한·윈도우 롤오버를 결정적으로 검증한다(gateway#460). */
    CspReportController(ObjectMapper objectMapper, LongSupplier clockMillis) {
        this.objectMapper = objectMapper;
        this.clockMillis = clockMillis;
    }

    @PostMapping("/api/csp-report")
    public Mono<ResponseEntity<Void>> collect(ServerHttpRequest request) {
        long contentLength = request.getHeaders().getContentLength();
        if (contentLength > MAX_BODY_BYTES) {
            return Mono.just(ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).build());
        }

        String host = sanitize(request.getURI().getHost());
        String clientIp = resolveClientIp(request);
        return DataBufferUtils.join(request.getBody(), MAX_BODY_BYTES)
                .map(buffer -> {
                    try {
                        byte[] bytes = new byte[buffer.readableByteCount()];
                        buffer.read(bytes);
                        return processBody(host, clientIp, bytes);
                    } finally {
                        DataBufferUtils.release(buffer);
                    }
                })
                .switchIfEmpty(Mono.just(ResponseEntity.badRequest().build()))
                .onErrorResume(DataBufferLimitException.class,
                        ex -> Mono.just(ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).build()))
                .onErrorResume(ex -> {
                    logger.debug("CSP report processing failed: {}", sanitize(ex.getMessage()));
                    return Mono.just(ResponseEntity.badRequest().build());
                });
    }

    private ResponseEntity<Void> processBody(String host, String clientIp, byte[] bytes) {
        if (bytes.length == 0) {
            return ResponseEntity.badRequest().build();
        }

        JsonNode root;
        try {
            root = objectMapper.readTree(bytes);
        } catch (JacksonException ex) {
            return ResponseEntity.badRequest().build();
        }

        if (root == null || root.isNull()) {
            return ResponseEntity.badRequest().build();
        }

        // 레거시 application/csp-report: {"csp-report": {...}}
        if (root.isObject() && root.path("csp-report").isObject()) {
            if (tryAcquireLogSlot(clientIp)) {
                logLegacyReport(host, root.path("csp-report"));
            }
            return ResponseEntity.noContent().build();
        }

        // Reporting API application/reports+json: [{"type":"csp-violation","url":"...","body":{...}}]
        if (root.isArray()) {
            int accepted = 0;
            int limit = Math.min(root.size(), MAX_REPORTS_PER_BATCH);
            for (int i = 0; i < limit; i++) {
                JsonNode entry = root.get(i);
                if (entry != null && entry.isObject()) {
                    if (tryAcquireLogSlot(clientIp)) {
                        logReportingApiEntry(host, entry);
                    }
                    accepted++;
                }
            }
            return accepted > 0
                    ? ResponseEntity.noContent().build()
                    : ResponseEntity.badRequest().build();
        }

        return ResponseEntity.badRequest().build();
    }

    /**
     * 클라이언트 IP 별 고정 윈도우(분당 30건) 로깅 슬롯을 확보한다.
     *
     * <p>Loki 로그 폭주를 막기 위해 한도를 넘어도 429 대신 204 를 유지한 채 WARN 로깅만 억제한다.
     * 맵 크기가 상한({@value #MAX_TRACKED_IPS})에 도달하면 만료 엔트리를 정리하고, 여전히 가득 차면
     * 신규 IP 로깅을 억제해 메모리 고갈을 방지한다.
     */
    private boolean tryAcquireLogSlot(String clientIp) {
        long now = clockMillis.getAsLong();
        long windowMs = RATE_LIMIT_WINDOW.toMillis();
        long lastCleanup = lastCleanupEpochMs.get();
        if (now - lastCleanup >= windowMs && lastCleanupEpochMs.compareAndSet(lastCleanup, now)) {
            evictExpired(now, windowMs);
        }

        if (!ipCounters.containsKey(clientIp) && ipCounters.size() >= MAX_TRACKED_IPS) {
            evictExpired(now, windowMs);
            if (ipCounters.size() >= MAX_TRACKED_IPS) {
                return false;
            }
        }

        boolean[] allowed = {false};
        ipCounters.compute(clientIp, (ip, counter) -> {
            if (counter == null || now - counter.windowStartEpochMs >= windowMs) {
                allowed[0] = true;
                return new WindowCounter(now, 1);
            }
            if (counter.count < MAX_LOGGED_REPORTS_PER_WINDOW) {
                counter.count++;
                allowed[0] = true;
            }
            return counter;
        });
        return allowed[0];
    }

    private void evictExpired(long now, long windowMs) {
        ipCounters.entrySet().removeIf(entry -> now - entry.getValue().windowStartEpochMs >= windowMs);
    }

    /**
     * Traefik 단일 프록시 홉 신뢰 모델에 맞춰 {@code X-Forwarded-For} 의 마지막 IP 를 우선 사용하고,
     * 없으면 {@code remoteAddress} 로 폴백한다(unresolved/null 안전).
     */
    private String resolveClientIp(ServerHttpRequest request) {
        String xff = request.getHeaders().getFirst("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int lastComma = xff.lastIndexOf(',');
            String candidate = (lastComma >= 0 ? xff.substring(lastComma + 1) : xff).trim();
            if (!candidate.isEmpty()) {
                return sanitize(candidate);
            }
        }
        InetSocketAddress remoteAddress = request.getRemoteAddress();
        if (remoteAddress == null) {
            return "unknown";
        }
        if (remoteAddress.getAddress() != null) {
            return sanitize(remoteAddress.getAddress().getHostAddress());
        }
        return remoteAddress.getHostString() != null ? sanitize(remoteAddress.getHostString()) : "unknown";
    }

    int trackedIpCount() {
        return ipCounters.size();
    }

    private void logLegacyReport(String host, JsonNode report) {
        logViolation(
                host,
                firstText(report, "document-uri"),
                firstText(report, "violated-directive"),
                firstText(report, "effective-directive"),
                firstText(report, "blocked-uri"),
                firstText(report, "source-file"),
                firstText(report, "line-number"),
                firstText(report, "disposition"));
    }

    private void logReportingApiEntry(String host, JsonNode entry) {
        JsonNode body = entry.path("body").isObject() ? entry.path("body") : entry;
        String documentUri = firstText(body, "documentURL", "document-uri");
        if (EMPTY_MARKER.equals(documentUri)) {
            documentUri = firstText(entry, "url");
        }
        logViolation(
                host,
                documentUri,
                firstText(body, "violatedDirective", "violated-directive"),
                firstText(body, "effectiveDirective", "effective-directive"),
                firstText(body, "blockedURL", "blocked-uri"),
                firstText(body, "sourceFile", "source-file"),
                firstText(body, "lineNumber", "line-number"),
                firstText(body, "disposition"));
    }

    private void logViolation(
            String host,
            String documentUri,
            String violatedDirective,
            String effectiveDirective,
            String blockedUri,
            String sourceFile,
            String lineNumber,
            String disposition) {
        logger.warn(
                "CSP_VIOLATION host={} document-uri={} violated-directive={} effective-directive={} "
                        + "blocked-uri={} source-file={} line-number={} disposition={}",
                host,
                documentUri,
                violatedDirective,
                effectiveDirective,
                blockedUri,
                sourceFile,
                lineNumber,
                disposition);
    }

    private static String firstText(JsonNode node, String... keys) {
        for (String key : keys) {
            JsonNode value = node.get(key);
            if (value != null && value.isValueNode() && !value.isNull()) {
                String text = sanitize(value.asString());
                if (!EMPTY_MARKER.equals(text)) {
                    return text;
                }
            }
        }
        return EMPTY_MARKER;
    }

    /** 개행·탭·ISO 제어문자를 공백으로 치환해 로그 인젝션을 막고, 필드 길이를 상한으로 자른다. */
    private static String sanitize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return EMPTY_MARKER;
        }
        int limit = Math.min(raw.length(), MAX_FIELD_LENGTH);
        StringBuilder sb = new StringBuilder(limit);
        for (int i = 0; i < limit; i++) {
            char c = raw.charAt(i);
            if (Character.isISOControl(c)) {
                sb.append(' ');
            } else {
                sb.append(c);
            }
        }
        String trimmed = sb.toString().trim();
        return trimmed.isEmpty() ? EMPTY_MARKER : trimmed;
    }
}
