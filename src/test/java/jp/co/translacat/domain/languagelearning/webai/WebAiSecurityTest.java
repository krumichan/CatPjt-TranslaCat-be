package jp.co.translacat.domain.languagelearning.webai;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.global.config.SecurityConfig;
import jp.co.translacat.global.logging.ApiLoggingFilter;
import jp.co.translacat.global.security.JWTService;
import jp.co.translacat.global.security.JwtFilter;
import jp.co.translacat.global.security.UserPrincipal;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningServiceException;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningWebAiClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = {WebAiLearningController.class, WebAiExternalController.class},
        properties = {"cors.allowed-origin=http://localhost:3000",
                "jwt.token.secret-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
                "jwt.token.expired.access=86400000", "jwt.token.expired.refresh=604800000"})
@Import({SecurityConfig.class, JwtFilter.class, JWTService.class, ApiLoggingFilter.class, WebAiExceptionAdvice.class,
        WebAiSecurityTest.Support.class})
class WebAiSecurityTest {
    private static final String ROOT = "/api/v1/language-learning/web-ai";
    private static final String CAPABILITY = "tcwa_synthetic_plan_capability_123456789";
    @Autowired private MockMvc mvc;
    @Autowired private LanguageLearningWebAiClient client;
    @Autowired private ObjectMapper json;

    @BeforeEach
    void resetClient() {
        reset(client);
    }

    // 계정 인증이 필요한 목록·연결 경로가 익명과 계획 토큰 모두를 거부하는지 확인한다.
    @Test
    void anonymousAndCapabilityCannotManagePlans() throws Exception {
        // 준비 / 실행
        mvc.perform(get(ROOT + "/plans")).andExpect(status().isUnauthorized());
        mvc.perform(get(ROOT + "/plans").header("Authorization", "Bearer " + CAPABILITY))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(ROOT + "/plans/plan-1/connection").contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized());

