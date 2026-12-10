package jp.co.translacat.domain.user.block.repository;

import com.querydsl.core.types.dsl.BooleanExpression;
import com.querydsl.jpa.impl.JPAQueryFactory;
import jp.co.translacat.domain.user.block.entity.QUserBlock;
import jp.co.translacat.domain.user.block.entity.UserBlock;
import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.Optional;

@RequiredArgsConstructor
public class UserBlockRepositoryImpl implements UserBlockRepositoryCustom {
    private final JPAQueryFactory queryFactory;

    /**
     * 차단 방향을 유지한 전체 이력를 조회한다.
     * @param blockerUserId 차단한 사용자 ID
     * @param blockedUserId 차단된 사용자 ID
     * @return 같은 방향의 차단 행 또는 빈 값
     */
    @Override
    public Optional<UserBlock> findByBlockerAndBlocked(Long blockerUserId, Long blockedUserId) {
        QUserBlock userBlock = QUserBlock.userBlock;

        UserBlock result = queryFactory.selectFrom(userBlock)
                                   .where(blockerAndBlocked(userBlock, blockerUserId, blockedUserId))
                                   .fetchFirst();

        return Optional.ofNullable(result);
    }

    /**
     * 활성 차단의 정확한 방향를 조회한다.
     * @param blockerUserId 차단한 사용자 ID
     * @param blockedUserId 차단된 사용자 ID
     * @return 삭제되지 않은 차단 행 또는 빈 값
     */
    @Override
    public Optional<UserBlock> findActiveByBlockerAndBlocked(Long blockerUserId, Long blockedUserId) {
        QUserBlock userBlock = QUserBlock.userBlock;

        UserBlock result =
                queryFactory.selectFrom(userBlock)
                        .where(userBlock.deleted.isFalse(), blockerAndBlocked(userBlock, blockerUserId, blockedUserId))
                        .fetchFirst();

        return Optional.ofNullable(result);
    }

    /**
     * 지정한 방향에서의 활성 차단 여부를 조회한다.
     * @param blockerUserId 차단한 사용자 ID
     * @param blockedUserId 차단된 사용자 ID
     * @return 조건에 맞는 활성 행이 있으면 true
     */
    @Override
    public boolean existsActiveByBlockerAndBlocked(Long blockerUserId, Long blockedUserId) {
        QUserBlock userBlock = QUserBlock.userBlock;

        Integer result =
                queryFactory.selectOne()
                        .from(userBlock)
                        .where(userBlock.deleted.isFalse(), blockerAndBlocked(userBlock, blockerUserId, blockedUserId))
                        .fetchFirst();

        return result != null;
    }

    /**
     * 두 사용자 사이 양방향 활성 차단를 조회한다.
     * @param userId1 첫 사용자 ID
     * @param userId2 두 번째 사용자 ID
     * @return 어느 방향이든 활성 행이 있으면 true
     */
    @Override
    public boolean existsActiveBlockBetweenUsers(Long userId1, Long userId2) {
        QUserBlock userBlock = QUserBlock.userBlock;

        Integer result = queryFactory.selectOne()
                                 .from(userBlock)
                                 .where(userBlock.deleted.isFalse(), blockBetweenUsers(userBlock, userId1, userId2))
                                 .fetchFirst();

        return result != null;
    }

    @Override
    public List<UserBlock> findActiveBlocksByBlockerUserId(Long blockerUserId) {
        QUserBlock userBlock = QUserBlock.userBlock;

        return queryFactory.selectFrom(userBlock)
                .where(userBlock.deleted.isFalse(), userBlock.blockerUser.id.eq(blockerUserId))
                .orderBy(userBlock.createdAt.desc())
                .fetch();
    }

    private BooleanExpression blockBetweenUsers(QUserBlock userBlock, Long userId1, Long userId2) {
        return blockerAndBlocked(userBlock, userId1, userId2).or(blockerAndBlocked(userBlock, userId2, userId1));
    }

    private BooleanExpression blockerAndBlocked(QUserBlock userBlock, Long blockerUserId, Long blockedUserId) {
        return userBlock.blockerUser.id.eq(blockerUserId).and(userBlock.blockedUser.id.eq(blockedUserId));
    }
}
