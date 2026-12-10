package jp.co.translacat.infrastructure.client.exchangerate;

import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;

import jp.co.translacat.domain.currency.service.ExchangeRateProvider;
import jp.co.translacat.domain.currency.service.RateUnavailableException;
import jp.co.translacat.domain.currency.service.RetryableRateUnavailableException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.time.LocalDate;

@Component
@ConditionalOnProperty(name = "exchange-rate.provider", havingValue = "frankfurter", matchIfMissing = true)
public class FrankfurterExchangeRateProvider implements ExchangeRateProvider {
    private final RestClient client;
    private final int lookbackDays;
    private final Retry retry;

    public FrankfurterExchangeRateProvider(
            @Value("${exchange-rate.frankfurter.base-url:https://api.frankfurter.dev}") String baseUrl,
            @Value("${exchange-rate.connect-timeout-ms:3000}") int connectTimeout,
            @Value("${exchange-rate.read-timeout-ms:5000}") int readTimeout,
            @Value("${exchange-rate.max-lookback-days:31}") int lookbackDays, RetryRegistry retryRegistry) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeout);
        factory.setReadTimeout(readTimeout);
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        this.lookbackDays = lookbackDays;
        this.retry = retryRegistry.retry("receiptExchangeRate");
    }

    public String name() {
        return "FRANKFURTER";
    }

    public Quote fetch(String source, String target, LocalDate requestedDate) {
        return retry.executeSupplier(() -> fetchPublishedRate(source, target, requestedDate));
    }

    // 지정 방향의 고시 환율과 실적용일을 반환한다. 요청일·허용 과거 범위·통화 방향이 다른 값은 거절하고 재시도 가능한 전송 오류를 구분한다.
    private Quote fetchPublishedRate(String source, String target, LocalDate requestedDate) {
        try {
            // The scalar v2 endpoint avoids downloading a whole historical series for one quote.
            RateRow row = client.get()
                                  .uri(builder
                                          -> builder.path("/v2/rate/{source}/{target}")
                                                  .queryParam("date", requestedDate)
                                                  .build(source, target))
                                  .retrieve()
                                  .body(RateRow.class);

            // 교환 방향과 고시일이 맞는 양수 환율만 캐시에 전달해 반대 방향이나 미래 값을 섞지 않는다.
            if (row == null
                    || row.date() == null
                    || row.date().isAfter(requestedDate)
                    || row.date().isBefore(requestedDate.minusDays(lookbackDays))
                    || !source.equalsIgnoreCase(row.base())
                    || !target.equalsIgnoreCase(row.quote())
                    || row.rate() == null
                    || row.rate().signum() <= 0)
                throw new RateUnavailableException();
            return new Quote(row.rate(), row.date());
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().is5xxServerError() || e.getStatusCode().value() == 429) {
                throw new RetryableRateUnavailableException();
            }
            throw new RateUnavailableException();
        } catch (ResourceAccessException e) {
            throw new RetryableRateUnavailableException();
        } catch (RestClientException | IllegalArgumentException e) {
            throw new RateUnavailableException();
        }
    }

    public record RateRow(LocalDate date, String base, String quote, BigDecimal rate) {}
}
