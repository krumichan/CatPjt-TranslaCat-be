package jp.co.translacat.domain.user.deletion;

import jp.co.translacat.domain.user.auth.AuthExceptionAdvice;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.global.security.JWTService;
import jp.co.translacat.global.security.UserPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 컨트롤러의 bounded/strict JSON 및 no-store 계약 검증. 실제 filter 인증 검증과 구분한다. */
class AccountDeletionControllerTest {
    private MockMvc mvc;
    private AccountDeletionService deletion;
    private AccountDeletionReauthentication reauth;
    private final String sid = UUID.randomUUID().toString();

    // 실제 컨트롤러 파싱을 사용하면서 서비스와 JWT만 대체하고 각 사례에 필요한 인증 사용자·세션을 설정한다.
    @BeforeEach
    void prepare() {
        // 준비: 서비스/토큰은 합성 mock이며 운영 설정과 DB를 읽지 않는다.
        deletion = mock(AccountDeletionService.class);
        reauth = mock(AccountDeletionReauthentication.class);
        JWTService jwt = mock(JWTService.class);
        when(jwt.getSessionId("synthetic")).thenReturn(sid);
        mvc = MockMvcBuilders.standaloneSetup(new AccountDeletionController(deletion, reauth, jwt))
                      .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                      .setControllerAdvice(new AuthExceptionAdvice())
                      .build();

        // mock 컨트롤러에 연결한 인증 principal에 요청 본문과 별개인 서버 사용자 ID를 넣는다.
        User user = User.createLocalUser("synthetic@example.com", "hash", "Synthetic", Role.USER, "TCAT-SYNTHETIC");
        user.setId(42L);
        var principal = new UserPrincipal(user);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
    }

    // 현재 principal과 서비스에서 확인한 sid로 재인증을 넘기고 성공 응답이 캐시되지 않는지 검증한다.
    @Test
    void successfulProofResponseIsNoStoreAndBoundToAuthenticatedActorAndSid() throws Exception {
        // 준비
        when(reauth.password(42, sid, "synthetic-password"))
                .thenReturn(new AccountDeletionReauthentication.ProofResponse("synthetic-proof", 300));

        // 실행
        mvc.perform(post("/api/v1/users/me/deletion-reauthentication/password")
                            .header("Authorization", "Bearer synthetic")
                            .contentType("application/json")
                            .content("{\"password\":\"synthetic-password\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));

        // 검증
        verify(reauth).password(42, sid, "synthetic-password");
    }

    // 클라이언트가 추가한 사용자 필드와 JSON 중복 키를 모두 거부하고 재인증 서비스에 전달하지 않는지 검증한다.
    @Test
    void unknownActorFieldAndDuplicateKeysAreRejectedWithoutServiceCall() throws Exception {
        // 준비 및 실행
        for (String body : java.util.List.of(
                     "{\"password\":\"secret\",\"actorId\":7}", "{\"password\":\"first\",\"password\":\"second\"}")) {
            mvc.perform(post("/api/v1/users/me/deletion-reauthentication/password")
                                .header("Authorization", "Bearer synthetic")
                                .contentType("application/json")
                                .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(header().string("Cache-Control", "no-store"));
        }

        // 검증
        verifyNoInteractions(reauth);
    }

    // 인증이 있는 호출도 본문 크기를 넘기면 비밀번호 검사보다 먼저 거부하는지 검증한다.
    @Test
    void oversizedBodyCannotReachReauthenticationService() throws Exception {
        // 준비
        String body = "{\"password\":\""
                + "x".repeat(25000) + "\"}";

        // 실행
        mvc.perform(post("/api/v1/users/me/deletion-reauthentication/password")
                            .header("Authorization", "Bearer synthetic")
                            .contentType("application/json")
                            .content(body))
                .andExpect(status().isBadRequest());

        // 검증
        verifyNoInteractions(reauth);
    }

    // 삭제 이후 로그인 세션 없이 상태 확인 영수증을 사용할 수 있고 응답을 캐시하지 않는지 검증한다.
    @Test
    void receiptStatusDoesNotRequireCurrentLoginAndAlwaysReturnsNoStore() throws Exception {
        // 준비
        SecurityContextHolder.clearContext();
        String id = UUID.randomUUID().toString();
        String receipt = DeletionTokens.issue();
        when(deletion.status(any(), any()))
                .thenReturn(new AccountDeletionService.Status(id, "PENDING", Instant.now(), null, null));

        // 실행
        mvc.perform(post("/api/v1/account-deletion/status")
                            .contentType("application/json")
                            .content("{\"operationId\":\"" + id + "\",\"receiptSecret\":\"" + receipt + "\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));

        // 검증
        verify(deletion).status(eq(new AccountDeletionService.StatusRequest(id, receipt)), any());
    }
}
