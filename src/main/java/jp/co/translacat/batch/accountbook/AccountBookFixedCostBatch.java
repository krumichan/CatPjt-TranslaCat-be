package jp.co.translacat.batch.accountbook;

import jp.co.translacat.batch.accountbook.service.AccountBookFixedCostBatchService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.YearMonth;
import java.time.ZoneId;

@Slf4j
@Component
@ConditionalOnProperty(prefix = "translacat.embedded", name = "accountbook-enabled",
        havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
public class AccountBookFixedCostBatch {
    private final AccountBookFixedCostBatchService accountBookFixedCostBatchService;

    @Value("${translacat.batch.fixed-cost.enabled:true}") private boolean enabled;

    @Value("${translacat.batch.zone:Asia/Tokyo}") private String zone;

    /**
     * 지정 시간대의 현재 월에 고정비 거래 생성 작업을 실행하고 처리 결과를 기록한다.
     * 배치 설정이 꺼져 있으면 월을 조회하거나 거래를 생성하지 않는다.
     */
    @Scheduled(cron = "${translacat.batch.fixed-cost.current-month.cron:0 0 3 1 * *}",
            zone = "${translacat.batch.zone:Asia/Tokyo}")
    public void generateCurrentMonthFixedCostTransactions() {
        if (!enabled) {
            log.info("Fixed cost batch is disabled.");
            return;
        }

        // 배치 활성 여부가 확인되면 스케줄러와 같은 시간대에서 대상 월을 결정한다.
        YearMonth targetMonth = YearMonth.now(ZoneId.of(zone));

        log.info("Fixed cost batch started. targetMonth={}", targetMonth);

        AccountBookFixedCostBatchResult result =
                accountBookFixedCostBatchService.generateTransactionsForMonth(targetMonth);

        // 가계부별 실행이 끝난 뒤 대상·성공·실패 가계부와 생성된 거래 수를 요약한다.
        log.info(
                "Fixed cost batch finished. targetMonth={}, targetAccountBookCount={}, successAccountBookCount={}, failedAccountBookCount={}, generatedTransactionCount={}",
                result.targetMonth(), result.targetAccountBookCount(), result.successAccountBookCount(),
                result.failedAccountBookCount(), result.generatedTransactionCount());
    }
}
