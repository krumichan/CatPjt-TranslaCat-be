package jp.co.translacat.global.exception;

import jakarta.persistence.EntityNotFoundException;
import jp.co.translacat.domain.accountbook.transaction.exception.ReceiptRegistrationException;
import jp.co.translacat.domain.languagelearning.listening.support.ListeningAiException;
import jp.co.translacat.domain.languagelearning.listening.support.ListeningErrorDto;
import jp.co.translacat.global.dto.ErrorDto;
import jp.co.translacat.global.dto.ResponseDto;
import jp.co.translacat.global.utils.ExceptionUtil;
import jp.co.translacat.global.utils.ResponseUtil;
import jp.co.translacat.infrastructure.languagelearning.client.LanguageLearningServiceException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.time.LocalDateTime;
import java.util.Objects;

@Slf4j
@RestControllerAdvice
public class ApiExceptionAdvice {
    /** LL에서 보낸 내부 인증 오류는 502로, 400 업무 오류는 기존 업무 봉투로 변환한다. 나머지는 원격 상태와 코드를 유지한다. */
    @ExceptionHandler(LanguageLearningServiceException.class)
    protected ResponseEntity<?> handleLanguageLearningServiceException(LanguageLearningServiceException e) {
        // 내부 인증 실패는 FE 로그인 만료가 아니다. 외부 Access Token 갱신 루프를 유발하지 않는다.
        if (e.getStatus() == HttpStatus.UNAUTHORIZED || "INTERNAL_ADMIN_REQUIRED".equals(e.getErrorCode())) {
            log.error("LL internal authentication failed. status={} code={}", e.getStatus().value(), e.getErrorCode());
            return entity(
                    HttpStatus.BAD_GATEWAY, "LL_INTERNAL_AUTH_FAILED", "언어학습 내부 인증 설정을 확인해 주세요.", e);
        }
        if (e.getStatus() == HttpStatus.BAD_REQUEST) {
            // 기존 FE의 BusinessException/ListeningErrorDto 포장을 그대로 유지한다.
            return handleBusinessException(new BusinessException(e.getMessage(), e.getErrorCode()));
        }
        log.warn("LL remote settings failed. status={} code={}", e.getStatus().value(), e.getErrorCode());
        return entity(e.getStatus(), e.getErrorCode(), "Message <" + e.getMessage() + ">", e);
    }

    /** 영수증 접수 예외에 담긴 HTTP 상태와 도메인 코드를 기존 오류 봉투에 담는다. */
    @ExceptionHandler(ReceiptRegistrationException.class)
    protected ResponseEntity<ResponseDto<ErrorDto>> handleReceiptRegistrationException(ReceiptRegistrationException e) {
        String responseMessage = this.trace(e);
        log.warn("Receipt registration rejected: code={}, message={}", e.getErrorCode(), e.getMessage());
        return this.entity(e.getStatus(), e.getErrorCode(), responseMessage, e);
    }

    /** 듣기 AI 실패의 단계·리소스·재시도 지연을 응답에 담는다. 재시도 가능 여부로 502 또는 422를 선택한다. */
    @ExceptionHandler(ListeningAiException.class)
    protected ResponseEntity<ResponseDto<ListeningErrorDto>> handleListeningAiException(ListeningAiException e) {
        log.error("Listening AI error: code={}, stage={}, resourceId={}", e.getErrorCode(), e.getFailedStage(),
                e.getResourceId(), e);

        // 먼저 클라이언트가 재시도 판단에 사용할 상태를 정하고 같은 값을 봉투의 resultCode로 기록한다.
        HttpStatus status = e.isRetryable() ? HttpStatus.BAD_GATEWAY : HttpStatus.UNPROCESSABLE_ENTITY;
        ListeningErrorDto body =
                new ListeningErrorDto(e.getErrorCode(), "languageLearning.listening." + e.getErrorCode().toLowerCase(),
                        e.isRetryable(), e.getRetryAfter() == null ? null : e.getRetryAfter().toSeconds(),
                        e.getFailedStage(), e.getResourceId());
        ResponseDto<ListeningErrorDto> response = ResponseDto.<ListeningErrorDto>builder()
                                                          .resultCode(status.value())
                                                          .message(e.getMessage())
                                                          .body(body)
                                                          .createDate(LocalDateTime.now())
                                                          .build();
        return ResponseEntity.status(status).body(response);
    }

