package jp.co.translacat.domain.board;

import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static jp.co.translacat.domain.board.BoardDtos.Board;
import static jp.co.translacat.domain.board.BoardDtos.Forum;

/** 기존 기본 게시판과 관리자가 개설한 독립 게시판의 이름·유형을 조회한다. */
@Repository
@RequiredArgsConstructor
class BoardForumRepository {
    private static final List<Board> DEFAULT_TYPES = List.of(Board.MEMBER, Board.ANONYMOUS, Board.ADMIN);
    private static final RowMapper<Forum> FORUM =
            (row, index) -> new Forum(
                    row.getString("id"), Board.valueOf(row.getString("board")), row.getString("name"));

    private final JdbcTemplate jdbc;

    // 현재 권한에서 보이는 기본 게시판을 먼저 반환하고 별도 게시판은 이름·ID 순으로 덧붙인다.
    List<Forum> list(boolean admin) {
        List<Forum> visible = new ArrayList<>();
        for (Board type : DEFAULT_TYPES) {
            if (type != Board.ADMIN || admin) {
                visible.add(defaultForum(type));
            }
        }

        // 기본 항목을 채운 뒤 DB의 관리 영역을 동일 권한으로 필터링한다.
        visible.addAll(jdbc.query("""
                SELECT id, board, name FROM board_forum
                WHERE board <> 'ADMIN' OR ?
                ORDER BY name, id
                """, FORUM, admin));
        return visible;
    }

    // 기본 게시판 ID를 우선 해석한 뒤 자체 게시판 ID를 DB에서 조회한다. 해당 항목이 없으면 조회 오류다.
    Forum find(String id) {
        for (Board type : DEFAULT_TYPES) {
            if (type.name().equals(id)) {
                return defaultForum(type);
            }
        }

        // 기본 게시판이 아니면 DB 조회 전에 생성 ID 길이를 검사한다.
        if (id.length() != 36) {
            throw BoardException.missing();
        }

        return jdbc.query("SELECT id, board, name FROM board_forum WHERE id = ?", FORUM, id)
                .stream()
                .findFirst()
                .orElseThrow(BoardException::missing);
    }

    // 새 게시판 ID를 만들어 저장한다. 같은 유형의 중복 이름은 게시판 충돌 코드로 변환한다.
    Forum create(Board type, String name) {
        String id = UUID.randomUUID().toString();
        try {
            jdbc.update("INSERT INTO board_forum (id, board, name) VALUES (?, ?, ?)", id, type.name(), name);
        } catch (DuplicateKeyException conflict) {
            throw BoardException.duplicateForum();
        }

        return new Forum(id, type, name);
    }

    private static Forum defaultForum(Board type) {
        return new Forum(type.name(), type, null);
    }
}
