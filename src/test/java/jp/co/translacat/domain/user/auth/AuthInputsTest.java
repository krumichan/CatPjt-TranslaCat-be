package jp.co.translacat.domain.user.auth;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.*;

class AuthInputsTest {
    // 주소 표기를 정규화하면서 점과 별칭을 보존하고 잘못된 로컬 부분과 여러 줄 주소를 거부하는지 검증한다.
    @Test
    void normalizesCaseButKeepsGmailAliasesSeparate() {
        // 앞뒤 공백과 대문자뿐 아니라 점과 +별칭이 포함된 주소를 준비한다.
        String address = "  First.Last+Cat@Gmail.com  ";

        // 실행
        String normalized = AuthInputs.normalizeEmail(address);

        // 검증
        assertThat(normalized).isEqualTo("first.last+cat@gmail.com");
        assertThatThrownBy(() -> AuthInputs.normalizeEmail("a..b@example.com")).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> AuthInputs.normalizeEmail("a@example.com\r\nBcc: x@example.com"))
                .isInstanceOf(AuthException.class);
    }

    // UTF-8 72바이트 경계와 공백을 포함한 비밀번호의 원래 길이를 검증한다.
    @Test
    void enforcesBcryptByteLimitWithoutTrimmingPasswords() {
        // 한 글자가 UTF-8 3바이트인 값으로 허용 경계와 초과 사례를 분리한다.
        String atLimit = "한".repeat(24);
        String overLimit = "한".repeat(25);

        // 실행 / 검증
        assertThatCode(() -> AuthInputs.validatePassword(atLimit)).doesNotThrowAnyException();
        assertThatCode(() -> AuthInputs.validatePassword(" short  ")).doesNotThrowAnyException();
        assertThatThrownBy(() -> AuthInputs.validatePassword(overLimit)).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> AuthInputs.validatePassword("        ")).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> AuthInputs.validatePassword("1234567")).isInstanceOf(AuthException.class);
    }

    // 닉네임의 공백 처리와 누락·미래 생년월일에 대한 입력 계약을 검증한다.
    @Test
    void requiresNicknameAndRealNonFutureBirthDate() {
        // 서비스와 같은 UTC 기준으로 오늘 허용과 내일 거부를 구분한다.
        LocalDate today = LocalDate.now(ZoneOffset.UTC);

        // 실행 / 검증
        assertThat(AuthInputs.validateNickname("  고양이  ")).isEqualTo("고양이");
        assertThat(AuthInputs.validateBirthDate(today)).isEqualTo(today);
        assertThatThrownBy(() -> AuthInputs.validateNickname(" ")).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> AuthInputs.validateNickname("x".repeat(31))).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> AuthInputs.validateBirthDate(null)).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> AuthInputs.validateBirthDate(today.plusDays(1))).isInstanceOf(AuthException.class);
    }
}
