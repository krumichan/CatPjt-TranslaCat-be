package jp.co.translacat.global.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class ApiLoggingFilterTest {
    // Web AI 연결 토큰과 제출 피드백의 원문은 로그에서 가려지고, 기존 요청과 응답은 래퍼 없이 전달되는지 검증한다.
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.
    ValueSource(strings = {"/api/v1/language-learning/web-ai/plans/plan-1/connection",
                        "/api/v1/language-learning/web-ai/external/results"})
    void webAiTokensAndOriginalFeedbackAreNeverLoggedOrBuffered(String path) throws Exception {
        // 준비
        var request = new MockHttpServletRequest("POST", path);
        request.setContentType(MediaType.APPLICATION_JSON_VALUE);
        request.setContent(
                "{\"originalFeedbackMarkdown\":\"synthetic-feedback-secret\"}".getBytes(StandardCharsets.UTF_8));
        var response = new MockHttpServletResponse();
        Logger logger = (Logger) LoggerFactory.getLogger(ApiLoggingFilter.class);
        Level previousLevel = logger.getLevel();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);

        // 테스트 appender가 붙은 동안만 실제 필터를 호출해 본문과 요청 객체의 전달을 확인한다.
        try {
            new ApiLoggingFilter().doFilter(request, response, (req, res) -> {
                assertThat(req).isSameAs(request);
                assertThat(res).isSameAs(response);
                res.getWriter().write("{\"token\":\"synthetic-capability-secret\"}");
            });
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }

        // 필터를 나와 설정을 복원한 뒤 수집한 로그와 실제 클라이언트 응답을 별도로 확인한다.
        String logs = appender.list.stream()
                              .map(ILoggingEvent::getFormattedMessage)
                              .collect(java.util.stream.Collectors.joining("\n"));
        assertThat(logs)
                .contains("WEB_AI_REDACTED")
                .doesNotContain("synthetic-feedback-secret", "synthetic-capability-secret");
        assertThat(response.getContentAsString()).contains("synthetic-capability-secret");
    }

    // 소설 음성 요청의 원문과 반환 오디오는 로그에서 숨기되 요청·응답은 원래 객체와 본문으로 전달되는지 검증한다.
    @Test
    void novelSourceAndAudioBodiesAreNeverLoggedOrBuffered() throws Exception {
        // 준비
        var request = new MockHttpServletRequest("POST", "/api/v1/syosyetu/n1234ab/episodes/1/audio");
        request.setContentType(MediaType.APPLICATION_JSON_VALUE);
        request.setContent("{\"private\":\"source-secret\"}".getBytes(StandardCharsets.UTF_8));
        var response = new MockHttpServletResponse();
        Logger logger = (Logger) LoggerFactory.getLogger(ApiLoggingFilter.class);
        var previousLevel = logger.getLevel();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);

        // 실제 필터 뒤에 오디오 응답을 쓰는 체인을 달아 원본 서블릿 객체가 유지되는지 확인한다.
        try {
            new ApiLoggingFilter().doFilter(request, response, (req, res) -> {
                assertThat(req).isSameAs(request);
                assertThat(res).isSameAs(response);
                res.getWriter().write("{\"audioBase64\":\"audio-secret\"}");
            });
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }

        // 원래 로그 설정으로 복구한 뒤 가림 라벨과 보존된 HTTP 응답을 따로 확인한다.
        String logs = appender.list.stream()
                              .map(ILoggingEvent::getFormattedMessage)
                              .collect(java.util.stream.Collectors.joining("\n"));
        assertThat(logs).contains("NOVEL_REDACTED").doesNotContain("source-secret", "audio-secret");
        assertThat(response.getContentAsString()).contains("audio-secret");
    }

    // 쓰기 답안, 평가 원문, 인증 주체가 로그에 나타나지 않고 응답 본문은 그대로 전달되는지 검증한다.
    @Test
    void writingAnswerAndEvaluationBodiesAreNeverLogged() throws Exception {
        // 준비: Writing 답변 요청과 평가 응답에 구별 가능한 합성 원문을 넣는다.
        var request = new MockHttpServletRequest("POST", "/api/v1/language-learning/writing/daily/items/1/answers");
        request.setContentType(MediaType.APPLICATION_JSON_VALUE);
        request.setContent("{\"answer\":\"synthetic-private-answer\"}".getBytes(StandardCharsets.UTF_8));
        var response = new MockHttpServletResponse();
        Logger logger = (Logger) LoggerFactory.getLogger(ApiLoggingFilter.class);
        Level previousLevel = logger.getLevel();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                User.withUsername("synthetic-writer@example.test").password("unused").authorities("ROLE_USER").build(),
                null, java.util.List.of()));

        // 실행: 실제 필터의 요청·응답 로그 분기를 지난다.
        try {
            new ApiLoggingFilter().doFilter(request, response, (ignoredRequest, servletResponse) -> {
                servletResponse.setContentType(MediaType.APPLICATION_JSON_VALUE);
                servletResponse.getWriter().write("{\"originText\":\"synthetic-private-origin\"}");
            });
        } finally {
            SecurityContextHolder.clearContext();
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }

        // 검증: API 응답은 유지하고 서버 로그에는 본문을 남기지 않는다.
        String logged = appender.list.stream()
                                .map(ILoggingEvent::getFormattedMessage)
                                .reduce("", (left, right) -> left + "\n" + right);
        assertThat(logged).contains("WRITING_REDACTED");
        assertThat(logged).doesNotContain(
                "synthetic-private-answer", "synthetic-private-origin", "synthetic-writer@example.test");
        assertThat(response.getContentAsString()).contains("synthetic-private-origin");
    }

    // 로그인 요청과 응답에서 비밀번호와 액세스 토큰 대신 인증 가림 라벨만 기록하는지 검증한다.
    @Test
    void authRequestAndResponseBodiesAreNeverLogged() throws Exception {
        var request = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        request.setContentType(MediaType.APPLICATION_JSON_VALUE);
        request.setContent(
                "{\"email\":\"user@example.com\",\"password\":\"plain-secret\"}".getBytes(StandardCharsets.UTF_8));
        var response = new MockHttpServletResponse();
        Logger logger = (Logger) LoggerFactory.getLogger(ApiLoggingFilter.class);
        Level previousLevel = logger.getLevel();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.INFO);

        // 비밀번호가 있는 요청과 발급 토큰 응답으로 실제 인증 경로의 로깅 분기를 실행한다.
        try {
            new ApiLoggingFilter().doFilter(request, response, (ignoredRequest, servletResponse) -> {
                servletResponse.setContentType(MediaType.APPLICATION_JSON_VALUE);
                servletResponse.getWriter().write("{\"accessToken\":\"token-secret\"}");
            });
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }

        // 사용한 appender를 복구한 뒤 수집본에서 라벨과 본문 가림을 확인한다.
        String logged = appender.list.stream()
                                .map(ILoggingEvent::getFormattedMessage)
                                .reduce("", (left, right) -> left + "\n" + right);
        assertThat(logged).contains("AUTH_REDACTED");
        assertThat(logged).doesNotContain("plain-secret", "token-secret", "user@example.com");
        assertThat(response.getContentAsString()).contains("token-secret");
    }
}
