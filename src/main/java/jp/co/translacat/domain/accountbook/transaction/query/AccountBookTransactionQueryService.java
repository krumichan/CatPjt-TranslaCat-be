package jp.co.translacat.domain.accountbook.transaction.query;

import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.transaction.dto.AccountBookStoreSuggestionResponseDto;
import jp.co.translacat.domain.accountbook.transaction.dto.AccountBookTransactionMonthResponseDto;
import jp.co.translacat.domain.accountbook.transaction.enums.AccountBookTransactionType;
import jp.co.translacat.domain.accountbook.transaction.repository.AccountBookTransactionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookTransactionQueryService {
    private final AccountBookAccessService accountBookAccessService;
    private final AccountBookTransactionRepository accountBookTransactionRepository;

    public BigDecimal getMonthlyExpenseAmount(Long accountBookId, Integer year, Integer month) {
        return accountBookTransactionRepository.sumExpenseAmountByMonth(accountBookId, year, month);
    }

    public BigDecimal getMonthlyExpenseAmount(Long accountBookId, Integer year, Integer month, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        return getMonthlyExpenseAmount(accountBookId, year, month);
    }

    /**
     * 가계부 멤버에게 기존 거래가 있는 월을 반환한다.
     * 현재 월이 저장소 결과에 없으면 서버의 현재 연·월을 맨 앞에 추가한다.
     */
    public List<AccountBookTransactionMonthResponseDto> getTransactionMonths(Long accountBookId, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        // 조회 권한 이후 월 목록을 복사해 현재 월을 추가할 수 있는 목록을 만든다.
        List<AccountBookTransactionMonthResponseDto> months =
                new ArrayList<>(accountBookTransactionRepository.findTransactionMonths(accountBookId));

        // 현재 연·월을 조회 결과와 같은 키 형식으로 계산한 뒤 중복 없이 보완한다.
        YearMonth currentYearMonth = YearMonth.now();
        String currentMonthValue = "%04d-%02d".formatted(currentYearMonth.getYear(), currentYearMonth.getMonthValue());

        boolean hasCurrentMonth = months.stream().anyMatch(month -> month.value().equals(currentMonthValue));

        if (!hasCurrentMonth) {
            months.addFirst(AccountBookTransactionMonthResponseDto.of(
                    currentYearMonth.getYear(), currentYearMonth.getMonthValue(), true));
        }

        return months;
    }

    public List<AccountBookStoreSuggestionResponseDto> getStoreSuggestions(
            Long accountBookId, AccountBookTransactionType type, String keyword, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        return accountBookTransactionRepository.findStoreSuggestions(accountBookId, type, keyword);
    }
}
