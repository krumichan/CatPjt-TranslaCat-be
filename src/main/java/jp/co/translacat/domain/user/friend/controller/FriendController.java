package jp.co.translacat.domain.user.friend.controller;

import jp.co.translacat.domain.user.friend.dto.FriendResponseDto;
import jp.co.translacat.domain.user.friend.service.FriendService;
import jp.co.translacat.global.dto.ResponseDto;
import jp.co.translacat.global.security.UserPrincipal;
import jp.co.translacat.global.utils.ResponseUtil;
import jp.co.translacat.global.utils.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/friends")
public class FriendController {
    private final FriendService friendService;

    @GetMapping
    public ResponseDto<List<FriendResponseDto>> getFriends(@AuthenticationPrincipal UserPrincipal userPrincipal) {
        Long loginUserId = SecurityUtil.getLoginUserId(userPrincipal);
        return ResponseUtil.ok(friendService.getFriends(loginUserId));
    }

    /**
     * 현재 로그인 사용자의 친구 관계를 지정한 사용자 ID로 찾아 제거한다.
     * @param userPrincipal 인증된 호출자
     * @param friendUserId 관계를 해제할 상대 사용자 ID
     * @return 친구 관계 해제가 처리된 경우 true를 담은 응답
     */
    @DeleteMapping("/{friendUserId}")
    public ResponseDto<Boolean> deleteFriend(
            @AuthenticationPrincipal UserPrincipal userPrincipal, @PathVariable Long friendUserId) {
        Long loginUserId = SecurityUtil.getLoginUserId(userPrincipal);
        friendService.deleteFriend(loginUserId, friendUserId);
        return ResponseUtil.ok(true);
    }
}
