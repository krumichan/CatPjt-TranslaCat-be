package jp.co.translacat.infrastructure.languagelearning.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jp.co.translacat.domain.languagelearning.common.enums.DailyWritingType;
import jp.co.translacat.domain.languagelearning.daily.dto.request.AnswerSubmitRequestDto;
import jp.co.translacat.domain.languagelearning.daily.dto.response.AnswerResultResponseDto;
import jp.co.translacat.domain.languagelearning.daily.dto.response.DailyWritingSetResponseDto;
import jp.co.translacat.domain.languagelearning.daily.model.WritingReportSnapshot;
import jp.co.translacat.infrastructure.languagelearning.client.dto.InternalApiErrorDto;
import jp.co.translacat.infrastructure.languagelearning.client.security.LanguageLearningInternalJwtProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.time.LocalDate;
import java.util.Map;

/**
 * Writing의 저장·평가·재생성을 LL에 한 번만 전달한다. Core DB fallback은 하지 않는다.
 */
public class LanguageLearningWritingClient {
    private static final String ROOT = "/internal/v1/language-learning/writing/daily";
    private static final String CURATED_ROOT = "/internal/v1/language-learning/writing/curated";
    private static final int MAX_BODY = 4 * 1024 * 1024;
    private final RestClient http;
    private final LanguageLearningInternalJwtProvider jwt;
    private final ObjectMapper json;

