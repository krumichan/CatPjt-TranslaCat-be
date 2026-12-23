package jp.co.translacat.domain.accountbook.monthlygoal.repository;

import com.querydsl.core.types.Projections;
import com.querydsl.core.types.dsl.Expressions;
import com.querydsl.core.types.dsl.NumberExpression;
import com.querydsl.jpa.impl.JPAQueryFactory;
import jp.co.translacat.domain.accountbook.monthlygoal.dto.AccountBookMonthlyGoalListItemResponseDto;
import jp.co.translacat.domain.accountbook.transaction.enums.AccountBookTransactionType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

import java.util.List;

import static jp.co.translacat.domain.accountbook.monthlygoal.entity.QAccountBookMonthlyGoal.accountBookMonthlyGoal;
import static jp.co.translacat.domain.accountbook.transaction.entity.QAccountBookTransaction.accountBookTransaction;

@Repository
@RequiredArgsConstructor
public class AccountBookMonthlyGoalRepositoryImpl implements AccountBookMonthlyGoalRepositoryCustom {
    private final JPAQueryFactory queryFactory;

    /**
     * 가계부별 월 목표를 최신 월부터 반환하고 해당 월의 지출 거래만 합산한다.
     * 거래가 없는 목표도 포함한다. 가계부 접근 권한은 호출자가 확인한다.
     */
    @Override
    public List<AccountBookMonthlyGoalListItemResponseDto> findAllMonthlyGoalsWithExpenseAmount(Long accountBookId) {
        // 목표 연·월과 비교할 거래 날짜 표현을 먼저 구성한다.
        NumberExpression<Integer> transactionYear =
                Expressions.numberTemplate(Integer.class, "year({0})", accountBookTransaction.transactionDate);
        NumberExpression<Integer> transactionMonth =
                Expressions.numberTemplate(Integer.class, "month({0})", accountBookTransaction.transactionDate);

        // 지출·월 일치 조건을 LEFT JOIN에 두어 거래가 하나도 없는 목표가 검색에서 사라지지 않게 한다.
        return queryFactory
                .select(Projections.constructor(AccountBookMonthlyGoalListItemResponseDto.class,
                        accountBookMonthlyGoal.id, accountBookMonthlyGoal.accountBook.id,
                        accountBookMonthlyGoal.targetYear, accountBookMonthlyGoal.targetMonth,
                        accountBookMonthlyGoal.goalAmount, accountBookTransaction.amount.sum()))
                .from(accountBookMonthlyGoal)
                .leftJoin(accountBookTransaction)
                .on(accountBookTransaction.accountBook.id.eq(accountBookMonthlyGoal.accountBook.id),
                        accountBookTransaction.type.eq(AccountBookTransactionType.EXPENSE),
                        transactionYear.eq(accountBookMonthlyGoal.targetYear),
                        transactionMonth.eq(accountBookMonthlyGoal.targetMonth))
                .where(accountBookMonthlyGoal.accountBook.id.eq(accountBookId))
                .groupBy(accountBookMonthlyGoal.id, accountBookMonthlyGoal.accountBook.id,
                        accountBookMonthlyGoal.targetYear, accountBookMonthlyGoal.targetMonth,
                        accountBookMonthlyGoal.goalAmount)
                .orderBy(accountBookMonthlyGoal.targetYear.desc(), accountBookMonthlyGoal.targetMonth.desc())
                .fetch();
    }
}