package jp.co.translacat.domain.accountbook.accountbook.repository;

import com.querydsl.core.types.Projections;
import com.querydsl.core.types.dsl.CaseBuilder;
import com.querydsl.core.types.dsl.NumberExpression;
import com.querydsl.jpa.impl.JPAQueryFactory;
import jp.co.translacat.domain.accountbook.accountbook.dto.AccountBookResponseDto;
import jp.co.translacat.domain.accountbook.accountbook.dto.AccountBookSearchRequestDto;
import jp.co.translacat.domain.accountbook.transaction.enums.AccountBookTransactionType;
import jp.co.translacat.global.utils.QueryDslUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.List;

import static jp.co.translacat.domain.accountbook.accountbook.entity.QAccountBook.accountBook;
import static jp.co.translacat.domain.accountbook.member.entity.QAccountBookMember.accountBookMember;
import static jp.co.translacat.domain.accountbook.transaction.entity.QAccountBookTransaction.accountBookTransaction;

@Repository
@RequiredArgsConstructor
public class AccountBookRepositoryImpl implements AccountBookRepositoryCustom {
    private final JPAQueryFactory queryFactory;

    /**
     * 사용자가 활성 멤버인 가계부를 검색하고 최신 생성순으로 거래 집계와 역할을 반환한다.
     * 거래가 없는 가계부도 포함하며 검색어·분류 조건은 지정한 경우에만 적용한다.
     */
    @Override
    public List<AccountBookResponseDto> search(Long userId, AccountBookSearchRequestDto condition) {
        // 수입과 지출 합계를 별도로 구성한 뒤 같은 집계에서 잔액과 고유 거래 수를 계산한다.
        NumberExpression<BigDecimal> incomeAmountExpression = amountExpression(AccountBookTransactionType.INCOME);
        NumberExpression<BigDecimal> expenseAmountExpression = amountExpression(AccountBookTransactionType.EXPENSE);

        NumberExpression<BigDecimal> balanceExpression = incomeAmountExpression.subtract(expenseAmountExpression);

        NumberExpression<Long> transactionCountExpression = accountBookTransaction.id.countDistinct();

        // 활성 멤버와 통화를 연결해 접근 범위를 제한하고, 거래는 LEFT JOIN으로 묶어 빈 가계부를 보존한다.
        return queryFactory
                .select(Projections.constructor(AccountBookResponseDto.class, accountBook.id, accountBook.name,
                        accountBook.description, accountBook.category, accountBook.currency.code,
                        accountBook.currency.symbol, accountBook.currency.decimalPlaces, incomeAmountExpression,
                        expenseAmountExpression, balanceExpression, transactionCountExpression, accountBookMember.role))
                .from(accountBook)
                .join(accountBook.currency)
                .join(accountBookMember)
                .on(accountBookMember.accountBook.eq(accountBook), accountBookMember.user.id.eq(userId),
                        accountBookMember.deleted.isFalse())
                .leftJoin(accountBookTransaction)
                .on(accountBookTransaction.accountBook.eq(accountBook))
                .where(accountBook.deleted.isFalse(),
                        QueryDslUtil.anyContainsIgnoreCaseIfHasText(
                                condition.getKeyword(), accountBook.name, accountBook.description),
                        QueryDslUtil.eqIfNotNull(accountBook.category, condition.getCategory()))
                .groupBy(accountBook.id, accountBook.name, accountBook.description, accountBook.category,
                        accountBook.currency.code, accountBook.currency.symbol, accountBook.currency.decimalPlaces,
                        accountBookMember.role, accountBook.createdAt)
                .orderBy(accountBook.createdAt.desc())
                .fetch();
    }

    private NumberExpression<BigDecimal> amountExpression(AccountBookTransactionType type) {
        return new CaseBuilder()
                .when(accountBookTransaction.type.eq(type))
                .then(accountBookTransaction.amount)
                .otherwise(BigDecimal.ZERO)
                .sum()
                .coalesce(BigDecimal.ZERO);
    }
}
