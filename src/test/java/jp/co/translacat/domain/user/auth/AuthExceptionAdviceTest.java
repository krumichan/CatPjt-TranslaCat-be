package jp.co.translacat.domain.user.auth;

import jakarta.validation.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.BadCredentialsException;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class AuthExceptionAdviceTest {
    private final AuthExceptionAdvice advice = new AuthExceptionAdvice();

    // 입력 예외와 로그인 예외가 각 상태 코드를 지키면서 시크릿 원문을 응답 메시지에 포함하지 않는지 검증한다.
    @Test
    void neverReflectsRejectedPasswordOrAuthenticationDetails() {
        // 준비
        String secret = "private-password-do-not-reflect";

        // 두 예외에 같은 시험 문자열을 넣고 각 예외 처리기의 공개 응답을 얻는다.
        var invalidInput = advice.handleInput(new ConstraintViolationException(secret, Set.of()));
        var invalidLogin = advice.handleCredentials(new BadCredentialsException(secret));

        // 검증
        assertThat(invalidInput.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(invalidLogin.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(invalidInput.getBody().getMessage()).doesNotContain(secret);
        assertThat(invalidLogin.getBody().getMessage()).doesNotContain(secret);
        assertThat(invalidLogin.getBody().getBody().errorCode()).isEqualTo("AUTH_INVALID_CREDENTIALS");
    }

    // 재전송 제한을 공개 429로 내보낼 때 헤더와 본문에 같은 대기 시간을 제공하며 캐시를 막는지 검증한다.
    @Test
    void exposesStableCodeAndRetryIntervalWithoutCaching() {
        // 준비
        var failure = new AuthException(
                HttpStatus.TOO_MANY_REQUESTS, "AUTH_EMAIL_RESEND_TOO_SOON", "잠시 후 다시 시도해주세요.", 60);

        // 실행
        var response = advice.handleAuth(failure);

        // 클라이언트가 헤더와 JSON 중 어느 쪽을 읽어도 같은 대기 시간을 얻어야 한다.
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("60");
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getBody().getBody().retryAfterSeconds()).isEqualTo(60);
    }
}
