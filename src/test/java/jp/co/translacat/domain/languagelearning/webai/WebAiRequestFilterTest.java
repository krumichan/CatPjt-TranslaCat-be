package jp.co.translacat.domain.languagelearning.webai;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class WebAiRequestFilterTest {
    // 길이 헤더 없는 요청이 본문 한도를 넘으면 체인을 호출하기 전에 413을 돌려주는지 확인한다.
    @Test
    void bodyLimitRejectsChunkedOversizeBeforeController() throws Exception {
        // 준비: Content-Length에 의존하지 않고 실제 스트림을 검사한다.
        var request = new MockHttpServletRequest("POST", "/api/v1/language-learning/web-ai/external/results");
        request.setContent(new byte[WebAiRequestFilter.BODY_LIMIT + 1]);
        var response = new MockHttpServletResponse();
        var called = new AtomicBoolean();

        // 실행
        new WebAiRequestFilter().doFilter(request, response, (req, res) -> called.set(true));

        // 오류의 상태·본문·캐시 헤더와 함께 파서가 한 번도 호출되지 않았음을 확인한다.
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("WEB_AI_REQUEST_TOO_LARGE");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(called).isFalse();
    }

    // 필터가 한도 확인에 쓴 바이트를 후속 JSON 파서가 UTF-8로 다시 읽을 수 있는지 확인한다.
    @Test
    void acceptedBodyRemainsAvailableToJsonParser() throws Exception {
        // 준비
        var request = new MockHttpServletRequest("POST", "/api/v1/language-learning/web-ai/results");
        request.setContent("{\"originalFeedbackMarkdown\":\"日本語 해설\"}".getBytes(StandardCharsets.UTF_8));
        var response = new MockHttpServletResponse();

        // 실제 체인 콜백에서 다시 읽어 한일 혼용 본문과 원래 응답 객체가 그대로 전달됐는지 확인한다.
        new WebAiRequestFilter().doFilter(request, response, (req, res) -> {
            assertThat(req.getReader().readLine()).contains("日本語 해설");
            assertThat(res).isSameAs(response);
        });
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
    }
}
