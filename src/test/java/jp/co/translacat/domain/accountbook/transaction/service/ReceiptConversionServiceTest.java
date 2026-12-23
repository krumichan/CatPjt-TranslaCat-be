package jp.co.translacat.domain.accountbook.transaction.service;

import jp.co.translacat.domain.currency.entity.Currency;
import jp.co.translacat.domain.currency.entity.ExchangeRate;
import jp.co.translacat.domain.currency.service.ExchangeRateService;
import jp.co.translacat.domain.currency.service.RateUnavailableException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ReceiptConversionServiceTest {
    final ExchangeRateService rates = mock(ExchangeRateService.class);
    final ReceiptConversionService service = new ReceiptConversionService(rates);
    final LocalDate date = LocalDate.of(2026, 9, 12);

    Currency target(String code, int digits) {
        return Currency.create(code, code, code, digits, false);
    }

    // 같은 원금과 고정 환율을 곱한 뒤 대상 통화 0·2·3자리에서만 반올림하는지 확인한다.
    @ParameterizedTest
    @CsvSource({"JPY,0,1851", "USD,2,1851.39", "KWD,3,1851.391"})
    void roundsTargetPrecisionAfterExactMultiplication(String code, int decimals, String expected) {
        when(rates.getRate("EUR", code, date))
                .thenReturn(
                        ExchangeRate.create("EUR", code, new BigDecimal("150.031666666666666666"), date, date, "FAKE"));

        // 고정 환율을 제공한 뒤 대상 통화별 환산값뿐 아니라 원금과 견적 근거가 보존되는지 검사한다.
        var result = service.convert(new BigDecimal("12.34"), "EUR", date, target(code, decimals));
        assertThat(result.convertedAmount()).isEqualByComparingTo(expected);
        assertThat(result.convertedAmount().scale()).isEqualTo(decimals);
        assertThat(result.originalAmount()).isEqualByComparingTo("12.34");
        assertThat(result.roundingPrecision()).isEqualTo(decimals);
        assertThat(result.roundingMode()).isEqualTo("HALF_UP");
        assertThat(result.conversionPolicyVersion()).isEqualTo("receipt-fx-v1");
        assertThat(result.conversionQuoteId()).matches("[a-f0-9]{64}");
        assertThat(result.convertedAt()).isNotNull();
    }

    // 요청일 환율 대신 이전 공표율을 받으면 요청일과 적용일을 따로 유지하고 대체 경고를 기록하는지 확인한다.
    @Test
    void recordsHistoricalFallbackSeparately() {
        when(rates.getRate("USD", "JPY", date))
                .thenReturn(ExchangeRate.create("USD", "JPY", new BigDecimal("150"), date, date.minusDays(1), "FAKE"));
        var result = service.convert(new BigDecimal("10"), "USD", date, target("JPY", 0));
        assertThat(result.requestedRateDate()).isEqualTo(date);
        assertThat(result.effectiveRateDate()).isEqualTo(date.minusDays(1));
        assertThat(result.rateDateFallback()).isTrue();
        assertThat(result.warnings()).contains("PREVIOUS_PUBLISHED_RATE");
    }

    // 통화가 같아 환율이 1이어도 가계부 통화 자릿수와 환산 불필요 상태를 보존하는지 확인한다.
    @Test
    void sameCurrencyStillRoundsToCurrencyMinorUnits() {
        when(rates.getRate("KWD", "KWD", date))
                .thenReturn(ExchangeRate.create("KWD", "KWD", BigDecimal.ONE, date, date, "IDENTITY"));
        var result = service.convert(new BigDecimal("10.125"), "KWD", date, target("KWD", 3));
        assertThat(result.convertedAmount()).isEqualByComparingTo("10.125");
        assertThat(result.conversionStatus()).isEqualTo("NOT_REQUIRED");
    }

    // 환율을 구할 수 없을 때 변환 금액과 환율을 비워 두고 환율 조회 실패 상태를 반환하는지 확인한다.
    @Test
    void unavailableRateHasNoConvertedAmount() {
        when(rates.getRate("USD", "JPY", date)).thenThrow(new RateUnavailableException());
        var result = service.convert(BigDecimal.TEN, "USD", date, target("JPY", 0));
        assertThat(result.conversionStatus()).isEqualTo("RATE_UNAVAILABLE");
        assertThat(result.convertedAmount()).isNull();
        assertThat(result.exchangeRate()).isNull();
    }

    // 거래일을 입력하지 않으면 임의 날짜로 환율을 조회하지 않고 검토 상태를 반환하는지 확인한다.
    @Test
    void missingDateNeedsReviewWithoutInventedHistoricalDate() {
        var result = service.convert(BigDecimal.TEN, "USD", null, target("JPY", 0));
        assertThat(result.conversionStatus()).isEqualTo("NEEDS_REVIEW");
        assertThat(result.requestedRateDate()).isNull();
        verifyNoInteractions(rates);
    }

    // 통화 누락·음수·소수 범위 초과를 환율 조회 전에 검토 상태로 처리하는지 확인한다.
    @Test
    void missingCurrencyAndInvalidAmountNeedReview() {
        assertThat(service.convert(BigDecimal.TEN, null, date, target("JPY", 0)).conversionStatus())
                .isEqualTo("NEEDS_REVIEW");
        assertThat(service.convert(new BigDecimal("-1"), "USD", date, target("JPY", 0)).conversionStatus())
                .isEqualTo("NEEDS_REVIEW");
        assertThat(service.convert(new BigDecimal("0.000000001"), "USD", date, target("JPY", 0)).conversionStatus())
                .isEqualTo("NEEDS_REVIEW");
        verifyNoInteractions(rates);
    }

    // 대상 통화의 자릿수로 반올림한 결과가 0이면 등록 가능한 견적이 될 수 없다.
    @Test
    void roundedZeroCannotBeRegistered() {
        when(rates.getRate("USD", "JPY", date))
                .thenReturn(ExchangeRate.create("USD", "JPY", BigDecimal.ONE, date, date, "FAKE"));
        assertThat(service.convert(new BigDecimal("0.1"), "USD", date, target("JPY", 0)).registrable()).isFalse();
    }

    // 같은 금액과 환율도 가계부가 달라지면 사용할 수 있는 견적 ID가 달라져야 한다.
    @Test
    void quoteCannotBeReusedForAnotherAccountBook() {
        when(rates.getRate("USD", "JPY", date))
                .thenReturn(ExchangeRate.create("USD", "JPY", new BigDecimal("150"), date, date, "FAKE",
                        Instant.parse("2026-09-12T01:02:03Z")));
        var first = service.convert(BigDecimal.TEN, "USD", date, target("JPY", 0), 10L);
        var second = service.convert(BigDecimal.TEN, "USD", date, target("JPY", 0), 11L);
        assertThat(first.conversionQuoteId()).isNotEqualTo(second.conversionQuoteId());
    }

    // 환율 수치가 같아도 공급자 관측 시각이 바뀌면 이전 견적과 구분되는지 확인한다.
    @Test
    void refreshedProviderObservationInvalidatesEarlierQuote() {
        when(rates.getRate("USD", "JPY", date))
                .thenReturn(ExchangeRate.create("USD", "JPY", new BigDecimal("150"), date, date, "FAKE",
                                    Instant.parse("2026-09-12T01:02:03Z")),
                        ExchangeRate.create("USD", "JPY", new BigDecimal("150"), date, date, "FAKE",
                                Instant.parse("2026-09-12T01:03:03Z")));

        // 받은 환율과 가계부를 그대로 두고 관측 시각만 바뀐 두 견적의 ID를 대조한다.
        var first = service.convert(BigDecimal.TEN, "USD", date, target("JPY", 0), 10L);
        var refreshed = service.convert(BigDecimal.TEN, "USD", date, target("JPY", 0), 10L);
        assertThat(first.conversionQuoteId()).isNotEqualTo(refreshed.conversionQuoteId());
    }
}
