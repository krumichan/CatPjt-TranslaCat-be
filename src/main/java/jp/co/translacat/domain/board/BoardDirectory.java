package jp.co.translacat.domain.board;

import jp.co.translacat.global.security.UserPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

import static jp.co.translacat.domain.board.BoardDtos.*;

/** 게시판 목록·기존 주소 조회와 게시판 유형별 열람 권한을 소유한다. */
@Service
@RequiredArgsConstructor
class BoardDirectory {
    private final BoardAccess access;
    private final BoardForumRepository forums;
    private final BoardRepository entries;

    // 세션을 확인한 뒤 현재 권한으로 열람할 수 있는 게시판만 읽는다.
    List<Forum> list(UserPrincipal principal, String authorization) {
        access.reader(principal, authorization, Board.MEMBER);
        return forums.list(access.isAdmin(principal));
    }

    // 요청한 기존 유형의 열람 자격을 확인한 뒤 글의 현재 게시판을 반환한다.
    ForumLocation location(UserPrincipal principal, String authorization, Board type, UUID post) {
        access.reader(principal, authorization, type);
        return new ForumLocation(entries.forumForPost(type, post));
    }

    // URL의 게시판을 조회하고 게시판 자체의 유형으로 현재 로그인 권한을 검증한다.
    ForumAccess forumAccess(UserPrincipal principal, String authorization, String board) {
        Forum forum = forums.find(board);
        return new ForumAccess(forum, access.reader(principal, authorization, forum.type()));
    }

    record ForumAccess(Forum forum, BoardAccess.Reader reader) {}
}
