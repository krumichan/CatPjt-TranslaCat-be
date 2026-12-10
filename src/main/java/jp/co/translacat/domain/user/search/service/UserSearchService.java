package jp.co.translacat.domain.user.search.service;

import jp.co.translacat.domain.user.block.service.UserBlockService;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.friend.request.repository.FriendRequestRepository;
import jp.co.translacat.domain.user.friend.service.FriendService;
import jp.co.translacat.domain.user.profile.dto.UserSummaryProfileResponseDto;
import jp.co.translacat.domain.user.profile.service.UserProfileQueryService;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.domain.user.search.dto.UserSearchResponseDto;
import jp.co.translacat.domain.user.search.enums.UserSearchFriendStatus;
import jp.co.translacat.global.exception.BusinessException;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class UserSearchService {
    private final UserRepository userRepository;
    private final UserProfileQueryService userProfileQueryService;
    private final FriendService friendService;
    private final FriendRequestRepository friendRequestRepository;
    private final UserBlockService userBlockService;

    /**
     * 로그인 사용자 기준으로 공개 ID의 프로필과 관계 상태를 반환한다.
     * @param loginUserId 요청한 로그인 사용자 ID
     * @param publicId 조회할 다른 계정 또는 자신의 공개 ID
     * @return 대상의 공개 프로필과 화면에 표시할 친구 상태
     * @throws BusinessException 로그인이 없거나 대상은 활성 사용자로 조회되지 않는 경우
     */
    public UserSearchResponseDto searchByPublicId(Long loginUserId, String publicId) {
        validateLoginUser(loginUserId);
        validatePublicId(publicId);

        // 검색 입력을 검증한 다음 활성 계정인지 확인해 존재하는 대상에만 프로필과 관계 조회를 진행한다.
        User targetUser =
                userRepository.findByPublicId(publicId.trim())
                        .filter(User::isActiveAccount)
                        .orElseThrow(() -> new BusinessException("사용자를 찾을 수 없습니다.", "PUBLIC_ID_NOT_FOUND"));

        UserSummaryProfileResponseDto profile = userProfileQueryService.getSummaryByUser(targetUser);

        // 확인된 대상과 로그인 사용자 조합으로 친구 상태를 계산하고 공개 프로필과 결합한다.
        UserSearchFriendStatus friendStatus = UserFriendStatusResolver.resolve(
                loginUserId, targetUser, userBlockService, friendService, friendRequestRepository);

        return UserSearchResponseDto.of(profile, friendStatus);
    }

    private void validateLoginUser(Long loginUserId) {
        if (loginUserId == null) {
            throw new BusinessException("로그인이 필요합니다.", "UNAUTHORIZED");
        }
    }

    private void validatePublicId(String publicId) {
        if (publicId == null || publicId.trim().isEmpty()) {
            throw new BusinessException("publicId는 필수입니다.", "PUBLIC_ID_REQUIRED");
        }
    }
}
