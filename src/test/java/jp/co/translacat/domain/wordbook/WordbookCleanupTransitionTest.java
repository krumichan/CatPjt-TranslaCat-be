package jp.co.translacat.domain.wordbook;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 두 미설치 응답과 실제 오류를 구분하며, 원자적 이름 변경 도중의 관측만 재확인한다. */
class WordbookCleanupTransitionTest {
    // SQLState는 MySQL의 테이블 없음·열 없음·권한 오류를 구분한다.
    private static final String PRESENT = "00000";
    private static final String ABSENT = "42S02";

    // 조회 순서를 고정한다. 예상보다 많은 SQL이나 순서 변경은 실패로 처리한다.
    private static WordbookStore store(ArrayDeque<String> replies) {
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString())).thenAnswer(call -> {
            String sql = call.getArgument(0);
            String code = replies.removeFirst();
            String table = replies.size() % 2 == 1 ? "wordbook_create_request" : "wordbook_entry";
            assertThat(sql).contains("FROM " + table + " ");
            if (PRESENT.equals(code)) {
                return List.of();
            }
            throw new BadSqlGrammarException("probe", sql, new SQLException("fixture", code));
        });
        return new WordbookStore(jdbc);
    }

    // 두 표가 모두 있거나 모두 없으면 기존처럼 두 번만 읽는다.
    @Test
    void stableSchemaDoesNotRetry() {
        var installed = new ArrayDeque<>(List.of(PRESENT, PRESENT));
        var removed = new ArrayDeque<>(List.of(ABSENT, ABSENT));

        assertThat(store(installed).hasCleanupSchema()).isTrue();
        assertThat(store(removed).hasCleanupSchema()).isFalse();
        assertThat(installed).isEmpty();
        assertThat(removed).isEmpty();
    }

    // 조회 도중 함께 이동하거나 복원된 경우 두 번째로 확인된 위치를 따른다.
    @Test
    void singleRenameBetweenProbesRechecksBothTables() {
        var detach = new ArrayDeque<>(List.of(PRESENT, ABSENT, ABSENT, ABSENT));
        var restore = new ArrayDeque<>(List.of(ABSENT, PRESENT, PRESENT, PRESENT));

        assertThat(store(detach).hasCleanupSchema()).isFalse();
        assertThat(store(restore).hasCleanupSchema()).isTrue();
        assertThat(detach).isEmpty();
        assertThat(restore).isEmpty();
    }

    // 불일치가 계속되거나 관측할 때마다 바뀌면 임의로 미설치 처리하지 않는다.
    @Test
    void persistentOrAlternatingPartialSchemaFailsClosed() {
        for (var second : List.of(List.of(PRESENT, ABSENT), List.of(ABSENT, PRESENT))) {
            var replies = new ArrayDeque<>(List.of(PRESENT, ABSENT));
            replies.addAll(second);

            assertThatThrownBy(() -> store(replies).hasCleanupSchema())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Wordbook cleanup schema is incomplete");
            assertThat(replies).isEmpty();
        }
    }

    // 두 번째 대조에서 열·권한 오류가 나면 마지막 응답을 읽지 않고 실패해야 한다.
    @Test
    void columnAndAccessFailuresAreNeverMissingTables() {
        for (String code : List.of("42S22", "42000")) {
            var replies = new ArrayDeque<>(List.of(PRESENT, ABSENT, code, ABSENT));

            assertThatThrownBy(() -> store(replies).hasCleanupSchema())
                    .isInstanceOf(BadSqlGrammarException.class)
                    .hasRootCauseInstanceOf(SQLException.class);
            assertThat(replies).containsExactly(ABSENT);
        }
    }
}
