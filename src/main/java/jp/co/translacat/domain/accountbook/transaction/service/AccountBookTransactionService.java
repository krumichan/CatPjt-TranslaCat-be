package jp.co.translacat.domain.accountbook.transaction.service;

import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.category.entity.AccountBookCategory;
import jp.co.translacat.domain.accountbook.category.service.AccountBookCategoryService;
import jp.co.translacat.domain.accountbook.transaction.dto.*;
import jp.co.translacat.domain.accountbook.transaction.entity.AccountBookTransaction;
import jp.co.translacat.domain.accountbook.transaction.repository.AccountBookTransactionRepository;
import jp.co.translacat.global.utils.PagingUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.web.PagedModel;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookTransactionService {
    private final AccountBookAccessService accountBookAccessService;
    private final AccountBookTransactionRepository accountBookTransactionRepository;
    private final AccountBookCategoryService accountBookCategoryService;

    /**
     * 활성 멤버의 가계부에서 필터에 맞는 거래 페이지와 가계부 표시 통화를 반환한다.
     */
    public AccountBookTransactionListResponseDto getTransactions(
            Long accountBookId, AccountBookTransactionRequestDto request, Long userId) {
        AccountBook accountBook = accountBookAccessService.getAccessibleAccountBook(accountBookId, userId);

        // 가계부 접근이 확인된 뒤에만 거래 검색 조건을 적용한다.
        Page<AccountBookTransactionResponseDto> page =
                accountBookTransactionRepository.findAllWithPage(accountBookId, request);

        // 저장소의 페이지를 외부 페이지 형식으로 바꿔 같은 가계부의 통화와 함께 돌려준다.
        PagedModel<AccountBookTransactionResponseDto> pagedModel = PagingUtil.toPagedModel(page);

        return new AccountBookTransactionListResponseDto(pagedModel, accountBook.getCurrency().getName());
    }

    /**
     * 가계부 멤버가 수동 거래를 저장하고 저장된 거래의 응답을 반환한다.
     * 가계부 접근을 확인하고 분류를 가져오거나 만든 뒤 거래를 저장한다.
     */
    @Transactional
    public AccountBookTransactionResponseDto createTransaction(
            Long accountBookId, AccountBookTransactionCreateRequestDto request, Long userId) {
        AccountBook accountBook = accountBookAccessService.getAccessibleAccountBook(accountBookId, userId);

        // 접근 권한을 확인한 다음 분류를 정규화해 가계부의 실제 분류 이름을 거래에 사용한다.
        AccountBookCategory category =
                accountBookCategoryService.findOrCreateCategory(accountBookId, request.category());

        // 분류가 확정되면 거래를 영속화해 응답에 생성된 거래 ID를 포함한다.
        AccountBookTransaction transaction =
                AccountBookTransaction.create(accountBook, request.type(), request.amount(), request.title(),
                        request.storeName(), category.getName(), request.transactionDate(), request.memo());

        AccountBookTransaction savedTransaction = accountBookTransactionRepository.save(transaction);

        return AccountBookTransactionResponseDto.from(savedTransaction);
    }

    /**
     * 활성 멤버의 가계부에 속한 지정 거래만 수정하고 같은 행의 최신 DTO를 반환한다.
     * 거래를 찾지 못하면 분류 생성이나 거래 수정 전에 예외가 발생한다.
     */
    @Transactional
    public AccountBookTransactionResponseDto updateTransaction(
            Long accountBookId, Long transactionId, AccountBookTransactionUpdateRequestDto request, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        AccountBookTransaction transaction =
                accountBookTransactionRepository.findByIdAndAccountBookId(transactionId, accountBookId)
                        .orElseThrow(() -> new IllegalArgumentException("Transaction not found."));

        // 요청 거래가 해당 가계부에 속하는지 확인한 뒤 분류 정보를 해석한다.
        AccountBookCategory category =
                accountBookCategoryService.findOrCreateCategory(accountBookId, request.category());

        transaction.update(
                request.type(), request.amount(), request.title(), request.storeName(),
                category.getName(), request.transactionDate(), request.memo());

        return AccountBookTransactionResponseDto.from(transaction);
    }

    /**
     * 활성 멤버가 가계부에 속한 지정 거래를 삭제하고 true를 반환한다.
     * 가계부가 다르거나 거래가 없으면 삭제하지 않고 조회 오류를 전달한다.
     */
    @Transactional
    public boolean deleteTransaction(Long accountBookId, Long transactionId, Long userId) {
        accountBookAccessService.validateAccessible(accountBookId, userId);

        AccountBookTransaction transaction =
                accountBookTransactionRepository.findByIdAndAccountBookId(transactionId, accountBookId)
                        .orElseThrow(() -> new IllegalArgumentException("Transaction not found."));


        // 접근 권한과 거래 소속을 모두 확인한 뒤 조회한 행만 삭제한다.
        accountBookTransactionRepository.delete(transaction);

        return true;
    }
}