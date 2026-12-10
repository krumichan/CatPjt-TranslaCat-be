package jp.co.translacat.infrastructure.client.exchangerate;

import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.retry.RetryConfig;
import io.github.resilience4j.retry.RetryRegistry;
import jp.co.translacat.domain.currency.service.RateUnavailableException;
import jp.co.translacat.domain.currency.service.RetryableRateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FrankfurterExchangeRateProviderTest {
    HttpServer server;
    FrankfurterExchangeRateProvider provider;
    String response;
    int status = 200;
    int failuresBeforeSuccess = 0;
    AtomicInteger calls = new AtomicInteger();
    AtomicReference<String> query = new AtomicReference<>();
    final LocalDate saturday = LocalDate.of(2026, 9, 12);

    // 합성 환율과 실패 응답을 제공하는 loopback 서버를 시작한 뒤 지정 횟수의 재시도 정책을 사용하는 실제 클라이언트를 구성한다.
    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // 호출 횟수와 날짜를 직접 관측할 수 있는 응답 핸들러를 서버의 지정 경로에 등록한다.
        server.createContext("/v2/rate/", exchange -> {
            query.set(exchange.getRequestURI().getQuery());
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(calls.incrementAndGet() <= failuresBeforeSuccess ? 503 : status, bytes.length);
            try (var stream = exchange.getResponseBody()) {
                stream.write(bytes);
            }
        });
        server.start();

        // 리스너의 나가는 포트가 정해진 뒤 지연 없는 재시도 정책과 provider를 연결한다.
        var retryRegistry = RetryRegistry.of(RetryConfig.custom()
                        .maxAttempts(2)
                        .waitDuration(java.time.Duration.ZERO)
                        .retryExceptions(RetryableRateUnavailableException.class)
                        .build());
        provider = new FrankfurterExchangeRateProvider(
                "http://127.0.0.1:" + server.getAddress().getPort(), 1000, 1000, 31, retryRegistry);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    // 토요일 요청에 이전 실제 고시값을 허용하면서 wire 요청에는 원래 토요일 날짜를 전달하는지 검증한다.
    @Test
    void acceptsNearestPublishedDateAndSendsHistoricalDate() {
        response = """
                {"date":"2026-09-11","base":"USD","quote":"JPY","rate":150.123456789012345678}
                """;
        var result = provider.fetch("USD", "JPY", saturday);
        assertThat(result.rate()).isEqualByComparingTo("150.123456789012345678");
        assertThat(result.effectiveDate()).isEqualTo(saturday.minusDays(1));
        assertThat(query.get()).contains("date=2026-09-12");
    }

    // 실제 응답의 통화 방향이 반대로 나오면 한 번 조회 후 거절하는지 검증한다.
    @Test
    void rejectsReversedAndFutureQuotes() {
        response = """
                {"date":"2026-09-11","base":"JPY","quote":"USD","rate":0.006}
                """;
        assertThatThrownBy(() -> provider.fetch("USD", "JPY", saturday)).isInstanceOf(RateUnavailableException.class);
        assertThat(calls.get()).isEqualTo(1);
    }

    // 두 번 연속 원격 503이 발생하면 재시도 한도 뒤 환율 없음 예외가 전달되는지 확인한다.
    @Test
    void handlesUnavailableCurrencyAndOutage() {
        status = 503;
        response = "{\"message\":\"unavailable\"}";
        assertThatThrownBy(() -> provider.fetch("THB", "JPY", saturday)).isInstanceOf(RateUnavailableException.class);
        assertThat(calls.get()).isEqualTo(2);
    }

    // 파싱할 수 없는 원격 본문은 재시도 없이 환율 없음으로 처리하는지 확인한다.
    @Test
    void handlesMalformedResponse() {
        response = "invalid";
        assertThatThrownBy(() -> provider.fetch("USD", "JPY", saturday)).isInstanceOf(RateUnavailableException.class);
        assertThat(calls.get()).isEqualTo(1);
    }

    // 초기 503 뒤 재시도에 성공해도 원래 과거 요청일이 유지되고 공급자가 준 과거 적용일을 보존하는지 검증한다.
    @Test
    void recoversFromTransient503WithoutChangingHistoricalDate() {
        failuresBeforeSuccess = 1;
        response = "{\"date\":\"2026-09-11\",\"base\":\"USD\",\"quote\":\"JPY\",\"rate\":150.25}";
        var result = provider.fetch("USD", "JPY", saturday);
        assertThat(calls.get()).isEqualTo(2);
        assertThat(result.rate()).isEqualByComparingTo("150.25");
        assertThat(result.effectiveDate()).isEqualTo(saturday.minusDays(1));
        assertThat(query.get()).contains("date=2026-09-12");
    }

    // 조회 불가 통화가 HTTP 404를 반환하면 재시도하지 않는지 호출 수로 확인한다.
    @Test
    void doesNotRetryUnsupportedCurrency404() {
        status = 404;
        response = "{\"message\":\"not found\"}";
        assertThatThrownBy(() -> provider.fetch("XCG", "JPY", saturday)).isInstanceOf(RateUnavailableException.class);
        assertThat(calls.get()).isEqualTo(1);
    }
}
