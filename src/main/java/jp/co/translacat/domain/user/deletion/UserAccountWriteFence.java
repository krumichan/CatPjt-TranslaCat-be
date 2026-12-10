package jp.co.translacat.domain.user.deletion;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.global.exception.BusinessException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 계정 소유 데이터를 쓰는 트랜잭션은 탈퇴 전환과 같은 사용자 행을 직렬화한다. */
public final class UserAccountWriteFence {
    private UserAccountWriteFence() {
    }

    /**
     * 활성 계정을 반환하고 실제 쓰기 트랜잭션이면 탈퇴 처리와 같은 사용자 행을 잠근다.
     * @param entities 사용자 상태를 읽을 영속성 관리자
     * @param candidate 인증이나 상위 로직에서 읽은 계정
     * @return 쓰기 경계에서는 잠금 이후 최신 사용자 상태
     * @throws BusinessException 사용자가 없거나 비활성 계정인 경우
     */
    public static User lock(EntityManager entities, User candidate) {
        User current = candidate;
        // read-only 조회는 잠그지 않는다. 쓰기 경계는 OSIV의 오래된 계정 상태를 다시 읽는다.
        if (entities != null
                && candidate != null
                && candidate.getId() != null
                && TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            current = entities.find(User.class, candidate.getId(), LockModeType.PESSIMISTIC_WRITE);
            if (current != null)
                entities.refresh(current, LockModeType.PESSIMISTIC_WRITE);
        }

        // 조회된 최신 상태를 확인해 삭제 상태로 전환된 계정을 쓰기 호출에 넘기지 않는다.
        if (current == null || !current.isActiveAccount()) {
            throw new BusinessException("사용자를 찾을 수 없습니다.", "USER_NOT_FOUND");
        }
        return current;
    }
}
