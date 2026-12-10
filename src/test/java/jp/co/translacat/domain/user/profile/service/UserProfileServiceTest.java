package jp.co.translacat.domain.user.profile.service;

import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.profile.dto.UserProfileResponseDto;
import jp.co.translacat.domain.user.profile.dto.UserProfileUpdateRequestDto;
import jp.co.translacat.domain.user.profile.entity.UserProfile;
import jp.co.translacat.domain.user.profile.repository.UserProfileRepository;
import jp.co.translacat.domain.user.profile.storage.service.UserProfileImageUrlResolver;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.global.exception.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UserProfileServiceTest {
    @Mock private UserRepository userRepository;

    @Mock private UserProfileRepository userProfileRepository;

    @Mock private UserProfileImageUrlResolver imageUrlResolver;

    @InjectMocks private UserProfileService userProfileService;

    // 저장되어 있는 프로필이 조회되면 중복 행을 저장하지 않고 같은 엔티티를 돌려주는지 검증한다.
    @Test
    @DisplayName("사용자별 UserProfile 1개만 생성되는지 테스트")
    void getExistingUserProfileWithoutCreatingNewProfile() {
        Long userId = 1L;

        User user = createUser(userId, "test@example.com", "testUser", "TCAT-00000001");

        UserProfile existingProfile = UserProfile.createDefault(user);

        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        when(userProfileRepository.findByUserAndDeletedFalse(user)).thenReturn(Optional.of(existingProfile));

        UserProfile profile = userProfileService.getOrCreateByUserId(userId);

        assertThat(profile).isEqualTo(existingProfile);

        verify(userProfileRepository, never()).save(any(UserProfile.class));
    }

    // 활성 계정에 프로필이 없으면 사용자 이름을 닉네임으로 사용해 기본 프로필을 저장하는지 검증한다.
    @Test
    @DisplayName("기존 사용자에 프로필이 없을 때 기본 프로필 생성 테스트")
    void createDefaultProfileWhenUserProfileDoesNotExist() {
        Long userId = 1L;

        User user = createUser(userId, "test@example.com", "testUser", "TCAT-00000001");

        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        when(userProfileRepository.findByUserAndDeletedFalse(user)).thenReturn(Optional.empty());

        when(userProfileRepository.save(any(UserProfile.class))).thenAnswer(invocation -> invocation.getArgument(0));

        UserProfile profile = userProfileService.getOrCreateByUserId(userId);

        assertThat(profile.getUser()).isEqualTo(user);
        assertThat(profile.getNickname()).isEqualTo("testUser");

        verify(userProfileRepository).save(any(UserProfile.class));
    }

    // 기존 프로필에서 로그인 사용자의 공개 ID와 현재 이미지 정보가 응답으로 변환되는지 검증한다.
    @Test
    @DisplayName("내 프로필 조회에 publicId 포함 테스트")
    void getMyProfileWithPublicId() {
        Long userId = 1L;

        User user = createUser(userId, "test@example.com", "testUser", "TCAT-00000001");

        UserProfile existingProfile = UserProfile.createDefault(user);

        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        when(userProfileRepository.findByUserAndDeletedFalse(user)).thenReturn(Optional.of(existingProfile));

        UserProfileResponseDto response = userProfileService.getMyProfile(userId);

        assertThat(response.userId()).isEqualTo(userId);
        assertThat(response.publicId()).isEqualTo("TCAT-00000001");
        assertThat(response.nickname()).isEqualTo("testUser");
        assertThat(response.profileImageUrl()).isNull();
        assertThat(response.profileBackgroundImageUrl()).isNull();
    }

    // 닉네임·소개 갱신이 프로필 응답에 반영되고 이미지 주소는 그대로인지 검증한다.
    @Test
    @DisplayName("내 프로필 텍스트 수정 테스트")
    void updateMyProfile() {
        Long userId = 1L;

        User user = createUser(userId, "test@example.com", "testUser", "TCAT-00000001");

        UserProfile existingProfile = UserProfile.createDefault(user);

        UserProfileUpdateRequestDto request =
                new UserProfileUpdateRequestDto("updatedNickname", "안녕하세요. TranslaCat을 사용하고 있습니다.");

        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        when(userProfileRepository.findByUserAndDeletedFalse(user)).thenReturn(Optional.of(existingProfile));

        // 기존 엔티티 조회를 준비한 뒤 갱신 호출 한 번으로 바뀐 텍스트가 응답에 포함되는지 확인한다.
        UserProfileResponseDto response = userProfileService.updateMyProfile(userId, request);

        assertThat(response.nickname()).isEqualTo("updatedNickname");
        assertThat(response.profileImageUrl()).isNull();
        assertThat(response.profileBackgroundImageUrl()).isNull();
        assertThat(response.bio()).isEqualTo("안녕하세요. TranslaCat을 사용하고 있습니다.");
    }

    // 조회할 활성 사용자가 없으면 기본 프로필을 만들기 전에 사용자 조회 오류를 반환하는지 검증한다.
    @Test
    @DisplayName("존재하지 않는 사용자 프로필 조회 실패 테스트")
    void failWhenUserDoesNotExist() {
        Long userId = 999L;

        when(userRepository.findById(userId)).thenReturn(Optional.empty());

        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> userProfileService.getMyProfile(userId))
                .satisfies(exception -> assertThat(exception.getErrorCode()).isEqualTo("USER_NOT_FOUND"));
    }

    // 지정된 내부·공개 ID와 표시 이름을 가진 모의 계정을 만든다.
    private User createUser(Long id, String email, String username, String publicId) {
        User user = User.createLocalUser(email, "password", username, Role.USER, publicId);

        user.setId(id);
        return user;
    }
}
