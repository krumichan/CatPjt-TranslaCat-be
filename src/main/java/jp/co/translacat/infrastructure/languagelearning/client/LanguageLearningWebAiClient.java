package jp.co.translacat.infrastructure.languagelearning.client;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.infrastructure.languagelearning.client.security.LanguageLearningInternalJwtProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;

/** Web AI 계획과 결과의 소유권·검증·저장은 LL이 처리한다. */
public class LanguageLearningWebAiClient {
    private static final String ROOT = "/internal/v1/language-learning/web-ai";
    private static final String AUTO_PRACTICE = "/internal/v1/language-learning/auto-practice";
    private static final int RESPONSE_LIMIT = 4 * 1024 * 1024;
    private final RestClient http;
    private final LanguageLearningInternalJwtProvider jwt;
    private final ObjectMapper json;

    public LanguageLearningWebAiClient(RestClient http, LanguageLearningInternalJwtProvider jwt, ObjectMapper json) {
        this.http = http;
        this.jwt = jwt;
        this.json = json.copy().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    public JsonNode plans(Long userId) {
        return read(userRequest(http.get().uri(ROOT + "/plans"), userId), "plans");
    }

    /** Reads one learner's automatic plans and prepared work without starting generation. */
    public JsonNode autoPractice(Long userId) {
        return read(userRequest(http.get().uri(AUTO_PRACTICE), userId), null);
    }

    /** 学習者の ID を署名し、手動準備の重複判定を LL に任せる。 */
    public JsonNode preparePracticeManually(Long userId) {
        return write(http.post().uri(AUTO_PRACTICE + "/manual"), userId, json.createObjectNode());
    }

    /** ログイン中の利用者で公開済みの自動出題からスピーキングを開始する。 */
    public JsonNode startPreparedSpeaking(Long userId, long jobId) {
        return write(http.post().uri(AUTO_PRACTICE + "/jobs/" + jobId + "/start"), userId, json.createObjectNode());
    }

    /** 学習者の ID を署名して既存予約の再準備を要求する。 */
    public void retryAutoPractice(Long userId, long jobId) {
        empty(userRequest(http.post().uri(AUTO_PRACTICE + "/jobs/" + jobId + "/retry"), userId));
    }

    /** Saves a learner's plan on the LL owner boundary. */
    public JsonNode saveAutoPractice(Long userId, String planId, JsonNode body) {
        var request = planId == null ? http.post().uri(AUTO_PRACTICE + "/plans")
                : http.put().uri(AUTO_PRACTICE + "/plans/" + id(planId));
        return write(request, userId, body);
    }

    /** Deletes the plan while keeping the learner's prepared work. */
    public void deleteAutoPractice(Long userId, String planId) {
        empty(userRequest(http.delete().uri(AUTO_PRACTICE + "/plans/" + id(planId)), userId));
    }

    /** Reads the current subtype limits with an authenticated administrator claim. */
    public JsonNode autoPracticeLimits(Long userId) {
        return read(http.get().uri(AUTO_PRACTICE + "/admin/limits")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt.issueAdminToken(userId)), null);
    }

