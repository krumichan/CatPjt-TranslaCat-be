package jp.co.translacat.infrastructure.chat.core.directory;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jp.co.translacat.domain.user.block.service.UserBlockService;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.friend.request.repository.FriendRequestRepository;
import jp.co.translacat.domain.user.friend.service.FriendService;
import jp.co.translacat.domain.user.profile.dto.UserSummaryProfileResponseDto;
import jp.co.translacat.domain.user.profile.entity.UserProfile;
import jp.co.translacat.domain.user.profile.repository.UserProfileRepository;
import jp.co.translacat.domain.user.profile.storage.service.UserProfileImageUrlResolver;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.domain.user.search.service.UserFriendStatusResolver;
import jp.co.translacat.infrastructure.chat.core.ChatCoreServicePrincipal;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.*;

@RestController
@Transactional(readOnly = true)
public class ChatCoreDirectoryController {
    private static final int MAXIMUM_TARGETS = 100;
    private final UserRepository users;
    private final UserProfileRepository profiles;
    private final UserProfileImageUrlResolver urls;
    private final FriendService friends;
    private final UserBlockService blocks;
    private final FriendRequestRepository requests;

    public ChatCoreDirectoryController(UserRepository users, UserProfileRepository profiles,
            UserProfileImageUrlResolver urls, FriendService friends, UserBlockService blocks,
            FriendRequestRepository requests) {
        this.users = users;
        this.profiles = profiles;
        this.urls = urls;
        this.friends = friends;
        this.blocks = blocks;
        this.requests = requests;
    }

    /**
     * CHAT 서비스에서 요청한 계정 목록을 읽기 전용으로 조회한다.
     * @param caller 계정 조회 권한을 보유한 내부 서비스 주체
     * @param request 내부 ID와 공개 ID 배열이 들어 있는 JSON 요청
     * @return 제한된 계정 프로필과 찾지 못한 ID를 담은 응답, 또는 입력·권한 오류
     */
    @PostMapping(
            value = "/internal/v1/chat/accounts/lookup", consumes = "application/json", produces = "application/json")
    public ResponseEntity<?>
    accounts(@AuthenticationPrincipal ChatCoreServicePrincipal caller, HttpServletRequest request) {
        // 인증된 CHAT 서비스의 제한된 projection만 제공한다. 비밀번호/role/social ID와 전체 목록 API는 없다.
        if (caller == null || !"chat:accounts:read".equals(caller.scope()))
            return ChatCoreJson.rejected(403);
        // 조회 시작 전 두 종류의 ID를 모두 검증해 잘못된 입력이 부분 조회를 일으키지 않게 한다.
        JsonNode body;
        List<Long> ids;
        List<String> publicIds = new ArrayList<>();
        try {
            body = ChatCoreJson.read(request, 32 * 1024);
            if (body.size() != 2 || !body.has("userIds") || !body.path("publicIds").isArray())
                throw new IOException();
            ids = ids(body.path("userIds"));
            for (JsonNode value : body.path("publicIds")) {
                if (!value.isTextual() || value.textValue().isBlank() || value.textValue().length() > 255)
                    throw new IOException();
                publicIds.add(value.textValue().trim());
            }
            if (ids.size() + publicIds.size() < 1 || ids.size() + publicIds.size() > MAXIMUM_TARGETS)
                throw new IOException();
        } catch (IOException ignored) {
            return ChatCoreJson.rejected(400);
        }

        // 사용자·프로필 원본을 읽기만 한다. profile 부재의 기본 summary도 저장하지 않는다.
        Map<Long, User> found = new LinkedHashMap<>();
        List<Long> missingIds = new ArrayList<>();
        List<String> missingPublicIds = new ArrayList<>();
        // JPA의 결과 순서는 요청 순서와 다를 수 있으므로 한 번 읽은 뒤 원래 ID 순서로 투영한다.
        Set<Long> requestedIds = new LinkedHashSet<>(ids);
        Map<Long, User> usersById = new HashMap<>();
        if (!requestedIds.isEmpty()) {
            for (User user : users.findAllById(requestedIds)) {
                usersById.put(user.getId(), user);
            }
        }
        for (Long id : requestedIds) {
            User user = usersById.get(id);
            if (user == null)
                missingIds.add(id);
            else
                found.put(user.getId(), user);
        }
        for (String publicId : new LinkedHashSet<>(publicIds)) {
            users.findByPublicId(publicId)
                    .filter(User::isActiveAccount)
                    .ifPresentOrElse(user -> found.put(user.getId(), user), () -> missingPublicIds.add(publicId));
        }

        // 두 ID 종류에서 확인된 계정 집합을 기준으로 현재 프로필을 한 번에 읽는다.
        Map<Long, UserProfile> byUser = new HashMap<>();
        if (!found.isEmpty()) {
            for (UserProfile profile : profiles.findByUserIdInAndDeletedFalse(found.keySet())) {
                byUser.put(profile.getUser().getId(), profile);
            }
        }

        // 계정 조회 순서를 유지하며 프로필이 없는 계정도 응답 DTO로 변환한다.
        List<Account> accounts = found.values().stream().map(user -> project(user, byUser.get(user.getId()))).toList();
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(new Accounts(accounts, missingIds, missingPublicIds));
    }

