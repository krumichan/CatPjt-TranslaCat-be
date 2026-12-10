package jp.co.translacat.global.exception;

import jp.co.translacat.global.dto.ErrorDto;
import jp.co.translacat.global.dto.ResponseDto;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningServiceException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class SettingsRemoteExceptionTest {
    private final ApiExceptionAdvice advice = new ApiExceptionAdvice();

    // LL의 내부 인증 오류를 502와 전용 코드로 변환해 웹의 계정 갱신 처리와 분리하는지 검증한다.
    @Test
    void internalTokenFailureIsNotAFrontendLogin401() {
        var response = advice.handleLanguageLearningServiceException(
                new LanguageLearningServiceException(HttpStatus.UNAUTHORIZED, "INTERNAL_AUTH_REQUIRED", "실패"));

        // HTTP 상태와 응답 봉투를 함께 확인해 프런트가 두 신호를 일관되게 받는지 검사한다.
        assertEquals(HttpStatus.BAD_GATEWAY, response.getStatusCode());
        var body = (ResponseDto<?>) response.getBody();
        assertNotNull(body);
        assertEquals(502, body.getResultCode());
        assertEquals("LL_INTERNAL_AUTH_FAILED", ((ErrorDto) body.getBody()).getErrorCode());
    }

    // 원격 LL 업무 거절의 400, 오류 코드, 메시지 형식이 기존 API와 호환되는지 검증한다.
    @Test
    void businessErrorsKeepExistingEnvelopeShape() {
        var response = advice.handleLanguageLearningServiceException(
                new LanguageLearningServiceException(HttpStatus.BAD_REQUEST, "SETTING_NOT_CONFIGURED", "설정 필요"));

        // 전송 상태 확인에 이어 앱이 읽는 내부 봉투의 코드·메시지를 검사한다.
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        var body = (ResponseDto<?>) response.getBody();
        assertNotNull(body);
        assertEquals("SETTING_NOT_CONFIGURED", ((ErrorDto) body.getBody()).getErrorCode());
        assertEquals("Message <설정 필요>", body.getMessage());
    }

    @Test
    void disabledRemoteRemainsUnavailableRatherThanSuccessfulDefault() {
        var response = advice.handleLanguageLearningServiceException(new LanguageLearningServiceException(
                HttpStatus.SERVICE_UNAVAILABLE, "LL_SETTINGS_REMOTE_DISABLED", "연결 비활성"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
    }
}
