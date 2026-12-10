package jp.co.translacat.global.config;

import jp.co.translacat.domain.novel.platform.controller.PlatformController;
import jp.co.translacat.domain.novel.platform.dto.PlatformResponseDto;
import jp.co.translacat.domain.novel.platform.service.PlatformService;
import jp.co.translacat.global.logging.ApiLoggingFilter;
import jp.co.translacat.global.security.JWTService;
import jp.co.translacat.global.security.JwtFilter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = PlatformController.class,
        properties = {"cors.allowed-origin=http://localhost:3000",
                "jwt.token.secret-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
                "jwt.token.expired.access=86400000", "jwt.token.expired.refresh=604800000"})
@Import({SecurityConfig.class, JwtFilter.class, JWTService.class, ApiLoggingFilter.class,
        SecurityConfigNovelAccessTest.SecurityRegressionController.class,
        SecurityConfigNovelAccessTest.TestSupportConfig.class})
@ContextConfiguration(classes = PlatformController.class)
class SecurityConfigNovelAccessTest {
    @Autowired private MockMvc mockMvc;

    @Autowired private JWTService jwt;

    // 계정 API가 갱신 토큰과 HTTP Basic 요청을 각각 401로 거부하며 Basic 인증 challenge를 내지 않는지 검증한다.
    @Test
    void refreshAndBasicCannotAuthenticateAccountApis() throws Exception {
        // 준비: 갱신 토큰과 Basic 인증은 비밀번호 확인 API 제한을 우회해서는 안 된다.
        String refresh = jwt.generateRefreshToken(1L, "fixture@example.com");

        // 실제 보안 체인에 지원하지 않는 두 인증 입력을 따로 보내 거부 응답을 비교한다.
        mockMvc.perform(get("/api/v1/auth/account").header("Authorization", "Bearer " + refresh))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(
                       get("/api/v1/auth/account")
                               .with(SecurityMockMvcRequestPostProcessors.httpBasic("fixture@example.com", "password")))
                .andExpect(status().isUnauthorized())
                .andExpect(result -> assertThat(result.getResponse().getHeader("WWW-Authenticate")).isNull());
    }

    @ParameterizedTest
    @ValueSource(strings = {"google/start", "google/complete", "email/challenges", "password"})
    void accountChangesRequireAuthentication(String path) throws Exception {
        // 준비
        String endpoint = "/api/v1/auth/account/" + path;

        // 실행 / 검증: 이메일 인증 공개 경로가 계정 변경 경로까지 열지 않는다.
        mockMvc.perform(post(endpoint).contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void adminCanAccessNovelApi() throws Exception {
        mockMvc.perform(
                       get("/api/v1/platforms").with(SecurityMockMvcRequestPostProcessors.user("admin").roles("ADMIN")))
                .andExpect(status().isOk());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/platforms", "/api/v1/syosetu/genres", "/api/v1/syosetu/ranking/periods",
                         "/api/v1/syosetu/novels/n1234", "/api/v1/syosetu/n1234/episodes/1",
                         "/api/v1/syosyetu/n1234ab/episodes/1/reader",
                         "/api/v1/syosyetu/n1234ab/episodes/1/translations/job-1", "/api/v1/syosetu/search/novels",
                         "/api/v1/recent/top10"})
    void userSeesNotFoundForEveryNovelGetApi(String path) throws Exception {
        mockMvc.perform(get(path).with(SecurityMockMvcRequestPostProcessors.user("user").roles("USER")))
                .andExpect(status().isNotFound());
    }

    @Test
    void userSeesNotFoundForNovelDictionaryApi() throws Exception {
        mockMvc.perform(post("/api/v1/dictionary/register")
                                .with(SecurityMockMvcRequestPostProcessors.user("user").roles("USER")))
                .andExpect(status().isNotFound());
    }

    // 번역·음성·용어집 명령은 관리자 전용이며 익명·일반 계정의 POST 요청은 모두 404인지를 검증한다.
    @ParameterizedTest
    @ValueSource(strings = {"translations", "audio", "glossary"})
    void paidReaderCommandsKeepAdminOnlyPolicy(String operation) throws Exception {
        // 실행 및 검증: 인증되지 않은 요청과 일반 사용자 모두 소설 API를 발견하지 못한다.
        String path = "/api/v1/syosyetu/n1234ab/episodes/1/" + operation;
        mockMvc.perform(post(path)).andExpect(status().isNotFound());
        mockMvc.perform(post(path).with(SecurityMockMvcRequestPostProcessors.user("user").roles("USER")))
                .andExpect(status().isNotFound());
    }

    @Test
    void anonymousUserSeesNotFoundForNovelApi() throws Exception {
        mockMvc.perform(get("/api/v1/platforms")).andExpect(status().isNotFound());
    }

    @Test
    void nonNovelProtectedApisKeepUnauthorizedAndForbiddenResponses() throws Exception {
        mockMvc.perform(get("/api/v1/security-regression/protected")).andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/v1/admin/security-regression")
                                .with(SecurityMockMvcRequestPostProcessors.user("user").roles("USER")))
                .andExpect(status().isForbidden());
    }

    @Test
    void languageLearningAdminDenialDoesNotRedispatchAsAnonymousError() throws Exception {
        // 준비: 일반 사용자 인증은 유효하지만 언어학습 관리자 권한은 없다.
        var request = get("/api/v1/admin/language-learning/settings")
                              .with(SecurityMockMvcRequestPostProcessors.user("user").roles("USER"));

        // 실행 및 검증: sendError를 통한 익명 /error 재진입 없이 원래 403을 확정한다.
        mockMvc.perform(request)
                .andExpect(status().isForbidden())
                .andExpect(result -> assertThat(result.getResponse().getErrorMessage()).isNull());
    }

    @RestController
    public static class SecurityRegressionController {
        @GetMapping("/api/v1/{platformCode}/genres")
        String genres() {
            return "ok";
        }

        @GetMapping("/api/v1/{platformCode}/ranking/periods")
        String rankingPeriods() {
            return "ok";
        }

        @GetMapping("/api/v1/{platformCode}/novels/{novelId}")
        String novel() {
            return "ok";
        }

        @GetMapping("/api/v1/{platformCode}/{novelId}/episodes/{episodeId}")
        String episode() {
            return "ok";
        }

        @GetMapping("/api/v1/{platformCode}/search/novels")
        String searchNovels() {
            return "ok";
        }

        @PostMapping("/api/v1/dictionary/register")
        String registerDictionary() {
            return "ok";
        }

        @GetMapping("/api/v1/recent/top10")
        String recentViews() {
            return "ok";
        }

        @GetMapping("/api/v1/security-regression/protected")
        String protectedApi() {
            return "ok";
        }

        @GetMapping("/api/v1/admin/security-regression")
        String adminApi() {
            return "ok";
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestSupportConfig {
        @Bean
        PlatformService platformService() {
            return new PlatformService(null, null) {
                @Override
                public List<PlatformResponseDto> platforms() {
                    return List.of();
                }
            };
        }
    }
}
