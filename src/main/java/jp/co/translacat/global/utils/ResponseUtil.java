package jp.co.translacat.global.utils;

import jp.co.translacat.global.dto.ErrorDto;
import jp.co.translacat.global.dto.RequestContextDto;
import jp.co.translacat.global.dto.ResponseDto;
import lombok.experimental.UtilityClass;
import org.springframework.http.HttpStatus;

import java.time.LocalDateTime;

/**
 * ResponseUtility 클래스
 * API 응답을 생성하는 공통 유틸리티 클래스.
 */
@UtilityClass
@SuppressWarnings("unchecked")
public class ResponseUtil {
    /* ===============================
     *  SUCCESS RESPONSE
     * =============================== */

    /**
     * body만 주는 기본 성공 응답
     */
    public <T> ResponseDto<T> ok(final T body) {
        return buildResponse(HttpStatus.OK.value(), HttpStatus.OK.getReasonPhrase(), body);
    }

    /**
     * status + body
     */
    public <T> ResponseDto<T> ok(final HttpStatus status, final T body) {
        return buildResponse(status.value(), status.getReasonPhrase(), body);
    }

    /**
     * resultCode + message + body (커스텀 성공)
     */
    public <T> ResponseDto<T> ok(final int resultCode, final String message, final T body) {
        return buildResponse(resultCode, message, body);
    }

    /**
     * 생성 성공 응답
     */
    public <T> ResponseDto<T> created(final T body) {
        return buildResponse(HttpStatus.CREATED.value(), HttpStatus.CREATED.getReasonPhrase(), body);
    }

    /**
     * 내용 없는 성공 응답
     */
    public ResponseDto<Void> noContent() {
        return buildResponse(HttpStatus.NO_CONTENT.value(), HttpStatus.NO_CONTENT.getReasonPhrase(), null);
    }

    /* ===============================
     *  ERROR RESPONSE
     * =============================== */

    /**
     * 명시 코드가 없는 오류 응답에 예외 클래스명을 넣는다. 디버그 요청에서만 스택 정보를 채운다.
     */
    public <T> ResponseDto<T> error(int status, String message, Throwable th, boolean debug) {
        String path = ServletRequestUtil.getRequestURI();
        String errorCode = th == null ? "" : th.getClass().getSimpleName();

        ErrorDto errorDto = buildErrorDto(errorCode, path, th, debug);
        return buildResponse(status, message, (T) errorDto);
    }

    /**
     * 호출자가 지정한 오류 코드와 현재 요청 URI를 공통 봉투에 넣는다. 스택 포함 여부는 debug로 제어한다.
     */
    public <T> ResponseDto<T> error(int status, String message, String errorCode, Throwable th, boolean debug) {
        String path = ServletRequestUtil.getRequestURI();

        ErrorDto errorDto = buildErrorDto(errorCode, path, th, debug);
        return buildResponse(status, message, (T) errorDto);
    }

    /* ===============================
     *  PRIVATE CORE
     * =============================== */

    // 공통 응답 메타데이터와 본문을 묶는다. 서블릿 요청 컨텍스트가 없는 호출의 GUID는 null로 남는다.
    private <T> ResponseDto<T> buildResponse(Integer resultCode, String message, final T body) {
        RequestContextDto contextVo = ServletRequestUtil.getServletRequestContextVo();
        String guid = contextVo != null ? contextVo.getGuid() : null;

        return ResponseDto.<T>builder()
                .resultCode(resultCode)
                .message(message)
                .body(body)
                .contextVo(contextVo)
                .guid(guid)
                .createDate(LocalDateTime.now())
                .build();
    }

    private ErrorDto buildErrorDto(String errorCode, String path, Throwable th, boolean debug) {
        String trace = debug ? ExceptionUtil.convertStackTrace(th) : "";
        return new ErrorDto(errorCode, path, trace);
    }
}
