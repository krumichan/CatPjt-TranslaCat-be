package jp.co.translacat.domain.user.profile;

import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.profile.dto.UserProfileResponseDto;
import jp.co.translacat.domain.user.profile.entity.UserProfile;
import jp.co.translacat.global.exception.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

class UserProfileTest {
    // 생성된 기본 프로필의 이름은 사용자에서 가져오고 이미지·소개·삭제 시각에는 아직 값이 없는지 검증한다.
    @Test
    @DisplayName("UserProfile 생성 테스트")
    void createDefaultProfile() {
        User user = createUser(1L, "test@example.com", "testUser", "TCAT-00000001");

        UserProfile userProfile = UserProfile.createDefault(user);

        assertThat(userProfile.getUser()).isEqualTo(user);
        assertThat(userProfile.getNickname()).isEqualTo("testUser");
        assertThat(userProfile.getProfileImageObjectKey()).isNull();
        assertThat(userProfile.getProfileBackgroundImageObjectKey()).isNull();
        assertThat(userProfile.getBio()).isNull();
        assertThat(userProfile.isDeleted()).isFalse();
        assertThat(userProfile.getDeletedAt()).isNull();
    }

    // 닉네임 갱신 후 프로필에서 새 표기가 읽히는지 검증한다.
    @Test
    @DisplayName("nickname 수정 테스트")
    void updateNickname() {
        UserProfile userProfile =
                UserProfile.createDefault(createUser(1L, "test@example.com", "testUser", "TCAT-00000001"));

        userProfile.updateText("updatedNickname", null);

        assertThat(userProfile.getNickname()).isEqualTo("updatedNickname");
    }

    // 프로필 이미지 교체는 이전 키를 돌려주고 엔티티에는 마지막 키만 보존하는지 검증한다.
    @Test
    @DisplayName("프로필 이미지 object key 교체 테스트")
    void replaceProfileImageObjectKey() {
        UserProfile userProfile =
                UserProfile.createDefault(createUser(1L, "test@example.com", "testUser", "TCAT-00000001"));

        String firstKey = "user-profile/1/profile/first.webp";
        String secondKey = "user-profile/1/profile/second.webp";

        // 신규 설정 뒤 바로 교체해 반환되는 이전 키가 실제 직전 상태인지 확인한다.
        String oldAtFirst = userProfile.replaceProfileImageObjectKey(firstKey);

        String oldAtSecond = userProfile.replaceProfileImageObjectKey(secondKey);

        assertThat(oldAtFirst).isNull();
        assertThat(oldAtSecond).isEqualTo(firstKey);
        assertThat(userProfile.getProfileImageObjectKey()).isEqualTo(secondKey);
    }

    // 초기 배경 이미지 설정은 이전 키를 반환하지 않고 배경 필드에 새 키를 기록하는지 검증한다.
    @Test
    @DisplayName("프로필 배경 이미지 object key 교체 테스트")
    void replaceProfileBackgroundImageObjectKey() {
        UserProfile userProfile =
                UserProfile.createDefault(createUser(1L, "test@example.com", "testUser", "TCAT-00000001"));

        String objectKey = "user-profile/1/background/background.jpg";

        String oldObjectKey = userProfile.replaceProfileBackgroundImageObjectKey(objectKey);

        assertThat(oldObjectKey).isNull();

        assertThat(userProfile.getProfileBackgroundImageObjectKey()).isEqualTo(objectKey);
    }

    // 프로필 텍스트 갱신이 소개 필드에 새 값을 보존하는지 검증한다.
    @Test
    @DisplayName("bio 수정 테스트")
    void updateBio() {
        UserProfile userProfile =
                UserProfile.createDefault(createUser(1L, "test@example.com", "testUser", "TCAT-00000001"));

        userProfile.updateText("testUser", "안녕하세요. TranslaCat을 사용하고 있습니다.");

        assertThat(userProfile.getBio()).isEqualTo("안녕하세요. TranslaCat을 사용하고 있습니다.");
    }

    // 프로필에 저장하지 않는 사용자 공개 ID가 응답에서는 원래 사용자 값으로 매핑되는지 검증한다.
    @Test
    @DisplayName("publicId가 UserProfile에 중복 저장되지 않는지 확인")
    void publicIdIsNotDuplicatedInUserProfile() {
        User user = createUser(1L, "test@example.com", "testUser", "TCAT-00000001");

        UserProfile userProfile = UserProfile.createDefault(user);

        // 응답 매핑 전에 엔티티 필드에서 별도의 공개 ID와 URL을 저장하지 않는지 점검한다.
        String[] userProfileFieldNames =
                Arrays.stream(UserProfile.class.getDeclaredFields()).map(Field::getName).toArray(String[]::new);

        UserProfileResponseDto response = UserProfileResponseDto.from(userProfile, null, null);

        assertThat(userProfileFieldNames).doesNotContain("publicId", "profileImageUrl");

        assertThat(response.publicId()).isEqualTo("TCAT-00000001");
    }

    // 공백 닉네임은 저장 모델에서 입력 오류로 거부하는지 검증한다.
    @Test
    @DisplayName("nickname 검증 실패 테스트")
    void failWhenNicknameIsBlank() {
        UserProfile userProfile =
                UserProfile.createDefault(createUser(1L, "test@example.com", "testUser", "TCAT-00000001"));

        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> userProfile.updateText("   ", null))
                .satisfies(
                        exception -> assertThat(exception.getErrorCode()).isEqualTo("USER_PROFILE_NICKNAME_REQUIRED"));
    }

    // 허용 길이보다 한 글자가 많은 소개에서 정해진 입력 오류를 반환하는지 검증한다.
    @Test
    @DisplayName("bio 길이 초과 테스트")
    void failWhenBioIsTooLong() {
        UserProfile userProfile =
                UserProfile.createDefault(createUser(1L, "test@example.com", "testUser", "TCAT-00000001"));

        String tooLongBio = "a".repeat(UserProfile.BIO_MAX_LENGTH + 1);

        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> userProfile.updateText("testUser", tooLongBio))
                .satisfies(exception -> assertThat(exception.getErrorCode()).isEqualTo("USER_PROFILE_BIO_TOO_LONG"));
    }

    // 지정된 내부·공개 ID와 표시 이름을 가진 모의 계정을 만든다.
    private User createUser(Long id, String email, String username, String publicId) {
        User user = User.createLocalUser(email, "password", username, Role.USER, publicId);

        user.setId(id);
        return user;
    }
}
