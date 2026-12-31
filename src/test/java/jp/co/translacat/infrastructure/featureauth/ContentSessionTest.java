package jp.co.translacat.infrastructure.featureauth;

import jp.co.translacat.global.security.UserPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ContentSessionTest {
    private static final String SESSION = "synthetic_session_for_content_test_001";
    private static final String CLEANUP = "synthetic_cleanup_for_content_test_001";

    /** Content 키로 역할과 가계부 권한을 얻지 못하며 비활성 상태에서는 조회가 거부된다. */
    @Test
    void returnsOnlyOwner() {
        // 준비
        var user = mock(UserPrincipal.class);
        when(user.getId()).thenReturn(42L);
        var keys = new FeatureServiceKeys(false, "", false, "", true, SESSION, CLEANUP);
        var disabled = new FeatureServiceKeys(false, "", false, "", false, SESSION, CLEANUP);
        var endpoint = new FeatureSessionController(keys);

        // 실행 및 검증
        var reply = endpoint.resolve(user, SESSION);
        assertThat(reply.getBody()).isEqualTo(new FeatureSessionController.SessionIdentity(42));
        assertThat(reply.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(keys.isAccountbook(SESSION)).isFalse();
        assertThat(endpoint.resolve(user, CLEANUP).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(endpoint.resolve(null, SESSION).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(disabled.isContent(SESSION)).isFalse();
    }

    /** 탈퇴 전용 키가 없거나 기존 키와 혼용될 때 기동을 거부한다. */
    @Test
    void requiresDistinctKeys() {
        assertThatThrownBy(() -> new FeatureServiceKeys(false, "", false, "", true, SESSION, ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FeatureServiceKeys(true, SESSION, false, "", true, SESSION, CLEANUP))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FeatureServiceKeys(false, "", false, "", true, SESSION, SESSION))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
