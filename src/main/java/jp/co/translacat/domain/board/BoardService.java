package jp.co.translacat.domain.board;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jp.co.translacat.domain.user.deletion.UserAccountWriteFence;
import jp.co.translacat.domain.user.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

import static jp.co.translacat.domain.board.BoardDtos.*;

@Service
@RequiredArgsConstructor
@Transactional
class BoardService {
    private static final int PAGE_SIZE = 20;
    private static final int MAX_REPLY_DEPTH = 8;

    private final BoardRepository entries;
    private final BoardPostRepository posts;
    private final BoardForumRepository forums;
    private final BoardAccess access;
    private final BoardAttachments attachments;
    private final BoardTranslation translation;
    private final JdbcTemplate jdbc;
    @PersistenceContext private EntityManager entities;

    // 지정 게시판의 글을 정해진 기준으로 페이지 조회한다. 비밀 글은 목록에 제한된 표시만 반환한다.
    Page posts(Forum forum, BoardAccess.Reader reader, Locale locale, int page, Sort sort) {
        List<BoardRepository.EntryRow> rows = entries.posts(forum, sort, offset(page), PAGE_SIZE + 1);

        // 한 건 더 조회한 결과는 다음 페이지 판단에만 사용하고, 공개할 항목을 변환한다.
        List<Entry> items = rows.stream()
                .limit(PAGE_SIZE)
                .map(row -> row.passwordHash() == null
                        ? visible(forum.type(), reader, row, true, locale)
                        : locked(row))
                .toList();
        return new Page(items, rows.size() > PAGE_SIZE);
    }

    // 상세 조회는 읽기만 수행하고 실제 열람은 별도 요청에서 집계한다.
    Entry post(Forum forum, BoardAccess.Reader reader, UUID post, Locale locale) {
        var row = entries.post(forum, post, false);
        return access.unlocked(reader, row) ? visible(forum.type(), reader, row, false, locale) : locked(row);
    }

    // 해당 글의 열람 권한을 확인한 뒤 조회수를 기록한다. 작성자 본인은 현재 누적값만 읽는다.
    long recordView(Forum forum, BoardAccess.Reader reader, UUID post) {
        var row = entries.post(forum, post, true);
        access.requireUnlocked(reader, row);
        if (row.authorId() == reader.id()) {
            return entries.post(forum, post, false).viewCount();
        }

        // 작성자 예외를 처리한 뒤 활성 계정에서만 열람 행을 갱신한다.
        lockAuthor(reader);
        return posts.recordView(post, reader.id());
    }

    // 해당 게시판 글을 잠그고 현재 세션의 열람 및 계정 상태를 확인한 뒤 투표와 최신 집계를 반환한다.
    Reactions vote(Forum forum, BoardAccess.Reader reader, UUID post, Reaction reaction) {
        var row = entries.post(forum, post, true);
        access.requireUnlocked(reader, row);
        lockAuthor(reader);

        // 권한이 유효한 경우에만 새 선택을 기록하고 같은 트랜잭션에서 최신 합계를 다시 읽는다.
        posts.setVote(post, reader.id(), reaction);
        return posts.reactions(post, reader.id());
    }

    // 새 카테고리는 일반과 익명 그룹에만 추가할 수 있다.
    Forum createForum(BoardAccess.Reader reader, ForumWrite request) {
        if (request.type() == Board.ADMIN) {
            throw BoardException.invalid();
        }

        // 계정의 쓰기 가능 여부를 확인한 뒤 선택한 그룹에 카테고리를 저장한다.
        lockAuthor(reader);
        String name = request.name().strip();
        if (name.isBlank()) {
            throw BoardException.invalid();
        }

        return forums.create(request.type(), name);
    }

    // 소유 게시판의 본문과 상위 댓글의 열람을 검사한 뒤 요청 깊이의 화면 표시용 댓글 페이지를 반환한다.
    Page replies(Forum forum, BoardAccess.Reader reader, UUID post, UUID parent, Locale locale, int page) {
        var root = entries.post(forum, post, false);
        access.requireUnlocked(reader, root);
        if (parent != null) {
            // 비밀 댓글의 답글은 상위 댓글까지 확인한 사용자에게만 반환한다.
            requireThread(reader, root, entries.reply(post, parent));
        }

        // 부모의 드러남 여부를 확인한 뒤 현재 레벨을 조회하고 댓글별 잠금 표시는 각각 계산한다.
        List<BoardRepository.EntryRow> rows =
                entries.replies(parent == null ? post : parent, offset(page), PAGE_SIZE + 1);
        List<Entry> items = rows.stream()
                .limit(PAGE_SIZE)
                .map(row -> access.unlocked(reader, row)
                        ? visible(forum.type(), reader, row, false, locale)
                        : locked(row))
                .toList();
        return new Page(items, rows.size() > PAGE_SIZE);
    }

