package jp.co.translacat.domain.currency.service;

import jp.co.translacat.domain.currency.entity.ExchangeRate;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.*;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ExchangeRateServiceTest {
    final LocalDate date = LocalDate.of(2026, 9, 12);
    final ExchangeRateCache cache = mock(ExchangeRateCache.class);
    final ExchangeRateProvider provider = mock(ExchangeRateProvider.class);
    final ExchangeRateService service = new ExchangeRateService(cache, provider);

    ExchangeRateServiceTest() {
        when(provider.name()).thenReturn("FAKE");
        when(cache.find(anyString(), anyString(), any(), anyString())).thenReturn(Optional.empty());
        when(cache.saveOrRefresh(any())).thenAnswer(i -> i.getArgument(0));
    }

    // 통화 대소문자를 맞춘 뒤 같은 통화면 단위 환율을 돌려주며 DB 캐시나 provider를 호출하지 않는지 검증한다.
    @Test
    void sameCurrencyUsesOneWithoutProviderOrCache() {
        var result = service.getRate("jpy", "JPY", date);

        // 단위 환율과 IDENTITY 표식을 확인한 뒤 외부 의존성이 호출되지 않았는지 별도로 확인한다.
        assertThat(result.getRate()).isEqualByComparingTo("1");
        assertThat(result.getProvider()).isEqualTo("IDENTITY");
        verifyNoInteractions(cache);
        verify(provider, never()).fetch(any(), any(), any());
    }

    // 과거 환율 캐시가 없으면 정규화한 방향으로 조회하고 요청일과 공급자가 준 실제 적용일을 별도 보존하는지 검증한다.
    @Test
    void historicalMissUsesRequestedDirectionAndEffectiveDate() {
        when(provider.fetch("USD", "JPY", date))
                .thenReturn(
                        new ExchangeRateProvider.Quote(new BigDecimal("147.123456789012345678"), date.minusDays(1)));

        // 요청일보다 하루 전인 provider 적용일을 준비하고 공백·소문자 입력을 보내 DB 표현으로 정규화되는지 검사한다.
        var result = service.getRate(" usd ", "JPY", date);
        assertThat(result.getRate()).isEqualByComparingTo("147.123456789012345678");
        assertThat(result.getRequestedRateDate()).isEqualTo(date);
        assertThat(result.getRateDate()).isEqualTo(date.minusDays(1));
        assertThat(result.getSourceCurrencyCode()).isEqualTo("USD");
        assertThat(result.getTargetCurrencyCode()).isEqualTo("JPY");
    }

    // 신선한 캐시를 반환할 때 동일 행을 쓰고 provider를 호출하지 않는지 검증한다.
    @Test
    void dbCacheHitSkipsExternalProvider() {
        var rate = ExchangeRate.create("USD", "JPY", new BigDecimal("150"), date, date, "FAKE");
        when(cache.find("USD", "JPY", date, "FAKE")).thenReturn(Optional.of(rate));

        // 캐시를 먼저 제공한 뒤 결과 참조와 provider 미호출을 확인한다.
        assertThat(service.getRate("USD", "JPY", date)).isSameAs(rate);
        verify(provider, never()).fetch(any(), any(), any());
    }

    @Test
    void sourceDoesNotRequireEnabledCurrencyMaster() {
        when(provider.fetch("THB", "JPY", date))
                .thenReturn(new ExchangeRateProvider.Quote(new BigDecimal("4.25"), date));
        assertThat(service.getRate("THB", "JPY", date).getRate()).isEqualByComparingTo("4.25");
    }

    // 공급자 오류를 그대로 전달하며 요청일의 조회에 대체 환율을 저장하지 않는지 검증한다.
    @Test
    void providerFailureNeverCachesIdentityOrTodayRate() {
        when(provider.fetch("USD", "JPY", date)).thenThrow(new RateUnavailableException());

        // 없는 과거 환율 요청을 실패시킨 뒤 대체값 저장이 발생하지 않았는지 조사한다.
        assertThatThrownBy(() -> service.getRate("USD", "JPY", date)).isInstanceOf(RateUnavailableException.class);
        verify(cache, never()).saveOrRefresh(any());
    }

    @Test
    void futureEffectiveDateIsRejected() {
        when(provider.fetch("USD", "JPY", date))
                .thenReturn(new ExchangeRateProvider.Quote(BigDecimal.ONE, date.plusDays(1)));
        assertThatThrownBy(() -> service.getRate("USD", "JPY", date)).isInstanceOf(RateUnavailableException.class);
    }

    @Test
    void unknownAndMalformedCurrenciesRejected() {
        assertThatThrownBy(() -> service.getRate("ZZZ", "JPY", date)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.getRate("$", "JPY", date)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void recognizesIsoAdditionsNewerThanJava21Catalog() {
        for (String code : java.util.List.of("XCG", "ZWG", "XAD")) {
            assertThat(ExchangeRateService.normalizeCode(code.toLowerCase())).isEqualTo(code);
        }
    }

    // 같은 키로 병행 호출하면 첫 결과를 뒤 호출이 공유하고 provider 호출은 한 번만 생기는지 검증한다.
    @Test
    void concurrentMissesCoalesceToSingleProviderCall() throws Exception {
        AtomicReference<ExchangeRate> stored = new AtomicReference<>();
        when(cache.find("USD", "JPY", date, "FAKE")).thenAnswer(i -> Optional.ofNullable(stored.get()));
        when(cache.saveOrRefresh(any())).thenAnswer(i -> {
            stored.set(i.getArgument(0));
            return stored.get();
        });
        when(provider.fetch("USD", "JPY", date))
                .thenReturn(new ExchangeRateProvider.Quote(new BigDecimal("150"), date));

        // 메모리 캐시가 저장 후 적중하도록 준비한 뒤 여러 호출을 동시에 실행한다.
        try (var pool = Executors.newFixedThreadPool(8)) {
            var work = java.util.stream.IntStream.range(0, 16)
                               .<Callable<ExchangeRate>>mapToObj(i -> () -> service.getRate("USD", "JPY", date))
                               .toList();
            for (var future : pool.invokeAll(work))
                assertThat(future.get().getRate()).isEqualByComparingTo("150");
        }
        verify(provider, times(1)).fetch("USD", "JPY", date);
    }

    // 고정 시계 기준으로 유효 기간이 지난 환율을 새 값으로 교체하고 현재 조회 시각을 남기는지 검증한다.
    @Test
    void staleCacheRefreshesProviderValueWhileFreshCacheDoesNot() {
        Instant now = Instant.parse("2026-09-21T00:00:00Z");
        var stale = ExchangeRate.create(
                "USD", "JPY", new BigDecimal("149"), date, date.minusDays(1), "FAKE", now.minus(Duration.ofHours(25)));
        when(cache.find("USD", "JPY", date, "FAKE")).thenReturn(Optional.of(stale));
        when(provider.fetch("USD", "JPY", date))
                .thenReturn(new ExchangeRateProvider.Quote(new BigDecimal("150"), date));
        when(cache.saveOrRefresh(any())).thenAnswer(i -> i.getArgument(0));

        // 응답 속도와 무관하게 신선도 비교가 반복 가능하도록 시계를 고정한 서비스를 호출한다.
        var refreshing =
                new ExchangeRateService(cache, provider, Duration.ofHours(24), Clock.fixed(now, ZoneOffset.UTC));
        var result = refreshing.getRate("USD", "JPY", date);
        assertThat(result.getRate()).isEqualByComparingTo("150");
        assertThat(result.getRateFetchedAt()).isEqualTo(now);
        verify(provider).fetch("USD", "JPY", date);
    }
}
