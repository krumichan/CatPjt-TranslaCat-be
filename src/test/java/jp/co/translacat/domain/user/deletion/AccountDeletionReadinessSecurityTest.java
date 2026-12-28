package jp.co.translacat.domain.user.deletion;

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
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 운영 보안 체인에서 사전 검사를 보호하고 준비 오류 본문을 숨기는지 확인한다. */
@WebMvcTest(controllers = AccountDeletionController.class, properties = {
        "cors.allowed-origin=http://localhost:3000",
        "jwt.token.secret-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "jwt.token.expired.access=300000", "jwt.token.expired.refresh=604800000"})
@ContextConfiguration(classes = AccountDeletionController.class)
@Import({SecurityConfig.class, JwtFilter.class, JWTService.class, MyUserDetailsService.class,
        ApiLoggingFilter.class, ApiExceptionAdvice.class})
class AccountDeletionReadinessSecurityTest {
    private static final String PATH = "/api/v1/admin/account-deletion/readiness";
    private static final String EMAIL = "release-admin@example.invalid";
    private static final String SID = "11111111-1111-4111-8111-111111111111";
    private static final long USER_ID = 53L;
    @Autowired MockMvc mvc;
    @Autowired JWTService jwt;
    @MockitoBean UserRepository users;
    @MockitoBean AuthSessionRepository sessions;
    @MockitoBean AccountDeletionService service;
    @MockitoBean AccountDeletionReauthentication proofs;

    /** 실제 JWT 필터에 합성 관리자와 세션만 제공한다. */
    @BeforeEach
    void prepareAdmin() {
        account(Role.ADMIN);
        when(sessions.existsByIdAndUserIdAndRevokedAtIsNullAndExpiresAtAfter(eq(SID), eq(USER_ID), any(Instant.class)))
                .thenReturn(true);
    }

    /** 검증된 세션은 읽기 경계만 호출하고 빈 응답을 받는다. */
    @Test
    void adminCanReadReadinessWithoutCaching() throws Exception {
        mvc.perform(get(PATH).header("Authorization", access()))
                .andExpect(status().isNoContent()).andExpect(content().string(""))
                .andExpect(header().string("Cache-Control", "no-store"));
        verify(service).requireAdmissionReady(USER_ID);
    }

    /** 운영자의 준비 실패는 구체 스키마와 방향 키를 숨긴다. */
    @Test
    void failedReadinessReturnsEmpty503() throws Exception {
        doThrow(AccountDeletionRemoteClients.unavailable()).when(service).requireAdmissionReady(USER_ID);
        mvc.perform(get(PATH).header("Authorization", access()))
                .andExpect(status().isServiceUnavailable()).andExpect(content().string(""))
                .andExpect(header().string("Cache-Control", "no-store"));
    }

    /** 사용자나 미로그인 호출로 준비 검사 내부를 실행하지 않는다. */
    @Test
    void rejectsAnonymousAndNonAdminBeforeReadiness() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isUnauthorized());
        String token = access();
        account(Role.USER);
        mvc.perform(get(PATH).header("Authorization", token)).andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    // 실제 권한 조회는 두 키 모두 같은 합성 행을 보도록 고정한다.
    private void account(Role role) {
        var user = User.createLocalUser(EMAIL, "unused-fixture-hash", "Synthetic", role, "fixture");
        user.setId(USER_ID);
        when(users.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(users.findById(USER_ID)).thenReturn(Optional.of(user));
    }

    // 동일 세션을 통해 제품 access token을 발급한다.
    private String access() {
        return "Bearer " + jwt.generateAccessToken(USER_ID, EMAIL, SID);
    }
}
