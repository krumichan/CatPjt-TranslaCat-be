package jp.co.translacat.infrastructure.languagelearning.client;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.languagelearning.keyword.dto.request.KeywordCreateRequestDto;
import jp.co.translacat.domain.languagelearning.keyword.dto.request.KeywordUpdateRequestDto;
import jp.co.translacat.domain.languagelearning.keyword.dto.request.SystemKeywordSelectionRequestDto;
import jp.co.translacat.domain.languagelearning.keyword.dto.response.KeywordListResponseDto;
import jp.co.translacat.domain.languagelearning.keyword.dto.response.KeywordResponseDto;
import jp.co.translacat.domain.languagelearning.keyword.model.KeywordCandidateSnapshot;
import jp.co.translacat.infrastructure.languagelearning.client.dto.InternalApiErrorDto;
import jp.co.translacat.infrastructure.languagelearning.client.dto.KeywordCandidatesDto;
import jp.co.translacat.infrastructure.languagelearning.client.security.LanguageLearningInternalJwtProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.io.IOException;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;

/**
 * 키워드의 유일한 원본은 LL이다. 자동 재시도, Core 테이블 fallback 및 dual-write는 없다.
 */
public class LanguageLearningKeywordClient {
    private static final String USER = "/internal/v1/language-learning/keywords";
    private static final String ADMIN = "/internal/v1/admin/language-learning/system-keywords";
    private final RestClient client;
    private final LanguageLearningInternalJwtProvider jwt;
    private final ObjectMapper json;

