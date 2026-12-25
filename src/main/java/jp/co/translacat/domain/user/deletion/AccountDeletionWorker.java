package jp.co.translacat.domain.user.deletion;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.UUID;

@Component
public class AccountDeletionWorker {
    private final AccountDeletionProperties properties;
    private final AccountDeletionStore store;
    private final AccountDeletionRemoteClients remote;
    private final AccountDeletionPersonalData personal;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public AccountDeletionWorker(AccountDeletionProperties properties, AccountDeletionStore store,
            AccountDeletionRemoteClients remote, AccountDeletionPersonalData personal, JdbcTemplate jdbc,
            PlatformTransactionManager manager) {
        this.properties = properties;
        this.store = store;
        this.remote = remote;
        this.personal = personal;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
    }

    @Scheduled(fixedDelayString = "${account.deletion.worker-delay-ms:30000}",
            initialDelayString = "${account.deletion.worker-initial-delay-ms:60000}")
    public void
    run() {
        if (!properties.isWorkerEnabled())
            return;
        for (String operationId : store.pending(Instant.now()))
            process(operationId);
        store.expireReceipts(Instant.now());
    }

    /**
     * 접수한 삭제 작업의 단계별 임대를 얻어 정리를 실행한다.
     * 외부 저장소의 실패는 같은 작업을 재시도하도록 기록하고 모든 단계가 확정되면 Core 영수증을 완료한다.
     *
     * @param id 접수할 때 만든 영속 작업 ID
     */
    public void process(String id) {
        // 없는 작업과 이미 종료된 작업은 원격 서비스에 재전송하지 않는다.
        var operation = tx.execute(status -> {
            var current = store.operation(id, true).orElse(null);
            if (current != null && "PENDING".equals(current.status())) {
                store.pinLegacyOwners(id, personal.ownerSteps(), Instant.now());
            }
            return current;
        });
        if (operation == null || !"PENDING".equals(operation.status()))
            return;

        for (String step : store.remaining(id)) {
            // 단계별 임대를 먼저 커밋하여 다른 워커가 처리하는 단계를 건너뛴다.
            String lease = UUID.randomUUID().toString();
            if (!Boolean.TRUE.equals(tx.execute(status -> store.claim(id, step, lease, Instant.now()))))
                continue;
            boolean completed = false;
            try {
                // 외부 서비스/실제 객체 삭제는 DB 트랜잭션 밖이다. 실패한 같은 operation은 다시 시도한다.
                completed = switch (step) {
                    case "CHAT", "LL", "DOCUMENT", "WORDBOOK", "WEBTOON", "ACCOUNTBOOK", "NOVEL_REMOTE" ->
                            remote.delete(step, operation);
                    case "BE_DATA" -> personal.clean(operation);
                    case "BE_OBJECTS" -> personal.cleanObjects(operation.operationId());
                    default -> step.startsWith("SRC:") && personal.cleanOwner(step, operation);
                };
            } catch (RuntimeException ignored) {
                // 비밀이나 본문을 포함할 수 있는 예외를 작업 테이블/로그에 저장하지 않는다.
            }
            boolean result = completed;
            tx.executeWithoutResult(status -> store.finish(id, step, lease, result, Instant.now()));
        }
        tx.executeWithoutResult(status -> {
            store.operation(id, true).ifPresent(current -> {
                if (store.remaining(id).isEmpty()) {
                    jdbc.update(
                            "update `user` set account_state='DELETED' where id=? and account_state='DELETION_PENDING'",
                            current.userId());
                    store.complete(id, Instant.now());
                }
            });
        });
    }
}
