package jp.co.translacat.domain.accountbook.lifecycle;

import jp.co.translacat.domain.user.deletion.AccountDeletionDomainCleanup;
import jp.co.translacat.domain.user.deletion.AccountDeletionStore;
import jp.co.translacat.domain.user.deletion.CoreBookArchiveOwnership;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 기존 장부의 소유권과 멤버십을 정리한다. 원격 장부의 탈퇴 응답과 별도로 완료를 기록한다. */
@Component
@ConditionalOnExpression("(${translacat.embedded.accountbook-enabled:true} or "
        + "${translacat.embedded.accountbook-cleanup-enabled:true}) and !${translacat.archive.accountbook-legacy.enabled:false}")
public class LegacyAccountBookCleanup implements AccountDeletionDomainCleanup {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    /** 기존 장부와 탈퇴 작업이 같은 DB 트랜잭션에서 처리되게 한다. */
    public LegacyAccountBookCleanup(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager);
    }

    @Override
    public String domain() {
        return "ACCOUNTBOOK";
    }

    @Override
    public void requireReady() {
        // 원본 DDL과 소유자 원장이 일치할 때만 구 정리기에서 신규 접수를 허용한다.
        CoreBookArchiveOwnership.requireLegacy(jdbc);
        jdbc.queryForList("select id, user_id from account_book where 1=0");
    }

    @Override
    public boolean clean(AccountDeletionStore.Operation operation) {
        return Boolean.TRUE.equals(transactions.execute(status -> {
            // 이전 임대가 완료된 작업이나 다른 계정의 장부를 건드리지 않도록 먼저 소유자를 확인한다.
            String state = jdbc.queryForObject(
                    "select status from account_deletion_operation where operation_id=? and user_id=? for update",
                    String.class, operation.operationId(), operation.userId());
            if (!"PENDING".equals(state)) {
                return "COMPLETED".equals(state);
            }

            // 확인과 삭제를 같은 트랜잭션에 넣어 원표 부재를 완료로 잘못 기록하지 않는다.
            CoreBookArchiveOwnership.requireLegacy(jdbc);
            cleanAccountBooks(operation.userId(), tables());
            return true;
        }));
    }

    // DB마다 설치된 기존 테이블이 달라 한 트랜잭션 안에서 목록을 한 번만 읽는다.
    private Set<String> tables() {
        return jdbc.execute((ConnectionCallback<Set<String>>) connection -> {
            Set<String> tables = new HashSet<>();
            try (var rows = connection.getMetaData().getTables(
                         connection.getCatalog(), connection.getSchema(), "%", new String[] {"TABLE"})) {
                while (rows.next()) {
                    tables.add(rows.getString("TABLE_NAME").toLowerCase(Locale.ROOT));
                }
            }
            return tables;
        });
    }

    // 이 모듈에서 지정한 테이블과 고정 SQL만 실행한다.
    private void execute(Set<String> tables, String table, String sql, Object... args) {
        if (tables.contains(table)) {
            jdbc.update(sql, args);
        }
    }

    // 탈퇴 사용자의 단독 가계부는 삭제하고, 남은 활성 구성원이 있는 가계부는 소유권을 양도한다.
    private void cleanAccountBooks(long userId, Set<String> tables) {
        if (!tables.contains("account_book"))
            return;
        // 공유 가계부는 다른 활성 계정 중 가장 오래된 멤버에게 넘기고 공동 거래 내역은 유지한다.
        List<Long> books = jdbc.queryForList(
                "select id from account_book where user_id=? order by id for update", Long.class, userId);
        for (long book : books) {
            List<Long> remaining = tables.contains("account_book_member")
                    ? jdbc.queryForList(
                              "select m.user_id from account_book_member m join `user` u on u.id=m.user_id where m.account_book_id=? and m.user_id<>? and m.deleted=false and u.account_state='ACTIVE' order by m.id limit 1",
                              Long.class, book, userId)
                    : List.of();
            if (!remaining.isEmpty()) {
                long successor = remaining.getFirst();
                jdbc.update("update account_book set user_id=? where id=?", successor, book);
                jdbc.update(
                        "update account_book_member set role='OWNER' where account_book_id=? and user_id=? and deleted=false",
                        book, successor);
            } else {
                // 혼자 쓰던 가계부의 자식 레코드만 FK 순서로 제거한다. 전역 통화/영수증 규칙은 지우지 않는다.
                for (String child : List.of("receipt_batch_registration", "account_book_invitation",
                             "account_book_member", "account_book_monthly_goals", "account_book_transactions",
                             "account_book_fixed_cost", "account_book_category")) {
                    execute(tables, child, "delete from " + child + " where account_book_id=?", book);
                }
                jdbc.update("delete from account_book where id=?", book);
            }
        }
        // 계정 삭제 시 대기 중인 분석 설명을 지우고, 이미 시작한 작업은 결과를 남기지 않게 한다.
        execute(tables, "account_book_spending_analysis_job", """
                update account_book_spending_analysis_job
                set status=case when status='QUEUED' then 'CANCELED' else 'CANCELING' end, request_json=null
                where requested_by=? and status in ('QUEUED', 'RUNNING')
                """, userId);

        // 가계부별 양도·삭제와 분석 취소를 적용한 뒤 사용자의 멤버십·초대·등록 기록을 제거한다.
        execute(tables, "account_book_member", "delete from account_book_member where user_id=?", userId);
        execute(tables, "account_book_invitation",
                "delete from account_book_invitation where inviter_user_id=? or invitee_user_id=?", userId, userId);
        execute(tables, "receipt_batch_registration", "delete from receipt_batch_registration where user_id=?", userId);
    }
}