    /**
     * 요청자와 대상 계정 사이의 친구·차단 상태를 Core의 관계 정책으로 계산한다.
     * @param caller 관계 조회 권한을 보유한 내부 서비스 주체
     * @param request 양의 요청자 ID와 비어 있지 않은 대상 ID 배열
     * @return 대상별 관계와 찾지 못한 ID, 또는 입력 400·권한 403·요청자 부재 404
     */
    @PostMapping(
            value = "/internal/v1/chat/relations/query", consumes = "application/json", produces = "application/json")
    public ResponseEntity<?>
    relations(@AuthenticationPrincipal ChatCoreServicePrincipal caller, HttpServletRequest request) {
        // 사용자/방의 접근 권한은 CHAT use case가 확인한다. Core는 기존 관계 정책만 계산한다.
        if (caller == null || !"chat:relations:read".equals(caller.scope()))
            return ChatCoreJson.rejected(403);
        JsonNode body;
        long requester;
        List<Long> targets;
        try {
            body = ChatCoreJson.read(request, 32 * 1024);
            if (body.size() != 2 || !body.path("requesterUserId").isIntegralNumber()
                    || !body.path("requesterUserId").canConvertToLong())
                throw new IOException();
            requester = body.path("requesterUserId").longValue();
            targets = ids(body.path("targetUserIds"));
            if (requester <= 0 || targets.isEmpty())
                throw new IOException();
        } catch (IOException ignored) {
            return ChatCoreJson.rejected(400);
        }

        // 요청자 계정이 존재할 때만 대상들의 관계를 조회한다.
        if (!users.existsById(requester))
            return ChatCoreJson.rejected(404);
        // 입력 순서로 각 대상을 한 번씩 확인하고, 누락된 대상은 관계 목록 밖에 기록한다.
        List<Relation> result = new ArrayList<>();
        List<Long> missing = new ArrayList<>();
        for (Long target : new LinkedHashSet<>(targets)) {
            Optional<User> user = users.findById(target);
            if (user.isEmpty()) {
                missing.add(target);
                continue;
            }
            result.add(new Relation(
                    target,
                    friends.areFriends(requester, target),
                    blocks.isBlockedBetween(requester, target),
                    UserFriendStatusResolver.resolve(requester, user.get(), blocks, friends, requests).name()));
        }
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(new Relations(result, missing));
    }

    // 활성 계정은 프로필이 없어도 요약을 제공하고, 탈퇴 계정은 식별 정보가 제거된 표현으로 매핑한다.
    private Account project(User user, UserProfile profile) {
        // FK tombstone은 내부 ID로만 연결한다. 실제 계정/프로필 식별자는 일반 CHAT projection에 남기지 않는다.
        if (!user.isActiveAccount()) {
            return new Account(user.getId(), "deleted@deleted.invalid", "탈퇴한 사용자", "DELETED", null,
                    new UserSummaryProfileResponseDto(user.getId(), "DELETED", "탈퇴한 사용자", null, null, null));
        }

        // 실제 profile nullable과 default summary를 분리해 notification/direct/message의 다른 fallback을 보존한다.
        Profile actual = profile == null ? null
                                         : new Profile(profile.getNickname(), urls.resolveProfileImageUrl(profile),
                                                   urls.resolveProfileBackgroundImageUrl(profile), profile.getBio());
        UserProfile summary = profile == null ? UserProfile.createDefault(user) : profile;
        return new Account(user.getId(), user.getEmail(), user.getUsername(), user.getPublicId(), actual,
                UserSummaryProfileResponseDto.from(
                        summary, urls.resolveProfileImageUrl(summary), urls.resolveProfileBackgroundImageUrl(summary)));
    }

    // 배열을 순서대로 양의 long ID로 변환한다. 형식이나 개수 제한 위반 시 호출자가 400으로 변환한다.
    private static List<Long> ids(JsonNode values) throws IOException {
        if (!values.isArray() || values.size() > MAXIMUM_TARGETS)
            throw new IOException();
        // 배열 길이를 먼저 제한하고 값별로 검증한다. 중복 처리 시점은 호출자가 정한다.
        List<Long> result = new ArrayList<>();
        for (JsonNode value : values) {
            if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0)
                throw new IOException();
            result.add(value.longValue());
        }
        return result;
    }

    public record Profile(String nickname, String profileImageUrl, String profileBackgroundImageUrl, String bio) {}

    public record Account(long userId, String email, String username, String publicId, Profile profile,
            UserSummaryProfileResponseDto summary) {}

    public record Accounts(List<Account> accounts, List<Long> missingUserIds, List<String> missingPublicIds) {}

    public record Relation(long targetUserId, boolean friends, boolean blocked, String friendStatus) {}

    public record Relations(List<Relation> relations, List<Long> missingUserIds) {}
}
