package jp.co.translacat.domain.user.friend.repository;

import com.querydsl.core.types.dsl.BooleanExpression;
import com.querydsl.jpa.impl.JPAQueryFactory;
import jp.co.translacat.domain.user.friend.entity.Friend;
import jp.co.translacat.domain.user.friend.entity.QFriend;
import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.Optional;

@RequiredArgsConstructor
public class FriendRepositoryImpl implements FriendRepositoryCustom {
    private final JPAQueryFactory queryFactory;

    /**
     * 복원 후보를 포함한 양방향 친구 관계를 조회한다.
     * @param userId1 첫 사용자 ID
     * @param userId2 두 번째 사용자 ID
     * @return 같은 사용자 조합의 관계 또는 빈 값
     */
    @Override
    public Optional<Friend> findByUserIds(Long userId1, Long userId2) {
        QFriend friend = QFriend.friend;

        Friend result = queryFactory.selectFrom(friend).where(betweenUsers(friend, userId1, userId2)).fetchFirst();

        return Optional.ofNullable(result);
    }

    /**
     * 논리 삭제를 제외한 친구 관계를 조회한다.
     * @param userId1 첫 사용자 ID
     * @param userId2 두 번째 사용자 ID
     * @return 두 사람의 활성 관계 또는 빈 값
     */
    @Override
    public Optional<Friend> findActiveByUserIds(Long userId1, Long userId2) {
        QFriend friend = QFriend.friend;

        Friend result = queryFactory.selectFrom(friend)
                                .where(friend.deleted.isFalse(), betweenUsers(friend, userId1, userId2))
                                .fetchFirst();

        return Optional.ofNullable(result);
    }

    /**
     * 두 사용자 간 활성 친구 여부를 조회한다.
     * @param userId1 첫 사용자 ID
     * @param userId2 두 번째 사용자 ID
     * @return 활성 행이 하나라도 있으면 true
     */
    @Override
    public boolean existsActiveByUserIds(Long userId1, Long userId2) {
        QFriend friend = QFriend.friend;

        Integer result = queryFactory.selectOne()
                                 .from(friend)
                                 .where(friend.deleted.isFalse(), betweenUsers(friend, userId1, userId2))
                                 .fetchFirst();

        return result != null;
    }

    @Override
    public List<Friend> findActiveFriendsByUserId(Long userId) {
        QFriend friend = QFriend.friend;

        return queryFactory.selectFrom(friend)
                .where(friend.deleted.isFalse(), friend.userLow.id.eq(userId).or(friend.userHigh.id.eq(userId)))
                .orderBy(friend.createdAt.desc())
                .fetch();
    }

    private BooleanExpression betweenUsers(QFriend friend, Long userId1, Long userId2) {
        return friend.userLow.id.eq(userId1)
                .and(friend.userHigh.id.eq(userId2))
                .or(friend.userLow.id.eq(userId2).and(friend.userHigh.id.eq(userId1)));
    }
}
