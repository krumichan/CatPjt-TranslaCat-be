package jp.co.translacat.domain.accountbook.monthlygoal.facade;

import jp.co.translacat.domain.accountbook.monthlygoal.dto.AccountBookMonthlyGoalListItemResponseDto;
import jp.co.translacat.domain.accountbook.monthlygoal.dto.AccountBookMonthlyGoalRequestDto;
import jp.co.translacat.domain.accountbook.monthlygoal.dto.AccountBookMonthlyGoalResponseDto;
import jp.co.translacat.domain.accountbook.monthlygoal.entity.AccountBookMonthlyGoal;
import jp.co.translacat.domain.accountbook.monthlygoal.service.AccountBookMonthlyGoalService;
import jp.co.translacat.domain.accountbook.transaction.query.AccountBookTransactionQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

@Component
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookMonthlyGoalFacade {
    private final AccountBookMonthlyGoalService accountBookMonthlyGoalService;
    private final AccountBookTransactionQueryService accountBookTransactionQueryService;

    /**
     * 가계부 멤버가 선택한 월의 목표와 현재 지출을 함께 조회한다.
     * 목표가 없어도 지출을 돌려주며 목표 ID와 금액은 비어 있을 수 있다.
     */
    public AccountBookMonthlyGoalResponseDto getMonthlyGoal(
            Long accountBookId, Integer year, Integer month, Long userId) {
        AccountBookMonthlyGoal monthlyGoal =
                accountBookMonthlyGoalService.getMonthlyGoalOrNull(accountBookId, year, month, userId);

        // 조회 권한을 확인한 뒤 같은 가계부와 기간의 지출을 집계해 사용률을 계산할 수 있게 한다.
        BigDecimal expenseAmount =
                accountBookTransactionQueryService.getMonthlyExpenseAmount(accountBookId, year, month);

        return AccountBookMonthlyGoalResponseDto.of(accountBookId, year, month, monthlyGoal, expenseAmount);
    }

    public List<AccountBookMonthlyGoalListItemResponseDto> getMonthlyGoalList(Long accountBookId, Long userId) {
        return accountBookMonthlyGoalService.getMonthlyGoalList(accountBookId, userId);
    }

    /**
     * 가계부 멤버의 월 목표를 저장하거나 같은 월 목표를 수정하고 최신 지출 집계를 포함해 반환한다.
     */
    @Transactional
    public AccountBookMonthlyGoalResponseDto saveMonthlyGoal(
            Long accountBookId, AccountBookMonthlyGoalRequestDto request, Long userId) {
        AccountBookMonthlyGoal savedGoal =
                accountBookMonthlyGoalService.saveMonthlyGoal(accountBookId, request, userId);

        // 저장한 월 목표와 동일한 가계부·년월의 지출을 읽은 뒤 하나의 응답에 반영한다.
        BigDecimal expenseAmount = accountBookTransactionQueryService.getMonthlyExpenseAmount(
                accountBookId, request.year(), request.month());

        return AccountBookMonthlyGoalResponseDto.of(
                accountBookId, request.year(), request.month(), savedGoal, expenseAmount);
    }

    @Transactional
    public Boolean deleteMonthlyGoal(Long accountBookId, Integer year, Integer month, Long userId) {
        accountBookMonthlyGoalService.deleteMonthlyGoal(accountBookId, year, month, userId);

        return true;
    }
}