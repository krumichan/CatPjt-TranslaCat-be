package jp.co.translacat.domain.user.friend.request.service;

import jp.co.translacat.domain.user.block.service.UserBlockService;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.friend.request.dto.FriendRequestListItemResponseDto;
import jp.co.translacat.domain.user.friend.request.entity.FriendRequest;
import jp.co.translacat.domain.user.friend.request.enums.FriendRequestStatus;
import jp.co.translacat.domain.user.friend.request.repository.FriendRequestRepository;
import jp.co.translacat.domain.user.friend.service.FriendService;
import jp.co.translacat.domain.user.profile.dto.UserSummaryProfileResponseDto;
import jp.co.translacat.domain.user.profile.service.UserProfileQueryService;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.global.exception.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FriendRequestManageServiceTest {
    @Mock private FriendRequestRepository friendRequestRepository;

    @Mock private UserRepository userRepository;

    @Mock private UserProfileQueryService userProfileQueryService;

    @Mock private FriendService friendService;

    @Mock private UserBlockService userBlockService;

    @InjectMocks private FriendRequestService friendRequestService;

    // 수신자 ID를 기준으로 미처리 요청을 조회하고 목록에 두 사용자의 방향과 대기 상태가 유지되는지 검증한다.
    @Test
    @DisplayName("받은 PENDING 친구 요청 목록 조회")
    void getReceivedPendingRequests() {
        // given
        User requester = createUser(1L, "requester@example.com", "requester", "TCAT-00000001");
        User receiver = createUser(2L, "receiver@example.com", "receiver", "TCAT-00000002");
        FriendRequest friendRequest = FriendRequest.create(requester, receiver);

        when(friendRequestRepository.findAllByReceiverUserIdAndStatusAndDeletedFalseOrderByRequestedAtDesc(
                     2L, FriendRequestStatus.PENDING))
                .thenReturn(List.of(friendRequest));
        mockProfiles(requester, receiver);

        // when
        List<FriendRequestListItemResponseDto> responses = friendRequestService.getReceivedPendingRequests(2L);

        // then
        assertThat(responses).hasSize(1);
        assertThat(responses.get(0).requester().userId()).isEqualTo(1L);
        assertThat(responses.get(0).receiver().userId()).isEqualTo(2L);
        assertThat(responses.get(0).status()).isEqualTo(FriendRequestStatus.PENDING);
    }

    // 발신자 ID로 조회한 대기 목록에서 요청 방향과 수신자 공개 요약이 보존되는지 검증한다.
    @Test
    @DisplayName("보낸 PENDING 친구 요청 목록 조회")
    void getSentPendingRequests() {
        // given
        User requester = createUser(1L, "requester@example.com", "requester", "TCAT-00000001");
        User receiver = createUser(2L, "receiver@example.com", "receiver", "TCAT-00000002");
        FriendRequest friendRequest = FriendRequest.create(requester, receiver);

        when(friendRequestRepository.findAllByRequesterUserIdAndStatusAndDeletedFalseOrderByRequestedAtDesc(
                     1L, FriendRequestStatus.PENDING))
                .thenReturn(List.of(friendRequest));
        mockProfiles(requester, receiver);

        // when
        List<FriendRequestListItemResponseDto> responses = friendRequestService.getSentPendingRequests(1L);

        // then
        assertThat(responses).hasSize(1);
        assertThat(responses.get(0).requester().userId()).isEqualTo(1L);
        assertThat(responses.get(0).receiver().userId()).isEqualTo(2L);
        assertThat(responses.get(0).status()).isEqualTo(FriendRequestStatus.PENDING);
    }

    // 수신자에게 수락을 허용하며 수락 시각과 기존 양쪽 사용자로 만든 친구 관계를 함께 확인한다.
    @Test
    @DisplayName("친구 요청 수락 시 친구 관계를 생성한다")
    void acceptFriendRequest() {
        // given
        User requester = createUser(1L, "requester@example.com", "requester", "TCAT-00000001");
        User receiver = createUser(2L, "receiver@example.com", "receiver", "TCAT-00000002");
        FriendRequest friendRequest = FriendRequest.create(requester, receiver);

        when(friendRequestRepository.findByIdAndDeletedFalse(100L)).thenReturn(Optional.of(friendRequest));
        mockProfiles(requester, receiver);

        // when
        FriendRequestListItemResponseDto response = friendRequestService.acceptFriendRequest(2L, 100L);

        // then
        assertThat(response.status()).isEqualTo(FriendRequestStatus.ACCEPTED);
        assertThat(response.respondedAt()).isNotNull();

        // 상태와 시각을 확인한 뒤 원래 요청 양쪽의 친구 관계를 만드는 호출이 있었는지 대조한다.
        verify(friendService).createFriend(requester, receiver);
    }

    // 발신자가 같은 요청을 수락하려 해도 수신자 오류로 중단되고 친구 관계는 생성되지 않는지 검증한다.
    @Test
    @DisplayName("친구 요청 수신자가 아니면 수락할 수 없다")
    void failToAcceptWhenNotReceiver() {
        // given
        User requester = createUser(1L, "requester@example.com", "requester", "TCAT-00000001");
        User receiver = createUser(2L, "receiver@example.com", "receiver", "TCAT-00000002");
        FriendRequest friendRequest = FriendRequest.create(requester, receiver);

        when(friendRequestRepository.findByIdAndDeletedFalse(100L)).thenReturn(Optional.of(friendRequest));

        // when & then
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> friendRequestService.acceptFriendRequest(1L, 100L))
                .satisfies(exception -> assertThat(exception.getErrorCode()).isEqualTo("FRIEND_REQUEST_NOT_RECEIVER"));

        verify(friendService, never()).createFriend(any(User.class), any(User.class));
    }

    // 수신자의 거절은 처리 시각을 반환하지만 친구 관계를 저장하지 않는지 검증한다.
    @Test
    @DisplayName("친구 요청 거절")
    void rejectFriendRequest() {
        // given
        User requester = createUser(1L, "requester@example.com", "requester", "TCAT-00000001");
        User receiver = createUser(2L, "receiver@example.com", "receiver", "TCAT-00000002");
        FriendRequest friendRequest = FriendRequest.create(requester, receiver);

        when(friendRequestRepository.findByIdAndDeletedFalse(100L)).thenReturn(Optional.of(friendRequest));
        mockProfiles(requester, receiver);

        // when
        FriendRequestListItemResponseDto response = friendRequestService.rejectFriendRequest(2L, 100L);

        // then
        assertThat(response.status()).isEqualTo(FriendRequestStatus.REJECTED);
        assertThat(response.respondedAt()).isNotNull();

        verify(friendService, never()).createFriend(any(User.class), any(User.class));
    }

    // 발신자의 취소는 취소 상태를 반환하고 친구 관계 생성은 호출하지 않는지 검증한다.
    @Test
    @DisplayName("친구 요청 취소")
    void cancelFriendRequest() {
        // given
        User requester = createUser(1L, "requester@example.com", "requester", "TCAT-00000001");
        User receiver = createUser(2L, "receiver@example.com", "receiver", "TCAT-00000002");
        FriendRequest friendRequest = FriendRequest.create(requester, receiver);

        when(friendRequestRepository.findByIdAndDeletedFalse(100L)).thenReturn(Optional.of(friendRequest));
        mockProfiles(requester, receiver);

        // when
        FriendRequestListItemResponseDto response = friendRequestService.cancelFriendRequest(1L, 100L);

        // then
        assertThat(response.status()).isEqualTo(FriendRequestStatus.CANCELED);
        assertThat(response.respondedAt()).isNotNull();

        verify(friendService, never()).createFriend(any(User.class), any(User.class));
    }

    // 같은 요청의 수신자도 발신자 대신 취소할 수 없는지 검증한다.
    @Test
    @DisplayName("친구 요청 발신자가 아니면 취소할 수 없다")
    void failToCancelWhenNotRequester() {
        // given
        User requester = createUser(1L, "requester@example.com", "requester", "TCAT-00000001");
        User receiver = createUser(2L, "receiver@example.com", "receiver", "TCAT-00000002");
        FriendRequest friendRequest = FriendRequest.create(requester, receiver);

        when(friendRequestRepository.findByIdAndDeletedFalse(100L)).thenReturn(Optional.of(friendRequest));

        // when & then
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> friendRequestService.cancelFriendRequest(2L, 100L))
                .satisfies(exception -> assertThat(exception.getErrorCode()).isEqualTo("FRIEND_REQUEST_NOT_REQUESTER"));
    }

    // 수락된 행을 다시 거절하려는 요청이 정의된 재처리 오류로 실패하는지 검증한다.
    @Test
    @DisplayName("이미 처리된 요청은 수락/거절/취소할 수 없다")
    void failWhenAlreadyProcessedRequest() {
        // given
        User requester = createUser(1L, "requester@example.com", "requester", "TCAT-00000001");
        User receiver = createUser(2L, "receiver@example.com", "receiver", "TCAT-00000002");
        FriendRequest friendRequest = FriendRequest.create(requester, receiver);
        friendRequest.accept();

        when(friendRequestRepository.findByIdAndDeletedFalse(100L)).thenReturn(Optional.of(friendRequest));

        // when & then
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> friendRequestService.rejectFriendRequest(2L, 100L))
                .satisfies(exception
                        -> assertThat(exception.getErrorCode()).isEqualTo("FRIEND_REQUEST_ALREADY_PROCESSED"));

        verify(friendService, never()).createFriend(any(User.class), any(User.class));
    }

    private void mockProfiles(User requester, User receiver) {
        when(userProfileQueryService.getSummaryByUser(requester))
                .thenReturn(new UserSummaryProfileResponseDto(
                        requester.getId(), requester.getPublicId(), requester.getUsername(), null));
        when(userProfileQueryService.getSummaryByUser(receiver))
                .thenReturn(new UserSummaryProfileResponseDto(
                        receiver.getId(), receiver.getPublicId(), receiver.getUsername(), null));
    }

    // 역할이 USER인 모의 사용자에 지정된 ID, 이메일, 닉네임과 공개 번호를 설정한다.
    private User createUser(Long id, String email, String username, String publicId) {
        User user = User.createLocalUser(email, "password", username, Role.USER, publicId);
        user.setId(id);
        return user;
    }
}
