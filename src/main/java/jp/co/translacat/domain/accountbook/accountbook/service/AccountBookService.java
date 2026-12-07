package jp.co.translacat.domain.accountbook.accountbook.service;

import jp.co.translacat.domain.accountbook.accountbook.dto.AccountBookCreateRequestDto;
import jp.co.translacat.domain.accountbook.accountbook.dto.AccountBookResponseDto;
import jp.co.translacat.domain.accountbook.accountbook.dto.AccountBookSearchRequestDto;
import jp.co.translacat.domain.accountbook.accountbook.dto.AccountBookUpdateRequestDto;
import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.accountbook.repository.AccountBookRepository;
import jp.co.translacat.domain.accountbook.member.entity.AccountBookMember;
import jp.co.translacat.domain.accountbook.member.enums.AccountBookMemberRole;
import jp.co.translacat.domain.accountbook.member.repository.AccountBookMemberRepository;
import jp.co.translacat.domain.currency.entity.Currency;
import jp.co.translacat.domain.currency.service.CurrencyService;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.service.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookService {
    private final AccountBookRepository accountBookRepository;
    private final UserService userService;
    private final CurrencyService currencyService;
    private final AccountBookMemberRepository accountBookMemberRepository;
    private final AccountBookAccessService accountBookAccessService;

    /**
     * 사용자와 활성 통화를 확인해 새 가계부와 첫 소유자 멤버십을 한 트랜잭션에 저장한다.
     * 성공하면 소유자 역할이 담긴 가계부 응답을 반환한다.
     */
    @Transactional
    public AccountBookResponseDto register(Long userId, AccountBookCreateRequestDto dto) {
        // 가계부와 멤버를 저장하기 전에 소유 계정과 활성 통화를 확정한다.
        User user = userService.getById(userId);
        Currency currency = currencyService.getEnabledCurrencyByCode(dto.currencyCode());

        // 가계부를 먼저 저장해야 생성한 식별자를 참조하는 소유자 멤버십을 만들 수 있다.
        AccountBook accountBook = AccountBook.create(user, currency, dto.name(), dto.category());

        AccountBook savedAccountBook = accountBookRepository.save(accountBook);

        accountBookMemberRepository.save(AccountBookMember.createOwner(savedAccountBook, user));

        return AccountBookResponseDto.from(savedAccountBook, AccountBookMemberRole.OWNER);
    }

    @Transactional(readOnly = true)
    public AccountBookResponseDto get(Long userId, Long accountBookId) {
        AccountBook accountBook = accountBookAccessService.getAccessibleAccountBook(accountBookId, userId);

        return AccountBookResponseDto.from(accountBook, getMyRole(accountBookId, userId));
    }

    public List<AccountBookResponseDto> list(Long userId, AccountBookSearchRequestDto searchDto) {
        return accountBookRepository.search(userId, searchDto);
    }

    /**
     * 활성 멤버십과 소유자 권한을 확인한 뒤 가계부 이름·설명·분류를 수정한다.
     * 응답에는 호출자의 기존 멤버 역할이 포함된다.
     */
    @Transactional
    public AccountBookResponseDto updateAccountBook(
            Long accountBookId, AccountBookUpdateRequestDto request, Long userId) {
        // 가계부가 접근 가능한지 확인할 멤버 행을 먼저 읽어 응답 역할과 미존재 오류를 유지한다.
        AccountBookMember member =
                accountBookMemberRepository.findByAccountBook_IdAndUser_IdAndDeletedFalse(accountBookId, userId)
                        .orElseThrow(() -> new IllegalArgumentException("가계부를 찾을 수 없습니다."));

        AccountBook accountBook = accountBookAccessService.getOwnerAccountBook(accountBookId, userId);

        // 소유자 검사를 통과한 경우에만 트랜잭션 안에서 엔티티를 변경한다.
        accountBook.update(request.name(), request.description(), request.category());

        return AccountBookResponseDto.from(accountBook, member.getRole());
    }

    /**
     * 소유자인 경우 가계부를 소프트 삭제하고 true를 반환한다.
     * 접근 불가와 소유권 부족은 권한 검사에서 예외로 전달된다.
     */
    @Transactional
    public boolean deleteAccountBook(Long accountBookId, Long userId) {
        AccountBook accountBook = accountBookAccessService.getOwnerAccountBook(accountBookId, userId);


        // 소유권을 확인한 뒤 삭제 상태를 반영해 활성 조회에서 제외되게 한다.
        accountBook.softDelete();

        return true;
    }

    private AccountBookMemberRole getMyRole(Long accountBookId, Long userId) {
        return accountBookMemberRepository.findByAccountBook_IdAndUser_IdAndDeletedFalse(accountBookId, userId)
                .map(AccountBookMember::getRole)
                .orElseThrow(() -> new IllegalArgumentException("가계부를 찾을 수 없습니다."));
    }
}
