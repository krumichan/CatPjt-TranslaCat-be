package jp.co.translacat.domain.currency.service;

import jp.co.translacat.domain.accountbook.accountbook.repository.AccountBookRepository;
import jp.co.translacat.domain.currency.dto.*;
import jp.co.translacat.domain.currency.entity.Currency;
import jp.co.translacat.domain.currency.repository.CurrencyRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CurrencyService {
    private final CurrencyRepository currencyRepository;
    private final AccountBookRepository accountBookRepository;

    public Currency getEnabledCurrencyByCode(String currencyCode) {
        String normalizedCode = normalizeCode(currencyCode);

        return currencyRepository.findByCodeAndEnabledTrue(normalizedCode)
                .orElseThrow(() -> new IllegalArgumentException("사용할 수 없는 통화입니다."));
    }

    public List<CurrencyResponseDto> listEnabledCurrencies() {
        return currencyRepository.findAllByEnabledTrueOrderByCodeAsc().stream().map(CurrencyResponseDto::from).toList();
    }

    public List<AdminCurrencyResponseDto> listAdminCurrencies() {
        return currencyRepository.findAllByOrderByCodeAsc().stream().map(AdminCurrencyResponseDto::from).toList();
    }

    /** 중복되지 않는 통화 코드를 등록한다. 기본 통화로 요청하면 기존 기본값을 해제하는 작업도 같은 트랜잭션으로 저장한다. */
    @Transactional
    public AdminCurrencyResponseDto create(CurrencyCreateRequestDto dto) {
        String normalizedCode = normalizeCode(dto.code());

        if (currencyRepository.existsByCode(normalizedCode)) {
            throw new IllegalArgumentException("이미 등록된 통화 코드입니다.");
        }

        // 새 코드의 중복을 확인한 뒤에만 기존 기본 통화의 상태를 변경한다.
        if (Boolean.TRUE.equals(dto.baseCurrency())) {
            unsetAllBaseCurrencies();
        }

        Currency currency =
                Currency.create(normalizedCode, dto.name().trim(), dto.symbol() == null ? null : dto.symbol().trim(),
                        dto.decimalPlaces(), Boolean.TRUE.equals(dto.baseCurrency()));

        return AdminCurrencyResponseDto.from(currencyRepository.save(currency));
    }

    /** 지정 통화를 찾고 표시 정보와 소수 자릿수를 갱신한다. 없는 ID는 업무 예외로 처리한다. */
    @Transactional
    public AdminCurrencyResponseDto update(Long currencyId, CurrencyUpdateRequestDto dto) {
        Currency currency = currencyRepository.findById(currencyId)
                                    .orElseThrow(() -> new IllegalArgumentException("통화를 찾을 수 없습니다."));

        // 존재하는 영속 엔티티에서 표시값을 정규화해 바꾼 뒤 갱신된 상태를 응답으로 변환한다.
        currency.update(dto.name().trim(), dto.symbol() == null ? null : dto.symbol().trim(), dto.decimalPlaces());

        return AdminCurrencyResponseDto.from(currency);
    }

    /** 가계부 참조가 없고 기본값이 아닌 통화를 삭제한다. 대상이 없거나 유지 조건에 걸리면 업무 예외를 던진다. */
    @Transactional
    public Boolean delete(Long currencyId) {
        Currency currency = currencyRepository.findById(currencyId)
                                    .orElseThrow(() -> new IllegalArgumentException("통화를 찾을 수 없습니다."));

        if (currency.isBaseCurrency()) {
            throw new IllegalArgumentException("기본 통화는 삭제할 수 없습니다.");
        }

        // 기본 상태를 확인한 뒤 다른 가계부의 통화 참조를 검사해 관계가 있는 행의 삭제를 방지한다.
        if (accountBookRepository.existsByCurrency_Id(currencyId)) {
            throw new IllegalArgumentException("사용 중인 통화는 삭제할 수 없습니다. 비활성화로 전환해주세요.");
        }

        currencyRepository.delete(currency);

        return true;
    }

    private void unsetAllBaseCurrencies() {
        currencyRepository.findAllByBaseCurrencyTrue().forEach(Currency::unsetBaseCurrency);
    }

    private String normalizeCode(String currencyCode) {
        if (currencyCode == null || currencyCode.isBlank()) {
            throw new IllegalArgumentException("통화 코드는 필수입니다.");
        }

        return currencyCode.trim().toUpperCase();
    }

    /** 지정 통화의 활성 상태를 바꾸어 저장한다. 명시적으로 true인 값만 활성으로 처리한다. */
    @Transactional
    public AdminCurrencyResponseDto updateEnabled(Long currencyId, CurrencyEnabledUpdateRequestDto dto) {
        Currency currency = currencyRepository.findById(currencyId)
                                    .orElseThrow(() -> new IllegalArgumentException("통화를 찾을 수 없습니다."));

        currency.changeEnabled(Boolean.TRUE.equals(dto.enabled()));

        return AdminCurrencyResponseDto.from(currency);
    }

    /** 활성 상태인 통화를 기본값으로 지정한다. 기존 기본 표시를 같은 트랜잭션에서 해제하며 비활성 통화는 거절한다. */
    @Transactional
    public AdminCurrencyResponseDto setBaseCurrency(Long currencyId) {
        Currency targetCurrency = currencyRepository.findById(currencyId)
                                          .orElseThrow(() -> new IllegalArgumentException("통화를 찾을 수 없습니다."));

        if (!targetCurrency.isEnabled()) {
            throw new IllegalArgumentException("비활성화된 통화는 기본 통화로 설정할 수 없습니다.");
        }

        // 새 대상으로 사용할 수 있음을 확인한 뒤 기존 기본값을 해제한다.
        currencyRepository.findAllByBaseCurrencyTrue().forEach(Currency::unsetBaseCurrency);

        targetCurrency.setBaseCurrency();

        return AdminCurrencyResponseDto.from(targetCurrency);
    }
}
