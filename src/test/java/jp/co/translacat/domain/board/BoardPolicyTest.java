package jp.co.translacat.domain.board;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static jp.co.translacat.domain.board.BoardDtos.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class BoardPolicyTest {
    private static final Forum DEFAULT_MEMBER = new Forum("MEMBER", Board.MEMBER, null);
    private static final Forum ADMIN_FORUM = new Forum("6de16b20-bb1e-4303-adec-0119624b28f7", Board.ADMIN, "Staff");
    private static final Forum ANONYMOUS_FORUM = new Forum(
            "dce4003e-c41b-4977-84ec-0a39558d0fab", Board.ANONYMOUS, "Anonymous");

    private final BoardRepository repository = mock(BoardRepository.class);
    private final BoardPostRepository postRepository = mock(BoardPostRepository.class);
    private final BoardForumRepository forums = mock(BoardForumRepository.class);
    private final BoardAccess access = mock(BoardAccess.class);
    private final BoardAttachments attachments = mock(BoardAttachments.class);
    private final BoardTranslation translation = mock(BoardTranslation.class);
    private final BoardService service =
            new BoardService(repository, postRepository, forums, access, attachments, translation, mock(JdbcTemplate.class));

    @Test
    void memberAndAnonymousFileLimitsAreDecimalMb() {
        // 실행 및 검증
        for (Board board : List.of(Board.MEMBER, Board.ANONYMOUS)) {
            assertThat(BoardAttachments.partBytes(board, 30_000_000)).isPositive();
            assertThatThrownBy(() -> BoardAttachments.partBytes(board, 30_000_001))
                    .isInstanceOf(BoardException.class)
                    .hasMessage("BOARD_INVALID_INPUT");
        }
    }

    // 허용 최대 관리자 첨부가 10,000개 이하의 유효 크기 파트로 나뉘며 최대값 바로 위를 거절하는지 검증한다.
    @Test
    void partitioningSupportsTheR2MaximumInAtMostTenThousandParts() {
        // 준비
        long bytes = (5L << 40) - (5L << 30);

        // 서비스의 파트 크기로 실제 조각 개수를 다시 계산한 뒤 상한과 조각 규칙을 함께 검사한다.
        long perPart = BoardAttachments.partBytes(Board.ADMIN, bytes);
        long count = (bytes + perPart - 1) / perPart;

        // 검증
        assertThat(count).isLessThanOrEqualTo(10_000);
        assertThat(perPart).isBetween(5L << 20, (5L << 30) - (5L << 20));
        assertThatThrownBy(() -> BoardAttachments.partBytes(Board.ADMIN, bytes + 1)).isInstanceOf(BoardException.class);
    }

    // 잠긴 글에서 본문·제목·작성자·집계·첨부를 숨기며 번역기와 첨부 서명 서비스에 접근하지 않는지 검증한다.
    @Test
    void lockedPostNeverReturnsRawContentOrStartsTranslationOrDownload() {
        // 준비
        var reader = new BoardAccess.Reader(7, "login");
        var row = row(null, null, "hash");
        when(repository.post(ADMIN_FORUM, row.id(), false)).thenReturn(row);
        doThrow(BoardException.locked()).when(access).requireUnlocked(reader, row);

        // 실행
        Entry result = service.post(ADMIN_FORUM, reader, row.id(), Locale.en);

        // 검증
        assertThat(result.locked()).isTrue();
        assertThat(result.title()).isNull();
        assertThat(result.content()).isNull();
        assertThat(result.author()).isNull();
        assertThat(result.viewCount()).isNull();
        assertThat(result.reactions()).isNull();
        assertThat(result.attachments()).isEmpty();
        assertThatThrownBy(() -> service.download(ADMIN_FORUM, reader, row.id(), UUID.randomUUID()))
                .hasMessage("BOARD_LOCKED");
        verifyNoInteractions(translation, attachments);
    }

    // 잠긴 글의 열람·투표 요청은 열람 경계에서 종료돼 게시글 집계 저장소를 호출하지 않는지 검증한다.
    @Test
    void lockedPostRejectsViewsAndVotesBeforeWriting() {
        // 준비: 비밀번호를 입력하지 않은 세션이 게시글 조회와 투표를 시도한다.
        var reader = new BoardAccess.Reader(7, "login");
        var post = row(null, null, "locked");
        when(repository.post(DEFAULT_MEMBER, post.id(), true)).thenReturn(post);
        doThrow(BoardException.locked()).when(access).requireUnlocked(reader, post);

        // 실행과 검증: 두 요청은 같은 열람 경계에서 거절되고 집계 저장소를 호출하지 않는다.
        assertThatThrownBy(() -> service.recordView(DEFAULT_MEMBER, reader, post.id()))
                .hasMessage("BOARD_LOCKED");
        assertThatThrownBy(() -> service.vote(DEFAULT_MEMBER, reader, post.id(), Reaction.LIKE))
                .hasMessage("BOARD_LOCKED");
        verifyNoInteractions(postRepository);
    }

    // 작성자가 자신의 글을 열람하면 기존 누적 조회수만 반환하고 기록 저장소에 쓰지 않는지 검증한다.
    @Test
    void authorViewsDoNotIncreaseTheCount() {
        // 준비: 자신의 게시글을 열람한다.
        var reader = new BoardAccess.Reader(7, "login");
        var post = row(null, null, null);
        when(repository.post(DEFAULT_MEMBER, post.id(), true)).thenReturn(post);
        when(repository.post(DEFAULT_MEMBER, post.id(), false)).thenReturn(post);

        // 작성자와 요청 계정이 같은 상태로 일반 열람 진입점을 호출한다.
        long views = service.recordView(DEFAULT_MEMBER, reader, post.id());

        // 검증: 현재 조회수를 그대로 반환한다.
        assertThat(views).isEqualTo(post.viewCount());
        verifyNoInteractions(postRepository);
    }

    // 관리자 유형에 새 카테고리를 만들려 하면 게시판 저장소를 부르기 전에 입력 오류가 발생하는지 검증한다.
    @Test
    void adminGroupDoesNotAcceptNewCategories() {
        // 준비: 관리자만 쓸 수 있는 게시판 개설 경로가 호출된다고 가정한다.
        var manager = new BoardAccess.Reader(7, "login");
        var request = new ForumWrite("Internal topics", Board.ADMIN);

        // 실행 및 검증: 기존 관리자 글은 유지하고 새 하위 카테고리 추가를 막는다.
        assertThatThrownBy(() -> service.createForum(manager, request))
                .hasMessage("BOARD_INVALID_INPUT");
        verifyNoInteractions(forums);
    }

    // 인기 정렬이 요청한 관리자 게시판과 서버 페이지 범위를 저장소에 전달하며 다른 게시판을 함께 검색하지 않는지 검증한다.
    @Test
    void popularOrderUsesTheRequestedAdminForum() {
        // 준비: 권한을 확인한 관리자가 관리자 게시판의 인기글을 요청한다.
        var reader = new BoardAccess.Reader(7, "login");
        var item = row(null, null, null);
        when(repository.posts(ADMIN_FORUM, Sort.POPULAR, 0, 21)).thenReturn(List.of(item));
        when(translation.read(item, Locale.ko)).thenReturn(new BoardTranslation.Result(null, null, false));

        // 실행
        Page result = service.posts(ADMIN_FORUM, reader, Locale.ko, 0, Sort.POPULAR);

        // 검증: 같은 유형의 다른 게시판을 검색하지 않는다.
        assertThat(result.items()).extracting(Entry::id).containsExactly(item.id());
        verify(repository).posts(ADMIN_FORUM, Sort.POPULAR, 0, 21);
        verifyNoMoreInteractions(repository);
    }

    // 하위 댓글 비밀번호를 직접 보내도 잠긴 상위 댓글을 건너뛸 수 없고 잠금 해제 기록을 생성하지 않는지 검증한다.
    @Test
    void lockedParentPreventsDirectReplyUnlock() {
        // 공개 루트 아래 잠긴 부모와 그 답글을 연결해 하위 항목만 지정하는 요청을 구성한다.
        var reader = new BoardAccess.Reader(7, "login");
        var post = row(null, null, null);
        var parent = row(post.id(), post.id(), "hash-a");
        var reply = row(post.id(), parent.id(), "hash-b");
        when(repository.post(ANONYMOUS_FORUM, post.id(), true)).thenReturn(post);
        when(repository.reply(post.id(), reply.id())).thenReturn(reply);
        when(repository.reply(post.id(), parent.id())).thenReturn(parent);
        doThrow(BoardException.locked()).when(access).requireUnlocked(reader, parent);

        // 실행 및 검증
        assertThatThrownBy(
                () -> service.unlock(ANONYMOUS_FORUM, reader, post.id(), reply.id(), new Unlock("personal password")))
                .hasMessage("BOARD_LOCKED");
        verify(access, never()).unlock(any(), any(), any());
    }

    // 익명 게시판에서 열람이 가능한 글이어도 작성자 이름은 응답에서 가려지는지 검증한다.
    @Test
    void anonymousContentDoesNotReturnTheAuthorsName() {
        // 준비
        var reader = new BoardAccess.Reader(22, "login");
        var row = row(null, null, null);
        when(repository.post(ANONYMOUS_FORUM, row.id(), false)).thenReturn(row);
        when(access.unlocked(reader, row)).thenReturn(true);
        when(translation.read(row, Locale.ja)).thenReturn(new BoardTranslation.Result(null, null, true));

        // 실행
        Entry result = service.post(ANONYMOUS_FORUM, reader, row.id(), Locale.ja);

        // 검증
        assertThat(result.author()).isNull();
        assertThat(result.mine()).isFalse();
        assertThat(result.content()).isEqualTo("sensitive content");
        assertThat(result.translating()).isTrue();
    }

    // 잠금 여부와 댓글 계층을 지정할 수 있는 게시글 데이터를 만든다.
    private static BoardRepository.EntryRow row(UUID root, UUID parent, String secret) {
        return new BoardRepository.EntryRow(UUID.randomUUID(), root, parent, 7, "author", "private title",
                "sensitive content", secret, 1, Instant.EPOCH, Instant.EPOCH, 4);
    }
}