    /** Replaces all subtype limits in the same LL transaction. */
    public JsonNode saveAutoPracticeLimits(Long userId, JsonNode body) {
        return read(http.put().uri(AUTO_PRACTICE + "/admin/limits")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt.issueAdminToken(userId))
                .body(object(body)), null);
    }

    public JsonNode createPlan(Long userId, JsonNode body) {
        return write(http.post().uri(ROOT + "/plans"), userId, body);
    }

    public JsonNode updatePlan(Long userId, String planId, JsonNode body) {
        return write(http.put().uri(ROOT + "/plans/" + id(planId)), userId, body);
    }

    public void deletePlan(Long userId, String planId) {
        empty(userRequest(http.delete().uri(ROOT + "/plans/" + id(planId)), userId));
    }

    public JsonNode connect(Long userId, String planId) {
        return write(http.post().uri(ROOT + "/plans/" + id(planId) + "/connection"), userId, json.createObjectNode());
    }

    public void revoke(Long userId, String planId) {
        empty(userRequest(http.delete().uri(ROOT + "/plans/" + id(planId) + "/connection"), userId));
    }

    public JsonNode createRun(Long userId, String planId, JsonNode body) {
        return write(http.post().uri(ROOT + "/plans/" + id(planId) + "/runs"), userId, body);
    }

    public JsonNode runs(Long userId, int limit) {
        return read(
                userRequest(http.get().uri(uri -> uri.path(ROOT + "/runs").queryParam("limit", limit).build()), userId),
                "runs");
    }

    public JsonNode run(Long userId, String runId) {
        return read(userRequest(http.get().uri(ROOT + "/runs/" + id(runId)), userId), null);
    }

    public JsonNode submit(Long userId, JsonNode body) {
        return write(http.post().uri(ROOT + "/results"), userId, body);
    }

    public JsonNode results(Long userId, int limit) {
        return read(userRequest(http.get().uri(uri -> uri.path(ROOT + "/results").queryParam("limit", limit).build()),
                            userId),
                "results");
    }

    public JsonNode result(Long userId, String resultId) {
        return read(userRequest(http.get().uri(ROOT + "/results/" + id(resultId)), userId), null);
    }

    public JsonNode retry(Long userId, String resultId) {
        return write(http.post().uri(ROOT + "/results/" + id(resultId) + "/retry"), userId, json.createObjectNode());
    }

    public JsonNode externalPrompt(String token, JsonNode body) {
        return external("/external/prompt", token, body);
    }

    public JsonNode externalResult(String token, JsonNode body) {
        return external("/external/results", token, body);
    }

    private JsonNode external(String path, String token, JsonNode body) {
        // 서비스 인증과 계획의 capability를 별도 헤더로 전달해 사용자 JWT와 혼용하지 않는다.
        return read(http.post()
                            .uri(ROOT + path)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt.issueWebAiServiceToken())
                            .header("X-Web-Ai-Token", token)
                            .body(object(body)),
                null);
    }

    private JsonNode write(RestClient.RequestBodySpec request, Long userId, JsonNode body) {
        return read(userRequest(request.body(object(body)), userId), null);
    }

    private RestClient.RequestHeadersSpec<?> userRequest(RestClient.RequestHeadersSpec<?> request, Long userId) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("사용자 식별자가 필요합니다.");
        }
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + jwt.issueUserToken(userId));
    }

    private JsonNode object(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new LanguageLearningServiceException(
                    HttpStatus.BAD_REQUEST, "WEB_AI_REQUEST_INVALID", "Web AI 요청 형식을 확인해 주세요.");
        }
        return body;
    }

    private JsonNode read(RestClient.RequestHeadersSpec<?> request, String arrayField) {
        // 긴 원문 피드백은 보존하되 비정상 응답의 크기와 JSON 형식은 경계에서 제한한다.
        return exchange(request, false, arrayField);
    }

    private void empty(RestClient.RequestHeadersSpec<?> request) {
        exchange(request, true, null);
    }

    // 이미 만들어진 Web AI 요청을 한 번 전송하고 성공 객체 또는 빈 성공을 돌려준다. 원격 오류는 공개 오류 변환에 전달한다.
    private JsonNode exchange(RestClient.RequestHeadersSpec<?> request, boolean empty, String arrayField) {
        try {
            return request.exchange((sent, response) -> {
                // 응답 상태로 본문 한도를 먼저 결정한다. 초과한 본문은 오류 메시지나 성공 객체로 읽지 않는다.
                int status = response.getStatusCode().value();
                int limit = status >= 400 ? 65_536 : RESPONSE_LIMIT;
                byte[] bytes = response.getBody().readNBytes(limit + 1);
                if (bytes.length > limit) {
                    throw contractFailure();
                }

                // 실패는 재시도하지 않는다. LL의 멱등 키로 명시적 재시도만 같은 작업에 연결한다.
                if (status >= 400) {
                    throw remoteFailure(status, bytes);
                }
                if (status < 200 || status >= 300) {
                    throw contractFailure();
                }

                // 쓰기 경로가 빈 응답을 요구하면 204 또는 빈 본문인지부터 확인하고 JSON 파싱을 건너뛴다.
                if (empty) {
                    if (status != 204 && bytes.length > 0) {
                        throw contractFailure();
                    }
                    return null;
                }
                // 내용을 반환하는 경로의 성공 응답은 객체를 요구한다. 목록은 사용하는 필드가 실제 배열인지도 검사한다.
                JsonNode value;
                try {
                    value = json.readTree(bytes);
                } catch (IOException invalid) {
                    throw contractFailure();
                }
                if (value == null || !value.isObject()
                        || (arrayField != null && !value.path(arrayField).isArray())) {
                    throw contractFailure();
                }
                return value;
            });
        } catch (RestClientException failure) {
            throw new LanguageLearningServiceException(HttpStatus.BAD_GATEWAY, "LL_WEB_AI_UNAVAILABLE",
                    "Web AI 학습 서비스에 연결하지 못했습니다.", failure);
        }
    }

    // HTTP 오류의 JSON 코드와 문구를 서비스 예외로 만든다. 응답이 오류 객체 계약과 맞지 않으면 계약 오류를 반환한다.
    private LanguageLearningServiceException remoteFailure(int status, byte[] bytes) {
        try {
            JsonNode error = json.readTree(bytes);
            if (error == null || !error.path("code").isTextual() || !error.path("message").isTextual()) {
                return contractFailure();
            }
            // 코드와 문구가 유효한 경우에만 전달한다. 매핑할 수 없는 원격 상태는 502로 제공한다.
            HttpStatus resolved = HttpStatus.resolve(status);
            return new LanguageLearningServiceException(resolved == null ? HttpStatus.BAD_GATEWAY : resolved,
                    error.path("code").asText(), error.path("message").asText());
        } catch (IOException | IllegalArgumentException invalid) {
            return contractFailure();
        }
    }

    private String id(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{1,100}")) {
            throw new LanguageLearningServiceException(
                    HttpStatus.BAD_REQUEST, "WEB_AI_ID_INVALID", "Web AI 학습 식별자를 확인해 주세요.");
        }
        return value;
    }

    private static LanguageLearningServiceException contractFailure() {
        return new LanguageLearningServiceException(HttpStatus.BAD_GATEWAY, "LL_WEB_AI_CONTRACT_ERROR",
                "Web AI 학습 서비스 응답 형식이 올바르지 않습니다.");
    }
}
