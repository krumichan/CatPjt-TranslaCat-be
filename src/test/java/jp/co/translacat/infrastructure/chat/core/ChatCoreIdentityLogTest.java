package jp.co.translacat.infrastructure.chat.core;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jp.co.translacat.global.logging.ApiLoggingFilter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class ChatCoreIdentityLogTest {
    // CHAT 경로의 필터가 응답 본문은 그대로 보내고 로그에서 식별자와 자격을 제거하는지 확인한다.
    @ParameterizedTest
    @ValueSource(strings = {"/internal/v1/chat/identity", "/api/v1/chat/rooms/1/messages",
                         "/api/v1/admin/chat/ai/profiles", "/ws/chat"})
    void identitySubjectAndServiceHeadersAreNotLogged(String path) throws Exception {
        // 합성 본문과 인증 헤더를 가진 요청을 만들고 실제 로거에 관측용 수집기를 연결한다.
        var request = new MockHttpServletRequest("POST", path);
        request.setContentType("application/json");
        request.setContent("{\"subject\":\"synthetic-private@example.invalid\"}".getBytes(StandardCharsets.UTF_8));
        request.addHeader("Authorization", "Bearer synthetic-service-token");
        request.addHeader("X-Chat-Service-Authorization", "Bearer synthetic-ingress-token");
        var response = new MockHttpServletResponse();
        Logger logger = (Logger) LoggerFactory.getLogger(ApiLoggingFilter.class);
        Level previous = logger.getLevel();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);

        // 필터를 실행해 본문이 있는 응답을 돌려준다. 케이스 종료 시 전역 로거 상태를 복원한다.
        try {
            new ApiLoggingFilter().doFilter(request, response,
                    (ignored, output) -> output.getWriter().write("{\"email\":\"synthetic-private@example.invalid\"}"));
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previous);
            appender.stop();
        }

        // 수집된 로그의 비공개 값 누락과 실제 응답에 필요한 본문 보존을 함께 확인한다.
        String log = appender.list.stream()
                             .map(ILoggingEvent::getFormattedMessage)
                             .reduce("", (left, right) -> left + right);
        assertThat(log)
                .contains(path.startsWith("/internal/") ? "CHAT_INTERNAL_REDACTED" : "CHAT_REDACTED")
                .doesNotContain(
                        "synthetic-private@example.invalid", "synthetic-service-token", "synthetic-ingress-token");
        assertThat(response.getContentAsString()).contains("synthetic-private@example.invalid");
    }
}
