package jp.co.translacat.global.exception;

import jp.co.translacat.domain.languagelearning.listening.support.ListeningErrorDto;
import jp.co.translacat.domain.languagelearning.support.LanguageLearningErrorCode;
import jp.co.translacat.global.dto.ResponseDto;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;

class ApiExceptionAdviceListeningContractTest {
    private final ApiExceptionAdvice advice = new ApiExceptionAdvice();

    // 듣기 요청 키 충돌에서 실제 HTTP 409와 구조화된 듣기 오류의 코드·번역 키·재시도 필드를 검사한다.
    @Test
    void idempotencyConflictUsesStructuredListeningContractAnd409() {
        BusinessException exception = new BusinessException(
                "same key with different payload", LanguageLearningErrorCode.LISTENING_IDEMPOTENCY_CONFLICT);

        // 같은 키에 다른 payload 오류를 실제 공통 advice로 보내 전용 응답 생성 경로를 사용한다.
        ResponseEntity<?> entity = advice.handleBusinessException(exception);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(entity.getBody()).isInstanceOf(ResponseDto.class);
        ResponseDto<?> response = (ResponseDto<?>) entity.getBody();
        assertThat(response.getResultCode()).isEqualTo(409);
        assertThat(response.getBody()).isInstanceOf(ListeningErrorDto.class);

        // 전송 상태를 검사한 뒤 상세 봉투의 재시도와 실패 단계 항목을 확인한다.
        ListeningErrorDto error = (ListeningErrorDto) response.getBody();
        assertThat(error.code()).isEqualTo(LanguageLearningErrorCode.LISTENING_IDEMPOTENCY_CONFLICT);
        assertThat(error.messageKey()).isEqualTo("languageLearning.listening.listening_idempotency_conflict");
        assertThat(error.retryable()).isFalse();
        assertThat(error.retryAfterSeconds()).isNull();
        assertThat(error.failedStage()).isNull();
        assertThat(error.resourceId()).isNull();
    }

    // 듣기 작업 조합 검증 실패의 400 응답도 동일한 전용 봉투와 오류 코드를 보존하는지 확인한다.
    @Test
    void listeningValidationErrorUsesSameStructuredContractAnd400() {
        BusinessException exception = new BusinessException(
                "invalid task combination", LanguageLearningErrorCode.LISTENING_INVALID_TASK_COMBINATION);

        // 충돌과 달리 잘못된 작업 조합을 전달해 HTTP 상태만 구분되는지 검사한다.
        ResponseEntity<?> entity = advice.handleBusinessException(exception);

        assertThat(entity.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseDto<?> response = (ResponseDto<?>) entity.getBody();
        assertThat(response.getBody()).isInstanceOf(ListeningErrorDto.class);
        ListeningErrorDto error = (ListeningErrorDto) response.getBody();
        assertThat(error.code()).isEqualTo(LanguageLearningErrorCode.LISTENING_INVALID_TASK_COMBINATION);
    }
}