    public LanguageLearningWritingClient(RestClient http, LanguageLearningInternalJwtProvider jwt, ObjectMapper json) {
        this.http = http;
        this.jwt = jwt;
        this.json = json.copy()
                            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    public DailyWritingSetResponseDto create(Long userId, DailyWritingType writingType) {
        if (writingType == null)
            throw new IllegalArgumentException("Writing 유형이 필요합니다.");
        return post(userId, "/sets", Map.of("writingType", writingType.name()), DailyWritingSetResponseDto.class);
    }

    /**
     * 인증된 사용자의 일일 작문 리포트를 조회한다. 기간은 시작일과 종료일을 함께 주거나 둘 다 생략한다.
     * 한쪽 날짜만 있으면 원격 요청 전에 잘못된 입력으로 처리한다.
     */
    public WritingReportSnapshot report(Long userId, LocalDate from, LocalDate to) {
        if ((from == null) != (to == null))
            throw new IllegalArgumentException("조회 시작일과 종료일을 함께 지정해 주세요.");
        String query = from == null ? "" : "?from=" + from + "&to=" + to;

        // 기간 입력을 확정한 뒤 GET만 실행해 세트 생성이나 평가에 영향을 주지 않는다.
        return get(userId, "/report" + query, WritingReportSnapshot.class);
    }

    public DailyWritingSetResponseDto get(Long userId, Long setId) {
        return get(userId, "/sets/" + learningId(setId), DailyWritingSetResponseDto.class);
    }

    public DailyWritingSetResponseDto history(Long userId, LocalDate date, DailyWritingType type) {
        if (date == null || type == null)
            throw new IllegalArgumentException("조회 날짜와 유형이 필요합니다.");
        return get(userId, "/history/" + date + "?writingType=" + type.name(), DailyWritingSetResponseDto.class);
    }

    public DailyWritingSetResponseDto retry(Long userId, Long setId) {
        return post(
                userId, "/sets/" + learningId(setId) + "/retry-generation", Map.of(), DailyWritingSetResponseDto.class);
    }

    public DailyWritingSetResponseDto regenerate(Long userId, Long setId) {
        return post(userId, "/sets/" + learningId(setId) + "/regenerate", Map.of(), DailyWritingSetResponseDto.class);
    }

    public AnswerResultResponseDto submit(Long userId, Long itemId, AnswerSubmitRequestDto request) {
        return post(userId, "/items/" + learningId(itemId) + "/answers", request, AnswerResultResponseDto.class);
    }

    public void resume(Long userId, Long itemId) {
        post(userId, "/items/" + learningId(itemId) + "/evaluation/resume", Map.of(), Void.class);
    }

    /** 신규 비점수 경로는 구형 DTO·점수형 API와 분리하여 정책 필드를 검증한다. */
    public JsonNode curatedStart(Long userId, DailyWritingType type, boolean rePractice) {
        if (type == null)
            throw new IllegalArgumentException("Writing 유형이 필요합니다.");
        return curatedSet(postAt(CURATED_ROOT, userId, "/sets",
                Map.of("writingType", type.name(), "rePractice", rePractice), JsonNode.class));
    }

    public JsonNode curatedGet(Long userId, Long setId) {
        return curatedSet(getAt(CURATED_ROOT, userId, "/sets/" + learningId(setId), JsonNode.class));
    }

    public JsonNode curatedHistory(Long userId, LocalDate date, DailyWritingType type) {
        if (date == null || type == null)
            throw new IllegalArgumentException("조회 날짜와 유형이 필요합니다.");
        return curatedSet(
                getAt(CURATED_ROOT, userId, "/history/" + date + "?writingType=" + type.name(), JsonNode.class));
    }

    public JsonNode curatedSubmit(Long userId, Long itemId, String answer, String revision) {
        if (answer == null || revision == null)
            throw new IllegalArgumentException("답안과 revision이 필요합니다.");
        return curatedSet(postAt(CURATED_ROOT, userId, "/items/" + learningId(itemId) + "/answers",
                Map.of("answer", answer, "contentRevision", revision), JsonNode.class));
    }

    public JsonNode curatedReplace(Long userId, Long setId, boolean rePractice) {
        return curatedSet(postAt(CURATED_ROOT, userId, "/sets/" + learningId(setId) + "/replace",
                Map.of("rePractice", rePractice), JsonNode.class));
    }

    private JsonNode curatedSet(JsonNode value) {
        if (value == null || !"curated-writing-v1".equals(value.path("policyVersion").asText())
                || !"REFERENCE_ONLY".equals(value.path("resultPolicy").asText())
                || value.path("sentenceCount").asInt(-1) != 5 || value.path("generatedItemCount").asInt(-1) != 5
                || !value.path("items").isArray() || value.path("items").size() != 5)
            throw contractFailure();
        return value;
    }

    /** QA opt-in 가변 목표는 기존 fixed5 DTO와 독립 계약으로 중계한다. */
    public JsonNode writingPlanConfig(Long userId) {
        return WritingPlanContract.config(getAt(CURATED_ROOT, userId, "/plans/config", JsonNode.class));
    }

    public JsonNode writingPlanPreview(Long userId, JsonNode request) {
        return WritingPlanContract.preview(postAt(CURATED_ROOT, userId, "/plans/preview", request, JsonNode.class));
    }

    public JsonNode writingPlanStart(Long userId, JsonNode request) {
        // 원래 JSON 정수/boolean 타입을 유지하여 LL의 엄격 입력 검사를 우회하지 않는다.
        return WritingPlanContract.plan(postAt(CURATED_ROOT, userId, "/plans", request, JsonNode.class));
    }

    public JsonNode writingPlanGet(Long userId, Long setId) {
        return WritingPlanContract.plan(getAt(CURATED_ROOT, userId, "/plans/" + learningId(setId), JsonNode.class));
    }

    public JsonNode writingPlanHistory(Long userId, LocalDate date, DailyWritingType type) {
        if (date == null || type == null)
            throw new IllegalArgumentException("조회 날짜와 유형이 필요합니다.");
        return WritingPlanContract.plan(
                getAt(CURATED_ROOT, userId, "/plans/history/" + date + "?writingType=" + type.name(), JsonNode.class));
    }

    public JsonNode writingPlanExpand(Long userId, Long setId, JsonNode request) {
        return WritingPlanContract.plan(
                postAt(CURATED_ROOT, userId, "/plans/" + learningId(setId) + "/target", request, JsonNode.class));
    }

    public JsonNode writingPlanRestore(Long userId, Long setId, JsonNode request) {
        return WritingPlanContract.plan(
                postAt(CURATED_ROOT, userId, "/plans/" + learningId(setId) + "/restore", request, JsonNode.class));
    }

    /** 삭제는 인증된 소유자의 계획과 비점수 활동에만 적용한다. 응답의 대상 ID도 대조한다. */
    public JsonNode writingPlanDelete(Long userId, Long setId, JsonNode request) {
        String publicId = String.valueOf(learningId(setId));
        JsonNode result = postAt(CURATED_ROOT, userId, "/plans/" + publicId + "/delete", request, JsonNode.class);

        // 원격 처리 결과가 성공이고 같은 세트 ID인지 확인한 경우에만 삭제 성공을 반환한다.
        if (result == null
                || !result.path("deleted").isBoolean() || !result.path("deleted").booleanValue()
                || !publicId.equals(result.path("dailySetId").asText()))
            throw contractFailure();
        return result;
    }

    public JsonNode writingPlanAnswer(Long userId, Long itemId, JsonNode request) {
        return WritingPlanContract.plan(postAt(
                CURATED_ROOT, userId, "/plans/items/" + learningId(itemId) + "/answers", request, JsonNode.class));
    }

    /** 저장된 수정 후보 적용만 전달한다. 원본·revision 검사는 LL 소유자 트랜잭션에서 수행한다. */
    public JsonNode writingPlanReplacement(Long userId, Long itemId, JsonNode request) {
        return WritingPlanContract.plan(postAt(
                CURATED_ROOT, userId, "/plans/items/" + learningId(itemId) + "/replacement", request, JsonNode.class));
    }

    /** 명시적 준비 명령은 한 번만 전달하고, 응답을 요청 식별자와 대조한다. */
    public JsonNode writingPreparationStart(Long userId, JsonNode request) {
        JsonNode result = WritingPreparationContract.response(
                postAt(CURATED_ROOT, userId, "/preparations", request, JsonNode.class));
        return WritingPreparationContract.matchesRequest(result, request);
    }

    /**
     * 사용자가 제출한 작문 준비 요청의 상태를 요청 키로 읽는다.
     * 올바른 요청 키와 일치하는 응답만 반환한다. 모델을 다시 실행하지 않는다.
     */
    public JsonNode writingPreparationGet(Long userId, String requestKey) {
        if (requestKey == null || !requestKey.matches("[a-zA-Z0-9._-]{1,80}"))
            throw new IllegalArgumentException("올바른 Writing 준비 식별자가 필요합니다.");
        JsonNode result = WritingPreparationContract.response(
                getAt(CURATED_ROOT, userId, "/preparations/" + requestKey, JsonNode.class));

        // 응답 구조를 검증한 다음 요청 키를 대조해 다른 작업의 상태를 반환하지 않도록 한다.
        if (!requestKey.equals(result.path("requestKey").textValue()))
            throw contractFailure();
        return result;
    }

    /** 실패한 답안의 명시적 피드백 재시도만 중계한다. */
    public JsonNode writingPlanFeedbackRetry(Long userId, Long answerId) {
        return WritingPlanContract.plan(postAt(CURATED_ROOT, userId,
                "/plans/answers/" + learningId(answerId) + "/feedback/retry", Map.of(), JsonNode.class));
    }

    private <T> T get(Long userId, String path, Class<T> type) {
        return getAt(ROOT, userId, path, type);
    }

    private <T> T post(Long userId, String path, Object value, Class<T> type) {
        return postAt(ROOT, userId, path, value, type);
    }

    private <T> T getAt(String root, Long userId, String path, Class<T> type) {
        return read(http.get().uri(root + path).header(HttpHeaders.AUTHORIZATION, token(userId)), type);
    }

    // 일일 또는 큐레이션 쓰기 경로에 사용자 인증을 붙여 JSON을 전송한다. 본문 직렬화에 실패하면 요청을 시작하지 않는다.
    private <T> T postAt(String root, Long userId, String path, Object value, Class<T> type) {
        // BE는 선택한 모드와 답변만 직렬화하고 학습 문맥은 LL이 준비한다.
        byte[] body;
        try {
            body = json.writeValueAsBytes(value);
        } catch (JsonProcessingException failure) {
            throw contractFailure();
        }

        // 전송 바이트가 준비된 후에만 해당 사용자로 POST를 전송하고 공통 응답 검사를 적용한다.
        return read(http.post()
                            .uri(root + path)
                            .header(HttpHeaders.AUTHORIZATION, token(userId))
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(body),
                type);
    }

    // 작성 요청을 한 번 실행한다. Void는 성공 상태만 필요하고, 다른 타입은 크기와 구조를 확인한 본문을 반환한다.
    private <T> T read(RestClient.RequestHeadersSpec<?> request, Class<T> type) {
        try {
            return request.exchange((sent, response) -> {
                // 성공 본문을 읽기 전에 HTTP 오류를 처리한다. Void 응답은 여기서 성공 상태만 확인한다.
                checkError(response.getStatusCode().value(), response.getBody());
                if (type == Void.class)
                    return null;
                // 값이 필요한 응답만 한도까지 읽고, JSON 변환 전에 빈 본문과 초과 본문을 거부한다.
                byte[] bytes = response.getBody().readNBytes(MAX_BODY + 1);
                if (bytes.length == 0 || bytes.length > MAX_BODY)
                    throw contractFailure();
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
            throw new LanguageLearningServiceException(HttpStatus.BAD_GATEWAY, "LL_WRITING_UNAVAILABLE",
                    "Writing 서비스에 연결하지 못했거나 제한 시간이 지났습니다. 같은 세트를 다시 조회해 주세요.",
                    failure);
        }
    }

    // 실패 상태의 오류 본문만 읽어 서비스 예외를 던진다. 성공이면 호출자가 같은 스트림을 읽을 수 있도록 보존한다.
    private void checkError(int status, java.io.InputStream body) throws IOException {
        if (status >= 200 && status < 300)
            return;
        // 오류 본문은 최대 크기를 넘지 않을 때만 파싱해 원격 오류 코드와 문구를 유지한다.
        byte[] bytes = body.readNBytes(65537);
        InternalApiErrorDto error = null;
        if (bytes.length <= 65536)
            try {
                error = json.readValue(bytes, InternalApiErrorDto.class);
            } catch (IOException ignored) {
                // 잘못된 오류 본문은 고정 계약 오류로만 처리한다.
            }

        // 지원하는 4xx·5xx 상태만 유지하고 나머지 실패 상태를 게이트웨이 오류로 매핑한다.
        HttpStatus resolved = HttpStatus.resolve(status);
        if (resolved == null || status < 400)
            resolved = HttpStatus.BAD_GATEWAY;
        throw new LanguageLearningServiceException(resolved,
                error == null || error.code() == null ? "LL_WRITING_REQUEST_FAILED" : error.code(),
                error == null || error.message() == null ? "Writing 서비스 요청이 실패했습니다." : error.message());
    }

    private String token(Long userId) {
        return "Bearer " + jwt.issueUserToken(positive(userId));
    }

    private static Long positive(Long value) {
        if (value == null || value <= 0)
            throw new IllegalArgumentException("양수 식별자가 필요합니다.");
        return value;
    }

    private static Long learningId(Long value) {
        // 양수 옛 ID도 LL에 전달해 명시적인 재개 불가 오류를 반환받는다.
        if (value == null || value == 0)
            throw new IllegalArgumentException("학습 식별자가 필요합니다.");
        return value;
    }

    private static LanguageLearningServiceException contractFailure() {
        return new LanguageLearningServiceException(
                HttpStatus.BAD_GATEWAY, "LL_WRITING_CONTRACT_ERROR", "Writing 서비스 응답 계약이 올바르지 않습니다.");
    }
}
