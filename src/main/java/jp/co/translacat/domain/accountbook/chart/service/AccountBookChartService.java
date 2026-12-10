package jp.co.translacat.domain.accountbook.chart.service;

import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.chart.dto.*;
import jp.co.translacat.domain.accountbook.monthlygoal.service.AccountBookMonthlyGoalQueryService;
import jp.co.translacat.domain.accountbook.transaction.enums.AccountBookTransactionType;
import jp.co.translacat.domain.accountbook.transaction.repository.AccountBookTransactionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.Year;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookChartService {
    private final AccountBookAccessService accountBookAccessService;
    private final AccountBookTransactionRepository accountBookTransactionRepository;
    private final AccountBookMonthlyGoalQueryService accountBookMonthlyGoalQueryService;

    /** 閲覧可能な帳簿について指定年の収入、支出、差額と目標を月ごとに返す。取引がない月は金額を 0 にする。 */
    public AccountBookMonthlyChartResponseDto getMonthlyChart(Long accountBookId, Integer year, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        // 閲覧できる帳簿に絞った後、年の開始以上・翌年の開始未満の範囲を取得する。
        LocalDate startDate = Year.of(year).atMonth(1).atDay(1);
        LocalDate endDate = startDate.plusYears(1);

        List<AccountBookMonthlyTransactionAggregateDto> aggregates =
                accountBookTransactionRepository.aggregateMonthlyAmounts(accountBookId, startDate, endDate);

        Map<Integer, BigDecimal> incomeAmountMap = new HashMap<>();
        Map<Integer, BigDecimal> expenseAmountMap = new HashMap<>();

        for (AccountBookMonthlyTransactionAggregateDto aggregate : aggregates) {
            if (aggregate.type() == AccountBookTransactionType.INCOME) {
                incomeAmountMap.put(aggregate.month(), aggregate.amount());
            } else if (aggregate.type() == AccountBookTransactionType.EXPENSE) {
                expenseAmountMap.put(aggregate.month(), aggregate.amount());
            }
        }

        // 目標は取引とは別に得る。取引がない月も 12 か月の同じ位置に表示する。
        Map<Integer, BigDecimal> goalAmountMap =
                accountBookMonthlyGoalQueryService.getGoalAmountMap(accountBookId, year);

        List<AccountBookMonthlyChartItemResponseDto> months =
                IntStream.rangeClosed(1, 12)
                        .mapToObj(month -> {
                            // 同じ月の集計を合わせてから残高を求める。取引がない場合は収入と支出の双方を 0 にする。
                            BigDecimal incomeAmount = incomeAmountMap.getOrDefault(month, BigDecimal.ZERO);
                            BigDecimal expenseAmount = expenseAmountMap.getOrDefault(month, BigDecimal.ZERO);
                            BigDecimal balance = incomeAmount.subtract(expenseAmount);

                            BigDecimal expenseGoalAmount = goalAmountMap.get(month);

                            return new AccountBookMonthlyChartItemResponseDto(
                                    year, month, incomeAmount, expenseAmount, balance, expenseGoalAmount);
                        })
                        .toList();

        return new AccountBookMonthlyChartResponseDto(year, months);
    }

    /** 指定月または全期間の支出をカテゴリ別に集計し、帳簿の閲覧権限があるユーザーへ返す。 */
    public AccountBookRankingChartResponseDto getCategoryChart(
            Long accountBookId, Integer year, Integer month, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        ChartDateRange dateRange = resolveDateRange(year, month);

        List<AccountBookRankingChartAggregateDto> aggregates =
                accountBookTransactionRepository.aggregateExpenseAmountsByCategory(
                        accountBookId, dateRange.startDate(), dateRange.endDate());

        return toRankingChartResponse(year, month, aggregates);
    }

    /** 指定月または全期間の支出を店舗別に集計し、帳簿の閲覧権限があるユーザーへ返す。 */
    public AccountBookRankingChartResponseDto getStoreChart(
            Long accountBookId, Integer year, Integer month, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        ChartDateRange dateRange = resolveDateRange(year, month);

        List<AccountBookRankingChartAggregateDto> aggregates =
                accountBookTransactionRepository.aggregateExpenseAmountsByStore(
                        accountBookId, dateRange.startDate(), dateRange.endDate());

        return toRankingChartResponse(year, month, aggregates);
    }

    // 集計全体の合計を分母にして、各項目の支出割合を付ける。結果の並びは集計側の順序を使う。
    private AccountBookRankingChartResponseDto toRankingChartResponse(
            Integer year, Integer month, List<AccountBookRankingChartAggregateDto> aggregates) {
        BigDecimal totalAmount = aggregates.stream()
                                         .map(AccountBookRankingChartAggregateDto::amount)
                                         .reduce(BigDecimal.ZERO, BigDecimal::add);

        List<AccountBookRankingChartItemResponseDto> items =
                aggregates.stream()
                        .map(aggregate
                                -> new AccountBookRankingChartItemResponseDto(aggregate.name(), aggregate.amount(),
                                        aggregate.transactionCount(),
                                        calculatePercentage(aggregate.amount(), totalAmount), aggregate.groupKey()))
                        .toList();

        return new AccountBookRankingChartResponseDto(year, month, totalAmount, items);
    }

    // 合計が 0 なら 0 を返す。割合は百分率で小数点以下二桁に丸める。
    private BigDecimal calculatePercentage(BigDecimal amount, BigDecimal totalAmount) {
        if (totalAmount.compareTo(BigDecimal.ZERO) == 0) {
            return BigDecimal.ZERO;
        }

        return amount.multiply(BigDecimal.valueOf(100)).divide(totalAmount, 2, RoundingMode.HALF_UP);
    }

    // 両方未指定なら期間条件なし。一方だけの場合は拒否し、指定月の末端には翌月の開始を使う。
    private ChartDateRange resolveDateRange(Integer year, Integer month) {
        if (year == null && month == null) {
            return new ChartDateRange(null, null);
        }

        if (year == null || month == null) {
            throw new IllegalArgumentException("year와 month는 함께 지정해야 합니다.");
        }

        YearMonth yearMonth = YearMonth.of(year, month);

        return new ChartDateRange(yearMonth.atDay(1), yearMonth.plusMonths(1).atDay(1));
    }

    private record ChartDateRange(LocalDate startDate, LocalDate endDate) {}
}
