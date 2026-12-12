package jp.co.translacat.domain.board;

import jp.co.translacat.domain.user.auth.AuthAttemptLimiter;
import jp.co.translacat.domain.user.entity.User;
import jp.co.translacat.domain.user.enums.Role;
import jp.co.translacat.global.security.JWTService;
import jp.co.translacat.global.security.UserPrincipal;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.Instant;
import java.util.UUID;

import static jp.co.translacat.domain.board.BoardDtos.Board;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class BoardAccessTest {
    private final JWTService jwt = mock(JWTService.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private final BoardAccess access = new BoardAccess(jwt, jdbc, encoder, new AuthAttemptLimiter());

    // 현재 일반 역할인 사용자에게 관리자 게시판을 숨기며 세션 지문 계산을 위해 JWT에 접근하지 않는지 확인한다.
    @Test
    void adminBoardRequiresCurrentAdminRole() {
        // 준비
        User user = mock(User.class);
        when(user.isActiveAccount()).thenReturn(true);
        when(user.getAuthority()).thenReturn(Role.USER);

        // 실행 및 검증
        assertThatThrownBy(() -> access.reader(new UserPrincipal(user), "Bearer a", Board.ADMIN))
                .isInstanceOf(BoardException.class)
                .hasMessage("BOARD_NOT_FOUND");
        verifyNoInteractions(jwt);
    }

    // 일반 사용자는 별도 ID의 관리자 게시판 목록을 열거나 게시판을 개설할 수 없으며 처리 서비스까지 도달하지 않는지 검증한다.
    @Test
    void nonAdministratorCannotCreateOrOpenAnAdminForum() {
        // 준비: 일반 회원 세션과 별개 ID를 가진 관리자 전용 게시판을 준비한다.
        var principal = new UserPrincipal(mock(User.class));
        when(principal.user().isActiveAccount()).thenReturn(true);
        when(principal.user().getAuthority()).thenReturn(Role.USER);
        var service = mock(BoardService.class);
        var forums = mock(BoardForumRepository.class);
        var directory = new BoardDirectory(access, forums, mock(BoardRepository.class));
        var controller = new BoardController(service, access, mock(BoardAttachments.class), directory);
        String id = UUID.randomUUID().toString();
        when(forums.find(id)).thenReturn(new BoardDtos.Forum(id, Board.ADMIN, "Staff"));

        // 실행 및 검증: 실제 게시판 유형에서 권한을 확인하고 처리 서비스에는 도달하지 않는다.
        assertThatThrownBy(() -> controller.createForum(principal, "Bearer a",
                new BoardDtos.ForumWrite("Questions", Board.MEMBER))).hasMessage("BOARD_NOT_FOUND");
        assertThatThrownBy(() -> controller.posts(principal, "Bearer a", id, BoardDtos.Locale.ko, 0,
                BoardDtos.Sort.POPULAR)).hasMessage("BOARD_NOT_FOUND");
        verifyNoInteractions(service, jwt);
    }


    // 올바른 비밀번호가 만든 열람 권한이 항목·버전·열람자·로그인 세션에 묶여 다른 사용자나 편집 버전에서 재사용되지 않는지 검증한다.
    @Test
    void grantIsScopedToEntryViewerAndSession() {
        // 준비
        String password = "open me 2026";
        UUID id = UUID.randomUUID();
        String hash = access.passwordHash(password);
        var row = new BoardRepository.EntryRow(
                id, null, null, 7, null, "title", "body", hash, 1, Instant.EPOCH, Instant.EPOCH, 0);
        var correctSession = new BoardAccess.Reader(7, "first");
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(id.toString()), eq(7L), eq("first"), eq(1)))
                .thenReturn(true);

        // 실행 및 검증
        assertThat(hash).doesNotContain(password);
        assertThatThrownBy(() -> access.unlock(correctSession, row, "wrong password"))
                .isInstanceOf(BoardException.class)
                .hasMessage("BOARD_WRONG_PASSWORD");

        // 틀린 값의 거절을 확인한 뒤 올바른 비밀번호로 저장을 유도해 저장 범위와 읽기 검사 키를 비교한다.
        access.unlock(correctSession, row, password);
        verify(jdbc).update(anyString(), eq(id.toString()), eq(7L), eq("first"), eq(1), eq(1));
        assertThat(access.unlocked(correctSession, row)).isTrue();
        assertThat(access.unlocked(new BoardAccess.Reader(7, "second"), row)).isFalse();
        assertThat(access.unlocked(new BoardAccess.Reader(8, "first"), row)).isFalse();

        // 비밀번호가 바뀐 버전에는 이전 세션의 잠금 권한을 재사용하지 않는다.
        var edited = new BoardRepository.EntryRow(
                id, null, null, 7, null, "title", "body", hash, 2, Instant.EPOCH, Instant.EPOCH, 0);
        assertThat(access.unlocked(correctSession, edited)).isFalse();
    }

    @Test
    void rejectsPasswordsThatWouldExceedBcryptByteLimit() {
        assertThatThrownBy(() -> access.passwordHash("비".repeat(25)))
                .isInstanceOf(BoardException.class)
                .hasMessage("BOARD_INVALID_INPUT");
    }
}