    /**
     * 사용자·관리자 범위의 LL 인증을 발급하는 클라이언트를 만든다.
     * 공통 JSON 매퍼를 복사해 키워드 응답만 필수 필드를 엄격히 검증한다.
     */
    public LanguageLearningKeywordClient(
            RestClient client,
            LanguageLearningInternalJwtProvider jwt,
            ObjectMapper json
    ) {
        this.client = client;
        this.jwt = jwt;
        this.json = json.copy()
                            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    /**
     * 사용자의 공용·커스텀 키워드 목록을 요청한 로케일로 조회한다. 로케일이 없으면 한국어를 요청한다.
     */
    public KeywordListResponseDto list(Long userId, String locale) {
        return read(()
                            -> client.get()
                                    .uri(USER)
                                    .header(HttpHeaders.AUTHORIZATION, bearer(jwt.issueKeywordUserToken(userId)))
                                    .header("X-TranslaCat-Locale", locale == null ? "ko" : locale)
                                    .retrieve()
                                    .body(byte[].class),
                KeywordListResponseDto.class);
    }

    /**
     * 사용자 범위로 커스텀 키워드를 등록하고 LL이 확정한 표시값을 반환한다.
     */
    public KeywordResponseDto createCustom(Long userId, KeywordCreateRequestDto request) {
        return read(()
                            -> client.post()
                                    .uri(USER + "/custom")
                                    .header(HttpHeaders.AUTHORIZATION, bearer(jwt.issueKeywordUserToken(userId)))
                                    .body(request)
                                    .retrieve()
                                    .body(byte[].class),
                KeywordResponseDto.class);
    }

    /**
     * 현재 사용자의 커스텀 키워드 ID에 PATCH를 적용한다. 존재하지 않는 항목과 잘못된 요청은 LL의 오류로 전달한다.
     */
    public KeywordResponseDto updateCustom(Long userId, Long keywordId, KeywordUpdateRequestDto request) {
        requireId(keywordId);
        return read(()
                            -> client.patch()
                                    .uri(USER + "/custom/" + keywordId)
                                    .header(HttpHeaders.AUTHORIZATION, bearer(jwt.issueKeywordUserToken(userId)))
                                    .body(request)
                                    .retrieve()
                                    .body(byte[].class),
                KeywordResponseDto.class);
    }

    /**
     * 지정한 커스텀 키워드의 삭제를 LL에 요청한다. 응답이 true여야 완료로 간주한다.
     */
    public void deleteCustom(Long userId, Long keywordId) {
        requireId(keywordId);
        Boolean deleted =
                read(()
                                -> client.delete()
                                        .uri(USER + "/custom/" + keywordId)
                                        .header(HttpHeaders.AUTHORIZATION, bearer(jwt.issueKeywordUserToken(userId)))
                                        .retrieve()
                                        .body(byte[].class),
                        Boolean.class);

        // HTTP 응답 이후 실제 삭제 확인값을 검사한다. false나 비어 있는 본문으로는 삭제를 확정하지 않는다.
        if (!Boolean.TRUE.equals(deleted))
            throw invalidResponse();
    }

    /**
     * 사용자 범위에서 시스템 키워드 선택 여부를 보내고 변경이 반영될 상태를 반환한다.
     */
    public KeywordResponseDto selectSystem(Long userId, Long keywordId, boolean selected) {
        requireId(keywordId);
        return read(()
                            -> client.put()
                                    .uri(USER + "/system/" + keywordId + "/selection")
                                    .header(HttpHeaders.AUTHORIZATION, bearer(jwt.issueKeywordUserToken(userId)))
                                    .body(new SystemKeywordSelectionRequestDto(selected))
                                    .retrieve()
                                    .body(byte[].class),
                KeywordResponseDto.class);
    }

    /**
     * 관리자 인증으로 공용 카탈로그를 조회하고 LL 순서를 유지하는 읽기 전용 목록을 반환한다.
     */
    public List<KeywordResponseDto> listSystem(Long adminId) {
        KeywordResponseDto[] rows =
                read(()
                                -> client.get()
                                        .uri(ADMIN)
                                        .header(HttpHeaders.AUTHORIZATION, bearer(jwt.issueKeywordAdminToken(adminId)))
                                        .retrieve()
                                        .body(byte[].class),
                        KeywordResponseDto[].class);
        return List.copyOf(Arrays.asList(rows));
    }

    /**
     * 관리자 범위에서 공용 키워드를 만들고 LL이 저장한 응답을 반환한다.
     */
    public KeywordResponseDto createSystem(Long adminId, KeywordCreateRequestDto request) {
        return read(()
                            -> client.post()
                                    .uri(ADMIN)
                                    .header(HttpHeaders.AUTHORIZATION, bearer(jwt.issueKeywordAdminToken(adminId)))
                                    .body(request)
                                    .retrieve()
                                    .body(byte[].class),
                KeywordResponseDto.class);
    }

    /**
     * 관리자 범위에서 공용 키워드를 수정한다. ID가 양수가 아니면 전송하기 전에 거절한다.
     */
    public KeywordResponseDto updateSystem(Long adminId, Long keywordId, KeywordUpdateRequestDto request) {
        requireId(keywordId);
        return read(()
                            -> client.patch()
                                    .uri(ADMIN + "/" + keywordId)
                                    .header(HttpHeaders.AUTHORIZATION, bearer(jwt.issueKeywordAdminToken(adminId)))
                                    .body(request)
                                    .retrieve()
                                    .body(byte[].class),
                KeywordResponseDto.class);
    }

    /**
     * 사용자와 학습 날짜에 해당하는 활성 학습 후보를 조회한다. 날짜가 없으면 LL에 요청하지 않는다.
     */
    public List<KeywordCandidateSnapshot> candidates(Long userId, LocalDate date) {
        if (date == null)
            throw new IllegalArgumentException("학습 날짜가 필요합니다.");
        return read(()
                            -> client.get()
                                    .uri(uri -> uri
                                            .path(USER + "/candidates")
                                            .queryParam("learningDate", date)
                                            .build())
                                    .header(HttpHeaders.AUTHORIZATION, bearer(jwt.issueKeywordUserToken(userId)))
                                    .retrieve()
                                    .body(byte[].class),
                KeywordCandidatesDto.class)
                .candidates();
    }

    // LL 요청을 한 번 실행하고 정해진 응답 타입을 검증해 반환한다. HTTP 상태, 연결 실패, 응답 계약 위반을 구분한다.
    private <T> T read(Call call, Class<T> type) {
        try {
            // 본문이 읽을 수 있는 크기인지 확인한 뒤 JSON으로 역직렬화한다. 검증을 통과한 값만 반환한다.
            byte[] bytes = call.execute();
            if (bytes == null || bytes.length == 0 || bytes.length > 1_048_576)
                throw invalidResponse();
            T value = json.readValue(bytes, type);
            validate(value);
            return value;
        } catch (RestClientResponseException failure) {
            // HTTP 실패에는 LL의 오류 코드와 메시지를 사용한다. 오류 본문을 읽을 수 없으면 공통 오류를 만든다.
            InternalApiErrorDto error = readError(failure.getResponseBodyAsByteArray());
            HttpStatus status = HttpStatus.resolve(failure.getStatusCode().value());
            throw new LanguageLearningServiceException(
                    status == null ? HttpStatus.BAD_GATEWAY : status,
                    error == null || error.code() == null ? "LL_SERVICE_ERROR" : error.code(),
                    error == null || error.message() == null ? "키워드 서비스 요청에 실패했습니다." : error.message(),
                    failure
            );
        } catch (ResourceAccessException failure) {
            throw new LanguageLearningServiceException(
                    HttpStatus.BAD_GATEWAY, "LL_SERVICE_UNAVAILABLE", "키워드 서비스에 연결할 수 없습니다.", failure);
        } catch (IOException | RestClientException | IllegalArgumentException failure) {
            throw new LanguageLearningServiceException(HttpStatus.BAD_GATEWAY, "LL_SERVICE_RESPONSE_ERROR",
                    "키워드 서비스 응답을 처리할 수 없습니다.", failure);
        }
    }

    // 키워드 응답이 비어 있거나 도메인에 필요한 필드가 없으면 계약 오류를 전달한다. 목록은 내부의 모든 항목을 대조한다.
    private static void validate(Object value) {
        if (value == null)
            throw invalidResponse();
        if (value instanceof KeywordResponseDto row) {
            if (row.id() == null || row.id() <= 0
                    || row.text() == null
                    || row.type() == null
                    || row.source() == null
                    || row.sortOrder() < 0)
                throw invalidResponse();
        } else if (value instanceof KeywordListResponseDto rows) {
            if (rows.systemKeywords() == null || rows.customKeywords() == null)
                throw invalidResponse();
            rows.systemKeywords().forEach(LanguageLearningKeywordClient::validate);
            rows.customKeywords().forEach(LanguageLearningKeywordClient::validate);
        } else if (value instanceof KeywordResponseDto[] rows) {
            Arrays.stream(rows).forEach(LanguageLearningKeywordClient::validate);
        } else if (value instanceof KeywordCandidatesDto rows) {
            if (rows.candidates() == null)
                throw invalidResponse();
            rows.candidates().forEach(LanguageLearningKeywordClient::validate);
        } else if (value instanceof KeywordCandidateSnapshot row) {
            if (row.key() == null
                    || row.text() == null
                    || row.type() == null
                    || row.source() == null
                    || row.availableFrom() == null)
                throw invalidResponse();
        }
    }

    // 정해진 한도 안의 오류 본문만 해석한다. 없거나 읽을 수 없으면 호출자가 일반 오류를 선택하도록 null을 반환한다.
    private InternalApiErrorDto readError(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > 65_536)
            return null;
        try {
            return json.readValue(bytes, InternalApiErrorDto.class);
        } catch (IOException | IllegalArgumentException ignored) {
            return null;
        }
    }

    private static LanguageLearningServiceException invalidResponse() {
        return new LanguageLearningServiceException(
                HttpStatus.BAD_GATEWAY, "LL_KEYWORDS_CONTRACT_ERROR", "키워드 응답 계약이 유효하지 않습니다.");
    }

    // URI에 넣을 키워드 ID가 양수인지 확인한다. 조건에 맞지 않으면 전송하기 전에 예외를 발생시킨다.
    private static void requireId(Long id) {
        if (id == null || id <= 0)
            throw new IllegalArgumentException("키워드 ID는 양수여야 합니다.");
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    @FunctionalInterface
    private interface Call {
        byte[] execute();
    }
}
