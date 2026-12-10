package jp.co.translacat.global.exception;

import jp.co.translacat.global.dto.ErrorDto;
import jp.co.translacat.global.dto.RequestContextDto;
import jp.co.translacat.global.dto.ResponseDto;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.assertj.core.api.Assertions.assertThat;

class ApiExceptionAdviceWritingTest {
    private final ApiExceptionAdvice advice = new ApiExceptionAdvice();

    // 쓰기 검증 공급자가 실패하면 503과 기존 안전 코드를 전달하며 중첩된 공급자 원문이 표시되지 않는지 검증한다.
    @Test
    void writingVerifierOutageIsServiceFailureWithSafeCode() {
        var failure = new AiServerCommunicationException("AI Server Language Learning Daily Generation Error",
                "WRITING_VERIFICATION_UNAVAILABLE", false, 503, new RuntimeException("private provider body"));

        // 민감한 원인을 담은 예외를 직접 전달한 뒤 공개 상태와 오류 봉투만 비교한다.
        var result = advice.handleAiServerCommunicationException(failure);
        ResponseDto<ErrorDto> response = result.getBody();
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response).isNotNull();
        assertThat(response.getResultCode()).isEqualTo(503);
        assertThat(response.getBody().getErrorCode()).isEqualTo("WRITING_VERIFICATION_UNAVAILABLE");
        assertThat(response.getMessage()).doesNotContain("private provider body");
    }

    // 쓰기 후보의 검증 실패 소진은 422와 전용 오류 코드를 유지하는지 검증한다.
    @Test
    void writingCandidateExhaustionIsNotAnInfrastructureFailure() {
        var failure = new AiServerCommunicationException("AI Server Language Learning Daily Generation Error",
                "WRITING_GENERATION_VALIDATION_EXHAUSTED", false, 422, null);

        // 검증 종결 원인을 공통 처리기에 전달한 뒤 서버 장애 상태로 바뀌지 않았는지 확인한다.
        var result = advice.handleAiServerCommunicationException(failure);
        assertThat(result.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(result.getBody().getBody().getErrorCode()).isEqualTo("WRITING_GENERATION_VALIDATION_EXHAUSTED");
    }

    // 쓰기 통신 오류 봉투에 현재 서블릿 요청의 trace와 경로가 보존되며 테스트 컨텍스트를 정리하는지 확인한다.
    @Test
    void writingFailureRetainsExistingRequestTraceId() {
        var request = new MockHttpServletRequest();
        request.setRequestURI("/api/v1/language-learning/writing/daily/1/regenerate");
        request.setAttribute("_REQUEST_CONTEXT_VO",
                new RequestContextDto(request.getRequestURI(), "POST", "writing-trace-1", request));

        // 요청 메타데이터를 먼저 구성하고 예외 처리기가 읽을 스레드에 연결한다.
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            var failure = new AiServerCommunicationException("AI Server Language Learning Daily Generation Error",
                    "WRITING_VERIFICATION_UNAVAILABLE", false, 503, null);
            var result = advice.handleAiServerCommunicationException(failure);
            assertThat(result.getBody().getGuid()).isEqualTo("writing-trace-1");
            assertThat(result.getBody().getBody().getPath())
                    .isEqualTo("/api/v1/language-learning/writing/daily/1/regenerate");
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }
}
