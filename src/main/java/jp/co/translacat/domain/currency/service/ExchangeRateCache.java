package jp.co.translacat.domain.currency.service;

import jp.co.translacat.domain.currency.entity.ExchangeRate;
import jp.co.translacat.domain.currency.repository.ExchangeRateRepository;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.Optional;

/**
 * Cache commits independently: duplicate insert cannot poison an enclosing receipt batch.
 */
@Component
public class ExchangeRateCache {
    private final ExchangeRateRepository repository;
    private final TransactionTemplate transaction;

    public ExchangeRateCache(ExchangeRateRepository repository, PlatformTransactionManager manager) {
        this.repository = repository;
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Optional<ExchangeRate> find(String source, String target, LocalDate date, String provider) {
        return transaction.execute(status
                -> repository.findBySourceCurrencyCodeAndTargetCurrencyCodeAndRequestedRateDateAndProvider(
                        source, target, date, provider));
    }

    /** 독립 트랜잭션으로 환율을 삽입하거나 같은 키의 조회 시각이 더 새롭지 않은 경우에만 갱신한다. 삽입 경합은 커밋된 행을 다시 읽는다. */
    public ExchangeRate saveOrRefresh(ExchangeRate rate) {
        try {
            return transaction.execute(status -> {
                // 날짜·방향·provider 키를 잠가 이미 저장된 가격의 조회 시각을 확인한다.
                var existing = repository.findForUpdate(rate.getSourceCurrencyCode(), rate.getTargetCurrencyCode(),
                        rate.getRequestedRateDate(), rate.getProvider());
                if (existing.isPresent()) {
                    ExchangeRate stored = existing.get();
                    // 구형 행의 빈 조회 시각이나 같거나 오래된 값만 새 조회로 보완한다.
                    if (stored.getRateFetchedAt() == null
                            || !stored.getRateFetchedAt().isAfter(rate.getRateFetchedAt())) {
                        stored.refresh(rate.getRate(), rate.getRateDate(), rate.getRateFetchedAt());
                    }
                    return repository.saveAndFlush(stored);
                }
                return repository.saveAndFlush(rate);
            });
        } catch (DataIntegrityViolationException duplicate) {
            // 독립 쓰기가 종료된 뒤 재조회해 충돌한 삽입이 상위 거래 작업에 전파되는 것을 줄인다.
            return find(rate.getSourceCurrencyCode(), rate.getTargetCurrencyCode(), rate.getRequestedRateDate(),
                    rate.getProvider())
                    .orElseThrow(() -> duplicate);
        }
    }

    public ExchangeRate saveOrGet(ExchangeRate rate) {
        return saveOrRefresh(rate);
    }
}
