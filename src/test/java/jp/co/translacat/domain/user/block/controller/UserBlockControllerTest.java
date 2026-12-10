package jp.co.translacat.domain.user.block.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.user.block.dto.UserBlockRequestDto;
import jp.co.translacat.domain.user.block.dto.UserBlockResponseDto;
import jp.co.translacat.domain.user.block.service.UserBlockService;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.profile.dto.UserSummaryProfileResponseDto;
import jp.co.translacat.global.exception.BusinessException;
import jp.co.translacat.global.security.UserPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class UserBlockControllerTest {
    private UserBlockService userBlockService;
    private UserBlockController userBlockController;
    private MockMvc mockMvc;
    private ObjectMapper objectMapper;

    // 외부 서버 없이 실제 컨트롤러의 파라미터 바인딩과 인증 principal 해석을 시험할 MockMvc를 준비한다.
    @BeforeEach
    void setUp() {
        userBlockService = mock(UserBlockService.class);
        userBlockController = new UserBlockController(userBlockService);
        objectMapper = new ObjectMapper();

        mockMvc = MockMvcBuilders.standaloneSetup(userBlockController)
                          .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                          .build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // 차단 요청에서 인증 주체와 대상 공개 ID를 전달하고 응답에 대상의 공개 요약이 들어가는지 검증한다.
    @Test
    @DisplayName("사용자 차단 API 테스트")
    void blockUser() throws Exception {
        // given
        Long loginUserId = 1L;
        setAuthentication(loginUserId);

        UserBlockRequestDto request = new UserBlockRequestDto("TCAT-00000002");
        UserBlockResponseDto response = createResponse();

        when(userBlockService.blockUser(loginUserId, request)).thenReturn(response);

        // when & then
        mockMvc.perform(post("/api/v1/blocks")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultCode").value(200))
                .andExpect(jsonPath("$.body.blockedUser.userId").value(2L))
                .andExpect(jsonPath("$.body.blockedUser.publicId").value("TCAT-00000002"));

        verify(userBlockService).blockUser(loginUserId, request);
    }

    // 인증한 사용자 기준의 차단 목록에 저장 서비스가 반환한 대상 ID와 공개 번호가 포함되는지 검증한다.
    @Test
    @DisplayName("차단 목록 조회 API 테스트")
    void getBlockedUsers() throws Exception {
        // given
        Long loginUserId = 1L;
        setAuthentication(loginUserId);

        when(userBlockService.getBlockedUsers(loginUserId)).thenReturn(List.of(createResponse()));

        // when & then
        mockMvc.perform(get("/api/v1/blocks"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultCode").value(200))
                .andExpect(jsonPath("$.body[0].blockedUser.userId").value(2L))
                .andExpect(jsonPath("$.body[0].blockedUser.publicId").value("TCAT-00000002"));

        verify(userBlockService).getBlockedUsers(loginUserId);
    }

    // DELETE 경로의 대상 ID를 로그인 사용자 ID와 함께 보내 성공 결과를 반환하는지 검증한다.
    @Test
    @DisplayName("차단 해제 API 테스트")
    void unblockUser() throws Exception {
        // given
        Long loginUserId = 1L;
        Long blockedUserId = 2L;
        setAuthentication(loginUserId);

        // when & then
        // 요청에는 대상의 경로 ID만 제공하고 호출자 ID는 인증 문맥에서 얻는지 검증한다.
        mockMvc.perform(delete("/api/v1/blocks/{blockedUserId}", blockedUserId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultCode").value(200))
                .andExpect(jsonPath("$.body").value(true));

        verify(userBlockService).unblockUser(loginUserId, blockedUserId);
    }

    // 누락된 사용자 인증으로 차단에 접근할 때 본문이 있어도 서비스를 호출하지 않는지 검증한다.
    @Test
    @DisplayName("로그인하지 않은 사용자는 차단할 수 없다")
    void failWhenUnauthenticatedBlockUser() {
        // given
        UserBlockRequestDto request = new UserBlockRequestDto("TCAT-00000002");

        // when & then
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> userBlockController.blockUser(null, request))
                .satisfies(exception -> assertThat(exception.getErrorCode()).isEqualTo("UNAUTHORIZED"));

        verify(userBlockService, never()).blockUser(anyLong(), any(UserBlockRequestDto.class));
    }

    @Test
    @DisplayName("로그인하지 않은 사용자는 차단 목록을 조회할 수 없다")
    void failWhenUnauthenticatedGetBlockedUsers() {
        // when & then
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> userBlockController.getBlockedUsers(null))
                .satisfies(exception -> assertThat(exception.getErrorCode()).isEqualTo("UNAUTHORIZED"));

        verify(userBlockService, never()).getBlockedUsers(anyLong());
    }

    @Test
    @DisplayName("로그인하지 않은 사용자는 차단 해제할 수 없다")
    void failWhenUnauthenticatedUnblockUser() {
        // when & then
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> userBlockController.unblockUser(null, 2L))
                .satisfies(exception -> assertThat(exception.getErrorCode()).isEqualTo("UNAUTHORIZED"));

        verify(userBlockService, never()).unblockUser(anyLong(), anyLong());
    }

    private UserBlockResponseDto createResponse() {
        return new UserBlockResponseDto(100L,
                new UserSummaryProfileResponseDto(2L, "TCAT-00000002", "blockedUser", null),
                LocalDateTime.of(2026, 6, 28, 10, 0));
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
