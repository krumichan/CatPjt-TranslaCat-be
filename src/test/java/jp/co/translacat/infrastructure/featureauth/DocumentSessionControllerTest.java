package jp.co.translacat.infrastructure.featureauth;

import jp.co.translacat.global.security.UserPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DocumentSessionControllerTest {
    private static final String SYNTHETIC_KEY = "synthetic_document_service_key_0001";
    private static final String ACCOUNTBOOK_KEY = "synthetic_accountbook_service_key_01";
    private final FeatureSessionController endpoint =
            new FeatureSessionController(new FeatureServiceKeys(true, SYNTHETIC_KEY, false, ""));

    /** 활성 인증 주체와 올바른 방향 키가 모두 있어야 ID만 반환한다. */
    @Test
    void requiresBothCredentialsAndPreservesLongIdentity() {
        // 준비: JavaScript의 정밀 범위를 넘는 계정 ID를 사용한다.
        var principal = mock(UserPrincipal.class);
        when(principal.getId()).thenReturn(Long.MAX_VALUE);

        // 실행: 실제 계정 인증 주체와 합성 키를 각각 제외한 요청도 검사한다.
        var accepted = endpoint.resolve(principal, SYNTHETIC_KEY);
        var noUser = endpoint.resolve(null, SYNTHETIC_KEY);
        var noService = endpoint.resolve(principal, null);
        var wrongService = endpoint.resolve(principal, "synthetic_document_service_key_0002");

        // 검증: 캐시 및 오류 응답에 계정 정보가 남지 않는다.
        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(accepted.getBody()).isEqualTo(new FeatureSessionController.SessionIdentity(Long.MAX_VALUE));
        assertThat(accepted.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(noUser.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(noService.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(wrongService.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(wrongService.getBody()).isNull();
    }

    /** 동일한 Core 세션에서 호출한 기능별로 필요한 필드만 전달한다. */
    @Test
    void scopesSessionResponsesToEachServiceKey() {
        // 준비: 문서와 가계부에 다른 합성 키를 배정하고 기존 관리자 권한을 인가한다.
        var endpoint = new FeatureSessionController(new FeatureServiceKeys(true, SYNTHETIC_KEY, true, ACCOUNTBOOK_KEY));
        var principal = mock(UserPrincipal.class);
        when(principal.getId()).thenReturn(42L);
        doReturn(List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))).when(principal).getAuthorities();

        // 실행: 같은 사용자 세션을 두 기능에서 각각 확인한다.
        var document = endpoint.resolve(principal, SYNTHETIC_KEY);
        var accountbook = endpoint.resolve(principal, ACCOUNTBOOK_KEY);

        // 검증: 문서에 역할을 보내지 않고 가계부에는 Core의 유효한 역할을 전달한다.
        assertThat(document.getBody()).isEqualTo(new FeatureSessionController.SessionIdentity(42L));
        assertThat(accountbook.getBody()).isEqualTo(new FeatureSessionController.AccountbookSessionIdentity(42L, "ROLE_ADMIN"));
        assertThatThrownBy(() -> new FeatureServiceKeys(true, SYNTHETIC_KEY, true, SYNTHETIC_KEY))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** 빈 인증 설정 또는 HTTP 헤더에 사용할 수 없는 키는 초기화에서 거부한다. */
    @Test
    void rejectsInvalidServiceKeys() {
        assertThatThrownBy(() -> new FeatureServiceKeys(true, "", false, ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FeatureServiceKeys(true, SYNTHETIC_KEY + "\r\n", false, ""))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
