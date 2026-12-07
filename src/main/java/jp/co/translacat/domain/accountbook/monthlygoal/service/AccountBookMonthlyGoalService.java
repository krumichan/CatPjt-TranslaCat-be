package jp.co.translacat.domain.accountbook.monthlygoal.service;

import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.monthlygoal.dto.AccountBookMonthlyGoalListItemResponseDto;
import jp.co.translacat.domain.accountbook.monthlygoal.dto.AccountBookMonthlyGoalRequestDto;
import jp.co.translacat.domain.accountbook.monthlygoal.entity.AccountBookMonthlyGoal;
import jp.co.translacat.domain.accountbook.monthlygoal.repository.AccountBookMonthlyGoalRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class AccountBookMonthlyGoalService {
    private final AccountBookAccessService accountBookAccessService;
    private final AccountBookMonthlyGoalRepository accountBookMonthlyGoalRepository;

    public AccountBookMonthlyGoal getMonthlyGoalOrNull(Long accountBookId, Integer year, Integer month, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        return accountBookMonthlyGoalRepository
                .findByAccountBookIdAndTargetYearAndTargetMonth(accountBookId, year, month)
                .orElse(null);
    }

    public List<AccountBookMonthlyGoalListItemResponseDto> getMonthlyGoalList(Long accountBookId, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        return accountBookMonthlyGoalRepository.findAllMonthlyGoalsWithExpenseAmount(accountBookId);
    }

    /**
     * 가계부 멤버가 지정한 연·월의 목표금액을 한 트랜잭션에서 저장한다.
     * 같은 기간 목표가 있으면 금액을 갱신하고 없으면 새 목표를 만든다.
     */
    @Transactional
    public AccountBookMonthlyGoal saveMonthlyGoal(
            Long accountBookId, AccountBookMonthlyGoalRequestDto request, Long userId) {
        AccountBook accountBook = accountBookAccessService.getAccessibleAccountBook(accountBookId, userId);

        // 가계부 접근을 확인한 후 동일 월의 행을 먼저 찾는다. 이미 있으면 식별자를 유지하고 금액만 바꾼다.
        AccountBookMonthlyGoal monthlyGoal =
                accountBookMonthlyGoalRepository
                        .findByAccountBookIdAndTargetYearAndTargetMonth(accountBookId, request.year(), request.month())
                        .map(goal -> {
                            goal.updateGoalAmount(request.goalAmount());
                            return goal;
                        })
                        .orElseGet(() -> AccountBookMonthlyGoal.create(
                                accountBook, request.year(), request.month(), request.goalAmount()));

        return accountBookMonthlyGoalRepository.save(monthlyGoal);
    }

    @Transactional
    public void deleteMonthlyGoal(Long accountBookId, Integer year, Integer month, Long userId) {
        accountBookAccessService.getAccessibleAccountBook(accountBookId, userId);

        accountBookMonthlyGoalRepository.findByAccountBookIdAndTargetYearAndTargetMonth(accountBookId, year, month)
                .ifPresent(accountBookMonthlyGoalRepository::delete);
    }
}