    // 현재 게시판의 새 글과 첨부 참조를 같은 트랜잭션에서 저장한다.
    Created createPost(Forum forum, BoardAccess.Reader reader, Write request) {
        lockAuthor(reader);
        String title = requiredTitle(request.title());
        String hash = access.passwordHash(request.password());

        // 첨부 연결을 글 생성과 함께 커밋한다.
        UUID id = entries.insert(forum, reader.id(), null, null, title, request.content(), hash);
        attachments.attach(forum, reader.id(), id, request.attachments());
        return new Created(id);
    }

    // 현재 게시판의 글이나 댓글에 새 답글을 저장한다.
    Created createReply(Forum forum, BoardAccess.Reader reader, UUID post, UUID parent, Write request) {
        // 수정과 답글 작성이 겹칠 때 현재 글을 먼저 잠근 뒤 작성 계정을 확인한다.
        var root = entries.post(forum, post, true);
        lockAuthor(reader);
        access.requireUnlocked(reader, root);

        // 상위 댓글이 잠긴 경우 답글 작성도 그 댓글의 열람 권한을 요구한다.
        if (parent != null && requireThread(reader, root, entries.reply(post, parent)) >= MAX_REPLY_DEPTH) {
            throw BoardException.invalid();
        }
        requireReplyFields(request);

        String hash = access.passwordHash(request.password());
        UUID id =
                entries.insert(forum, reader.id(), post, parent == null ? post : parent, null, request.content(), hash);
        return new Created(id);
    }

    // 현재 게시판에서 작성자와 상위 글의 열람 권한을 확인하고 수정한다.
    Created update(Forum forum, BoardAccess.Reader reader, UUID post, UUID reply, Write request) {
        // 수정과 답글 작성이 겹칠 때 현재 글을 먼저 잠근 뒤 작성 계정을 확인한다.
        var root = entries.post(forum, post, true);
        lockAuthor(reader);
        var row = reply == null ? root : entries.reply(post, reply);

        // 작성자도 비밀 콘텐츠를 열어야 수정할 수 있다.
        requireOwner(reader, row);
        requireThread(reader, root, row);
        if (reply != null) {
            requireReplyFields(request);
        }

        String title = reply == null ? requiredTitle(request.title()) : null;
        String hash = access.passwordHash(request.password());
        entries.update(row, title, request.content(), hash);
        attachments.attach(forum, reader.id(), row.id(), request.attachments());
        return new Created(row.id());
    }

    // 게시글을 지울 때 댓글 계층과 게시글 전용 집계도 함께 지운다.
    boolean delete(Forum forum, BoardAccess.Reader reader, UUID post, UUID reply) {
        // 수정과 답글 작성이 겹칠 때 현재 글을 먼저 잠근 뒤 작성 계정을 확인한다.
        var root = entries.post(forum, post, true);
        lockAuthor(reader);
        var row = reply == null ? root : entries.reply(post, reply);

        // 비밀 댓글을 포함한 하위 스레드는 상위 글·댓글과 함께 제거한다.
        requireOwner(reader, row);
        requireThread(reader, root, row);
        if (reply == null) {
            attachments.remove(post);
            posts.delete(post);
        }
        entries.delete(row);
        return true;
    }

    // 현재 게시판의 글이나 댓글에 대해 로그인 세션의 잠금을 해제한다.
    boolean unlock(Forum forum, BoardAccess.Reader reader, UUID post, UUID reply, Unlock request) {
        var root = entries.post(forum, post, true);
        if (reply == null) {
            access.unlock(reader, root, request.password());
            return true;
        }

        // 답글 자신의 비밀번호를 검사하기 전에 게시글과 부모 댓글을 확인한다.
        access.requireUnlocked(reader, root);
        var row = entries.reply(post, reply);
        if (!post.equals(row.parent())) {
            requireThread(reader, root, entries.reply(post, row.parent()));
        }
        access.unlock(reader, row, request.password());
        return true;
    }

