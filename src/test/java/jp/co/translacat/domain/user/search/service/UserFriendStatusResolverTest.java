package jp.co.translacat.domain.user.search.service;

import jp.co.translacat.domain.user.block.service.UserBlockService;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.friend.request.entity.FriendRequest;
import jp.co.translacat.domain.user.friend.request.enums.FriendRequestStatus;
import jp.co.translacat.domain.user.friend.request.repository.FriendRequestRepository;
import jp.co.translacat.domain.user.friend.service.FriendService;
import jp.co.translacat.domain.user.search.enums.UserSearchFriendStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UserFriendStatusResolverTest {
    @Mock private UserBlockService userBlockService;

    @Mock private FriendService friendService;

    @Mock private FriendRequestRepository friendRequestRepository;

    @Mock private User targetUser;

    @Mock private FriendRequest friendRequest;

    // 대상 ID가 현재 사용자와 같을 때 저장소를 조회하기 전에 SELF를 반환하는지 검증한다.
    @Test
    void resolveReturnsSelf() {
        when(targetUser.getId()).thenReturn(1L);

        UserSearchFriendStatus result = UserFriendStatusResolver.resolve(
                1L, targetUser, userBlockService, friendService, friendRequestRepository);

        assertThat(result).isEqualTo(UserSearchFriendStatus.SELF);
        verifyNoInteractions(userBlockService, friendService, friendRequestRepository);
    }

    // 차단 상태가 참이면 친구·대기 요청 조회를 생략하고 BLOCKED를 반환하는지 검증한다.
    @Test
    void resolveReturnsBlockedBeforeFriendCheck() {
        when(targetUser.getId()).thenReturn(2L);
        // 서로 다른 ID에서 차단만 설정해 친구 서비스가 필요한지 독립적으로 확인한다.
        when(userBlockService.isBlockedBetween(1L, 2L)).thenReturn(true);

        UserSearchFriendStatus result = UserFriendStatusResolver.resolve(
                1L, targetUser, userBlockService, friendService, friendRequestRepository);

        assertThat(result).isEqualTo(UserSearchFriendStatus.BLOCKED);
        verifyNoInteractions(friendService, friendRequestRepository);
    }

    // 차단이 없고 친구인 경우 저장소에서 대기 요청을 조회하지 않고 FRIEND를 반환하는지 검증한다.
    @Test
    void resolveReturnsFriend() {
        when(targetUser.getId()).thenReturn(2L);
        when(userBlockService.isBlockedBetween(1L, 2L)).thenReturn(false);
        when(friendService.areFriends(1L, 2L)).thenReturn(true);

        UserSearchFriendStatus result = UserFriendStatusResolver.resolve(
                1L, targetUser, userBlockService, friendService, friendRequestRepository);

        assertThat(result).isEqualTo(UserSearchFriendStatus.FRIEND);
        verifyNoInteractions(friendRequestRepository);
    }

    // 차단과 친구가 없고 현재 사용자가 발신자인 대기 요청이면 REQUEST_SENT를 반환하는지 검증한다.
    @Test
    void resolveReturnsRequestSent() {
        when(targetUser.getId()).thenReturn(2L);
        when(userBlockService.isBlockedBetween(1L, 2L)).thenReturn(false);
        when(friendService.areFriends(1L, 2L)).thenReturn(false);
        when(friendRequestRepository.findBetweenUsersByStatus(1L, 2L, FriendRequestStatus.PENDING))
                .thenReturn(Optional.of(friendRequest));
        when(friendRequest.isRequestedBy(1L)).thenReturn(true);

        UserSearchFriendStatus result = UserFriendStatusResolver.resolve(
                1L, targetUser, userBlockService, friendService, friendRequestRepository);

        assertThat(result).isEqualTo(UserSearchFriendStatus.REQUEST_SENT);
    }

    // 차단과 친구가 없고 현재 사용자가 수신자인 대기 요청이면 REQUEST_RECEIVED를 반환하는지 검증한다.
    @Test
    void resolveReturnsRequestReceived() {
        when(targetUser.getId()).thenReturn(2L);
        when(userBlockService.isBlockedBetween(1L, 2L)).thenReturn(false);
        when(friendService.areFriends(1L, 2L)).thenReturn(false);
        when(friendRequestRepository.findBetweenUsersByStatus(1L, 2L, FriendRequestStatus.PENDING))
                .thenReturn(Optional.of(friendRequest));
        when(friendRequest.isRequestedBy(1L)).thenReturn(false);
        when(friendRequest.isReceivedBy(1L)).thenReturn(true);

        UserSearchFriendStatus result = UserFriendStatusResolver.resolve(
                1L, targetUser, userBlockService, friendService, friendRequestRepository);

        assertThat(result).isEqualTo(UserSearchFriendStatus.REQUEST_RECEIVED);
    }

    // 차단·친구·미처리 요청이 없는 다른 사용자에게 NONE을 반환하는지 검증한다.
    @Test
    void resolveReturnsNone() {
        when(targetUser.getId()).thenReturn(2L);
        when(userBlockService.isBlockedBetween(1L, 2L)).thenReturn(false);
        when(friendService.areFriends(1L, 2L)).thenReturn(false);
        when(friendRequestRepository.findBetweenUsersByStatus(1L, 2L, FriendRequestStatus.PENDING))
                .thenReturn(Optional.empty());

        UserSearchFriendStatus result = UserFriendStatusResolver.resolve(
                1L, targetUser, userBlockService, friendService, friendRequestRepository);

        assertThat(result).isEqualTo(UserSearchFriendStatus.NONE);
    }
}
