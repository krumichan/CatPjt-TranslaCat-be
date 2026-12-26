package jp.co.translacat.novel.infrastructure.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.global.config.AiServiceConnection;
import jp.co.translacat.novel.domain.NovelProblem;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 비활성 연결은 키를 요구하지 않고 활성 연결의 기본 계약을 유지한다. */
class OptionalAiConnectionTest {
    // 소설 연결을 제거해도 공용 AI는 독립적으로 사용할 수 있다.
    @Test
    void removingNovelLeavesSharedConnectionAvailable() {
        var settings = new MockEnvironment().withProperty("novel.ai.enabled", "false")
                .withProperty("ai-server.url", "http://127.0.0.1:1")
                .withProperty("ai-server.api-key", "shared-only");

        var shared = AiServiceConnection.shared(settings);
        var novel = new OpenAiExecutionAdapter(new ObjectMapper(), settings, "model", "speech", "tier");

        assertThat(shared.enabled()).isTrue();
        assertThat(shared.toString()).doesNotContain("shared-only");
        assertThatThrownBy(() -> novel.synthesize("fixture", "text", "ja", 1000))
                .isInstanceOfSatisfying(NovelProblem.class, error -> {
                    assertThat(error.status()).isEqualTo(503);
                    assertThat(error.code()).isEqualTo("NOVEL_DEPENDENCY_UNAVAILABLE");
                });
    }

    // 공용 연결을 제거하면 남아 있는 주소나 자격도 읽지 않는다.
    @Test
    void disablingSharedAiSkipsBothCredentials() {
        var settings = new MockEnvironment().withProperty("translacat.ai.enabled", "false")
                .withProperty("ai-server.url", "${removed.url}")
                .withProperty("novel.ai.api-key", "${removed.key}");

        var connection = AiServiceConnection.shared(settings);
        var novel = new OpenAiExecutionAdapter(new ObjectMapper(), settings, "model", "speech", "tier");

        assertThat(connection.enabled()).isFalse();
        assertThat(connection.url()).isEmpty();
        assertThat(connection.key()).isEmpty();
        assertThatThrownBy(() -> novel.synthesize("fixture", "text", "ja", 1000))
                .isInstanceOf(NovelProblem.class).hasMessage("NOVEL_DEPENDENCY_UNAVAILABLE");
    }

    // 설정되지 않은 연결을 자동으로 해제해 활성 환경의 구성을 숨기지 않는다.
    @Test
    void defaultsRequireCredentialsAndRejectUnknownSelectors() {
        var settings = new MockEnvironment().withProperty("novel.ai.base-url", "http://127.0.0.1:1");

        assertThatThrownBy(() -> AiServiceConnection.shared(settings)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new OpenAiExecutionAdapter(new ObjectMapper(), settings, "model", "speech", "tier"))
                .isInstanceOf(IllegalStateException.class);

        settings.setProperty("translacat.ai.enabled", "invalid");
        assertThatThrownBy(() -> AiServiceConnection.shared(settings)).isInstanceOf(RuntimeException.class);
    }
}
