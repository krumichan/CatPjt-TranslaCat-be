package jp.co.translacat.infrastructure.languagelearning.growth;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.languagelearning.common.enums.LearningSource;
import jp.co.translacat.domain.languagelearning.growth.model.GrowthActivitySnapshot;
import jp.co.translacat.domain.languagelearning.growth.model.GrowthSnapshot;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningServiceException;
import jp.co.translacat.infrastructure.languagelearning.client.security.LanguageLearningInternalJwtProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public class GrowthHttpClient {
    private final RestClient client;
    private final LanguageLearningInternalJwtProvider jwt;
    private final ObjectMapper mapper;

    public GrowthHttpClient(RestClient client, LanguageLearningInternalJwtProvider jwt, ObjectMapper mapper) {
        this.client = client;
        this.jwt = jwt;
        this.mapper = mapper;
    }

    /**
     * 인증된 사용자와 필요한 키워드를 보내 LL의 성장 스냅샷을 받는다.
     * 응답의 사용자 ID가 다르거나 계약이 맞지 않으면 502로 종료한다.
     */
    public GrowthSnapshot snapshot(long userId, List<String> keys) {
        // 인증된 사용자에게 필요한 현재 LL mastery 범위만 요청한다.
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("masteryKeys", keys);

        // 다른 사용자의 응답과 잘못된 본문은 외부 Profile로 반환하지 않는다.
        try {
            var result = decode(client.post()
                                        .uri("/internal/v1/language-learning/growth/snapshot")
                                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt.issueUserToken(userId))
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .body(payload)
                                        .retrieve()
                                        .body(byte[].class),
                    GrowthSnapshot.class);

            // 응답을 DTO로 읽은 뒤 요청 사용자와 일치할 때만 성장 정보를 돌려준다.
            if (result.userId() != userId)
                throw invalid();
            return result;
        } catch (RestClientResponseException failure) {
            throw readFailure(failure);
        } catch (ResourceAccessException failure) {
            throw unavailable();
        }
    }

    /**
     * 사용자·출처·기간·시작 커서로 성장 활동 한 페이지를 조회한다.
     * 응답에는 요청 사용자와 활동 배열, 여러 페이지의 일관성을 확인하는 revision이 있어야 한다.
     */
    public ActivityPage activities(long userId, LearningSource source, LocalDate from, LocalDate to, long after) {
        try {
            var result = decode(client.get()
                                        .uri(builder
                                                -> builder.path("/internal/v1/language-learning/growth/activities")
                                                        .queryParam("source", source == null ? "" : source.name())
                                                        .queryParam("from", from)
                                                        .queryParam("to", to)
                                                        .queryParam("afterId", after)
                                                        .build())
                                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt.issueUserToken(userId))
                                        .retrieve()
                                        .body(byte[].class),
                    ActivityPage.class);

            // 원격 결과와 사용자 ID를 먼저 대조하고 활동 배열과 revision이 있어야 다음 페이지를 요청할 수 있다.
            if (result.userId() != userId
                    || result.activities() == null || result.projectionRevision() == null)
                throw invalid();
            return result;
        } catch (RestClientResponseException failure) {
            throw readFailure(failure);
        } catch (ResourceAccessException failure) {
            throw unavailable();
        }
    }

    private <T> T decode(byte[] bytes, Class<T> type) {
        try {
            if (bytes == null || bytes.length == 0 || bytes.length > 4_194_304)
                throw invalid();
            return Objects.requireNonNull(mapper.readValue(bytes, type));
        } catch (java.io.IOException | NullPointerException failure) {
            throw invalid();
        }
    }

    // LL의 HTTP 오류를 외부용 503으로 바꾼다. 레벨 테스트 필요 코드만 보존하고 원문 오류는 공개하지 않는다.
    private LanguageLearningServiceException readFailure(RestClientResponseException failure) {
        String code = "LL_GROWTH_REQUEST_FAILED";
        try {
            var body = mapper.readTree(failure.getResponseBodyAsByteArray());
            String value = body.path("code").asText();
            if ("LEVEL_TEST_REQUIRED".equals(value))
                code = value;
        } catch (Exception ignored) { /* 원문 오류는 로그/외부 응답에 노출하지 않는다. */
        }

        // 원격 오류 본문에서는 허용한 코드만 사용하고 사용자용 문구는 고정한다.
        return new LanguageLearningServiceException(
                HttpStatus.SERVICE_UNAVAILABLE, code, "언어학습 성장 데이터 조회가 실패했습니다.");
    }

    private static LanguageLearningServiceException invalid() {
        return new LanguageLearningServiceException(
                HttpStatus.BAD_GATEWAY, "LL_GROWTH_CONTRACT_ERROR", "성장 서비스 응답이 계약과 다릅니다.");
    }

    private static LanguageLearningServiceException unavailable() {
        return new LanguageLearningServiceException(
                HttpStatus.SERVICE_UNAVAILABLE, "LL_GROWTH_UNAVAILABLE", "성장 서비스에 연결할 수 없습니다.");
    }

    public record ActivityPage(
            long userId, List<GrowthActivitySnapshot> activities, Long nextAfterId, String projectionRevision) {}
}
