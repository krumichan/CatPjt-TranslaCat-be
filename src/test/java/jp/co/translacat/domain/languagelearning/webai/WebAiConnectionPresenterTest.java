package jp.co.translacat.domain.languagelearning.webai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WebAiConnectionPresenterTest {
    private final ObjectMapper json = new ObjectMapper();

    // 요청 호스트 없이 설정된 원점만으로 실행 주소를 만들고 입력 JSON을 보존하는지 확인한다.
    @Test
    void configuredOriginMakesBootstrapUsableWithoutRequestHost() throws Exception {
        // 준비
        var connection = json.readTree("{\"planId\":\"plan-1\",\"token\":\"tcwa_synthetic_capability_1234567890\"}");

        // 테스트 원점의 끝에 슬래시를 둬 경로를 붙일 때 이중 슬래시가 생기지 않는 실제 생성 경로를 통과한다.
        var presented = new WebAiConnectionPresenter("https://api.example.test/").present(connection);

        // 검증
        assertThat(presented.path("promptUrl").asText())
                .isEqualTo("https://api.example.test/api/v1/language-learning/web-ai/external/prompt");
        assertThat(presented.path("bootstrapPrompt").asText())
                .contains("https://api.example.test/api/v1/language-learning/web-ai/external/prompt",
                        "https://api.example.test/api/v1/language-learning/web-ai/external/results",
                        "tcwa_synthetic_capability_1234567890");
        assertThat(connection.has("bootstrapPrompt")).isFalse();
    }

    // 원점이 없으면 FE가 자체 API 주소를 붙일 수 있는 상대 경로를 반환하는지 확인한다.
    @Test
    void absentOriginReturnsPathsForConfiguredFrontendApiResolution() throws Exception {
        // 준비
        var connection = json.readTree("{\"planId\":\"plan-1\",\"token\":\"tcwa_synthetic_capability_1234567890\"}");

        // 실행
        var presented = new WebAiConnectionPresenter("").present(connection);

        // 문자로 '/'부터 시작하는 API 경로인지 확인한다. 상대 주소의 호스트는 FE 설정이 채운다.
        assertThat(presented.path("promptUrl").asText()).startsWith("/api/v1/");
    }

    // 반복 일정만 프롬프트에 남기고 비공개 학습 메모를 제거하는지 확인한다.
    @Test
    void bootstrapIncludesConfiguredScheduleAndHonestPlatformConfirmation() throws Exception {
        // 준비
        var connection = json.readTree("""
                {"planId":"plan-1","token":"tcwa_synthetic_capability_1234567890",
                 "plan":{"name":"주중 일본어","recurrence":"WEEKLY","time":"18:00","timezone":"Asia/Tokyo",
                         "weekdays":[1,3,5],"monthDays":[],"includeLastDay":false,"focus":"private-learning-focus"}}
                """);

        // 실행
        var presented = new WebAiConnectionPresenter("https://api.example.test").present(connection);

        // 일정 값과 성공 확인 문구를 먼저 대조한 뒤 프롬프트에 비공개 학습 주제가 없는지 검사한다.
        assertThat(presented.path("bootstrapPrompt").asText())
                .contains("\"recurrence\":\"WEEKLY\"", "\"time\":\"18:00\"", "\"timezone\":\"Asia/Tokyo\"",
                        "\"weekdays\":[1,3,5]", "0=Sunday", "only after the platform reports success",
                        "scheduling is unavailable")
                .doesNotContain("private-learning-focus");
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://api.example.test", "https://user:secret@api.example.test",
                         "https://api.example.test/path", "https://api.example.test?token=bad", "javascript:alert(1)",
                         "//api.example.test"})
    void unsafeConfiguredOriginsAreRejected(String origin) {
        // 준비 / 실행 / 검증
        assertThrows(IllegalStateException.class, () -> new WebAiConnectionPresenter(origin));
    }
}
