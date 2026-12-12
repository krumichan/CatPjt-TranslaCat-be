package jp.co.translacat.domain.user.block.entity;

import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.global.exception.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

class UserBlockTest {
    // 차단자와 대상의 방향을 저장하고 새 관계에 삭제 시각이 없는지 검증한다.
    @Test
    @DisplayName("사용자 차단 관계 생성 테스트")
    void createUserBlock() {
        // given
        User blocker = createUser(1L, "blocker@example.com", "blocker", "TCAT-00000001");
        User blocked = createUser(2L, "blocked@example.com", "blocked", "TCAT-00000002");

        // 고정 사용자 두 명으로 차단을 생성해 방향과 초기 상태를 확인한다.
        UserBlock userBlock = UserBlock.create(blocker, blocked);

        // then
        assertThat(userBlock.getBlockerUser()).isEqualTo(blocker);
        assertThat(userBlock.getBlockedUser()).isEqualTo(blocked);
        assertThat(userBlock.isActive()).isTrue();
        assertThat(userBlock.isDeleted()).isFalse();
        assertThat(userBlock.getDeletedAt()).isNull();
    }

    // 동일한 사용자를 차단자와 피차단자로 전달하면 자기 차단 오류가 발생하는지 확인한다.
    @Test
    @DisplayName("자기 자신을 차단할 수 없다")
    void failWhenBlockSelf() {
        // given
        User user = createUser(1L, "user@example.com", "user", "TCAT-00000001");

        // when & then
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> UserBlock.create(user, user))
                .satisfies(exception -> assertThat(exception.getErrorCode()).isEqualTo("USER_BLOCK_SELF_NOT_ALLOWED"));
    }

    // 방향을 지정한 차단 판정은 입력 순서를 구별하고 두 사용자 사이 판정은 양쪽에서 참인지 검증한다.
    @Test
    @DisplayName("차단 방향 확인 테스트")
    void checkBlockDirection() {
        // given
        User blocker = createUser(1L, "blocker@example.com", "blocker", "TCAT-00000001");
        User blocked = createUser(2L, "blocked@example.com", "blocked", "TCAT-00000002");
        UserBlock userBlock = UserBlock.create(blocker, blocked);

        // when & then
        assertThat(userBlock.isBlockerAndBlocked(1L, 2L)).isTrue();
        assertThat(userBlock.isBlockerAndBlocked(2L, 1L)).isFalse();
        assertThat(userBlock.isBlockedBetween(1L, 2L)).isTrue();
        assertThat(userBlock.isBlockedBetween(2L, 1L)).isTrue();
        assertThat(userBlock.isBlockedBy(1L)).isTrue();
        assertThat(userBlock.isBlockedBy(2L)).isFalse();
    }

    // 논리 삭제한 차단이 비활성 상태이며 삭제 시각을 갖는지 검증한다.
    @Test
    @DisplayName("차단 관계 soft delete 테스트")
    void softDeleteUserBlock() {
        // given
        UserBlock userBlock = createPendingUserBlock();

        // when
        userBlock.softDelete();

        // then
        assertThat(userBlock.isDeleted()).isTrue();
        assertThat(userBlock.isActive()).isFalse();
        assertThat(userBlock.getDeletedAt()).isNotNull();
    }

    // 차단 관계를 다시 활성화하면 이전 삭제 시각이 지워지는지 검증한다.
    @Test
    @DisplayName("soft delete된 차단 관계 복구 테스트")
    void restoreUserBlock() {
        // given
        UserBlock userBlock = createPendingUserBlock();
        userBlock.softDelete();

        // when
        userBlock.restore();

        // then
        assertThat(userBlock.isDeleted()).isFalse();
        assertThat(userBlock.isActive()).isTrue();
        assertThat(userBlock.getDeletedAt()).isNull();
    }

    // 서로 다른 두 사용자의 활성 차단을 만들어 삭제와 복원 사례에 제공한다.
    private UserBlock createPendingUserBlock() {
        User blocker = createUser(1L, "blocker@example.com", "blocker", "TCAT-00000001");
        User blocked = createUser(2L, "blocked@example.com", "blocked", "TCAT-00000002");
        return UserBlock.create(blocker, blocked);
    }

    // DB 없이 차단 테스트에 사용할 사용자에게 지정된 내부·공개 ID를 설정한다.
    private User createUser(Long id, String email, String username, String publicId) {
        User user = User.createLocalUser(email, "password", username, Role.USER, publicId);
        user.setId(id);
        return user;
    }
}
