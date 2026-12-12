package jp.co.translacat.domain.user.friend.entity;

import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.global.exception.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

class FriendTest {
    // 두 사용자의 친구 관계에 낮은·높은 ID가 각 필드에 들어가고 새 행이 활성 상태인지 검증한다.
    @Test
    @DisplayName("친구 관계 생성 테스트")
    void createFriend() {
        // given
        User user1 = createUser(1L, "user1@example.com", "user1", "TCAT-00000001");
        User user2 = createUser(2L, "user2@example.com", "user2", "TCAT-00000002");

        // 고정 사용자 두 명으로 친구을 생성해 방향과 초기 상태를 확인한다.
        Friend friend = Friend.create(user1, user2);

        // then
        assertThat(friend.getUserLow()).isEqualTo(user1);
        assertThat(friend.getUserHigh()).isEqualTo(user2);
        assertThat(friend.isActive()).isTrue();
        assertThat(friend.isDeleted()).isFalse();
        assertThat(friend.getDeletedAt()).isNull();
    }

    // 사용자를 높은 ID부터 전달해도 저장 순서가 항상 동일한지 검증한다.
    @Test
    @DisplayName("친구 관계는 userId 순서와 상관없이 정규화된다")
    void normalizeFriendUserOrder() {
        // given
        User user1 = createUser(1L, "user1@example.com", "user1", "TCAT-00000001");
        User user2 = createUser(2L, "user2@example.com", "user2", "TCAT-00000002");

        // when
        Friend friend = Friend.create(user2, user1);

        // then
        assertThat(friend.getUserLow()).isEqualTo(user1);
        assertThat(friend.getUserHigh()).isEqualTo(user2);
    }

    // 같은 사용자를 양쪽에 전달하면 자기 자신과의 친구 생성 오류를 던지는지 검증한다.
    @Test
    @DisplayName("자기 자신과 친구 관계를 생성할 수 없다")
    void failWhenCreateFriendWithSelf() {
        // given
        User user = createUser(1L, "user@example.com", "user", "TCAT-00000001");

        // when & then
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> Friend.create(user, user))
                .satisfies(exception -> assertThat(exception.getErrorCode()).isEqualTo("FRIEND_SELF_NOT_ALLOWED"));
    }

    // 두 참여자의 포함 여부는 참이고 다른 사용자 ID는 포함되지 않으며 친구 관계는 양방향으로 조회되는지 검증한다.
    @Test
    @DisplayName("친구 관계 포함 사용자 확인 테스트")
    void containsUser() {
        // given
        User user1 = createUser(1L, "user1@example.com", "user1", "TCAT-00000001");
        User user2 = createUser(2L, "user2@example.com", "user2", "TCAT-00000002");
        Friend friend = Friend.create(user1, user2);

        // when & then
        assertThat(friend.containsUser(1L)).isTrue();
        assertThat(friend.containsUser(2L)).isTrue();
        assertThat(friend.containsUser(3L)).isFalse();
        assertThat(friend.isBetween(1L, 2L)).isTrue();
        assertThat(friend.isBetween(2L, 1L)).isTrue();
    }

    // 친구 관계를 논리 삭제하면 비활성 상태와 삭제 시각이 함께 설정되는지 검증한다.
    @Test
    @DisplayName("친구 관계 soft delete 테스트")
    void softDeleteFriend() {
        // given
        Friend friend = createPendingFriend();

        // when
        friend.softDelete();

        // then
        assertThat(friend.isDeleted()).isTrue();
        assertThat(friend.isActive()).isFalse();
        assertThat(friend.getDeletedAt()).isNotNull();
    }

    // 친구 관계 복원 시 삭제 표시와 시각이 초기화되는지 검증한다.
    @Test
    @DisplayName("soft delete된 친구 관계 복구 테스트")
    void restoreFriend() {
        // given
        Friend friend = createPendingFriend();
        friend.softDelete();

        // when
        friend.restore();

        // then
        assertThat(friend.isDeleted()).isFalse();
        assertThat(friend.isActive()).isTrue();
        assertThat(friend.getDeletedAt()).isNull();
    }

    // 고정 사용자 두 명의 활성 관계를 만들어 삭제·복원 사례의 시작 상태로 반환한다.
    private Friend createPendingFriend() {
        User user1 = createUser(1L, "user1@example.com", "user1", "TCAT-00000001");
        User user2 = createUser(2L, "user2@example.com", "user2", "TCAT-00000002");
        return Friend.create(user1, user2);
    }

    // DB 없이 친구 테스트에 사용할 사용자에게 지정된 내부·공개 ID를 설정한다.
    private User createUser(Long id, String email, String username, String publicId) {
        User user = User.createLocalUser(email, "password", username, Role.USER, publicId);
        user.setId(id);
        return user;
    }
}
