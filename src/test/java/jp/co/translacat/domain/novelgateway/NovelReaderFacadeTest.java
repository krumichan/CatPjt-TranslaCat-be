package jp.co.translacat.domain.novelgateway;

import jp.co.translacat.infrastructure.novel.client.NovelGatewayException;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.global.security.UserPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class NovelReaderFacadeTest {
    @Test
    void acceptsOnlyOpeningQwenFollowUps() {
        var request = new NovelReaderCommandService.AudioRequest(
                "r1", "s2", "ja", 0, "ko", "qwen-prepared-02", 0, null, "s1");
        assertThat(request.afterSegmentId()).isEqualTo("s1");
        assertThat(new NovelReaderCommandService.AudioRequest(
                "r1", "s2", "ja", 0, "ko", "qwen-prepared-02", 0, null).afterSegmentId()).isNull();

        assertThatThrownBy(() -> new NovelReaderCommandService.AudioRequest(
                "r1", "s2", "ja", 0, "ko", "marin", null, null, "s1"))
                .isInstanceOf(NovelGatewayException.class);
        assertThatThrownBy(() -> new NovelReaderCommandService.AudioRequest(
                "r1", "s2", "ja", 1, "ko", "qwen-prepared-02", 0, null, "s1"))
                .isInstanceOf(NovelGatewayException.class);
    }

    private final NovelReaderQueryService queries = mock(NovelReaderQueryService.class);
    private final NovelReaderCommandService commands = mock(NovelReaderCommandService.class);
    private final NovelReaderFacade facade = new NovelReaderFacade(queries, commands);
    private final NovelReaderAddress address = new NovelReaderAddress("syosyetu", "n1234ab", "1");

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    // 관리자 인증에 연결된 사용자 ID만 내부 조회에 전달된다.
    @Test
    void onlyVerifiedAdministratorIdentityReachesService() {
        // 준비
        var user = new User();
        user.setId(12L);
        user.setAuthority(Role.ADMIN);
        var principal = new UserPrincipal(user);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));

        // 보안 컨텍스트를 설정한 뒤 회차를 읽고 조회에는 현재 계정만 쓰이는지 확인한다.
        facade.reader(address);
        verify(queries).reader(12L, address);
        verifyNoInteractions(commands);
    }

    // 익명 또는 사용자 엔티티가 없는 인증으로는 소설 내부 요청을 위임하지 않아야 한다.
    @Test
    void anonymousAndForgedPrincipalNeverReachInternalService() {
        // 준비 및 실행: 헤더/문자열 기반 이름만으로 내부 주체를 만들지 않는다.
        assertThatThrownBy(() -> facade.reader(address)).hasMessage("NOVEL_NOT_FOUND");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken("12", null,
                java.util.List.of(
                        new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN"))));

        // 검증
        assertThatThrownBy(() -> facade.reader(address)).hasMessage("NOVEL_NOT_FOUND");
        // 양쪽 거부 응답 이후 조회·명령 대역이 모두 호출되지 않았는지 확인한다.
        verifyNoInteractions(queries, commands);
    }

    // 회차 주소, 음성 부분 번호와 번역 재실행 키의 형식 계약을 지키지 않는 입력은 생성 단계에서 거부한다.
    @Test
    void unsafePathsAndInvalidPaidCommandsAreRejected() {
        // 실행 및 검증
        assertThatThrownBy(() -> new NovelReaderAddress("syosyetu", "..", "https://private"))
                .hasMessage("NOVEL_REQUEST_INVALID");
        assertThatThrownBy(() -> new NovelReaderCommandService.AudioRequest("r1", "s1", "ko", -1))
                .hasMessage("NOVEL_REQUEST_INVALID");
        assertThatThrownBy(() -> new NovelReaderCommandService.TranslationStart("r1", "", false))
                .hasMessage("NOVEL_REQUEST_INVALID");
    }

    // 취소를 실행하려면 검증된 관리자가 필요하며 허용되면 조회 없이 취소 명령을 호출한다.
    @Test
    void cancellationRequiresTheVerifiedActor() {
        // 준비 및 실행: 익명 취소는 내부 명령까지 도달하지 않는다.
        assertThatThrownBy(() -> facade.cancel(address, "job_1")).hasMessage("NOVEL_NOT_FOUND");
        verifyNoInteractions(commands);

        // 익명 요청의 미위임을 먼저 확인한 뒤 실제 관리자 주체로 같은 작업을 요청한다.
        var user = new User();
        user.setId(12L);
        user.setAuthority(Role.ADMIN);
        var principal = new UserPrincipal(user);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));

        // 실행 및 검증
        facade.cancel(address, "job_1");
        verify(commands).cancel(12L, address, "job_1");
        verifyNoInteractions(queries);
    }
}