        // 검증
        verifyNoInteractions(client);
    }

    // 계획 토큰을 받도록 허용된 HTTP 메서드와 URL의 범위가 유지되는지 확인한다.
    @Test
    void externalCapabilityDoesNotAuthenticateArbitraryExternalOrWrongMethodRoutes() throws Exception {
        // 동일 토큰으로 먼저 허용되지 않은 메서드를 사용하고 이어서 미등록 경로를 호출한다.
        mvc.perform(get(ROOT + "/external/prompt").header("Authorization", "Bearer " + CAPABILITY))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(ROOT + "/external/other")
                            .header("Authorization", "Bearer " + CAPABILITY)
                            .contentType("application/json")
                            .content("{}"))
                .andExpect(status().isUnauthorized());

        // 검증
        verifyNoInteractions(client);
    }

    // 허용된 외부 프롬프트 요청이 계획 토큰과 함께 한 번 전달되고 응답을 저장하지 않도록 표시하는지 확인한다.
    @Test
    void externalPromptUsesCapabilityWithoutAccountJwt() throws Exception {
        // 준비
        when(client.externalPrompt(eq(CAPABILITY), any())).thenReturn(json.readTree("{\"id\":\"run-1\"}"));

        // 실행
        mvc.perform(post(ROOT + "/external/prompt")
                            .header("Authorization", "Bearer " + CAPABILITY)
                            .contentType("application/json")
                            .content("{\"executionKey\":\"2026-10-15T18:00\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.body.id").value("run-1"))
                .andExpect(header().string("Cache-Control", "no-store"));

        // HTTP 성공 이후 LL 대역에 동일 계획 토큰이 한 번만 전달됐음을 검사한다.
        verify(client).externalPrompt(eq(CAPABILITY), any());
        verifyNoMoreInteractions(client);
    }

    // 누락·형식 오류인 토큰은 모두 같은 오류를 내고 원격 쓰기나 조회에 도달하지 않아야 한다.
    @Test
    void missingOrMalformedCapabilityIsUnauthorizedWithoutNetworkCall() throws Exception {
        // 결과 접수에는 토큰을 빼고 프롬프트 요청에는 짧은 토큰을 넣어 각각의 거부 응답을 확인한다.
        mvc.perform(post(ROOT + "/external/results").contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.body.errorCode").value("WEB_AI_TOKEN_INVALID"));
        mvc.perform(post(ROOT + "/external/prompt")
                            .header("Authorization", "Bearer too-short")
                            .contentType("application/json")
                            .content("{}"))
                .andExpect(status().isUnauthorized());

        // 검증
        verifyNoInteractions(client);
    }

    // 계획 폐기와 내부 연결 인증 실패를 공개 오류 상태에서 구분하는지 확인한다.
    @Test
    void revokedCapabilityKeeps401WhileInternalAuthFailureBecomes502() throws Exception {
        // LL 대역이 동일 요청에서 계획 폐기 응답을 먼저, 내부 인증 실패 응답을 다음에 내도록 설정한다.
        when(client.externalPrompt(eq(CAPABILITY), any()))
                .thenThrow(new LanguageLearningServiceException(
                        HttpStatus.UNAUTHORIZED, "WEB_AI_TOKEN_REVOKED", "연결이 해제되었습니다."))
                .thenThrow(new LanguageLearningServiceException(
                        HttpStatus.UNAUTHORIZED, "INTERNAL_AUTH_INVALID", "내부 인증 실패"));

        // 실행 / 검증
        mvc.perform(post(ROOT + "/external/prompt")
                            .header("Authorization", "Bearer " + CAPABILITY)
                            .contentType("application/json")
                            .content("{}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.body.errorCode").value("WEB_AI_TOKEN_REVOKED"));
        mvc.perform(post(ROOT + "/external/prompt")
                            .header("Authorization", "Bearer " + CAPABILITY)
                            .contentType("application/json")
                            .content("{}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.body.errorCode").value("LL_INTERNAL_AUTH_FAILED"));
    }

    // 로그인 계정 ID가 요청의 userId보다 우선하고 같은 계정으로 원격 조회되는지 확인한다.
    @Test
    void accountOwnerComesFromPrincipalAndCannotBeReplacedInQuery() throws Exception {
        // 준비
        var principal = mock(UserPrincipal.class);
        when(principal.getId()).thenReturn(123L);
        when(client.plans(123L)).thenReturn(json.readTree("{\"plans\":[]}"));
        var auth = new UsernamePasswordAuthenticationToken(principal, null, List.of());

        // 인증 객체와 다른 사용자 ID를 쿼리에 넣어 원격 조회에 쿼리 값이 쓰이지 않는지 검사한다.
        mvc.perform(get(ROOT + "/plans").param("userId", "999").with(authentication(auth)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.body.plans").isArray());

        // 검증
        verify(client).plans(123L);
        verifyNoMoreInteractions(client);
    }

    // LL에서 이용할 수 없는 계정으로 판정하면 기존 403과 학습자 오류 코드가 보존되는지 확인한다.
    @Test
    void disabledLearnerDenialIsNotAnInternalAuthenticationFailure() throws Exception {
        // 유효한 계획 토큰에 대한 LL 대역의 응답을 학습자 이용 불가 403으로 고정한다.
        when(client.externalPrompt(eq(CAPABILITY), any()))
                .thenThrow(new LanguageLearningServiceException(
                        HttpStatus.FORBIDDEN, "LEARNER_UNAVAILABLE", "이 학습자는 현재 이용할 수 없습니다."));

        // 실행 / 검증
        mvc.perform(post(ROOT + "/external/prompt")
                            .header("Authorization", "Bearer " + CAPABILITY)
                            .contentType("application/json")
                            .content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.body.errorCode").value("LEARNER_UNAVAILABLE"));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Support {
        @Bean
        LanguageLearningWebAiClient languageLearningWebAiClient() {
            return mock(LanguageLearningWebAiClient.class);
        }

        @Bean
        WebAiConnectionPresenter webAiConnectionPresenter() {
            return new WebAiConnectionPresenter("https://api.example.test");
        }
    }
}
