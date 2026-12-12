package jp.co.translacat.domain.accountbook.accountbook.service;

import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.accountbook.repository.AccountBookRepository;
import jp.co.translacat.domain.accountbook.member.enums.AccountBookMemberRole;
import jp.co.translacat.domain.accountbook.member.repository.AccountBookMemberRepository;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.deletion.UserAccountWriteFence;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookAccessService {
    private final AccountBookRepository accountBookRepository;
    private final AccountBookMemberRepository accountBookMemberRepository;

    @PersistenceContext private EntityManager entities;

    public AccountBook getActiveAccountBook(Long accountBookId) {
        return accountBookRepository.findByIdAndDeletedFalse(accountBookId)
                .orElseThrow(() -> new IllegalArgumentException("가계부를 찾을 수 없습니다."));
    }

    /**
     * 계정 ID와 가계부 ID로 활성 멤버십이 있는 가계부를 반환한다.
     * 가계부 부재와 접근 불가는 같은 오류로 전달한다. 실제 쓰기 트랜잭션에서는 계정 삭제와 경쟁하지 않도록 사용자 영역을 잠근다.
     */
    public AccountBook getAccessibleAccountBook(Long accountBookId, Long userId) {
        // 이미 시작된 거래/초대 쓰기도 탈퇴 상태 전환 뒤 계정 데이터를 되살리지 않는다.
        if (entities != null)
            UserAccountWriteFence.lock(entities, entities.find(User.class, userId));

        // 계정 상태 확인을 먼저 마친 뒤 존재하는 가계부와 현재 멤버십을 대조한다.
        AccountBook accountBook = getActiveAccountBook(accountBookId);

        boolean accessible =
                accountBookMemberRepository.existsByAccountBook_IdAndUser_IdAndDeletedFalse(accountBookId, userId);

        if (!accessible) {
            throw new IllegalArgumentException("가계부를 찾을 수 없습니다.");
        }

        return accountBook;
    }

    /**
     * 활성 멤버 중 소유자 역할인 경우에만 같은 가계부를 반환한다.
     * 멤버십 접근에 실패하면 조회 오류가 먼저 전달되며, 멤버가 소유자가 아니면 권한 오류가 발생한다.
     */
    public AccountBook getOwnerAccountBook(Long accountBookId, Long userId) {
        AccountBook accountBook = getAccessibleAccountBook(accountBookId, userId);

        // 접근 가능한 가계부를 얻은 뒤 별도로 소유자 역할을 확인해 일반 멤버에게 관리 권한이 생기지 않도록 한다.
        boolean owner = accountBookMemberRepository.existsByAccountBook_IdAndUser_IdAndRoleAndDeletedFalse(
                accountBookId, userId, AccountBookMemberRole.OWNER);

        if (!owner) {
            throw new IllegalArgumentException("가계부에 대한 권한이 없습니다.");
        }

        return accountBook;
    }

    public void validateAccessible(Long accountBookId, Long userId) {
        getAccessibleAccountBook(accountBookId, userId);
    }
}
