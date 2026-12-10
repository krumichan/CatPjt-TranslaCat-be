package jp.co.translacat.domain.user.profile.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.profile.dto.UserProfileResponseDto;
import jp.co.translacat.domain.user.profile.dto.UserProfileUpdateRequestDto;
import jp.co.translacat.domain.user.profile.service.UserProfileService;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class UserProfileControllerTest {
    private UserProfileService userProfileService;
    private UserProfileController userProfileController;
    private MockMvc mockMvc;
    private ObjectMapper objectMapper;

    // 외부 서버 없이 실제 컨트롤러의 파라미터 바인딩과 인증 principal 해석을 시험할 MockMvc를 준비한다.
    @BeforeEach
    void setUp() {
        userProfileService = mock(UserProfileService.class);
        userProfileController = new UserProfileController(userProfileService);
        objectMapper = new ObjectMapper();

        mockMvc = MockMvcBuilders.standaloneSetup(userProfileController)
                          .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                          .build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // 인증된 사용자의 내 프로필 조회가 공개 ID·닉네임·소개를 반환하는지 검증한다.
    @Test
    @DisplayName("내 프로필 조회 API 테스트")
    void getMyProfile() throws Exception {
        Long loginUserId = 1L;
        setAuthentication(loginUserId);

        UserProfileResponseDto response = new UserProfileResponseDto(loginUserId, "TCAT-00000001", "testUser", null,
                null, "안녕하세요", LocalDateTime.of(2026, 6, 28, 10, 0), LocalDateTime.of(2026, 6, 28, 10, 0));

        when(userProfileService.getMyProfile(loginUserId)).thenReturn(response);

        mockMvc.perform(get("/api/v1/users/me/profile"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultCode").value(200))
                .andExpect(jsonPath("$.body.userId").value(loginUserId))
                .andExpect(jsonPath("$.body.publicId").value("TCAT-00000001"))
                .andExpect(jsonPath("$.body.nickname").value("testUser"))
                .andExpect(jsonPath("$.body.bio").value("안녕하세요"));

        verify(userProfileService).getMyProfile(loginUserId);
    }

    // 텍스트 갱신 JSON과 인증 사용자 ID가 서비스에 전달되며 변경 후 닉네임과 소개가 응답되는지 검증한다.
    @Test
    @DisplayName("내 프로필 텍스트 수정 API 테스트")
    void updateMyProfile() throws Exception {
        Long loginUserId = 1L;
        setAuthentication(loginUserId);

        UserProfileUpdateRequestDto request = new UserProfileUpdateRequestDto("updatedNickname", "수정된 자기소개");

        UserProfileResponseDto response =
                new UserProfileResponseDto(loginUserId, "TCAT-00000001", "updatedNickname", null, null,
                        "수정된 자기소개", LocalDateTime.of(2026, 6, 28, 10, 0), LocalDateTime.of(2026, 6, 28, 10, 5));

        when(userProfileService.updateMyProfile(eq(loginUserId), any(UserProfileUpdateRequestDto.class)))
                .thenReturn(response);

        // 인증 상태를 먼저 설정하고 수정할 정보만 JSON으로 보내 사용자 ID가 본문에서 오지 않는지 확인한다.
        mockMvc.perform(patch("/api/v1/users/me/profile")
                                .contentType("application/json")
                                .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resultCode").value(200))
                .andExpect(jsonPath("$.body.userId").value(loginUserId))
                .andExpect(jsonPath("$.body.publicId").value("TCAT-00000001"))
                .andExpect(jsonPath("$.body.nickname").value("updatedNickname"))
                .andExpect(jsonPath("$.body.bio").value("수정된 자기소개"));

        verify(userProfileService).updateMyProfile(eq(loginUserId), any(UserProfileUpdateRequestDto.class));
    }

    @Test
    @DisplayName("로그인하지 않은 사용자는 내 프로필을 조회할 수 없다")
    void failToGetMyProfileWhenUnauthenticated() {
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> userProfileController.getMyProfile(null))
                .satisfies(exception -> assertThat(exception.getErrorCode()).isEqualTo("UNAUTHORIZED"));

        verify(userProfileService, never()).getMyProfile(anyLong());
    }

    // 인증 주체가 없으면 프로필 갱신 요청 본문이 있어도 서비스 호출 전에 거부하는지 검증한다.
    @Test
    @DisplayName("로그인하지 않은 사용자는 내 프로필을 수정할 수 없다")
    void failToUpdateMyProfileWhenUnauthenticated() {
        UserProfileUpdateRequestDto request = new UserProfileUpdateRequestDto("updatedNickname", null);

        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> userProfileController.updateMyProfile(null, request))
                .satisfies(exception -> assertThat(exception.getErrorCode()).isEqualTo("UNAUTHORIZED"));

        verify(userProfileService, never()).updateMyProfile(anyLong(), any(UserProfileUpdateRequestDto.class));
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
