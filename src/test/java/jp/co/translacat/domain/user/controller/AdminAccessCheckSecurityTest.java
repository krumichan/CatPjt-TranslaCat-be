package jp.co.translacat.domain.user.controller;

import jp.co.translacat.domain.currency.controller.AdminCurrencyController;
import jp.co.translacat.domain.user.auth.session.AuthSessionRepository;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.domain.user.repository.UserRepository;
import jp.co.translacat.global.config.SecurityConfig;
import jp.co.translacat.global.exception.ApiExceptionAdvice;
import jp.co.translacat.global.logging.ApiLoggingFilter;
import jp.co.translacat.global.security.JWTService;
import jp.co.translacat.global.security.JwtFilter;
import jp.co.translacat.global.security.MyUserDetailsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 실제 Core 보안 체인이 로그인·세션·현재 관리자 역할을 모두 확인하는지 검증한다. */
@WebMvcTest(controllers = {AdminAccessCheckController.class, AdminCurrencyController.class},
        properties = {"cors.allowed-origin=http://localhost:3000", "translacat.embedded.accountbook-enabled=false",
                "jwt.token.secret-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=", "jwt.token.expired.access=300000",
                "jwt.token.expired.refresh=604800000"})
@ContextConfiguration(classes = {AdminAccessCheckController.class, AdminCurrencyController.class})
@Import({SecurityConfig.class, JwtFilter.class, JWTService.class, MyUserDetailsService.class, ApiLoggingFilter.class,
        ApiExceptionAdvice.class})
class AdminAccessCheckSecurityTest {
    private static final String PATH = "/api/v1/admin/access-check";
    private static final String EMAIL = "admin-check@example.invalid";
    private static final String SID = "11111111-1111-4111-8111-111111111111";
    private static final long USER_ID = 41L;
    @Autowired MockMvc mvc;
    @Autowired JWTService jwt;
    @Autowired AdminAccessCheckController controller;
    @MockitoBean UserRepository users;
    @MockitoBean AuthSessionRepository sessions;

    // 동일한 합성 계정과 활성 세션을 준비하고 각 시험에서 필요한 상태만 바꾼다.
    @BeforeEach
    void setUp() {
        account(Role.ADMIN);
        setSession(true);
    }

    // 가계부가 꺼진 상태에서 실제 JWT가 GET과 HEAD의 빈 204 응답을 받는다.
    @Test
    void checksAdministratorWithoutAnEmbeddedAccountbook() throws Exception {
        String access = access();

        mvc.perform(get(PATH).header("Authorization", access))
                .andExpect(status().isNoContent())
                .andExpect(content().string(""))
                .andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(head(PATH).header("Authorization", access))
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));
        mvc.perform(post(PATH).header("Authorization", access)).andExpect(result ->
                assertThat(result.getHandler()).isNull());
    }

    // 원래 Nginx 하위 요청은 경로가 사라져 제품의 예외 어드바이스에서 500이 된다.
    @Test
    void demonstratesWhyTheOldCurrencySubrequestFails() throws Exception {
        mvc.perform(get("/api/v1/admin/currencies").header("Authorization", access()))
                .andExpect(status().isInternalServerError())
                .andExpect(result -> assertThat(result.getResolvedException()).isInstanceOf(NoResourceFoundException.class));
    }

    // 로그인 없이 접근하거나 refresh를 넣어도 관리자 확인을 통과할 수 없다.
    @Test
    void deniesAnonymousAndRefreshCredentials() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        mvc.perform(head(PATH).header("Authorization", "Bearer " + jwt.generateRefreshToken(USER_ID, EMAIL, SID)))
                .andExpect(status().isUnauthorized());
    }

    // 같은 토큰을 다시 제시해도 현재 DB 역할이 USER면 거부하고 별도 헤더나 파라미터를 믿지 않는다.
    @Test
    void rechecksAdministratorRoleAndRejectsDelegatedParameters() throws Exception {
        String access = access();
        mvc.perform(get(PATH).header("Authorization", access)).andExpect(status().isNoContent());

        account(Role.USER);
        mvc.perform(get(PATH).header("Authorization", access).header("X-Role", "ADMIN").param("userId", "1"))
                .andExpect(status().isForbidden());
    }

    // 계정이 삭제 대기이거나 세션을 폐기하면 이미 발급한 같은 access도 거부한다.
    @Test
    void rejectsInactiveAccountsAndRevokedSessions() throws Exception {
        String access = access();
        setSession(false);
        mvc.perform(get(PATH).header("Authorization", access)).andExpect(status().isUnauthorized());

        setSession(true);
        User blocked = account(Role.ADMIN);
        blocked.requestDeletion(Instant.now());
        mvc.perform(get(PATH).header("Authorization", access)).andExpect(status().isUnauthorized());
    }

    // URL 필터와 별개로 Spring 메서드 보호 역시 일반 호출자를 거부한다.
    @WithMockUser(roles = "USER")
    @Test
    void controllerMethodHasItsOwnAdministratorBarrier() {
        assertThatThrownBy(controller::check).isInstanceOf(AccessDeniedException.class);
    }

    // JWT의 subject 조회와 ID 조회가 같은 합성 DB 계정을 돌려주도록 구성한다.
    private User account(Role role) {
        User user = User.createLocalUser(EMAIL, "unused-fixture-hash", "Synthetic", role, "fixture");
        user.setId(USER_ID);
        when(users.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(users.findById(USER_ID)).thenReturn(Optional.of(user));
        return user;
    }

    // 운영 JWTService가 직접 사용하는 세션 유효 기간·폐기 조회의 응답만 제어한다.
    private void setSession(boolean active) {
        when(sessions.existsByIdAndUserIdAndRevokedAtIsNullAndExpiresAtAfter(eq(SID), eq(USER_ID), any(Instant.class)))
                .thenReturn(active);
    }

    // 이 검증만의 JWTService에서 합성 access를 발급한다.
    private String access() {
        return "Bearer " + jwt.generateAccessToken(USER_ID, EMAIL, SID);
    }
}
