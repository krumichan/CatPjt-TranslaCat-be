package jp.co.translacat.domain.accountbook.receiptkeyword.service;

import jp.co.translacat.domain.accountbook.category.entity.AccountBookCategory;
import jp.co.translacat.domain.accountbook.category.repository.AccountBookCategoryRepository;
import jp.co.translacat.domain.accountbook.receiptkeyword.entity.ReceiptKeyword;
import jp.co.translacat.domain.accountbook.receiptkeyword.enums.ReceiptKeywordType;
import jp.co.translacat.domain.accountbook.receiptkeyword.repository.ReceiptKeywordRepository;
import jp.co.translacat.infrastructure.client.ai.server.dto.AiReceiptAnalysisOptions;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ReceiptAnalysisOptionQueryService {
    private final ReceiptKeywordRepository receiptKeywordRepository;
    private final AccountBookCategoryRepository categoryRepository;

    /**
     * 영수증 분석에 적용하는 공통 OCR 규칙과 가계부 활성 분류를 반환한다.
     * 특정 통화에 한정한 키워드는 분석에 포함하지 않는다.
     */
    public AiReceiptAnalysisOptions getOptions(Long accountBookId) {
        // OCR 언어와 통화는 영수증에서 판정한다. 여기서는 통화가 지정되지 않은 활성 규칙만 읽는다.
        var keywords = receiptKeywordRepository
                               .findByCurrencyCodeIsNullAndEnabledTrueAndDeletedFalseOrderByDisplayOrderAscIdAsc();

        // 공통 키워드를 용도별 중복 없이 나눈 뒤 가계부에서 제안할 분류 목록을 합친다.
        return new AiReceiptAnalysisOptions(null, null, words(keywords, ReceiptKeywordType.STOP_AFTER),
                words(keywords, ReceiptKeywordType.IMPORTANT), words(keywords, ReceiptKeywordType.EXCLUDE_ITEM),
                categoryRepository.findByAccountBookIdAndActiveTrueOrderByDisplayOrderAscNameAsc(accountBookId)
                        .stream()
                        .map(AccountBookCategory::getName)
                        .toList(),
                ReceiptCategorySuggestionPolicy.DEFAULT_CATEGORIES);
    }

    private List<String> words(List<ReceiptKeyword> keywords, ReceiptKeywordType type) {
        return keywords.stream()
                .filter(k -> k.getKeywordType() == type)
                .map(ReceiptKeyword::getKeyword)
                .distinct()
                .toList();
    }
}
