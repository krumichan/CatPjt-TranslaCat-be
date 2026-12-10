package jp.co.translacat.domain.user.block.service;

import jp.co.translacat.domain.user.block.entity.UserBlock;
import jp.co.translacat.domain.user.block.repository.UserBlockRepository;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.friend.service.FriendService;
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
class UserBlockServiceTest {
    @Mock private UserBlockRepository userBlockRepository;

    @Mock private UserRepository userRepository;

    @Mock private FriendService friendService;

    @InjectMocks private UserBlockService userBlockService;

    // 새 차단에 두 사용자 방향이 저장되고 친구가 아닐 때 관계 삭제는 호출하지 않는지 검증한다.
    @Test
    @DisplayName("사용자 차단 생성 테스트")
    void blockUser() {
        // given
        User blocker = createUser(1L, "blocker@example.com", "blocker", "TCAT-00000001");
        User blocked = createUser(2L, "blocked@example.com", "blocked", "TCAT-00000002");

        when(userRepository.findById(1L)).thenReturn(Optional.of(blocker));
        when(userRepository.findById(2L)).thenReturn(Optional.of(blocked));
        when(userBlockRepository.findByBlockerAndBlocked(1L, 2L)).thenReturn(Optional.empty());
        when(userBlockRepository.save(any(UserBlock.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(friendService.areFriends(1L, 2L)).thenReturn(false);

        // when
        UserBlock userBlock = userBlockService.blockUser(1L, 2L);

        // then
        assertThat(userBlock.getBlockerUser()).isEqualTo(blocker);
        assertThat(userBlock.getBlockedUser()).isEqualTo(blocked);
        assertThat(userBlock.isActive()).isTrue();

        verify(userBlockRepository).save(any(UserBlock.class));
        verify(friendService, never()).deleteFriend(anyLong(), anyLong());
    }

    // 친구를 차단할 때 활성 차단을 만들고 같은 사용자 조합의 친구 삭제를 호출하는지 검증한다.
    @Test
    @DisplayName("친구인 사용자를 차단하면 친구 관계를 soft delete 한다")
    void blockFriendUserDeletesFriendRelation() {
        // given
        User blocker = createUser(1L, "blocker@example.com", "blocker", "TCAT-00000001");
        User blocked = createUser(2L, "blocked@example.com", "blocked", "TCAT-00000002");

        when(userRepository.findById(1L)).thenReturn(Optional.of(blocker));
        when(userRepository.findById(2L)).thenReturn(Optional.of(blocked));
        when(userBlockRepository.findByBlockerAndBlocked(1L, 2L)).thenReturn(Optional.empty());
        when(userBlockRepository.save(any(UserBlock.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(friendService.areFriends(1L, 2L)).thenReturn(true);

        // when
        UserBlock userBlock = userBlockService.blockUser(1L, 2L);

        // then
        assertThat(userBlock.isActive()).isTrue();

        verify(friendService).deleteFriend(1L, 2L);
    }

    // 이미 같은 방향의 활성 관계가 있으면 별도의 차단 행을 저장하지 않는지 검증한다.
    @Test
    @DisplayName("이미 차단한 사용자는 중복 차단할 수 없다")
    void failWhenUserBlockAlreadyExists() {
        // given
        User blocker = createUser(1L, "blocker@example.com", "blocker", "TCAT-00000001");
        User blocked = createUser(2L, "blocked@example.com", "blocked", "TCAT-00000002");
        UserBlock existingBlock = UserBlock.create(blocker, blocked);

        when(userRepository.findById(1L)).thenReturn(Optional.of(blocker));
        when(userRepository.findById(2L)).thenReturn(Optional.of(blocked));
        when(userBlockRepository.findByBlockerAndBlocked(1L, 2L)).thenReturn(Optional.of(existingBlock));

        // when & then
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> userBlockService.blockUser(1L, 2L))
                .satisfies(exception -> assertThat(exception.getErrorCode()).isEqualTo("USER_BLOCK_ALREADY_EXISTS"));

        verify(userBlockRepository, never()).save(any(UserBlock.class));
    }

    // 논리 삭제된 동일 차단을 복원하고 새 행을 생성하지 않는지 검증한다.
    @Test
    @DisplayName("soft delete된 차단 관계는 재차단 시 복구된다")
    void restoreSoftDeletedBlock() {
        // given
        User blocker = createUser(1L, "blocker@example.com", "blocker", "TCAT-00000001");
        User blocked = createUser(2L, "blocked@example.com", "blocked", "TCAT-00000002");
        UserBlock deletedBlock = UserBlock.create(blocker, blocked);
        deletedBlock.softDelete();

        when(userRepository.findById(1L)).thenReturn(Optional.of(blocker));
        when(userRepository.findById(2L)).thenReturn(Optional.of(blocked));
        // 이미 삭제된 행을 찾도록 준비해 신규 저장과 복원 경로를 구분한다.
        when(userBlockRepository.findByBlockerAndBlocked(1L, 2L)).thenReturn(Optional.of(deletedBlock));
        when(friendService.areFriends(1L, 2L)).thenReturn(false);

        // when
        UserBlock userBlock = userBlockService.blockUser(1L, 2L);

        // then
        assertThat(userBlock.isActive()).isTrue();
        assertThat(userBlock.isDeleted()).isFalse();
        assertThat(userBlock.getDeletedAt()).isNull();

        verify(userBlockRepository, never()).save(any(UserBlock.class));
    }

    // 정상 사용자 조합의 활성 여부를 조회하고 누락 또는 동일 ID는 거부하는지 검증한다.
    @Test
    @DisplayName("차단 여부 확인 테스트")
    void isBlockedBetween() {
        // given
        when(userBlockRepository.existsActiveBlockBetweenUsers(1L, 2L)).thenReturn(true);

        // when & then
        assertThat(userBlockService.isBlockedBetween(1L, 2L)).isTrue();
        assertThat(userBlockService.isBlockedBetween(2L, 1L)).isFalse();
        assertThat(userBlockService.isBlockedBetween(1L, 1L)).isFalse();
        assertThat(userBlockService.isBlockedBetween(null, 2L)).isFalse();
    }

    // 주어진 방향의 활성 관계만 판정하고 순서를 바꾼 조합은 같은 차단으로 취급하지 않는지 검증한다.
    @Test
    @DisplayName("차단 방향 확인 테스트")
    void isBlocking() {
        // given
        when(userBlockRepository.existsActiveByBlockerAndBlocked(1L, 2L)).thenReturn(true);

        // when & then
        assertThat(userBlockService.isBlocking(1L, 2L)).isTrue();
        assertThat(userBlockService.isBlocking(2L, 1L)).isFalse();
        assertThat(userBlockService.isBlocking(1L, 1L)).isFalse();
    }

    // 활성 차단을 찾아 해제하면 삭제 시각을 가진 논리 삭제가 기록되는지 검증한다.
    @Test
    @DisplayName("차단 해제 테스트")
    void unblockUser() {
        // given
        User blocker = createUser(1L, "blocker@example.com", "blocker", "TCAT-00000001");
        User blocked = createUser(2L, "blocked@example.com", "blocked", "TCAT-00000002");
        UserBlock userBlock = UserBlock.create(blocker, blocked);

        when(userBlockRepository.findActiveByBlockerAndBlocked(1L, 2L)).thenReturn(Optional.of(userBlock));

        // when
        userBlockService.unblockUser(1L, 2L);

        // then
        assertThat(userBlock.isDeleted()).isTrue();
        assertThat(userBlock.isActive()).isFalse();
        assertThat(userBlock.getDeletedAt()).isNotNull();
    }

    // 현재 차단 행이 없을 때 차단 해제 요청이 조회 실패로 처리되는지 검증한다.
    @Test
    @DisplayName("차단 관계가 없으면 차단 해제할 수 없다")
    void failWhenUnblockNonBlockedUser() {
        // given
        when(userBlockRepository.findActiveByBlockerAndBlocked(1L, 2L)).thenReturn(Optional.empty());

        // when & then
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> userBlockService.unblockUser(1L, 2L))
                .satisfies(exception -> assertThat(exception.getErrorCode()).isEqualTo("USER_BLOCK_NOT_FOUND"));
    }

    // 특정 차단자의 목록에 활성 결과와 정확한 차단자·대상 ID가 남는지 검증한다.
    @Test
    @DisplayName("내가 차단한 사용자 목록 조회 테스트")
    void getActiveBlocksByBlockerUserId() {
        // given
        User blocker = createUser(1L, "blocker@example.com", "blocker", "TCAT-00000001");
        User blocked = createUser(2L, "blocked@example.com", "blocked", "TCAT-00000002");
        UserBlock userBlock = UserBlock.create(blocker, blocked);

        when(userBlockRepository.findActiveBlocksByBlockerUserId(1L)).thenReturn(List.of(userBlock));

        // when
        List<UserBlock> userBlocks = userBlockService.getActiveBlocksByBlockerUserId(1L);

        // then
        assertThat(userBlocks).hasSize(1);
        assertThat(userBlocks.get(0).getBlockerUser().getId()).isEqualTo(1L);
        assertThat(userBlocks.get(0).getBlockedUser().getId()).isEqualTo(2L);
    }

    // 역할이 USER인 모의 사용자에 지정된 ID, 이메일, 닉네임과 공개 번호를 설정한다.
    private User createUser(Long id, String email, String username, String publicId) {
        User user = User.createLocalUser(email, "password", username, Role.USER, publicId);
        user.setId(id);
        return user;
    }
}
