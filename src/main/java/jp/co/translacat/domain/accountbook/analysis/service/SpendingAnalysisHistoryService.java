package jp.co.translacat.domain.accountbook.analysis.service;

import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.analysis.dto.SpendingAnalysisDtos.*;
import jp.co.translacat.domain.accountbook.analysis.repository.SpendingAnalysisHistoryStore;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@RequiredArgsConstructor
public class SpendingAnalysisHistoryService {
    private final AccountBookAccessService access;
    private final SpendingAnalysisHistoryStore store;

    public void save(Long bookId, Long userId, Response response) {
        // 저장 시에도 접근권한을 다시 확인한다. 외부 AI 호출을 DB 트랜잭션에 포함하지 않는다.
        access.getAccessibleAccountBook(bookId, userId);
        store.save(bookId, userId, response);
    }

    /**
     * 가계부 멤버가 요청한 분석 이력 목록과 전체 건수를 반환한다.
     * 페이지 번호와 크기가 허용 범위를 벗어나면 저장소를 조회하기 전에 400으로 종료한다.
     */
    public HistoryPage list(Long bookId, Long userId, int page, int size) {
        access.getAccessibleAccountBook(bookId, userId);
        if (page < 0 || page > 100000 || size < 1 || size > 50)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_HISTORY_PAGE");
        // 접근과 페이지 범위를 검증한 뒤 저장된 분석을 목록용 요약으로 바꾼다.
        var items = store.list(bookId, page, size)
                            .stream()
                            .map(result
                                    -> new HistoryItem(result.analysisId(), result.periodType(), result.periodStart(),
                                            result.periodEndExclusive(), result.currencyCode(), result.totalExpense(),
                                            result.summary(), result.contextComment(), result.generatedAt(),
                                            result.policyVersion(), result.savings()))
                            .toList();
        return new HistoryPage(items, store.count(bookId), page, size);
    }

    public Response find(Long bookId, Long userId, String analysisId) {
        access.getAccessibleAccountBook(bookId, userId);
        return store.find(bookId, analysisId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ANALYSIS_NOT_FOUND"));
    }

    /**
     * 가계부 접근 확인 후 지정 날짜까지 종료된 기간의 분석 조언을 최대 여섯 건 반환한다.
     * 공급자 입력에 사용할 각 조언은 4,000자까지 포함한다.
     */
    public java.util.List<String> previousAdvice(Long bookId, Long userId, java.time.LocalDate before) {
        access.getAccessibleAccountBook(bookId, userId);

        // 권한을 확인한 뒤 종료 시점이 분석 시작과 겹치지 않는 보고서만 찾아 다음 분석의 과거 문맥으로 사용한다.
        return store.list(bookId, 0, 50)
                .stream()
                .filter(result -> !result.periodEndExclusive().isAfter(before))
                .limit(6)
                .map(result
                        -> result.periodStart() + "~" + result.periodEndExclusive() + ": "
                                + result.findings()
                                        .stream()
                                        .map(finding -> finding.title() + ": " + finding.action())
                                        .collect(java.util.stream.Collectors.joining("; ")))
                .map(text -> text.length() > 4000 ? text.substring(0, 4000) : text)
                .toList();
    }
}
