package jp.co.translacat.domain.board;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.UUID;

import static jp.co.translacat.domain.board.BoardDtos.*;

/** 게시글 행과 함께 저장되는 조회와 투표를 관리한다. */
@Repository
@RequiredArgsConstructor
class BoardPostRepository {
    private final JdbcTemplate jdbc;

    // 호출자가 게시글 행을 잠근 트랜잭션에서 하루 한 번의 조회만 누적한다.
    long recordView(UUID post, long viewer) {
        String id = post.toString();
        // 잠금 읽기로 최근에 승인된 조회를 확인해 동시 요청도 한 번만 집계한다.
        boolean countedRecently = !jdbc.queryForList("""
                SELECT viewer_id FROM board_post_view
                WHERE post_id = ? AND viewer_id = ? AND last_viewed_at > UTC_TIMESTAMP(6) - INTERVAL 1 DAY
                FOR UPDATE
                """, Long.class, id, viewer).isEmpty();
        if (!countedRecently) {
            // 최근 열람 시각과 누적 카운터는 같은 트랜잭션에서 갱신한다.
            jdbc.update("""
                    INSERT INTO board_post_view (post_id, viewer_id, last_viewed_at)
                    VALUES (?, ?, UTC_TIMESTAMP(6))
                    ON DUPLICATE KEY UPDATE last_viewed_at = UTC_TIMESTAMP(6)
                    """, id, viewer);
            jdbc.update("""
                    INSERT INTO board_post_meta (post_id, view_count) VALUES (?, 1)
                    ON DUPLICATE KEY UPDATE view_count = view_count + 1
                    """, id);
        }
        return jdbc.queryForObject("""
                SELECT COALESCE((SELECT view_count FROM board_post_meta WHERE post_id = ?), 0)
                """, Long.class, id);
    }

    // 게시글의 찬성·반대 합계와 요청 계정의 선택만 반환한다. 선택 행이 없으면 NONE으로 표시한다.
    Reactions reactions(UUID post, long voter) {
        return jdbc.queryForObject("""
                SELECT COUNT(CASE WHEN reaction = 'LIKE' THEN 1 END) AS likes,
                       COUNT(CASE WHEN reaction = 'DISLIKE' THEN 1 END) AS dislikes,
                       MAX(CASE WHEN voter_id = ? THEN reaction END) AS mine
                FROM board_post_vote WHERE post_id = ?
                """, (row, index) -> {
                    String mine = row.getString("mine");
                    return new Reactions(row.getLong("likes"), row.getLong("dislikes"),
                            mine == null ? Reaction.NONE : Reaction.valueOf(mine));
                }, voter, post.toString());
    }

    // 게시글과 계정의 선택을 지정 값으로 맞춘다. NONE은 삭제하고 같은 값의 반복 전송은 토글하지 않는다.
    void setVote(UUID post, long voter, Reaction reaction) {
        if (reaction == Reaction.NONE) {
            jdbc.update("DELETE FROM board_post_vote WHERE post_id = ? AND voter_id = ?", post.toString(), voter);
            return;
        }

        // 한 계정의 기존 선택을 변경하거나 처음 받은 선택을 한 SQL로 기록한다.
        jdbc.update("""
                INSERT INTO board_post_vote (post_id, voter_id, reaction) VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE reaction = ?
                """, post.toString(), voter, reaction.name(), reaction.name());
    }

    // 게시글 삭제 트랜잭션 안에서 해당 글의 개인 열람·투표 및 집계 메타데이터를 정리한다.
    void delete(UUID post) {
        jdbc.update("DELETE FROM board_post_view WHERE post_id = ?", post.toString());
        jdbc.update("DELETE FROM board_post_vote WHERE post_id = ?", post.toString());
        jdbc.update("DELETE FROM board_post_meta WHERE post_id = ?", post.toString());
    }

    // 인기 집계 기간을 지난 계정별 열람 정보는 작은 배치로 정리한다.
    void deleteExpiredViews() {
        jdbc.update("""
                DELETE FROM board_post_view WHERE last_viewed_at < UTC_TIMESTAMP(6) - INTERVAL 7 DAY LIMIT 1000
                """);
    }
}