    /** 서블릿 업로드 크기 오류를 413과 고정 코드로 반환한다. */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ResponseDto<ErrorDto>> handleMaxUploadSizeExceededException(
            MaxUploadSizeExceededException e) {
        String responseMessage = this.trace(e);
        log.error("Upload file size exceeded: ", e);
        return this.entity(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE", responseMessage, e);
    }

    /** AI 통신 실패의 소설·쓰기 코드를 상태별로 변환하고, 다른 기능은 기존 400 오류 계약을 유지한다. */
    @ExceptionHandler(AiServerCommunicationException.class)
    protected ResponseEntity<ResponseDto<ErrorDto>> handleAiServerCommunicationException(
            AiServerCommunicationException e) {
        String responseMessage = this.trace(e);
        log.error("Ai Server Communication logic error: code={}, message={}", e.getErrorCode(), e.getMessage());

        if (e.getErrorCode().startsWith("NOVEL_")) {
            // 제공자/내부 통신 실패를 사용자 입력 오류(400)로 취급하지 않는다.
            return this.entity(HttpStatus.BAD_GATEWAY, e.getErrorCode(), responseMessage, e);
        }
        if (e.getErrorCode().startsWith("WRITING_")) {
            HttpStatus status = switch (e.getHttpStatus() == null ? 0 : e.getHttpStatus()) {
                case 422 -> HttpStatus.UNPROCESSABLE_ENTITY;
                case 503 -> HttpStatus.SERVICE_UNAVAILABLE;
                case 504 -> HttpStatus.GATEWAY_TIMEOUT;
                default -> HttpStatus.BAD_GATEWAY;
            };
            return this.entity(status, e.getErrorCode(), responseMessage, e);
        }
        return this.entity(HttpStatus.BAD_REQUEST, e.getErrorCode(), responseMessage, e);
    }

    /** 일반 업무 오류는 400 오류 봉투로, 듣기 계약에 속한 오류는 클라이언트가 읽는 듣기 전용 형태로 반환한다. */
    @ExceptionHandler(BusinessException.class)
    protected ResponseEntity<?> handleBusinessException(BusinessException e) {
        String responseMessage = this.trace(e);
        log.error("Business logic error: code={}, message={}", e.getErrorCode(), e.getMessage());

        // 듣기 전용 포장이 필요한 코드부터 처리해 기존 클라이언트가 일반 오류 형태로 받지 않게 한다.
        if (isListeningContractError(e.getErrorCode())) {
            HttpStatus status = listeningBusinessStatus(e.getErrorCode());
            ListeningErrorDto body = new ListeningErrorDto(e.getErrorCode(),
                    "languageLearning.listening." + e.getErrorCode().toLowerCase(), false, null, null, null);
            ResponseDto<ListeningErrorDto> response = ResponseDto.<ListeningErrorDto>builder()
                                                              .resultCode(status.value())
                                                              .message(e.getMessage())
                                                              .body(body)
                                                              .createDate(LocalDateTime.now())
                                                              .build();
            return ResponseEntity.status(status).body(response);
        }

        return this.entity(HttpStatus.BAD_REQUEST, e.getErrorCode(), responseMessage, e);
    }

    private boolean isListeningContractError(String errorCode) {
        return errorCode != null && (errorCode.startsWith("LISTENING_") || errorCode.startsWith("AI_"));
    }

    private HttpStatus listeningBusinessStatus(String errorCode) {
        if ("LISTENING_ACTIVE_SESSION_EXISTS".equals(errorCode) || "LISTENING_IDEMPOTENCY_CONFLICT".equals(errorCode)) {
            return HttpStatus.CONFLICT;
        }
        return HttpStatus.BAD_REQUEST;
    }

    /** 인가에 실패한 요청의 예외를 공통 403 ACCESS_DENIED 오류로 변환한다. */
    @ExceptionHandler(AccessDeniedException.class)
    protected ResponseEntity<ResponseDto<ErrorDto>> handleAccessDeniedException(AccessDeniedException e) {
        String responseMessage = this.trace(e);
        log.error("Access denied: ", e);
        return this.entity(HttpStatus.FORBIDDEN, "ACCESS_DENIED", responseMessage, e);
    }

    /** 번역 또는 저장의 부분 처리 실패를 502와 고정 도메인 코드로 반환한다. */
    @ExceptionHandler(GeminiPartialProcessingException.class)
    protected ResponseEntity<ResponseDto<ErrorDto>> handleGeminiPartialProcessingException(
            GeminiPartialProcessingException e) {
        String responseMessage = this.trace(e);
        log.error("Failed to translate or save data in DB: ", e);
        return this.entity(HttpStatus.BAD_GATEWAY, "GEMINI_PARTIAL_PROCESSING_ERROR", responseMessage, e);
    }

    /** 외부 API 호출 예외를 502로 매핑하고 공통 오류 봉투에 외부 호출 실패 코드를 넣는다. */
    @ExceptionHandler(ExternalApiInvocationException.class)
    protected ResponseEntity<ResponseDto<ErrorDto>> handleExternalApiInvocationException(
            ExternalApiInvocationException e) {
        String responseMessage = this.trace(e);
        log.error("External API call failed: ", e);
        return this.entity(HttpStatus.BAD_GATEWAY, "EXTERNAL_API_ERROR", responseMessage, e);
    }

    /** JPA의 대상 없음 예외를 고정 HTTP 404와 비어 있는 업무 코드로 돌려준다. */
    @ExceptionHandler(EntityNotFoundException.class)
    protected ResponseEntity<ResponseDto<ErrorDto>> handleEntityNotFoundException(EntityNotFoundException e) {
        String responseMessage = this.trace(e);
        log.error("Entity not found: ", e);
        return this.entity(HttpStatus.NOT_FOUND, "", responseMessage, e);
    }

    /** 구체적인 처리기가 선택되지 않은 예외를 서버 로그에 기록하고 공통 500 응답을 반환한다. */
    @ExceptionHandler(Exception.class)
    protected ResponseEntity<ResponseDto<ErrorDto>> exception(Exception e) {
        String responseMessage = this.trace(e);
        log.error("Exception occurred: ", e);
        return this.entity(HttpStatus.INTERNAL_SERVER_ERROR, "", responseMessage, e);
    }

    // 기존 응답용 메시지 형식으로 변환한다. 메시지가 없으면 스택 문자열 변환을 시도한다.
    private String trace(Exception e) {
        String errorMessage = e.getMessage();
        if (Objects.isNull(errorMessage)) {
            try {
                errorMessage = ExceptionUtil.convertStackTrace(e);
            } catch (Exception ex) {
                errorMessage = "Failed to read stack trace of exception.";
            }
        }
        return "Message <" + errorMessage + ">";
    }

    private ResponseEntity<ResponseDto<ErrorDto>> entity(
            HttpStatus status, String errorCode, String responseMessage, Exception e) {
        ResponseDto<ErrorDto> errorVo = ResponseUtil.error(status.value(), responseMessage, errorCode, e, false);
        return new ResponseEntity<>(errorVo, null, status);
    }
}
