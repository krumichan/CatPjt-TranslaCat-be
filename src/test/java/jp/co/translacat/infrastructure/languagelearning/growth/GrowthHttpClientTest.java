package jp.co.translacat.infrastructure.languagelearning.growth;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.languagelearning.common.enums.LearningSource;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningServiceException;
import jp.co.translacat.infrastructure.languagelearning.client.config.LanguageLearningClientProperties;
import jp.co.translacat.infrastructure.languagelearning.client.security.LanguageLearningInternalJwtProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class GrowthHttpClientTest {
    private MockRestServiceServer server;
    private GrowthHttpClient client;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private static final String URL = "http://localhost:8081/internal/v1/language-learning/growth/snapshot";

    // 각 테스트마다 모의 HTTP 교환과 실제 서명·JSON 처리를 연결해 응답 상태를 독립 실행한다.
    @BeforeEach
    void setup() {
        // 준비: HTTP 교환만 고정하고 실제 직렬화와 사용자 JWT 발급을 실행한다.
        var builder = RestClient.builder().baseUrl("http://localhost:8081");
        server = MockRestServiceServer.bindTo(builder).build();
        var properties = new LanguageLearningClientProperties();
        properties.getInternalJwt().setSecretBase64(Base64.getEncoder().encodeToString(new byte[32]));
        client = new GrowthHttpClient(
                builder.build(), new LanguageLearningInternalJwtProvider(properties, Clock.systemUTC()), mapper);
    }

    // 성장 스냅샷 요청의 JWT 사용자와 본문의 키 목록만 기존 계약대로 전송하는지 확인한다.
    @Test
    void currentSnapshotUsesUserTokenAndOnlyRequestedKeys() {
        // 준비: 내부 조회 계약에서 이관 source·sequence·preview를 제거한다.
        server.expect(requestTo(URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("{\"masteryKeys\":[\"topic:travel\"]}", true))
                .andExpect(request -> {
                    String token = Objects.requireNonNull(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION))
                                           .substring(7);

                    // 인증 헤더에서 서명된 토큰을 얻은 뒤 테스트는 사용자와 토큰 용도가 요청과 맞는지만 검사한다.
                    var claims = mapper.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
                    assertEquals("123", claims.path("sub").asText());
                    assertEquals("ll-internal", claims.path("tokenUse").asText());
                })
                .andRespond(withSuccess(snapshot(123), MediaType.APPLICATION_JSON));

        // 실행
        var result = client.snapshot(123, List.of("topic:travel"));

        // 검증
        assertEquals(123, result.userId());
        assertNull(result.profile());
        server.verify();
    }

    // 성공 응답의 사용자 ID가 요청 계정과 다르면 개인 성장 정보를 반환하지 않아야 한다.
    @Test
    void otherUserResponseIsRejected() {
        // 요청과 다른 사용자 ID만 넣어 응답의 소유자 검증을 분리한다.
        server.expect(requestTo(URL)).andRespond(withSuccess(snapshot(456), MediaType.APPLICATION_JSON));

        // 실행
        var failure = assertThrows(LanguageLearningServiceException.class, () -> client.snapshot(123, null));

        // 검증
        assertEquals("LL_GROWTH_CONTRACT_ERROR", failure.getErrorCode());
        server.verify();
    }

    // HTTP 성공 본문에 필수 성장 필드가 없으면 계약 오류를 반환해야 한다.
    @Test
    void malformedCurrentSnapshotIsRejected() {
        // 준비
        server.expect(requestTo(URL)).andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        // 실행
        var failure = assertThrows(LanguageLearningServiceException.class, () -> client.snapshot(123, null));

        // 검증
        assertEquals("LL_GROWTH_CONTRACT_ERROR", failure.getErrorCode());
        server.verify();
    }

    // 성장 서비스의 측정 필요 오류가 기존 코드와 503을 유지하고 로컬 프로필을 사용하지 않는지 확인한다.
    @Test
    void unavailableCurrentReadDoesNotUseLocalProfileFallback() {
        // 준비
        server.expect(requestTo(URL))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE)
                                .body("{\"code\":\"LEVEL_TEST_REQUIRED\"}")
                                .contentType(MediaType.APPLICATION_JSON));

        // 실행
        var failure = assertThrows(LanguageLearningServiceException.class, () -> client.snapshot(123, null));

        // 검증
        assertEquals("LEVEL_TEST_REQUIRED", failure.getErrorCode());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, failure.getStatus());
        server.verify();
    }

    // 활동 조회의 기간과 커서를 GET으로 보내고 응답의 projection revision을 보존하는지 확인한다.
    @Test
    void activityQueryKeepsCurrentCursorAndRevisionWithoutMigrationParameters() {
        // 준비
        var from = LocalDate.parse("2026-09-01");
        var to = LocalDate.parse("2026-09-27");
        server
                .expect(requestTo(
                        "http://localhost:8081/internal/v1/language-learning/growth/activities?source=WRITING&from=2026-09-01&to=2026-09-27&afterId=12"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(
                        "{\"userId\":123,\"activities\":[],\"nextAfterId\":null,\"projectionRevision\":\"7\"}",
                        MediaType.APPLICATION_JSON));

        // 실행
        var page = client.activities(123, LearningSource.WRITING, from, to, 12);

        // 검증
        assertEquals("7", page.projectionRevision());
        assertTrue(page.activities().isEmpty());
        server.verify();
    }

    // 사용자와 활동 배열이 있어도 다음 페이지와 대조할 revision이 없으면 계약 오류가 되는지 확인한다.
    @Test
    void activityPageWithoutRevisionIsRejected() {
        // 사용자와 활동은 정상으로 두고 페이지의 일관성을 확인할 revision만 생략한다.
        server.expect(anything())
                .andRespond(withSuccess("{\"userId\":123,\"activities\":[]}", MediaType.APPLICATION_JSON));

        // 실행
        var failure = assertThrows(LanguageLearningServiceException.class,
                () -> client.activities(123, null, LocalDate.MIN, LocalDate.MAX, 0));

        // 검증
        assertEquals("LL_GROWTH_CONTRACT_ERROR", failure.getErrorCode());
        server.verify();
    }

    // 지정한 사용자에 해당하는 최소 성장 스냅샷 JSON을 반환한다. 프로필과 학습 데이터가 없는 상태다.
    private String snapshot(long userId) {
        return "{\"userId\":" + userId + ",\"profile\":null,\"masteries\":[],\"signals\":{}}";
    }
}
