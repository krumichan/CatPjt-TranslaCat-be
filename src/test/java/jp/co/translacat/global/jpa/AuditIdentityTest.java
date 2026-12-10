package jp.co.translacat.global.jpa;

import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.global.security.UserPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AuditIdentityTest {
    private static class AuditedFixture extends BaseAuditable {
        void insert() {
            prePersist();
        }

        void update() {
            preUpdate();
        }
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    // Spring Security의 현재 스레드에 ID와 이메일을 가진 테스트 계정 주체를 등록한다.
    private void authenticate(long id, String email) {
        User user = mock(User.class);
        when(user.getId()).thenReturn(id);
        when(user.getEmail()).thenReturn(email);

        // 사용자 대역의 ID와 이메일을 채운 뒤에만 감사 콜백이 읽는 인증을 설정한다.
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(new UserPrincipal(user), null, List.of()));
    }

    // 기존 컬럼 안에 들어가는 이메일은 삽입·수정 감사 주체 양쪽에 동일하게 보존되는지 검증한다.
    @Test
    void existingShortEmailRemainsTheAuditor() {
        authenticate(12L, "qa@example.invalid");
        AuditedFixture fixture = new AuditedFixture();

        // 인증을 설정한 뒤 삽입·수정 콜백을 호출해 두 감사 필드를 각각 채운다.
        fixture.insert();
        fixture.update();
        assertThat(fixture.getCreatedBy()).isEqualTo("qa@example.invalid");
        assertThat(fixture.getUpdatedBy()).isEqualTo("qa@example.invalid");
    }

    // 이메일이 기존 컬럼보다 길면 삽입과 갱신 모두 자르지 않은 계정 ID 형식을 사용하는지 검증한다.
    @Test
    void validLongEmailUsesStableUserIdWithinExistingAuditColumn() {
        authenticate(42L, "long-but-valid-user-address-with-more-than-fifty-characters@example.invalid");
        AuditedFixture fixture = new AuditedFixture();

        // 긴 이메일 인증을 먼저 둔 뒤 두 영속 콜백의 감사 값이 동일하게 해석되는지 비교한다.
        fixture.insert();
        fixture.update();
        assertThat(fixture.getCreatedBy()).isEqualTo("USER:42");
        assertThat(fixture.getUpdatedBy()).isEqualTo("USER:42");
    }
}
