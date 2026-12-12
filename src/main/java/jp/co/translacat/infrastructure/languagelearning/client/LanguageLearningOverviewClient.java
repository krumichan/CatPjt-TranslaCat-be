package jp.co.translacat.infrastructure.languagelearning.client;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.languagelearning.dashboard.port.OverviewGateway;
import jp.co.translacat.infrastructure.languagelearning.client.dto.InternalApiErrorDto;
import jp.co.translacat.infrastructure.languagelearning.client.security.LanguageLearningInternalJwtProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.util.List;
import java.util.Map;

public class LanguageLearningOverviewClient implements OverviewGateway {
    private static final String ROOT = "/internal/v1/language-learning/overview";
    private final RestClient http;
    private final LanguageLearningInternalJwtProvider jwt;
    private final ObjectMapper json;

    public LanguageLearningOverviewClient(RestClient http, LanguageLearningInternalJwtProvider jwt, ObjectMapper json) {
        this.http = http;
        this.jwt = jwt;
        this.json = json.copy()
                            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    @Override
    public <T> T get(Long userId, String path, Map<String, ?> query, Class<T> type) {
        return read(userId, path, query, json.getTypeFactory().constructType(type));
    }

    @Override
    public <T> List<T> list(Long userId, String path, Map<String, ?> query, Class<T> type) {
        return read(userId, path, query, json.getTypeFactory().constructCollectionType(List.class, type));
    }

    // 사용자와 내부 조회 경로로 LL 응답을 읽는다. 유효한 원격 오류는 보존하고 연결·응답 계약 오류는 502로 구분한다.
    private <T> T read(Long userId, String path, Map<String, ?> query, JavaType type) {
        if (userId == null || userId <= 0)
            throw new IllegalArgumentException("사용자 식별자가 필요합니다.");

        // 고정 내부 접두어를 붙이기 전에 경로의 형식과 제어 문자를 검사한다. 쿼리는 별도 인자로 받아 조립한다.
        if (path == null || !path.startsWith("/")
                || path.contains("..") || path.contains("?")
                || path.contains("\r") || path.contains("\n"))
            throw new IllegalArgumentException("공통 조회 경로가 올바르지 않습니다.");

        // 기존 내부 사용자 인증과 오류 코드를 그대로 전달하고 성공 응답의 누락 DTO를 거부한다.
        try {
            return http.get()
                    .uri(uri -> {
                        uri.path(ROOT + path);
                        // 누락된 필터는 쿼리에 쓰지 않아 LL의 기본값 결정을 보존한다.
                        query.forEach((key, value) -> {
                            if (value != null)
                                uri.queryParam(key, value);
                        });
                        return uri.build();
                    })
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt.issueUserToken(userId))
                    .exchange((request, response) -> {
                        // 상태로 본문 한도를 선택한다. 한도보다 1바이트 더 읽어 한도에 딱 맞는 응답과 초과 응답을 구별한다.
                        int status = response.getStatusCode().value();
                        int limit = status >= 400 ? 65_536 : 4 * 1024 * 1024;
                        byte[] bytes = response.getBody().readNBytes(limit + 1);
                        if (bytes.length == 0 || bytes.length > limit)
                            throw contractFailure();

                        // 오류 응답을 성공 DTO보다 먼저 분리해 LL 오류 코드와 HTTP 상태를 잃지 않도록 한다.
                        if (status >= 400) {
                            InternalApiErrorDto error;
                            try {
                                error = json.readValue(bytes, InternalApiErrorDto.class);
                            } catch (IOException failure) {
                                throw contractFailure();
                            }
                            if (error == null || error.code() == null || error.message() == null)
                                throw contractFailure();
                            throw new LanguageLearningServiceException(
                                    HttpStatus.valueOf(status), error.code(), error.message());
                        }
                        if (status < 200 || status >= 300)
                            throw contractFailure();
                        // 성공 응답만 버전 호환 처리를 거쳐 읽는다. 언어 필드 외의 잘못된 구조는 계약 오류로 바꾼다.
                        try {
                            T value = HistoryLanguageMetadata.readValue(json, bytes, type);
                            if (value == null)
                                throw contractFailure();
                            return value;
                        } catch (IOException | IllegalArgumentException failure) {
                            throw contractFailure();
                        }
                    });
        } catch (RestClientException failure) {
            throw new LanguageLearningServiceException(HttpStatus.BAD_GATEWAY, "LL_OVERVIEW_UNAVAILABLE",
                    "학습 조회 서비스에 연결하지 못했습니다.", failure);
        }
    }

    private static LanguageLearningServiceException contractFailure() {
        return new LanguageLearningServiceException(
                HttpStatus.BAD_GATEWAY, "LL_OVERVIEW_CONTRACT_ERROR", "학습 조회 응답 계약이 올바르지 않습니다.");
    }
}
