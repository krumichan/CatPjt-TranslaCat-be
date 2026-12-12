package jp.co.translacat.domain.accountbook.transaction.query;

import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.transaction.enums.AccountBookTransactionType;
import jp.co.translacat.domain.accountbook.transaction.repository.AccountBookTransactionRepository;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class AccountBookTransactionQueryServiceTest {
    // 상점 제안을 조회하기 전에 가계부 접근을 확인하고 검색어와 수입 유형을 저장소에 전달하는지 확인한다.
    @Test
    void storeSuggestionsAreScopedByTransactionTypeAfterAccessValidation() {
        var access = mock(AccountBookAccessService.class);
        var repository = mock(AccountBookTransactionRepository.class);
        var service = new AccountBookTransactionQueryService(access, repository);
        when(repository.findStoreSuggestions(1L, AccountBookTransactionType.INCOME, "salary")).thenReturn(List.of());

        assertThat(service.getStoreSuggestions(1L, AccountBookTransactionType.INCOME, "salary", 2L)).isEmpty();


        // 응답을 읽은 후 접근 검사에 쓰인 계정과 가계부, 실제 추천 검색의 거래 유형과 검색어를 대조한다.
        verify(access).validateAccessible(1L, 2L);
        verify(repository).findStoreSuggestions(1L, AccountBookTransactionType.INCOME, "salary");
    }
}
