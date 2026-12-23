package jp.co.translacat.domain.accountbook.analysis.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.accountbook.analysis.dto.SpendingAnalysisDtos.Response;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;

@Repository
@RequiredArgsConstructor
public class JdbcSpendingAnalysisHistoryStore implements SpendingAnalysisHistoryStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    /**
     * 지정 가계부와 작성자에 대해 현재 분석 스냅샷을 새 행으로 기록한다. 동일 기간의 이전 분석도 보존한다.
     * 결과를 JSON으로 만들 수 없으면 저장 시도 전에 예외가 발생한다.
     */
    @Override
    public void save(Long bookId, Long userId, Response response) {
        // 기간이 같아도 INSERT로 새 스냅샷을 남긴다. 이전 결과는 갱신하지 않는다.
        try {
            // 분석 ID·생성 시각과 전체 스냅샷을 함께 입력해 나중에 동일한 분석 내용으로 읽을 수 있게 한다.
            jdbc.update(
                    "INSERT INTO account_book_spending_analysis (id, account_book_id, created_by, generated_at, result_json) VALUES (?, ?, ?, ?, ?)",
                    response.analysisId(), bookId, userId, Timestamp.from(response.generatedAt()),
                    mapper.writeValueAsString(response));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not serialize analysis snapshot");
        }
    }

    @Override
    public List<Response> list(Long bookId, int page, int size) {
        return jdbc.query(
                "SELECT result_json FROM account_book_spending_analysis WHERE account_book_id=? ORDER BY generated_at DESC,id DESC LIMIT ? OFFSET ?",
                (row, index) -> decode(row.getString(1)), bookId, size, Math.multiplyExact(page, size));
    }

    @Override
    public long count(Long bookId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM account_book_spending_analysis WHERE account_book_id=?", Long.class, bookId);
        return count == null ? 0 : count;
    }

    @Override
    public Optional<Response> find(Long bookId, String analysisId) {
        return jdbc
                .query("SELECT result_json FROM account_book_spending_analysis WHERE account_book_id=? AND id=?",
                        (row, index) -> decode(row.getString(1)), bookId, analysisId)
                .stream()
                .findFirst();
    }

    private Response decode(String json) {
        try {
            return mapper.readValue(json, Response.class);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not read saved analysis snapshot");
        }
    }
}
