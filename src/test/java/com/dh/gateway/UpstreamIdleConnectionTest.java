package com.dh.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.UriComponentsBuilder;

import io.netty.handler.codec.http.HttpMethod;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

/**
 * 프론트(Next.js)가 닫는 연결을 게이트웨이가 다시 쓰지 않는지 본다(gateway#459).
 *
 * <p>Node 는 {@code Keep-Alive: timeout=5} 를 알리고 쉬는 연결을 닫는다. 닫는다는 신호가 도착하기 직전에
 * 게이트웨이가 그 연결로 요청을 보내면 응답 없이 끊겨 5xx 가 된다.
 *
 * <p>연결 풀은 백엔드 주소마다 따로다. 그래서 "쉬었다 보내기"를 여러 번 반복하는 대신 스텁을 여러 개 띄워
 * 한 번의 대기로 같은 횟수를 확인한다.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "management.server.port=0",
                "spring.data.redis.host=localhost",
                "spring.data.redis.port=1"
        })
class UpstreamIdleConnectionTest {

    private static final String STUB_PORT_HEADER = "X-Test-Stub-Port";
    private static final Duration UPSTREAM_KEEP_ALIVE = Duration.ofSeconds(5);
    private static final Duration PAUSE = Duration.ofSeconds(6);
    private static final int ROUNDS = 20;
    private static final int CONCURRENCY = 20;

    @LocalServerPort
    private int port;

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
            URI upstream = exchange.getRequiredAttribute(GATEWAY_REQUEST_URL_ATTR);
            String stubPort = exchange.getRequest().getHeaders().getFirst(STUB_PORT_HEADER);
            exchange.getAttributes().put(GATEWAY_REQUEST_URL_ATTR, UriComponentsBuilder.fromUri(upstream)
                    .host("127.0.0.1").port(Integer.parseInt(stubPort)).build(true).toUri());
            return chain.filter(exchange);
        }

        @Override
        public int getOrder() {
            return RouteToRequestUrlFilter.ROUTE_TO_URL_FILTER_ORDER + 1;
        }
    }

    @Test
    void noServerErrorAfterUpstreamClosedIdleConnections() throws Exception {
        assertNoServerErrorAfterPause(CloseMode.ON_TIMEOUT);
    }

    /** 닫힘 신호와 요청이 엇갈리는 순간을 매번 재현한다. 실제 서버에서는 운에 따라 가끔만 난다. */
    @Test
    void noServerErrorWhenCloseCrossesWithNextRequest() throws Exception {
        assertNoServerErrorAfterPause(CloseMode.CROSSING_WITH_REQUEST);
    }

    /** 백엔드가 연결을 강제로 끊어도(RST) 게이트웨이 내부 오류(500)가 아니라 502 다. */
    @Test
    void returns502WhenUpstreamResetsConnection() throws Exception {
        try (StubFront stub = new StubFront(CloseMode.RESET_ON_REQUEST)) {
            assertThat(send(HttpMethod.GET, stub).block(Duration.ofSeconds(10))).isEqualTo(502);
        }
    }

    private void assertNoServerErrorAfterPause(CloseMode mode) throws Exception {
        List<StubFront> stubs = new ArrayList<>();
        try {
            for (int i = 0; i < ROUNDS; i++) {
                stubs.add(new StubFront(mode));
            }
            assertThat(sendToAll(stubs)).as("첫 요청").hasSize(ROUNDS * CONCURRENCY).containsOnly(200);
            assertThat(stubs).as("동시 요청 수만큼 연결이 열려야 풀에 쉬는 연결이 남는다")
                    .allSatisfy(stub -> assertThat(stub.connections.get()).isGreaterThan(CONCURRENCY / 2));

            Thread.sleep(PAUSE.toMillis());

            assertThat(sendToAll(stubs)).as("쉬었다 보낸 요청").hasSize(ROUNDS * CONCURRENCY).containsOnly(200);
        } finally {
            for (StubFront stub : stubs) {
                stub.close();
            }
        }
    }

    private List<Integer> sendToAll(List<StubFront> stubs) {
        return Flux.fromIterable(stubs)
                .flatMap(stub -> Flux.fromStream(IntStream.range(0, CONCURRENCY).boxed())
                        .flatMap(i -> send(HttpMethod.GET, stub), CONCURRENCY), ROUNDS)
                .collectList()
                .block(Duration.ofSeconds(30));
    }

    private Mono<Integer> send(HttpMethod method, StubFront stub) {
        return HttpClient.create(ConnectionProvider.newConnection())
                .headers(h -> h.set("Host", "www.posselect.com").set(STUB_PORT_HEADER, stub.port()))
                .request(method)
                .uri("http://127.0.0.1:" + port + "/products/1")
                .responseSingle((response, body) -> body.asByteArray().then(Mono.just(response.status().code())));
    }

    private enum CloseMode {
        /** 유휴 시간이 지나면 서버가 먼저 닫는다. */
        ON_TIMEOUT,
        /** 유휴 시간이 지난 연결로 요청이 오면 응답 없이 닫는다. */
        CROSSING_WITH_REQUEST,
        /** 요청을 받자마자 RST 로 끊는다. */
        RESET_ON_REQUEST
    }

    /** Next.js 처럼 쉬는 연결을 일정 시간 뒤 닫는 HTTP/1.1 서버. */
    private static final class StubFront implements AutoCloseable {
        private static final byte[] RESPONSE = ("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n"
                + "Keep-Alive: timeout=5\r\nContent-Length: 2\r\n\r\nok").getBytes(StandardCharsets.US_ASCII);

        private final ServerSocket server = new ServerSocket(0, 200, InetAddress.getByName("127.0.0.1"));
        private final AtomicInteger connections = new AtomicInteger();
        private final CloseMode mode;

        StubFront(CloseMode mode) throws IOException {
            this.mode = mode;
            Thread.ofVirtual().start(this::acceptLoop);
        }

        int port() {
            return server.getLocalPort();
        }

        private void acceptLoop() {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    connections.incrementAndGet();
                    Thread.ofVirtual().start(() -> serve(socket));
                } catch (IOException e) {
                    return; // 스텁 종료
                }
            }
        }

        private void serve(Socket socket) {
            try (socket) {
                InputStream in = new BufferedInputStream(socket.getInputStream());
                if (mode == CloseMode.ON_TIMEOUT) {
                    socket.setSoTimeout((int) UPSTREAM_KEEP_ALIVE.toMillis());
                }
                long idleSince = System.nanoTime();
                while (readHeaders(in)) {
                    if (mode == CloseMode.RESET_ON_REQUEST) {
                        socket.setSoLinger(true, 0);
                        return;
                    }
                    if (System.nanoTime() - idleSince >= UPSTREAM_KEEP_ALIVE.toNanos()) {
                        return;
                    }
                    Thread.sleep(200); // 동시 요청이 서로 다른 연결을 쓰게 한다
                    socket.getOutputStream().write(RESPONSE);
                    idleSince = System.nanoTime();
                }
            } catch (SocketTimeoutException e) {
                // 유휴 시간 초과 - try-with-resources 가 닫는다
            } catch (IOException e) {
                // 게이트웨이가 먼저 닫음
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /** 본문 없는 요청 하나의 헤더를 끝까지 읽는다. 연결이 끝났으면 false. */
        private static boolean readHeaders(InputStream in) throws IOException {
            int matched = 0;
            int b;
            while ((b = in.read()) != -1) {
                boolean expected = b == (matched % 2 == 0 ? '\r' : '\n');
                matched = expected ? matched + 1 : (b == '\r' ? 1 : 0);
                if (matched == 4) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }
}
