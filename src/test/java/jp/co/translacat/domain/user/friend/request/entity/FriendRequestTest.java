package jp.co.translacat.domain.user.friend.request.entity;

import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.friend.request.enums.FriendRequestStatus;
import jp.co.translacat.global.exception.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

class FriendRequestTest {
    // 서로 다른 사용자의 새 요청이 방향을 보존하고 응답 시각이 없는 대기 상태인지 검증한다.
    @Test
    @DisplayName("FriendRequest 생성 테스트")
    void createFriendRequest() {
        // given
        User requester = createUser(1L, "requester@example.com", "requester", "TCAT-00000001");
        User receiver = createUser(2L, "receiver@example.com", "receiver", "TCAT-00000002");

        // 고정 사용자 두 명으로 친구 요청을 생성해 방향과 초기 상태를 확인한다.
        FriendRequest friendRequest = FriendRequest.create(requester, receiver);

        // then
        assertThat(friendRequest.getRequesterUser()).isEqualTo(requester);
        assertThat(friendRequest.getReceiverUser()).isEqualTo(receiver);
        assertThat(friendRequest.getStatus()).isEqualTo(FriendRequestStatus.PENDING);
        assertThat(friendRequest.getRequestedAt()).isNotNull();
        assertThat(friendRequest.getRespondedAt()).isNull();
        assertThat(friendRequest.isPending()).isTrue();
    }

    // 서로 다른 엔티티여도 사용자 ID가 같으면 자기 자신에게 보낸 요청으로 거부되는지 검증한다.
    @Test
    @DisplayName("자기 자신에게 친구 요청할 수 없다")
    void failWhenRequestToSelf() {
        // given
        User requester = createUser(1L, "requester@example.com", "requester", "TCAT-00000001");
        User receiver = createUser(1L, "requester@example.com", "requester", "TCAT-00000001");

        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> FriendRequest.create(requester, receiver))
                .satisfies(
                        exception -> assertThat(exception.getErrorCode()).isEqualTo("FRIEND_REQUEST_SELF_NOT_ALLOWED"));
    }

    // 대기 요청을 수락하면 상태와 처리 시각이 갱신되는지 검증한다.
    @Test
    @DisplayName("친구 요청 수락 상태 전이 테스트")
    void acceptFriendRequest() {
        // given
        FriendRequest friendRequest = createPendingFriendRequest();

        // when
        friendRequest.accept();

        // then
        assertThat(friendRequest.getStatus()).isEqualTo(FriendRequestStatus.ACCEPTED);
        assertThat(friendRequest.getRespondedAt()).isNotNull();
        assertThat(friendRequest.isPending()).isFalse();
    }

    // 대기 요청을 거절하면 거절 상태를 기록하고 대기 목록에서 빠지는지 검증한다.
    @Test
    @DisplayName("친구 요청 거절 상태 전이 테스트")
    void rejectFriendRequest() {
        // given
        FriendRequest friendRequest = createPendingFriendRequest();

        // when
        friendRequest.reject();

        // then
        assertThat(friendRequest.getStatus()).isEqualTo(FriendRequestStatus.REJECTED);
        assertThat(friendRequest.getRespondedAt()).isNotNull();
        assertThat(friendRequest.isPending()).isFalse();
    }

    // 대기 요청을 취소하면 취소 상태와 처리 시각이 기록되는지 검증한다.
    @Test
    @DisplayName("친구 요청 취소 상태 전이 테스트")
    void cancelFriendRequest() {
        // given
        FriendRequest friendRequest = createPendingFriendRequest();

        // when
        friendRequest.cancel();

        // then
        assertThat(friendRequest.getStatus()).isEqualTo(FriendRequestStatus.CANCELED);
        assertThat(friendRequest.getRespondedAt()).isNotNull();
        assertThat(friendRequest.isPending()).isFalse();
    }

    // 수락한 요청을 거절 상태로 다시 바꾸려는 동작이 이미 처리된 요청 오류로 끝나는지 검증한다.
    @Test
    @DisplayName("이미 처리된 요청은 재처리할 수 없다")
    void failWhenAlreadyProcessedRequest() {
        // given
        FriendRequest friendRequest = createPendingFriendRequest();
        friendRequest.accept();

        // when & then
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(friendRequest::reject)
                .satisfies(exception
                        -> assertThat(exception.getErrorCode()).isEqualTo("FRIEND_REQUEST_ALREADY_PROCESSED"));
    }

    // 서로 다른 두 사용자로 아직 처리되지 않은 요청을 새로 만든다.
    private FriendRequest createPendingFriendRequest() {
        User requester = createUser(1L, "requester@example.com", "requester", "TCAT-00000001");
        User receiver = createUser(2L, "receiver@example.com", "receiver", "TCAT-00000002");
        return FriendRequest.create(requester, receiver);
    }

    // DB 없이 친구 요청 테스트에 사용할 사용자에게 지정된 내부·공개 ID를 설정한다.
    private User createUser(Long id, String email, String username, String publicId) {
        User user = User.createLocalUser(email, "password", username, Role.USER, publicId);
        user.setId(id);
        return user;
    }
}
