package com.dh.gateway.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import com.dh.gateway.security.JwtAuthenticationFilter;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import reactor.core.publisher.Mono;

class CorrelationIdFilterTest {

    private final CorrelationIdFilter filter = new CorrelationIdFilter();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void 헤더가_없으면_UUID를_발급해_다운스트림과_응답에_전파한다() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("https://product.posselect.com/api/products"));
        AtomicReference<String> downstreamHeader = new AtomicReference<>();

        filter.filter(exchange, mutated -> {
            downstreamHeader.set(mutated.getRequest().getHeaders().getFirst(CorrelationIdFilter.REQUEST_ID_HEADER));
            mutated.getResponse().setStatusCode(HttpStatus.OK);
            return mutated.getResponse().setComplete();
        }).block();

        String issued = downstreamHeader.get();
        assertThat(issued).isNotBlank().matches("^[0-9a-f-]{36}$");
        assertThat(exchange.getResponse().getHeaders().getFirst(CorrelationIdFilter.REQUEST_ID_HEADER))
                .isEqualTo(issued);
        assertThat((Object) exchange.getAttribute(CorrelationIdFilter.ATTR_REQUEST_ID)).isEqualTo(issued);
    }

    @Test
    void 유효한_클라이언트_요청ID는_그대로_유지한다() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("https://customer.posselect.com/api/auth/me")
                        .header(CorrelationIdFilter.REQUEST_ID_HEADER, "client-req_01.abc"));
        AtomicReference<String> downstreamHeader = new AtomicReference<>();

        filter.filter(exchange, mutated -> {
            downstreamHeader.set(mutated.getRequest().getHeaders().getFirst(CorrelationIdFilter.REQUEST_ID_HEADER));
            mutated.getResponse().setStatusCode(HttpStatus.OK);
            return mutated.getResponse().setComplete();
        }).block();

        assertThat(downstreamHeader.get()).isEqualTo("client-req_01.abc");
        assertThat(exchange.getResponse().getHeaders().getFirst(CorrelationIdFilter.REQUEST_ID_HEADER))
                .isEqualTo("client-req_01.abc");
    }

    @Test
    void 유효하지_않거나_너무_긴_요청ID는_새_UUID로_교체한다() {
        String malicious = "bad value with spaces and\nnewline";
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("https://product.posselect.com/api/products")
                        .header(CorrelationIdFilter.REQUEST_ID_HEADER, malicious));
        AtomicReference<String> downstreamHeader = new AtomicReference<>();

        filter.filter(exchange, mutated -> {
            downstreamHeader.set(mutated.getRequest().getHeaders().getFirst(CorrelationIdFilter.REQUEST_ID_HEADER));
            mutated.getResponse().setStatusCode(HttpStatus.OK);
            return mutated.getResponse().setComplete();
        }).block();

        assertThat(downstreamHeader.get()).isNotEqualTo(malicious).matches("^[0-9a-f-]{36}$");
        assertThat(exchange.getResponse().getHeaders().getFirst(CorrelationIdFilter.REQUEST_ID_HEADER))
                .isEqualTo(downstreamHeader.get());
    }

    @Test
    void 인증된_userId와_requestId가_로그_MDC에_기록되고_기존_OTel_키를_지우지_않는다() {
        Logger logger = (Logger) LoggerFactory.getLogger(CorrelationIdFilter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            MDC.put("trace_id", "0123456789abcdef0123456789abcdef");
            MockServerWebExchange exchange = MockServerWebExchange.from(
                    MockServerHttpRequest.get("https://customer.posselect.com/api/orders")
                            .header(CorrelationIdFilter.REQUEST_ID_HEADER, "req-trace-check-1"));

            filter.filter(exchange, mutated -> {
                mutated.getAttributes().put(CorrelationIdFilter.ATTR_USER_ID, "sub-user-42");
                mutated.getResponse().setStatusCode(HttpStatus.OK);
                return mutated.getResponse().setComplete();
            }).block();

            List<Map<String, String>> mdcList = new ArrayList<>();
            for (ILoggingEvent event : appender.list) {
                mdcList.add(event.getMDCPropertyMap());
            }
            assertThat(mdcList).isNotEmpty();
            assertThat(mdcList.getFirst())
                    .containsEntry("requestId", "req-trace-check-1")
                    .containsEntry("userId", "sub-user-42")
                    .containsEntry("trace_id", "0123456789abcdef0123456789abcdef");

            // 필터 종료 후 자신이 넣은 키만 정리하고 외부(OTel) MDC 키는 유지한다.
            assertThat(MDC.get("requestId")).isNull();
            assertThat(MDC.get("userId")).isNull();
            assertThat(MDC.get("trace_id")).isEqualTo("0123456789abcdef0123456789abcdef");
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void 인증_리다이렉트처럼_단축_종료되는_응답에도_X_Request_Id가_붙는다() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("https://customer.posselect.com/mypage"));

        filter.filter(exchange, mutated -> {
            mutated.getResponse().setStatusCode(HttpStatus.FOUND);
            return mutated.getResponse().setComplete();
        }).block();

        assertThat(exchange.getResponse().getHeaders().getFirst(CorrelationIdFilter.REQUEST_ID_HEADER))
                .isNotBlank()
                .matches("^[0-9a-f-]{36}$");
    }

    @Test
    void 체인_예외를_삼키지_않고_그대로_전파한다() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("https://product.posselect.com/api/products"));

        Mono<Void> result = filter.filter(exchange, mutated -> Mono.error(new IllegalStateException("downstream-fail")));

        assertThatThrownBy(result::block).hasMessageContaining("downstream-fail");
    }

    @Test
    void 우선순위가_CSP와_JWT_필터보다_앞선다() {
        assertThat(filter.getOrder()).isGreaterThan(Ordered.HIGHEST_PRECEDENCE);
        assertThat(filter.getOrder()).isLessThan(Ordered.HIGHEST_PRECEDENCE + 4);
        assertThat(filter.getOrder()).isLessThan(Ordered.HIGHEST_PRECEDENCE + 10);
    }
}
