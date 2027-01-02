package jp.co.translacat.domain.screentranslation;

import org.springframework.http.HttpStatus;

import java.util.Map;

/** 화면 번역 오류를 응답용 고정 코드와 연결한다. */
final class ScreenProblem extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final Integer retryAfter;

    /** 요청 내용 없이 업무 상태를 전달한다. */
    ScreenProblem(HttpStatus status, String code) {
        this(status, code, null);
    }

    /** 제한 오류에만 다음 요청까지의 대기 초를 포함한다. */
    ScreenProblem(HttpStatus status, String code, Integer retryAfter) {
        super(code);
        this.status = status;
        this.code = code;
        this.retryAfter = retryAfter;
    }

    HttpStatus status() {
        return status;
    }

    Integer retryAfter() {
        return retryAfter;
    }

    Map<String, String> body() {
        return Map.of("errorCode", code);
    }

    /** 공개 계약의 입력 오류를 만든다. */
    static ScreenProblem invalid() {
        return new ScreenProblem(HttpStatus.BAD_REQUEST, "INVALID_INPUT");
    }

    /** 일시 장애를 본문이나 원인 메시지 없이 보고한다. */
    static ScreenProblem unavailable() {
        return new ScreenProblem(HttpStatus.SERVICE_UNAVAILABLE, "TEMPORARILY_UNAVAILABLE");
    }
}
