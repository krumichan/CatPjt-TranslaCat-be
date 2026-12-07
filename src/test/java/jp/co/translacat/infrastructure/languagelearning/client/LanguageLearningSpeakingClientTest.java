package jp.co.translacat.infrastructure.languagelearning.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.languagelearning.speaking.session.dto.response.SpeakingSessionDetailResponseDto;
import jp.co.translacat.infrastructure.languagelearning.client.config.LanguageLearningClientProperties;
import jp.co.translacat.infrastructure.languagelearning.client.security.LanguageLearningInternalJwtProvider;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class LanguageLearningSpeakingClientTest {
    private final RestClient.Builder builder = RestClient.builder().baseUrl("http://ll.test");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final LanguageLearningSpeakingClient client = client();

    // 모의 교환이 연결된 전송기에 합성 서명 키와 응답 매퍼를 설정한 말하기 클라이언트를 반환한다.
    private LanguageLearningSpeakingClient client() {
        var properties = new LanguageLearningClientProperties();
        properties.getInternalJwt().setSecretBase64(Base64.getEncoder().encodeToString(new byte[32]));

        // 테스트용 인증 구성을 완성한 뒤 HTTP 대역과 실제 응답 파서를 클라이언트에 연결한다.
        return new LanguageLearningSpeakingClient(
                builder.build(), new LanguageLearningInternalJwtProvider(properties, Clock.systemUTC()), mapper);
    }

    // 활성 세션 선택 조회에서만 JSON null을 허용하고 특정 세션 응답의 null은 계약 오류가 되는지 확인한다.
    @Test
    void activeMayBeNullWhileOrdinaryResponsesMustBePresent() {
        // 같은 null 응답을 두 경로에 배치해 활성 세션의 선택 계약만 허용되는지 검사한다.
        server.expect(requestTo("http://ll.test/internal/v1/language-learning/speaking/sessions/active"))
                .andRespond(withSuccess("null", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://ll.test/internal/v1/language-learning/speaking/sessions/-1"))
                .andRespond(withSuccess("null", MediaType.APPLICATION_JSON));

        // 실행
        var absent = client.optional(101L, "/sessions/active", Reply.class);
        var failed = assertThrows(
                LanguageLearningServiceException.class, () -> client.get(101L, "/sessions/-1", Reply.class));

        // 검증
        assertNull(absent);
        assertEquals("LL_SPEAKING_CONTRACT_ERROR", failed.getErrorCode());
        server.verify();
    }

    // 말하기 평가 생략이 거부되면 LL의 오류 코드와 상태를 유지하고 다른 완료 경로를 호출하지 않는지 확인한다.
    @Test
    void preservesOriginalSpeakingFailureWithoutBusinessFallback() {
        // 준비
        server.expect(requestTo("http://ll.test/internal/v1/language-learning/speaking/sessions/-1/complete"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("{\"skipEvaluation\":true}", true))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST)
                                .contentType(MediaType.APPLICATION_JSON)
                                .body("{\"code\":\"SPEAKING_EVALUATION_SKIP_NOT_ALLOWED\",\"message\":\"평가 생략 불가\"}"));

        // 실행
        var failed = assertThrows(LanguageLearningServiceException.class,
                () -> client.post(101L, "/sessions/-1/complete", Map.of("skipEvaluation", true), Reply.class));

        // 검증
        assertEquals(HttpStatus.BAD_REQUEST, failed.getStatus());
        assertEquals("SPEAKING_EVALUATION_SKIP_NOT_ALLOWED", failed.getErrorCode());
        server.verify();
    }

    // 말하기 주제 수정은 PATCH로 보내고 인증된 행위자 ID와 관리자 역할을 함께 서명하는지 확인한다.
    @Test
    void adminPatchBindsTheAuthenticatedActorAndAdminRole() {
        // 준비
        server.expect(requestTo("http://ll.test/internal/v1/language-learning/speaking/admin/topics/-2"))
                .andExpect(method(HttpMethod.PATCH))
                .andExpect(request -> {
                    String token = request.getHeaders().getFirst("Authorization").substring(7);
                    var payload = mapper.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
                    assertEquals("303", payload.path("sub").asText());
                    assertEquals("ADMIN", payload.path("roles").get(0).asText());
                })
                .andRespond(withSuccess("{\"id\":-2,\"status\":\"ACTIVE\"}", MediaType.APPLICATION_JSON));

        // 실행
        var result = client.adminPatch(303L, "/admin/topics/-2", Map.of("title", "Synthetic title"), Reply.class);

        // 검증
        assertEquals(-2L, result.id());
        server.verify();
    }

    // 누락 필드가 있는 세션 JSON과 음원 경로에 돌아온 JSON을 각각 잘못된 응답으로 처리하는지 확인한다.
    @Test
    void incompleteJsonAndNonAudioBytesAreContractFailures() {
        // 준비
        server.expect(requestTo("http://ll.test/internal/v1/language-learning/speaking/sessions/-1"))
                .andRespond(withSuccess("{\"id\":-1}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://ll.test/internal/v1/language-learning/speaking/sessions/-1/audio/opening"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        // 세션 디코더와 음원 디코더를 따로 호출해 각 성공 응답에서 계약 오류가 발생하는지 확인한다.
        var jsonFailure = assertThrows(
                LanguageLearningServiceException.class, () -> client.get(101L, "/sessions/-1", Reply.class));
        var audioFailure = assertThrows(
                LanguageLearningServiceException.class, () -> client.audio(101L, "/sessions/-1/audio/opening"));

        // 검증
        assertEquals("LL_SPEAKING_CONTRACT_ERROR", jsonFailure.getErrorCode());
        assertEquals("LL_SPEAKING_CONTRACT_ERROR", audioFailure.getErrorCode());
        server.verify();
    }

    // 원본 변경으로 사용할 수 없는 코칭 요약이 DTO에 재직렬화되어도 제한 사유와 빈 요약이 보존되는지 확인한다.
    @Test
    void relaysSourceEvidenceLimitationsWithoutRestoringHiddenSummaryOrScores() {
        // 준비: LL이 원본 변경 때문에 요약과 코칭 인용을 숨긴 응답을 그대로 중계한다.
        String response = """
                {
                  "session": {
                    "id": -1, "learningDate": "2026-10-03", "topicId": null,
                    "topicTitle": "Synthetic topic", "topicCategory": "FREE_TALK", "topicVersion": null,
                    "customTopic": null, "goal": null, "persona": null,
                    "originLanguage": "ko", "learningLanguage": "en", "status": "COMPLETED",
                    "evaluationStatus": "NOT_REQUESTED", "resultKind": "SESSION_COACHING",
                    "resultPolicyVersion": "free-session-coaching-v1", "resultStatus": "SUCCEEDED",
                    "practiceMode": "FREE", "conversationStartMode": "AI_FIRST", "resolvedStartMode": "AI_FIRST",
                    "correctionMode": "CONVERSATION", "targetMinutes": 5, "maxTurns": 10,
                    "completedTurns": 2, "totalDurationSeconds": 100, "voiceId": "marin", "playbackSpeed": "NORMAL",
                    "openingAssistantText": "Synthetic opening", "openingPromptGuide": null,
                    "openingAssistantAudioUrl": null, "sessionSummary": null,
                    "summaryEvidenceAvailability": "UNAVAILABLE", "summaryEvidenceLimitations": ["SOURCE_CHANGED"],
                    "startedAt": "2026-10-03T00:00:00", "completedAt": "2026-10-03T00:02:00",
                    "lastActivityAt": "2026-10-03T00:02:00"
                  },
                  "dailyUsage": null, "turns": [], "readAloudProblemEvaluations": [], "evaluationEligibility": null,
                  "coachingResult": {
                    "id": -1, "resultKind": "SESSION_COACHING", "resultPolicyVersion": "free-session-coaching-v1",
                    "schemaVersion": "speaking-session-coaching-schema-v1", "sourceSnapshotHash": "synthetic",
                    "contentStatus": "GROUNDED", "limitationReasons": [], "items": [],
                    "promptVersion": "synthetic", "createdAt": "2026-10-03T00:02:00",
                    "evidenceAvailability": "UNAVAILABLE", "evidenceLimitations": ["SOURCE_CHANGED"]
                  },
                  "resumable": false
                }
                """;
        server.expect(requestTo("http://ll.test/internal/v1/language-learning/speaking/sessions/-1"))
                .andRespond(withSuccess(response, MediaType.APPLICATION_JSON));

        // 실행
        var result = client.get(101L, "/sessions/-1", SpeakingSessionDetailResponseDto.class);
        var publicJson = mapper.valueToTree(result);

        // 검증: BE DTO 재직렬화 후에도 현재 원본의 제한과 null이 유지된다.
        assertEquals("UNAVAILABLE", result.coachingResult().evidenceAvailability());
        assertEquals(java.util.List.of("SOURCE_CHANGED"), result.coachingResult().evidenceLimitations());
        assertEquals("UNAVAILABLE", result.session().summaryEvidenceAvailability());
        assertEquals(java.util.List.of("SOURCE_CHANGED"), result.session().summaryEvidenceLimitations());
        assertTrue(publicJson.path("session").path("sessionSummary").isNull());
        assertEquals("UNAVAILABLE", publicJson.path("coachingResult").path("evidenceAvailability").asText());
        assertFalse(publicJson.path("coachingResult").has("overallScore"));
        server.verify();
    }

    private record Reply(long id, String status) {}
}