    // 현재 게시판 글의 열람 권한을 확인하고 그 글에 연결된 첨부 하나의 서명 URL을 반환한다.
    @Transactional(readOnly = true)
    SignedUrl download(Forum forum, BoardAccess.Reader reader, UUID post, UUID attachment) {
        var root = entries.post(forum, post, false);
        access.requireUnlocked(reader, root);

        // 본문을 열 수 있는 세션에 대해서만 저장소 서명 URL 생성을 요청한다.
        return attachments.download(post, attachment);
    }

    @Scheduled(fixedDelayString = "${translacat.board.unlock-cleanup.interval-ms:60000}", initialDelayString = "60000")
    void cleanExpiredUnlocks() {
        jdbc.update("DELETE FROM board_unlock WHERE expires_at <= UTC_TIMESTAMP(6) LIMIT 1000");
    }

    // 누적 조회수는 유지하고 개인별 열람 시각만 만료한다.
    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    void cleanExpiredViews() {
        posts.deleteExpiredViews();
    }

    // 루트와 부모 체인 전체의 열람을 확인하고 현재 깊이를 반환한다. 비밀·단절·허용 깊이를 넘은 체인은 거절한다.
    private int requireThread(BoardAccess.Reader reader, BoardRepository.EntryRow post, BoardRepository.EntryRow row) {
        access.requireUnlocked(reader, post);
        int depth = 0;

        // 부모 체인 전체를 순회해 숨겨진 상위 댓글을 건너뛰는 요청을 거절한다.
        while (!row.id().equals(post.id())) {
            if (++depth > MAX_REPLY_DEPTH || row.parent() == null) {
                throw BoardException.missing();
            }
            access.requireUnlocked(reader, row);
            if (row.parent().equals(post.id())) {
                break;
            }
            row = entries.reply(post.id(), row.parent());
        }

        return depth;
    }

    // 열람 가능한 글에만 집계를 추가하고 내 투표는 글 상세에서 반환한다.
    private Entry visible(
            Board board, BoardAccess.Reader reader, BoardRepository.EntryRow row, boolean summary, Locale locale) {
        // 익명 작성자의 식별자는 API 응답에 포함하지 않는다.
        String author = board == Board.ANONYMOUS ? null : row.author();
        var translated =
                locale == null ? new BoardTranslation.Result(null, null, false) : translation.read(row, locale);
        boolean post = row.parent() == null;

        return new Entry(row.id(), false, row.passwordHash() != null, row.authorId() == reader.id(), author,
                row.createdAt(), row.updatedAt(), row.title(), summary ? null : row.content(), translated.title(),
                summary ? null : translated.content(), translated.translating(),
                !summary && post ? attachments.list(row.id()) : List.of(),
                post ? row.viewCount() : null, !summary && post ? posts.reactions(row.id(), reader.id()) : null);
    }

    // 잠긴 목록과 상세에는 본문과 집계를 포함하지 않는다.
    private static Entry locked(BoardRepository.EntryRow row) {
        return new Entry(row.id(), true, true, false, null, row.createdAt(), row.updatedAt(), null, null, null, null,
                false, List.of(), null, null);
    }

    private void lockAuthor(BoardAccess.Reader reader) {
        UserAccountWriteFence.lock(entities, entities.find(User.class, reader.id()));
    }

    private static void requireOwner(BoardAccess.Reader reader, BoardRepository.EntryRow row) {
        if (row.authorId() != reader.id()) {
            throw BoardException.missing();
        }
    }

    private static String requiredTitle(String title) {
        if (title == null || title.isBlank()) {
            throw BoardException.invalid();
        }
        return title.strip();
    }

    // 제목과 첨부는 게시글에만 허용한다.
    private static void requireReplyFields(Write request) {
        if (request.title() != null || (request.attachments() != null && !request.attachments().isEmpty())) {
            throw BoardException.invalid();
        }
    }

    private static int offset(int page) {
        if (page < 0 || page > Integer.MAX_VALUE / PAGE_SIZE) {
            throw BoardException.invalid();
        }
        return page * PAGE_SIZE;
    }
}
