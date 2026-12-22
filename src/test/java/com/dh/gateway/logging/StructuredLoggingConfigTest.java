package com.dh.gateway.logging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

@SpringBootTest
@ExtendWith(OutputCaptureExtension.class)
class StructuredLoggingConfigTest {

    private static final Logger logger = LoggerFactory.getLogger(StructuredLoggingConfigTest.class);
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void 구조화_JSON_로깅이_필수_필드와_MDC_상관ID를_포함해_출력한다(CapturedOutput output) throws Exception {
        MDC.put("trace_id", "abcdef0123456789abcdef0123456789");
        MDC.put("span_id", "0123456789abcdef");
        MDC.put("requestId", "req-json-001");
        MDC.put("userId", "user-sub-123");
        try {
            logger.info("structured-logging-verification-sentinel");
        } finally {
            MDC.clear();
        }

        String line = output.getOut().lines()
                .filter(l -> l.contains("structured-logging-verification-sentinel"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("JSON log line not found in stdout:\n" + output.getOut()));

        Map<String, Object> parsed = objectMapper.readValue(line, new TypeReference<>() {});
        assertThat(parsed)
                .containsEntry("level", "INFO")
                .containsEntry("service", "gateway")
                .containsEntry("message", "structured-logging-verification-sentinel")
                .containsEntry("traceId", "abcdef0123456789abcdef0123456789")
                .containsEntry("spanId", "0123456789abcdef")
                .containsEntry("requestId", "req-json-001")
                .containsEntry("userId", "user-sub-123")
                .containsKey("timestamp");
    }
}
