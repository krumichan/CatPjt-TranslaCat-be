package jp.co.translacat.domain.accountbook.receiptkeyword.service;

import jp.co.translacat.domain.accountbook.receiptkeyword.dto.*;
import jp.co.translacat.domain.accountbook.receiptkeyword.entity.ReceiptKeyword;
import jp.co.translacat.domain.accountbook.receiptkeyword.entity.ReceiptOcrSetting;
import jp.co.translacat.domain.accountbook.receiptkeyword.enums.ReceiptKeywordType;
import jp.co.translacat.domain.accountbook.receiptkeyword.repository.ReceiptKeywordRepository;
import jp.co.translacat.domain.accountbook.receiptkeyword.repository.ReceiptOcrSettingRepository;
import jp.co.translacat.domain.currency.repository.CurrencyRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AdminReceiptAiSettingService {
    private final ReceiptOcrSettingRepository receiptOcrSettingRepository;
    private final ReceiptKeywordRepository receiptKeywordRepository;
    private final CurrencyRepository currencyRepository;

    public List<AdminReceiptOcrSettingResponseDto> getOcrSettings() {
        return receiptOcrSettingRepository.findAllByDeletedFalseOrderByCurrencyCodeAsc()
                .stream()
                .map(AdminReceiptOcrSettingResponseDto::from)
                .toList();
    }

    /**
     * 보존 중인 OCR 설정을 찾아 언어와 사용 여부를 변경한다. 삭제된 설정은 조회 오류로 처리한다.
     */
    @Transactional
    public AdminReceiptOcrSettingResponseDto updateOcrSetting(
            Long settingId, AdminReceiptOcrSettingUpdateRequestDto request) {
        ReceiptOcrSetting setting = receiptOcrSettingRepository.findByIdAndDeletedFalse(settingId).orElseThrow(
                () -> new IllegalArgumentException("OCR 설정을 찾을 수 없습니다."));

        // 대상 행을 확인한 뒤 필수 언어를 정규화하고 사용 여부와 함께 갱신한다.
        setting.update(normalizeOcrLanguage(request.ocrLanguage()), request.enabled());

        return AdminReceiptOcrSettingResponseDto.from(setting);
    }

    public List<AdminReceiptKeywordResponseDto> getKeywords() {
        return receiptKeywordRepository
                .findAllByDeletedFalseOrderByOcrLanguageAscCurrencyCodeAscKeywordTypeAscDisplayOrderAscIdAsc()
                .stream()
                .map(AdminReceiptKeywordResponseDto::from)
                .toList();
    }

    /**
     * 새 영수증 키워드의 통화·OCR 언어·유형·문구 조합을 검증하고 등록한다.
     * 사용 여부가 생략되면 활성으로 저장한다. 등록되지 않은 통화나 중복 조합은 거절한다.
     */
    @Transactional
    public AdminReceiptKeywordResponseDto createKeyword(AdminReceiptKeywordCreateRequestDto request) {
        String currencyCode = normalizeCurrencyCodeOrNull(request.currencyCode());
        String ocrLanguage = normalizeOcrLanguage(request.ocrLanguage());
        ReceiptKeywordType keywordType = request.keywordType();
        String keyword = normalizeKeyword(request.keyword());

        // 정규화된 조합을 사용해 통화 등록 여부와 중복을 검사한 뒤 새 행을 저장한다.
        validateCurrencyCodeIfPresent(currencyCode);
        validateDuplicateKeyword(null, currencyCode, ocrLanguage, keywordType, keyword);

        ReceiptKeyword savedKeyword =
                receiptKeywordRepository.save(ReceiptKeyword.create(currencyCode, ocrLanguage, keywordType, keyword,
                        request.enabled() == null || Boolean.TRUE.equals(request.enabled()), request.displayOrder()));

        return AdminReceiptKeywordResponseDto.from(savedKeyword);
    }

    /**
     * 삭제되지 않은 영수증 키워드의 조합과 표시 설정을 수정한다.
     * 현재 키워드를 제외한 기존 조합과 충돌하지 않는지 확인한다.
     */
    @Transactional
    public AdminReceiptKeywordResponseDto updateKeyword(Long keywordId, AdminReceiptKeywordUpdateRequestDto request) {
        ReceiptKeyword targetKeyword = receiptKeywordRepository.findByIdAndDeletedFalse(keywordId).orElseThrow(
                () -> new IllegalArgumentException("키워드를 찾을 수 없습니다."));

        String currencyCode = normalizeCurrencyCodeOrNull(request.currencyCode());
        String ocrLanguage = normalizeOcrLanguage(request.ocrLanguage());
        ReceiptKeywordType keywordType = request.keywordType();
        String keyword = normalizeKeyword(request.keyword());

        // 대상 행과 정규화한 새 조합이 확정된 뒤에만 통화와 중복을 대조해 현재 행이 중복으로 잡히지 않게 한다.
        validateCurrencyCodeIfPresent(currencyCode);
        validateDuplicateKeyword(keywordId, currencyCode, ocrLanguage, keywordType, keyword);

        targetKeyword.update(
                currencyCode, ocrLanguage, keywordType, keyword, request.enabled(), request.displayOrder());

        return AdminReceiptKeywordResponseDto.from(targetKeyword);
    }

    /**
     * 삭제되지 않은 키워드를 소프트 삭제하고 성공 여부를 반환한다. 대상이 없으면 예외가 발생한다.
     */
    @Transactional
    public Boolean deleteKeyword(Long keywordId) {
        ReceiptKeyword keyword = receiptKeywordRepository.findByIdAndDeletedFalse(keywordId).orElseThrow(
                () -> new IllegalArgumentException("키워드를 찾을 수 없습니다."));

        // 대상 키워드의 삭제 여부를 먼저 확인한 뒤 선택 목록에서 빠지도록 상태를 기록한다.
        keyword.delete();

        return true;
    }

    private void validateDuplicateKeyword(Long currentKeywordId, String currencyCode, String ocrLanguage,
            ReceiptKeywordType keywordType, String keyword) {
        receiptKeywordRepository
                .findFirstByCurrencyCodeAndOcrLanguageAndKeywordTypeAndKeywordAndDeletedFalse(
                        currencyCode, ocrLanguage, keywordType, keyword)
                .filter(existingKeyword -> !existingKeyword.getId().equals(currentKeywordId))
                .ifPresent(existingKeyword -> { throw new IllegalArgumentException("이미 등록된 키워드입니다."); });
    }

    private void validateCurrencyCodeIfPresent(String currencyCode) {
        if (currencyCode == null) {
            return;
        }

        if (!currencyRepository.existsByCode(currencyCode)) {
            throw new IllegalArgumentException("등록되지 않은 통화 코드입니다.");
        }
    }

    private String normalizeCurrencyCodeOrNull(String currencyCode) {
        if (currencyCode == null || currencyCode.isBlank()) {
            return null;
        }

        return currencyCode.trim().toUpperCase();
    }

    private String normalizeOcrLanguage(String ocrLanguage) {
        if (ocrLanguage == null || ocrLanguage.isBlank()) {
            throw new IllegalArgumentException("OCR 언어는 필수입니다.");
        }

        return ocrLanguage.trim().toLowerCase();
    }

    private String normalizeKeyword(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            throw new IllegalArgumentException("키워드는 필수입니다.");
        }

        return keyword.trim();
    }
}