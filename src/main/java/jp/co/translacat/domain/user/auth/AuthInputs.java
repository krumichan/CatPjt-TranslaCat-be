package jp.co.translacat.domain.user.auth;

import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.regex.Pattern;

public final class AuthInputs {
    private static final Pattern EMAIL =
            Pattern.compile("^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?"
                    + "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)+$");

    private AuthInputs() {
    }

    /**
     * 인증과 계정 검색에 공통으로 사용할 주소를 반환한다. 공급자별 별칭은 입력에 포함된 그대로 보존한다.
     * @param value 사용자가 제공한 이메일
     * @return 앞뒤 공백을 제거한 소문자 주소
     * @throws AuthException 이메일 형식 또는 길이가 허용되지 않는 경우
     */
    public static String normalizeEmail(String value) {
        // 공백/대소문자만 정규화한다. Gmail의 점과 +별칭을 지워 다른 주소를 합치지 않는다.
        String email = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);

        // 주소 구조를 확인한 다음 앞부분을 참조해 비어 있거나 비정상적인 구분자를 안전하게 거부한다.
        int at = email.indexOf('@');
        if (email.length() > 254
                || at < 1
                || at > 64
                || !EMAIL.matcher(email).matches()
                || email.startsWith(".")
                || email.charAt(at - 1) == '.'
                || email.substring(0, at).contains("..")) {
            throw invalid("AUTH_EMAIL_INVALID", "올바른 이메일 주소를 입력해주세요.");
        }
        return email;
    }

    /**
     * 새 비밀번호의 최소 길이와 BCrypt 입력 한도를 확인한다.
     * @param password 원문을 그대로 전달할 새 비밀번호
     * @throws AuthException 비어 있거나 최소 길이 또는 UTF-8 한도를 위반한 경우
     */
    public static void validatePassword(String password) {
        // BCrypt의 입력 한도는 문자 수가 아닌 UTF-8 바이트 수로 검사한다. 비밀번호는 trim하지 않는다.
        if (password == null || password.isBlank() || password.length() < 8
                || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw invalid("AUTH_PASSWORD_INVALID", "비밀번호는 8자 이상, UTF-8 기준 72바이트 이하로 입력해주세요.");
        }
    }

    /**
     * 닉네임에서 앞뒤 공백을 걷어내 저장 가능한 표기인지 검사한다.
     * @param value 사용자가 입력한 닉네임
     * @return 정규화한 닉네임
     * @throws AuthException 정규화 후 비어 있거나 30자를 초과하는 경우
     */
    public static String validateNickname(String value) {
        String nickname = value == null ? "" : value.trim();
        if (nickname.isEmpty() || nickname.length() > 30) {
            throw invalid("AUTH_NICKNAME_INVALID", "닉네임은 1자 이상 30자 이하로 입력해주세요.");
        }
        return nickname;
    }

    /**
     * UTC 기준으로 계정에 저장 가능한 달력 날짜를 검증한다.
     * @param value 사용자가 제공한 생년월일
     * @return 검증에 통과한 입력 날짜
     * @throws AuthException 날짜가 없거나 미래 또는 서기 1년 미만인 경우
     */
    public static LocalDate validateBirthDate(LocalDate value) {
        // 연령 제한은 별도의 제품 정책이다. 여기서는 날짜 누락과 미래 날짜만 거부한다.
        if (value == null || value.isAfter(LocalDate.now(ZoneOffset.UTC)) || value.getYear() < 1) {
            throw invalid("AUTH_BIRTH_DATE_INVALID", "올바른 생년월일을 입력해주세요.");
        }
        return value;
    }

    private static AuthException invalid(String code, String message) {
        return new AuthException(HttpStatus.BAD_REQUEST, code, message);
    }
}
