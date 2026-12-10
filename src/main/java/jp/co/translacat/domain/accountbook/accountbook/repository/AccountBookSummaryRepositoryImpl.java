package jp.co.translacat.domain.accountbook.accountbook.repository;

import com.querydsl.core.types.Expression;
import com.querydsl.core.types.dsl.CaseBuilder;
import com.querydsl.core.types.dsl.Expressions;
import com.querydsl.core.types.dsl.NumberExpression;
import com.querydsl.jpa.impl.JPAQueryFactory;
import jp.co.translacat.domain.accountbook.accountbook.dto.AccountBookSummaryResponseDto;
import jp.co.translacat.domain.accountbook.transaction.enums.AccountBookTransactionType;
import jp.co.translacat.global.utils.QueryDslUtil;
import jp.co.translacat.global.utils.ValueUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;

import static jp.co.translacat.domain.accountbook.accountbook.entity.QAccountBook.accountBook;
import static jp.co.translacat.domain.accountbook.transaction.entity.QAccountBookTransaction.accountBookTransaction;

@Repository
@RequiredArgsConstructor
public class AccountBookSummaryRepositoryImpl implements AccountBookSummaryRepositoryCustom {
    private final JPAQueryFactory queryFactory;

    /**
     * 지정 가계부의 선택한 연·월에 해당하는 수입·지출·잔액과 거래 수를 반환한다.
     * 조회 권한은 호출자가 먼저 확인한다. 집계가 비어 있으면 금액과 거래 수에 0을 사용한다.
     */
    @Override
    public AccountBookSummaryResponseDto getSummary(Long accountBookId, Integer year, Integer month) {
        // 같은 거래 날짜에서 연도·월을 구해 금액과 거래 수에 같은 필터를 적용한다.
        NumberExpression<Integer> transactionYear = QueryDslUtil.yearOf(accountBookTransaction.transactionDate);

        NumberExpression<Integer> transactionMonth = QueryDslUtil.monthOf(accountBookTransaction.transactionDate);

        // 거래 유형을 나눠 수입과 지출을 구한 다음 기간에 맞는 전체 거래 수를 확인한다.
        BigDecimal incomeAmount = sumAmountByType(
                accountBookId, year, month, AccountBookTransactionType.INCOME, transactionYear, transactionMonth);

        BigDecimal expenseAmount = sumAmountByType(
                accountBookId, year, month, AccountBookTransactionType.EXPENSE, transactionYear, transactionMonth);

        Long transactionCount = queryFactory.select(accountBookTransaction.id.count())
                                        .from(accountBookTransaction)
                                        .where(accountBookTransaction.accountBook.id.eq(accountBookId),
                                                year != null ? transactionYear.eq(year) : null,
                                                month != null ? transactionMonth.eq(month) : null)
                                        .fetchOne();

        // 거래 유무와 관계없이 기본 표시 통화가 필요하므로 가계부의 통화 정보를 독립적으로 읽는다.
        var currency = queryFactory.select(accountBook.currency.code, accountBook.currency.decimalPlaces)
                               .from(accountBook)
                               .where(accountBook.id.eq(accountBookId))
                               .fetchOne();

        // 거래 결과가 비어 있을 때 0으로 정규화한 뒤 잔액을 계산해 응답 규격을 유지한다.
        BigDecimal normalizedIncomeAmount = ValueUtil.defaultIfNull(incomeAmount, BigDecimal.ZERO);
        BigDecimal normalizedExpenseAmount = ValueUtil.defaultIfNull(expenseAmount, BigDecimal.ZERO);
        Long normalizedTransactionCount = ValueUtil.defaultIfNull(transactionCount, 0L);

        return new AccountBookSummaryResponseDto(accountBookId,
                currency == null ? null : currency.get(accountBook.currency.code),
                currency == null ? null : currency.get(accountBook.currency.decimalPlaces), normalizedIncomeAmount,
                normalizedExpenseAmount, normalizedIncomeAmount.subtract(normalizedExpenseAmount),
                normalizedTransactionCount);
    }

    private Expression<BigDecimal> amountIfType(AccountBookTransactionType type) {
        return new CaseBuilder()
                .when(accountBookTransaction.type.eq(type))
                .then(accountBookTransaction.amount)
                .otherwise(BigDecimal.ZERO);
    }

    private BigDecimal sumAmountByType(Long accountBookId, Integer year, Integer month, AccountBookTransactionType type,
            NumberExpression<Integer> transactionYear, NumberExpression<Integer> transactionMonth) {
        return queryFactory
                .select(Expressions.numberTemplate(BigDecimal.class, "coalesce(sum({0}), 0)", amountIfType(type)))
                .from(accountBookTransaction)
                .where(accountBookTransaction.accountBook.id.eq(accountBookId),
                        year != null ? transactionYear.eq(year) : null,
                        month != null ? transactionMonth.eq(month) : null)
                .fetchOne();
    }
}
