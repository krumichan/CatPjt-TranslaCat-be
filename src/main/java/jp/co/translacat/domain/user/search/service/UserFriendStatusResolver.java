package jp.co.translacat.domain.user.search.service;

import jp.co.translacat.domain.user.block.service.UserBlockService;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.friend.request.entity.FriendRequest;
import jp.co.translacat.domain.user.friend.request.enums.FriendRequestStatus;
import jp.co.translacat.domain.user.friend.request.repository.FriendRequestRepository;
import jp.co.translacat.domain.user.friend.service.FriendService;
import jp.co.translacat.domain.user.search.enums.UserSearchFriendStatus;

public final class UserFriendStatusResolver {
    private UserFriendStatusResolver() {
    }

    /**
     * 검색하는 사용자 기준으로 대상의 차단·친구·요청 상태를 하나의 화면 상태로 결정한다.
     * @param loginUserId 검색하는 사용자 ID
     * @param targetUser 이미 조회한 검색 대상
     * @param userBlockService 양방향 차단 조회
     * @param friendService 활성 친구 관계 조회
     * @param friendRequestRepository 대기 중인 양방향 요청 조회
     * @return 자신, 차단, 친구, 보낸·받은 요청 또는 관계 없음
     */
    public static UserSearchFriendStatus resolve(Long loginUserId, User targetUser, UserBlockService userBlockService,
            FriendService friendService, FriendRequestRepository friendRequestRepository) {
        Long targetUserId = targetUser.getId();

        if (targetUserId.equals(loginUserId)) {
            return UserSearchFriendStatus.SELF;
        }

        // 자기 조회를 제외한 뒤에는 차단이 친구 관계나 대기 요청보다 우선한다.
        if (userBlockService.isBlockedBetween(loginUserId, targetUserId)) {
            return UserSearchFriendStatus.BLOCKED;
        }

        if (friendService.areFriends(loginUserId, targetUserId)) {
            return UserSearchFriendStatus.FRIEND;
        }

        // 활성 친구가 없을 때만 미처리 요청이 어느 방향인지 조회한다.
        return friendRequestRepository.findBetweenUsersByStatus(loginUserId, targetUserId, FriendRequestStatus.PENDING)
                .map(friendRequest -> resolvePendingRequestStatus(friendRequest, loginUserId))
                .orElse(UserSearchFriendStatus.NONE);
    }

    // 대기 요청의 발신자와 수신자를 로그인 사용자와 대조해 화면에 표시할 방향을 반환한다.
    private static UserSearchFriendStatus resolvePendingRequestStatus(FriendRequest friendRequest, Long loginUserId) {
        if (friendRequest.isRequestedBy(loginUserId)) {
            return UserSearchFriendStatus.REQUEST_SENT;
        }

        if (friendRequest.isReceivedBy(loginUserId)) {
            return UserSearchFriendStatus.REQUEST_RECEIVED;
        }

        return UserSearchFriendStatus.NONE;
    }
}
