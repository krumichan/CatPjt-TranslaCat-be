package jp.co.translacat.domain.user.pushinstallation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class PushInstallationValidationTest {
    private static final String PROJECT = "11111111-1111-4111-8111-111111111111";

    // Expo 클라이언트의 두 표기에서 길이 256 payload는 받고 257 payload는 거부하는지 검증한다.
    @ParameterizedTest
    @ValueSource(strings = {"ExpoPushToken", "ExponentPushToken"})
    void token_boundary_matches_mobile_256_character_payload(String prefix) {
        // 준비 / 실행 / 검증
        var accepted = input(prefix + "[" + "x".repeat(256) + "]", 1);

        // 동일한 접두어와 생성 번호를 유지해 길이 경계만 검사한다.
        assertThatCode(() -> PushInstallationValidation.put(accepted)).doesNotThrowAnyException();
        assertThatThrownBy(() -> PushInstallationValidation.put(
                input(prefix + "[" + "x".repeat(257) + "]", 1)))
                .isInstanceOf(PushInstallationException.class);
    }

    // 토큰, 세대, 설치 증명과 프로젝트 번호의 형식 오류가 서버 입력 예외로 처리되는지 검증한다.
    @Test
    void malformed_proof_token_uuid_and_unsafe_generation_are_rejected_without_reflection() {
        // 준비 / 실행 / 검증
        for (String token :
                List.of("native-fcm-token", "ExpoPushToken[bad+character]", "ExpoPushToken[]", "ExpoPushToken[x]\n")) {
            assertThatThrownBy(() -> PushInstallationValidation.put(input(token, 1)))
                    .isInstanceOf(PushInstallationException.class);
        }

        // 정상 형식의 토큰을 사용해 최소 세대와 JavaScript 정수 최대 범위를 벗어나는 경우를 따로 확인한다.
        for (long generation : List.of(0L, -1L, 9_007_199_254_740_992L)) {
            assertThatThrownBy(() -> PushInstallationValidation.put(input("ExpoPushToken[x]", generation)))
                    .isInstanceOf(PushInstallationException.class);
        }
        assertThatThrownBy(() -> PushInstallationValidation.proof("A".repeat(64)))
                .isInstanceOf(PushInstallationException.class);
        assertThatThrownBy(() -> PushInstallationValidation.uuid(PROJECT.toUpperCase().replace("1", "A")))
                .isInstanceOf(PushInstallationException.class);
    }

    // 기본 비활성 상태, 허용된 환경·프로젝트, 지원하지 않는 설정과 10개 기기 한도를 각각 검증한다.
    @Test
    void explicit_configuration_is_closed_by_default_and_never_allows_over_ten_devices() {
        // 준비 / 실행 / 검증
        var options = new PushInstallationProperties();
        assertThatThrownBy(options::requireConfigured)
                .isInstanceOfSatisfying(PushInstallationException.class,
                        error -> assertThat(error.code()).isEqualTo("PUSH_NOT_CONFIGURED"));

        // 기본값 확인 뒤 올바른 등록 경로 하나를 열고 한도와 프로젝트 형식 오류를 한 항목씩 주입한다.
        options.setEnabled(true);
        options.setAllowedProjects(Map.of("development", List.of(PROJECT)));
        assertThatCode(() -> options.requireAllowed("development", PROJECT)).doesNotThrowAnyException();
        options.setMaximumActivePerUser(11);
        assertThatThrownBy(options::requireConfigured).isInstanceOf(PushInstallationException.class);
        options.setMaximumActivePerUser(10);
        options.setAllowedProjects(Map.of("production", List.of("not-a-real-project")));
        assertThatThrownBy(options::requireConfigured).isInstanceOf(PushInstallationException.class);
    }

    private static PushInstallationDtos.Put input(String token, long generation) {
        return new PushInstallationDtos.Put(
                "expo", token, "android", "development", PROJECT, "a".repeat(64), generation);
    }
}
