package jp.co.translacat.domain.accountbook.analysis.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.accountbook.analysis.dto.SpendingAnalysisDtos.Request;
import jp.co.translacat.domain.accountbook.analysis.service.SpendingAnalysisPeriods.Range;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;

@Repository
@RequiredArgsConstructor
public class SpendingAnalysisJobStore {
    public enum Status { QUEUED, RUNNING, CANCELING, SUCCEEDED, FAILED, CANCELED }

    public record Job(long id, long bookId, long requestedBy, LocalDate start, LocalDate endExclusive, Status status,
            String analysisId, String errorCode) {}

    private static final RowMapper<Job> JOB = (row, index)
            -> new Job(row.getLong("id"), row.getLong("account_book_id"), row.getLong("requested_by"),
                    row.getObject("period_start", LocalDate.class),
                    row.getObject("period_end_exclusive", LocalDate.class), Status.valueOf(row.getString("status")),
                    row.getString("analysis_id"), row.getString("error_code"));

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    /** 가계부별 활성 작업을 등록하고 발급된 ID를 반환한다. leaseUntil이 없으면 대기, 있으면 호출자가 소유한 실행 상태로 시작한다. */
    public Job insert(long bookId, long userId, Request request, Range range, Instant leaseUntil) {
        // 직렬화가 실패하면 활성 슬롯을 만들지 않도록 요청 본문을 먼저 인코딩한다.
        String json;
        try {
            json = mapper.writeValueAsString(request);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not encode spending analysis request");
        }

        // 실행 방식과 기한을 접수 행에 바로 기록한다. DB 유일 키로 동시 접수에서도 활성 슬롯 하나를 유지한다.
        var key = new GeneratedKeyHolder();
        var status = leaseUntil == null ? Status.QUEUED : Status.RUNNING;
        jdbc.update(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO account_book_spending_analysis_job
                        (account_book_id, requested_by, period_start, period_end_exclusive, status, request_json, lease_until)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);

            // INSERT 열 순서에 맞춰 가계부·요청자·기간·상태·리스 값을 바인딩한다. 반환할 작업 ID는 DB가 발급한다.
            statement.setLong(1, bookId);
            statement.setLong(2, userId);
            statement.setObject(3, range.start());
            statement.setObject(4, range.end());
            statement.setString(5, status.name());
            statement.setString(6, json);
            statement.setTimestamp(7, leaseUntil == null ? null : Timestamp.from(leaseUntil));
            return statement;
        }, key);

        // DB가 발급한 키를 반환해야 후속 조회와 상태 전이가 같은 작업을 가리킨다.
        return new Job(key.getKey().longValue(), bookId, userId, range.start(), range.end(), status, null, null);
    }

    /** 가계부의 활성 슬롯을 점유한 작업을 반환한다. 취소 정리 중인 작업도 상태가 종료되기 전까지 포함된다. */
    public Optional<Job> active(long bookId) {
        return jdbc.query("SELECT * FROM account_book_spending_analysis_job WHERE active_book_id=?", JOB, bookId)
                .stream()
                .findFirst();
    }

    /** 같은 가계부에서 지정 사용자가 마지막으로 접수한 작업을 상태와 관계없이 조회한다. */
    public Optional<Job> latestRequested(long bookId, long userId) {
        return jdbc.query("""
                SELECT * FROM account_book_spending_analysis_job
                WHERE account_book_id=? AND requested_by=? ORDER BY id DESC LIMIT 1
                """, JOB, bookId, userId).stream().findFirst();
    }

    /** 작업 ID와 가계부 ID가 함께 일치할 때만 반환한다. 요청자 권한은 서비스에서 판정한다. */
    public Optional<Job> find(long bookId, long jobId) {
        return jdbc
                .query("SELECT * FROM account_book_spending_analysis_job WHERE account_book_id=? AND id=?", JOB, bookId,
                        jobId)
                .stream()
                .findFirst();
    }

    /** 상태 변경에 앞서 지정 작업 행을 잠근다. 잠금이 필요한 호출자는 조회부터 변경까지 같은 트랜잭션을 유지한다. */
    public Optional<Job> lock(long bookId, long jobId) {
        return jdbc.query("""
                SELECT * FROM account_book_spending_analysis_job WHERE account_book_id=? AND id=? FOR UPDATE
                """, JOB, bookId, jobId).stream().findFirst();
    }

    /** ID가 가장 작은 대기 작업을 후보로 반환한다. 실행권은 claim이 성공한 워커만 가진다. */
    public Optional<Job> nextQueued() {
        return jdbc
                .query("SELECT * FROM account_book_spending_analysis_job WHERE status='QUEUED' ORDER BY id LIMIT 1",
                        JOB)
                .stream()
                .findFirst();
    }

    /** 여전히 대기 중인 작업을 지정 기한까지 실행 상태로 바꾼다. 상태를 바꾼 워커만 true를 받는다. */
    public boolean claim(long id, Instant leaseUntil) {
        return jdbc.update("""
                UPDATE account_book_spending_analysis_job SET status='RUNNING', lease_until=?
                WHERE id=? AND status='QUEUED'
                """, Timestamp.from(leaseUntil), id) == 1;
    }

    /** 실행 중인 요청 본문을 복원한다. 취소되거나 본문이 없으면 null이며 손상된 JSON은 예외로 처리한다. */
    public Request request(long id) {
        // 대기 중 취소된 작업은 본문을 이미 지웠으므로 실행하지 않는다.
        String json = jdbc.query("""
                SELECT request_json FROM account_book_spending_analysis_job WHERE id=? AND status='RUNNING'
                """, (row, index) -> row.getString(1), id).stream().findFirst().orElse(null);

        // 현재 본문이 없으면 외부 요청을 만들지 않는다. 본문이 남은 경우에만 역직렬화를 진행한다.
        if (json == null)
            return null;
        try {
            return mapper.readValue(json, Request.class);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Could not decode spending analysis request");
        }
    }

    /** 작업이 실행 중이고 기한이 지정 시각보다 뒤일 때 true를 반환한다. 외부 호출 직전 확인에 사용한다. */
    public boolean canCallProvider(long id, Instant minimumLease) {
        return !jdbc.queryForList("""
                SELECT id FROM account_book_spending_analysis_job WHERE id=? AND status='RUNNING' AND lease_until>?
                """, Long.class, id, Timestamp.from(minimumLease)).isEmpty();
    }

    /** 대기 작업은 즉시 종료하고 실행 중인 작업은 정리 대기로 변경한다. 두 경우 모두 원래 요청 본문을 지운다. */
    public void cancel(long id) {
        // 실행 중이면 기존 외부 호출이 정리될 때까지 같은 가계부의 슬롯을 유지한다.
        jdbc.update("""
                UPDATE account_book_spending_analysis_job
                SET status=CASE WHEN status='QUEUED' THEN 'CANCELED' ELSE 'CANCELING' END, request_json=NULL
                WHERE id=? AND status IN ('QUEUED', 'RUNNING')
                """, id);
    }

    /** 취소되지 않았고 실행 기한이 남은 경우 결과 ID를 확정한다. 상태가 바뀌었으면 false를 반환한다. */
    public boolean complete(long id, String analysisId, Instant now) {
        return jdbc.update("""
                UPDATE account_book_spending_analysis_job SET status='SUCCEEDED', analysis_id=?, request_json=NULL, lease_until=NULL
                WHERE id=? AND status='RUNNING' AND lease_until>?
                """, analysisId, id, Timestamp.from(now)) == 1;
    }

    /** 결과가 없는 실행을 닫고 본문·기한을 지운다. 취소 중이었던 경우 오류 코드 없이 취소 상태를 확정한다. */
    public void finishWithoutResult(long id, String error) {
        jdbc.update("""
                UPDATE account_book_spending_analysis_job
                SET error_code=CASE WHEN status='RUNNING' THEN ? ELSE NULL END,
                    status=CASE WHEN status='CANCELING' THEN 'CANCELED' ELSE 'FAILED' END,
                    request_json=NULL, lease_until=NULL
                WHERE id=? AND status IN ('RUNNING', 'CANCELING')
                """, error, id);
    }

    /** 기한이 지난 실행과 취소 정리 작업을 종료한다. 다음 스캔에서 작업을 재요청하지 않도록 대기 상태로 돌리지 않는다. */
    public void expire(Instant now) {
        // 재기동 전의 실행은 재호출하지 않고 실패로 닫아 중복 비용을 방지한다.
        jdbc.update("""
                UPDATE account_book_spending_analysis_job
                SET error_code=CASE WHEN status='RUNNING' THEN 'SPENDING_ANALYSIS_UNAVAILABLE' ELSE NULL END,
                    status=CASE WHEN status='CANCELING' THEN 'CANCELED' ELSE 'FAILED' END,
                    request_json=NULL, lease_until=NULL
                WHERE status IN ('RUNNING', 'CANCELING') AND lease_until<=?
                """, Timestamp.from(now));
    }
}
