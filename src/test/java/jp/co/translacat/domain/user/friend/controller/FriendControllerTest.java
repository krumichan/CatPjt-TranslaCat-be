package jp.co.translacat.domain.user.friend.controller;

import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.friend.dto.FriendResponseDto;
import jp.co.translacat.domain.user.friend.service.FriendService;
import jp.co.translacat.domain.user.profile.dto.UserSummaryProfileResponseDto;
import jp.co.translacat.global.exception.BusinessException;
import jp.co.translacat.global.security.UserPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class FriendControllerTest {
    private FriendService friendService;
    private FriendController friendController;
    private MockMvc mockMvc;

    // 외부 서버 없이 실제 컨트롤러의 파라미터 바인딩과 인증 principal 해석을 시험할 MockMvc를 준비한다.
    @BeforeEach
    void setUp() {
        friendService = mock(FriendService.class);
        friendController = new FriendController(friendService);

        mockMvc = MockMvcBuilders.standaloneSetup(friendController)
                          .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                          .build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // 친구 목록 응답이 로그인 사용자를 기준으로 하고 상대의 ID·공개 번호·닉네임을 포함하는지 검증한다.
    @Test
    @DisplayName("친구 목록 조회 API 테스트")
    void getFriends() throws Exception {
        // given
        Long loginUserId = 1L;
        setAuthentication(loginUserId);

        FriendResponseDto response =
                new FriendResponseDto(100L, new UserSummaryProfileResponseDto(2L, "TCAT-00000002", "friendUser", null),
                        LocalDateTime.of(2026, 6, 28, 10, 0));

        when(friendService.getFriends(loginUserId)).thenReturn(List.of(response));

        // when & then
        mockMvc.perform(get("/api/v1/friends"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultCode").value(200))
                .andExpect(jsonPath("$.body[0].id").value(100L))
                .andExpect(jsonPath("$.body[0].friend.userId").value(2L))
                .andExpect(jsonPath("$.body[0].friend.publicId").value("TCAT-00000002"))
                .andExpect(jsonPath("$.body[0].friend.nickname").value("friendUser"));

        verify(friendService).getFriends(loginUserId);
    }

    // 로그인 사용자가 경로 ID의 친구 관계를 제거하면 서비스에 둘의 ID가 전달되는지 검증한다.
    @Test
    @DisplayName("친구 삭제 API 테스트")
    void deleteFriend() throws Exception {
        // given
        Long loginUserId = 1L;
        Long friendUserId = 2L;
        setAuthentication(loginUserId);

        // when & then
        // 상대 사용자 ID는 경로의 값으로 보내고 서비스에서 호출자 ID와 함께 받은 것을 확인한다.
        mockMvc.perform(delete("/api/v1/friends/{friendUserId}", friendUserId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultCode").value(200))
                .andExpect(jsonPath("$.body").value(true));

        verify(friendService).deleteFriend(loginUserId, friendUserId);
    }

    @Test
    @DisplayName("로그인하지 않은 사용자는 친구 목록을 조회할 수 없다")
    void failWhenUnauthenticatedGetFriends() {
        // when & then
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> friendController.getFriends(null))
                .satisfies(exception -> assertThat(exception.getErrorCode()).isEqualTo("UNAUTHORIZED"));

        verify(friendService, never()).getFriends(anyLong());
    }

    @Test
    @DisplayName("로그인하지 않은 사용자는 친구를 삭제할 수 없다")
    void failWhenUnauthenticatedDeleteFriend() {
        // when & then
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> friendController.deleteFriend(null, 2L))
                .satisfies(exception -> assertThat(exception.getErrorCode()).isEqualTo("UNAUTHORIZED"));

        verify(friendService, never()).deleteFriend(anyLong(), anyLong());
    }

    // 지정한 내부 사용자 ID의 principal을 현재 테스트 요청에서 읽을 수 있게 인증 문맥에 넣는다.
    private void setAuthentication(Long userId) {
        User user = User.createLocalUser("test@example.com", "password", "testUser", Role.USER, "TCAT-00000001");
        user.setId(userId);

        UserPrincipal userPrincipal = new UserPrincipal(user);

        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(userPrincipal, null, userPrincipal.getAuthorities());

        SecurityContextHolder.getContext().setAuthentication(authentication);
    }
}
