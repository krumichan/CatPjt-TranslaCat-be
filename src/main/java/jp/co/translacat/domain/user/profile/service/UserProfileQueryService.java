package jp.co.translacat.domain.user.profile.service;

import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.profile.dto.UserSummaryProfileResponseDto;
import jp.co.translacat.domain.user.profile.entity.UserProfile;
import jp.co.translacat.domain.user.profile.repository.UserProfileRepository;
import jp.co.translacat.domain.user.profile.storage.service.UserProfileImageUrlResolver;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class UserProfileQueryService {
    private final UserRepository userRepository;
    private final UserProfileRepository userProfileRepository;
    private final UserProfileImageUrlResolver imageUrlResolver;

    /**
     * 조회된 계정의 공개 프로필 요약을 반환한다. 저장된 프로필이 없으면 응답에 기본 프로필을 사용한다.
     * @param user 호출자가 조회한 사용자
     * @return 프로필 표기와 현재 공개 이미지 URL
     * @throws BusinessException 사용자 값이 없는 경우
     */
    public UserSummaryProfileResponseDto getSummaryByUser(User user) {
        validateUser(user);

        // 사용자 존재를 확인한 뒤 저장 프로필을 조회한다. 없으면 읽기 요청에서 저장하지 않고 기본값만 만든다.
        UserProfile userProfile =
                userProfileRepository.findByUserAndDeletedFalse(user).orElseGet(() -> UserProfile.createDefault(user));

        // 프로필의 현재 객체 키로 공개 주소를 해석한 뒤 요약 데이터와 함께 전달한다.
        return UserSummaryProfileResponseDto.from(userProfile, imageUrlResolver.resolveProfileImageUrl(userProfile),
                imageUrlResolver.resolveProfileBackgroundImageUrl(userProfile));
    }

    public UserSummaryProfileResponseDto getSummaryByUserId(Long userId) {
        User user = getUser(userId);
        return getSummaryByUser(user);
    }

    /**
     * 공개 ID를 검증하고 활성 계정에 해당하는 공개 프로필 요약을 조회한다.
     * @param publicId 클라이언트가 전달한 공개 ID
     * @return 활성 사용자 공개 프로필 응답
     * @throws BusinessException ID가 비었거나 활성 사용자를 찾지 못한 경우
     */
    public UserSummaryProfileResponseDto getSummaryByPublicId(String publicId) {
        validatePublicId(publicId);

        // 입력 검사를 지나온 ID로 활성 사용자를 확인한 뒤에만 그 계정의 프로필을 조회한다.
        User user =
                userRepository.findByPublicId(publicId.trim())
                        .filter(User::isActiveAccount)
                        .orElseThrow(() -> new BusinessException("사용자를 찾을 수 없습니다.", "PUBLIC_ID_NOT_FOUND"));

        return getSummaryByUser(user);
    }

    private User getUser(Long userId) {
        if (userId == null) {
            throw new BusinessException("사용자 ID는 필수입니다.", "USER_ID_REQUIRED");
        }

        return userRepository.findById(userId)
                .filter(User::isActiveAccount)
                .orElseThrow(() -> new BusinessException("사용자를 찾을 수 없습니다.", "USER_NOT_FOUND"));
    }

    private void validateUser(User user) {
        if (user == null) {
            throw new BusinessException("사용자를 찾을 수 없습니다.", "USER_NOT_FOUND");
        }
    }

    private void validatePublicId(String publicId) {
        if (publicId == null || publicId.trim().isEmpty()) {
            throw new BusinessException("publicId는 필수입니다.", "PUBLIC_ID_REQUIRED");
        }
    }
}
