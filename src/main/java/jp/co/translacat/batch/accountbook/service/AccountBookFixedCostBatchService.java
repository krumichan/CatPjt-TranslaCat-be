package jp.co.translacat.batch.accountbook.service;

import jp.co.translacat.batch.accountbook.AccountBookFixedCostBatchResult;
import jp.co.translacat.domain.accountbook.fixedcost.dto.AccountBookFixedCostGenerateRequestDto;
import jp.co.translacat.domain.accountbook.fixedcost.dto.AccountBookFixedCostGenerateResponseDto;
import jp.co.translacat.domain.accountbook.fixedcost.repository.AccountBookFixedCostRepository;
import jp.co.translacat.domain.accountbook.fixedcost.service.AccountBookFixedCostService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class AccountBookFixedCostBatchService {
    private final AccountBookFixedCostRepository accountBookFixedCostRepository;
    private final AccountBookFixedCostService accountBookFixedCostService;

    /**
     * 지정 월의 고정비 생성 대상 가계부를 처리하고 성공·실패 및 생성 거래 수를 반환한다.
     * 개별 가계부의 실패는 기록하고 다음 가계부를 계속 처리한다.
     */
    public AccountBookFixedCostBatchResult generateTransactionsForMonth(YearMonth targetMonth) {
        LocalDate targetMonthDate = targetMonth.atDay(1);

        // 월의 첫날을 저장소 조회에 사용해 적용 범위의 고정비가 있는 가계부만 고른다.
        List<Long> accountBookIds = accountBookFixedCostRepository.findGenerationTargetAccountBookIds(targetMonthDate);

        int successAccountBookCount = 0;
        int failedAccountBookCount = 0;
        int generatedTransactionCount = 0;


        // 대상 가계부별로 생성 결과를 집계해 한 가계부의 실패가 뒤의 작업을 중단시키지 않게 한다.
        for (Long accountBookId : accountBookIds) {
            try {
                AccountBookFixedCostGenerateResponseDto response =
                        accountBookFixedCostService.generateTransactionsForBatch(accountBookId,
                                new AccountBookFixedCostGenerateRequestDto(
                                        targetMonth.getYear(), targetMonth.getMonthValue()));

                successAccountBookCount++;
                generatedTransactionCount += response.generatedCount();
            } catch (Exception e) {
                failedAccountBookCount++;

                log.error("Failed to generate fixed cost transactions. accountBookId={}, targetMonth={}", accountBookId,
                        targetMonth, e);
            }
        }

        return new AccountBookFixedCostBatchResult(targetMonth, accountBookIds.size(), successAccountBookCount,
                failedAccountBookCount, generatedTransactionCount);
    }
}
