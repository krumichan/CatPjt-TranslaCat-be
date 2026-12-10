package jp.co.translacat.domain.user.friend.request.service;

import jp.co.translacat.domain.user.block.service.UserBlockService;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.deletion.UserAccountWriteFence;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jp.co.translacat.domain.user.friend.request.dto.FriendRequestListItemResponseDto;
import jp.co.translacat.domain.user.friend.request.dto.FriendRequestResponseDto;
import jp.co.translacat.domain.user.friend.request.dto.FriendRequestSendRequestDto;
import jp.co.translacat.domain.user.friend.request.entity.FriendRequest;
import jp.co.translacat.domain.user.friend.request.enums.FriendRequestStatus;
import jp.co.translacat.domain.user.friend.request.repository.FriendRequestRepository;
import jp.co.translacat.domain.user.friend.service.FriendService;
import jp.co.translacat.domain.user.profile.dto.UserSummaryProfileResponseDto;
import jp.co.translacat.domain.user.profile.service.UserProfileQueryService;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class FriendRequestService {
    private final FriendRequestRepository friendRequestRepository;
    private final UserRepository userRepository;

    @PersistenceContext private EntityManager entities;
    private final UserProfileQueryService userProfileQueryService;
    private final FriendService friendService;
    private final UserBlockService userBlockService;

    /**
     * 로그인 사용자와 대상 공개 ID로 친구 요청을 만들고 화면에 표시할 대기 상태와 상대 프로필을 반환한다.
     * @param requesterUserId 인증된 발신자 ID
     * @param request 수신자의 공개 ID가 포함된 전송 요청
     * @return 저장된 대기 요청과 상대의 공개 프로필 요약
     */
    @Transactional
    public FriendRequestResponseDto sendFriendRequest(Long requesterUserId, FriendRequestSendRequestDto request) {
        validateSendRequest(request);

        // 요청 형태 검사를 마친 뒤 활성 사용자 두 명을 확인하고 저장할 대기 요청을 만든다.
        User requesterUser = getUser(requesterUserId);
        User receiverUser = getUserByPublicId(request.receiverPublicId());

        FriendRequest friendRequest = createPendingRequest(requesterUser, receiverUser);

        // 요청 저장 결과를 얻은 뒤 수신자의 프로필을 읽어 발신자에게 전달한다.
        UserSummaryProfileResponseDto receiverProfile = userProfileQueryService.getSummaryByUser(receiverUser);

        return FriendRequestResponseDto.of(friendRequest, receiverProfile);
    }

    /**
     * 두 사용자에 대한 관계를 잠금 아래 검사하고 대기 요청을 하나 저장한다.
     * @param requesterUser 요청을 보낼 사용자
     * @param receiverUser 요청을 받을 다른 사용자
     * @return 새로 저장된 대기 요청
     * @throws BusinessException 사용자가 올바르지 않거나 차단·대기 요청·친구 관계가 있는 경우
     */
    @Transactional
    public FriendRequest createPendingRequest(User requesterUser, User receiverUser) {
        // 서비스 직접 호출에서도 탈퇴와 새 요청 저장을 같은 사용자 행 잠금으로 직렬화한다.
        if (requesterUser != null
                && receiverUser != null
                && requesterUser.getId() != null
                && receiverUser.getId() != null) {
            boolean requesterFirst = requesterUser.getId() < receiverUser.getId();
            User first = UserAccountWriteFence.lock(entities, requesterFirst ? requesterUser : receiverUser);
            User second = UserAccountWriteFence.lock(entities, requesterFirst ? receiverUser : requesterUser);
            requesterUser = requesterFirst ? first : second;
            receiverUser = requesterFirst ? second : first;
        }

        // 확보한 최신 사용자로 입력을 검사한 뒤 차단 관계와 기존 요청·친구 관계를 조회한다.
        validateUsers(requesterUser, receiverUser);
        validateSelfRequest(requesterUser, receiverUser);
        validateBlockRelation(requesterUser, receiverUser);
        validateDuplicatePendingRequest(requesterUser, receiverUser);
        validateAlreadyFriend(requesterUser, receiverUser);

        FriendRequest friendRequest = FriendRequest.create(requesterUser, receiverUser);

        return friendRequestRepository.save(friendRequest);
    }

    public List<FriendRequestListItemResponseDto> getReceivedPendingRequests(Long loginUserId) {
        return friendRequestRepository
                .findAllByReceiverUserIdAndStatusAndDeletedFalseOrderByRequestedAtDesc(
                        loginUserId, FriendRequestStatus.PENDING)
                .stream()
                .map(this::toListItemResponse)
                .toList();
    }

    public List<FriendRequestListItemResponseDto> getSentPendingRequests(Long loginUserId) {
        return friendRequestRepository
                .findAllByRequesterUserIdAndStatusAndDeletedFalseOrderByRequestedAtDesc(
                        loginUserId, FriendRequestStatus.PENDING)
                .stream()
                .map(this::toListItemResponse)
                .toList();
    }

    /**
     * 권한을 확인하고 대기 요청을 수락한 뒤 같은 트랜잭션에서 친구 관계를 만든다.
     * @param loginUserId 요청의 수신자로 인증된 사용자 ID
     * @param requestId 처리할 대기 요청 ID
     * @return 처리 후 양쪽 사용자와 요청 상태를 담은 목록 항목
     */
    @Transactional
    public FriendRequestListItemResponseDto acceptFriendRequest(Long loginUserId, Long requestId) {
        FriendRequest friendRequest = getFriendRequest(requestId);

        validateReceiver(friendRequest, loginUserId);

        FriendRequest acceptedRequest = accept(friendRequest);

        // 대기 상태가 수락으로 바뀔 수 있는 경우에만 관계를 만든다. 저장 오류는 같은 트랜잭션으로 전파된다.
        friendService.createFriend(acceptedRequest.getRequesterUser(), acceptedRequest.getReceiverUser());

        return toListItemResponse(acceptedRequest);
    }

    /**
     * 권한을 확인한 수신자의 대기 요청을 거절 상태로 변경한다.
     * @param loginUserId 요청의 수신자로 인증된 사용자 ID
     * @param requestId 처리할 대기 요청 ID
     * @return 처리 후 양쪽 사용자와 요청 상태를 담은 목록 항목
     */
    @Transactional
    public FriendRequestListItemResponseDto rejectFriendRequest(Long loginUserId, Long requestId) {
        FriendRequest friendRequest = getFriendRequest(requestId);

        validateReceiver(friendRequest, loginUserId);

        return toListItemResponse(reject(friendRequest));
    }

    /**
     * 권한을 확인한 발신자의 대기 요청을 취소 상태로 변경한다.
     * @param loginUserId 요청의 발신자로 인증된 사용자 ID
     * @param requestId 처리할 대기 요청 ID
     * @return 처리 후 양쪽 사용자와 요청 상태를 담은 목록 항목
     */
    @Transactional
    public FriendRequestListItemResponseDto cancelFriendRequest(Long loginUserId, Long requestId) {
        FriendRequest friendRequest = getFriendRequest(requestId);

        validateRequester(friendRequest, loginUserId);

        return toListItemResponse(cancel(friendRequest));
    }

    public FriendRequest getFriendRequest(Long requestId) {
        return friendRequestRepository.findByIdAndDeletedFalse(requestId).orElseThrow(
                () -> new BusinessException("친구 요청을 찾을 수 없습니다.", "FRIEND_REQUEST_NOT_FOUND"));
    }

    @Transactional
    public FriendRequest accept(FriendRequest friendRequest) {
        friendRequest.accept();
        return friendRequest;
    }

    @Transactional
    public FriendRequest reject(FriendRequest friendRequest) {
        friendRequest.reject();
        return friendRequest;
    }

    @Transactional
    public FriendRequest cancel(FriendRequest friendRequest) {
        friendRequest.cancel();
        return friendRequest;
    }

    // 요청의 발신자·수신자를 각각 공개 프로필로 조회하고 저장 상태와 함께 목록 항목을 반환한다.
    private FriendRequestListItemResponseDto toListItemResponse(FriendRequest friendRequest) {
        UserSummaryProfileResponseDto requesterProfile =
                userProfileQueryService.getSummaryByUser(friendRequest.getRequesterUser());

        UserSummaryProfileResponseDto receiverProfile =
                userProfileQueryService.getSummaryByUser(friendRequest.getReceiverUser());

        return FriendRequestListItemResponseDto.of(friendRequest, requesterProfile, receiverProfile);
    }

    private User getUser(Long userId) {
        return userRepository.findById(userId)
                .map(user -> UserAccountWriteFence.lock(entities, user))
                .filter(User::isActiveAccount)
                .orElseThrow(() -> new BusinessException("사용자를 찾을 수 없습니다.", "USER_NOT_FOUND"));
    }

    private User getUserByPublicId(String publicId) {
        return userRepository.findByPublicId(publicId.trim())
                .map(user -> UserAccountWriteFence.lock(entities, user))
                .filter(User::isActiveAccount)
                .orElseThrow(() -> new BusinessException("사용자를 찾을 수 없습니다.", "PUBLIC_ID_NOT_FOUND"));
    }

    private void validateSendRequest(FriendRequestSendRequestDto request) {
        if (request == null || request.receiverPublicId() == null || request.receiverPublicId().trim().isEmpty()) {
            throw new BusinessException("친구 요청 대상 publicId는 필수입니다.", "RECEIVER_PUBLIC_ID_REQUIRED");
        }
    }

    private void validateUsers(User requesterUser, User receiverUser) {
        if (requesterUser == null || receiverUser == null) {
            throw new BusinessException("친구 요청 사용자를 찾을 수 없습니다.", "USER_NOT_FOUND");
        }

        if (requesterUser.getId() == null || receiverUser.getId() == null) {
            throw new BusinessException("친구 요청 사용자를 찾을 수 없습니다.", "USER_NOT_FOUND");
        }
    }

    private void validateSelfRequest(User requesterUser, User receiverUser) {
        if (requesterUser.getId().equals(receiverUser.getId())) {
            throw new BusinessException(
                    "자기 자신에게 친구 요청을 보낼 수 없습니다.", "FRIEND_REQUEST_SELF_NOT_ALLOWED");
        }
    }

    private void validateBlockRelation(User requesterUser, User receiverUser) {
        if (userBlockService.isBlockedBetween(requesterUser.getId(), receiverUser.getId())) {
            throw new BusinessException(
                    "차단 관계가 있는 사용자에게 친구 요청을 보낼 수 없습니다.", "USER_BLOCKED_BETWEEN");
        }
    }

    private void validateDuplicatePendingRequest(User requesterUser, User receiverUser) {
        if (friendRequestRepository.existsPendingBetweenUsers(requesterUser.getId(), receiverUser.getId())) {
            throw new BusinessException("이미 대기 중인 친구 요청이 있습니다.", "FRIEND_REQUEST_ALREADY_PENDING");
        }
    }

    private void validateAlreadyFriend(User requesterUser, User receiverUser) {
        if (friendService.areFriends(requesterUser.getId(), receiverUser.getId())) {
            throw new BusinessException("이미 친구 관계인 사용자입니다.", "FRIEND_ALREADY_EXISTS");
        }
    }

    private void validateReceiver(FriendRequest friendRequest, Long loginUserId) {
        if (!friendRequest.isReceivedBy(loginUserId)) {
            throw new BusinessException("친구 요청 수신자만 처리할 수 있습니다.", "FRIEND_REQUEST_NOT_RECEIVER");
        }
    }

    private void validateRequester(FriendRequest friendRequest, Long loginUserId) {
        if (!friendRequest.isRequestedBy(loginUserId)) {
            throw new BusinessException("친구 요청 발신자만 취소할 수 있습니다.", "FRIEND_REQUEST_NOT_REQUESTER");
        }
    }
}
