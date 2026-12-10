package jp.co.translacat.infrastructure.novel.client;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.*;

class NovelReaderRequestLimitFilterTest {
    // 본문 상한을 넘긴 요청은 컨트롤러 실행 전 공개 오류 413으로 마무리해야 한다.
    @Test
    void oversizedBodyIsRejectedBeforeParsingOrPaidExecution() throws Exception {
        // 준비
        var request = new MockHttpServletRequest("POST", "/api/v1/syosyetu/n123aa/episodes/1/translations");
        request.setContent(new byte[8193]);
        var response = new MockHttpServletResponse();

        // 본문이 너무 크면 이후 체인이 호출되지 않도록 실패 감시 대역을 연결한다.
        new NovelReaderRequestLimitFilter().doFilter(
                request, response, (req, res) -> fail("Must not reach controller"));

        // 검증
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("NOVEL_REQUEST_TOO_LARGE");
    }

    // 제한 안의 본문을 검증한 뒤에도 DTO 파서는 원래 바이트를 읽을 수 있어야 한다.
    @Test
    void boundedBodyIsPreservedForDtoParser() throws Exception {
        // 준비
        var request = new MockHttpServletRequest("POST", "/api/v1/syosyetu/n123aa/episodes/1/audio");
        byte[] bytes = "{\"revision\":\"r1\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        request.setContent(bytes);

        // 필터가 본문을 읽은 다음 후속 체인에서 다시 읽어도 바이트가 그대로인지 비교한다.
        new NovelReaderRequestLimitFilter().doFilter(request, new MockHttpServletResponse(),
                (req, res) -> assertThat(req.getInputStream().readAllBytes()).isEqualTo(bytes));
    }
}
