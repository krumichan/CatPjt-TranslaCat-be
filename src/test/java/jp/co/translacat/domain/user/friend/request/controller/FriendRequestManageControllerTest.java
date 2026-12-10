package jp.co.translacat.domain.user.friend.request.controller;

import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.friend.request.dto.FriendRequestListItemResponseDto;
import jp.co.translacat.domain.user.friend.request.enums.FriendRequestStatus;
import jp.co.translacat.domain.user.friend.request.service.FriendRequestService;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class FriendRequestManageControllerTest {
    private FriendRequestService friendRequestService;
    private FriendRequestController friendRequestController;
    private MockMvc mockMvc;

    // 외부 서버 없이 실제 컨트롤러의 파라미터 바인딩과 인증 principal 해석을 시험할 MockMvc를 준비한다.
    @BeforeEach
    void setUp() {
        friendRequestService = mock(FriendRequestService.class);
        friendRequestController = new FriendRequestController(friendRequestService);

        mockMvc = MockMvcBuilders.standaloneSetup(friendRequestController)
                          .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                          .build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // 수신자의 인증 ID로 받은 요청을 찾아 표준 응답에 두 사용자와 대기 상태가 포함되는지 검증한다.
    @Test
    @DisplayName("받은 친구 요청 목록 조회 API 테스트")
    void getReceivedPendingRequests() throws Exception {
        // given
        Long loginUserId = 2L;
        setAuthentication(loginUserId);

        when(friendRequestService.getReceivedPendingRequests(loginUserId)).thenReturn(List.of(createResponse()));

        // when & then
        mockMvc.perform(get("/api/v1/friend-requests/received"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultCode").value(200))
                .andExpect(jsonPath("$.body[0].requester.userId").value(1L))
                .andExpect(jsonPath("$.body[0].receiver.userId").value(2L))
                .andExpect(jsonPath("$.body[0].status").value("PENDING"));

        verify(friendRequestService).getReceivedPendingRequests(loginUserId);
    }

    // 발신자의 인증 ID로 보낸 대기 목록을 읽고 양쪽 프로필의 방향이 유지되는지 검증한다.
    @Test
    @DisplayName("보낸 친구 요청 목록 조회 API 테스트")
    void getSentPendingRequests() throws Exception {
        // given
        Long loginUserId = 1L;
        setAuthentication(loginUserId);

        when(friendRequestService.getSentPendingRequests(loginUserId)).thenReturn(List.of(createResponse()));

        // when & then
        mockMvc.perform(get("/api/v1/friend-requests/sent"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultCode").value(200))
                .andExpect(jsonPath("$.body[0].requester.userId").value(1L))
                .andExpect(jsonPath("$.body[0].receiver.userId").value(2L))
                .andExpect(jsonPath("$.body[0].status").value("PENDING"));

        verify(friendRequestService).getSentPendingRequests(loginUserId);
    }

    // 수락 PATCH에서 로그인 수신자와 요청 ID를 서비스에 넘기고 수락 상태를 반환하는지 검증한다.
    @Test
    @DisplayName("친구 요청 수락 API 테스트")
    void acceptFriendRequest() throws Exception {
        // given
        Long loginUserId = 2L;
        Long requestId = 100L;
        setAuthentication(loginUserId);

        FriendRequestListItemResponseDto response = createResponse(FriendRequestStatus.ACCEPTED);
        when(friendRequestService.acceptFriendRequest(loginUserId, requestId)).thenReturn(response);

        // when & then
        // 수신자의 시험 인증 상태를 이용해 경로 ID와 서비스 입력이 함께 전달되는지 확인한다.
        mockMvc.perform(patch("/api/v1/friend-requests/{requestId}/accept", requestId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultCode").value(200))
                .andExpect(jsonPath("$.body.status").value("ACCEPTED"));

        verify(friendRequestService).acceptFriendRequest(loginUserId, requestId);
    }

    // 거절 PATCH에서 로그인 수신자와 요청 ID가 사용되며 결과의 상태가 거절인지 검증한다.
    @Test
    @DisplayName("친구 요청 거절 API 테스트")
    void rejectFriendRequest() throws Exception {
        // given
        Long loginUserId = 2L;
        Long requestId = 100L;
        setAuthentication(loginUserId);

        FriendRequestListItemResponseDto response = createResponse(FriendRequestStatus.REJECTED);
        when(friendRequestService.rejectFriendRequest(loginUserId, requestId)).thenReturn(response);

        // when & then
        mockMvc.perform(patch("/api/v1/friend-requests/{requestId}/reject", requestId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultCode").value(200))
                .andExpect(jsonPath("$.body.status").value("REJECTED"));

        verify(friendRequestService).rejectFriendRequest(loginUserId, requestId);
    }

    // 취소 PATCH에서 로그인 발신자와 요청 ID를 넘기고 취소 상태로 응답하는지 검증한다.
    @Test
    @DisplayName("친구 요청 취소 API 테스트")
    void cancelFriendRequest() throws Exception {
        // given
        Long loginUserId = 1L;
        Long requestId = 100L;
        setAuthentication(loginUserId);

        FriendRequestListItemResponseDto response = createResponse(FriendRequestStatus.CANCELED);
        when(friendRequestService.cancelFriendRequest(loginUserId, requestId)).thenReturn(response);

        // when & then
        mockMvc.perform(patch("/api/v1/friend-requests/{requestId}/cancel", requestId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultCode").value(200))
                .andExpect(jsonPath("$.body.status").value("CANCELED"));

        verify(friendRequestService).cancelFriendRequest(loginUserId, requestId);
    }

    @Test
    @DisplayName("로그인하지 않은 사용자는 받은 친구 요청 목록을 조회할 수 없다")
    void failWhenUnauthenticated() {
        // when & then
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> friendRequestController.getReceivedPendingRequests(null))
                .satisfies(exception -> assertThat(exception.getErrorCode()).isEqualTo("UNAUTHORIZED"));

        verify(friendRequestService, never()).getReceivedPendingRequests(anyLong());
    }

    private FriendRequestListItemResponseDto createResponse() {
        return createResponse(FriendRequestStatus.PENDING);
    }

    private FriendRequestListItemResponseDto createResponse(FriendRequestStatus status) {
        return new FriendRequestListItemResponseDto(100L,
                new UserSummaryProfileResponseDto(1L, "TCAT-00000001", "requester", null),
                new UserSummaryProfileResponseDto(2L, "TCAT-00000002", "receiver", null), status,
                LocalDateTime.of(2026, 6, 28, 10, 0),
                status == FriendRequestStatus.PENDING ? null : LocalDateTime.of(2026, 6, 28, 10, 5));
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
