package jp.co.translacat.domain.user.deletion;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** 가계부 Archive와 소설 정산에 함께 등록된 작업의 최종 증거와 상태를 확정한다. */
final class CoreJointDeletion {
    static final String BOOK = "SRC:ACCOUNTBOOK";
    static final String OBJECTS = "BE_OBJECTS";
    private static final Set<String> GROUP = Set.of(BOOK, "SRC:NOVEL", "NOVEL_REMOTE", "NOVEL_JOINT");
    private final JdbcTemplate jdbc;
    private final AccountDeletionStore store;
    private final AccountDeletionPersonalData personal;
    private final AuditArchiveLifecycle audit;
    private final TransactionTemplate tx;

    /** 기존 Core DB 트랜잭션과 도메인별 검증기를 공유한다. */
    CoreJointDeletion(JdbcTemplate jdbc, AccountDeletionStore store, AccountDeletionPersonalData personal,
            AuditArchiveLifecycle audit, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.store = store;
        this.personal = personal;
        this.audit = audit;
        this.tx = new TransactionTemplate(manager);
    }

    /** 접수·사용자 차단 트랜잭션에 두 소유자와 그 시점의 전체 작업 목록을 고정한다. */
    static void pin(JdbcTemplate jdbc, String id, String generation) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw AccountDeletionRemoteClients.unavailable();
        }
        var steps = frozenSteps(jdbc, id);
        if (!steps.containsAll(GROUP) || !steps.containsAll(List.of("ACCOUNTBOOK", "BE_DATA", OBJECTS))
                || jdbc.update("""
                        update account_deletion_operation set joint_book_generation=?,joint_step_digest=?
                        where operation_id=? and status='PENDING'
                        and joint_book_generation is null and joint_step_digest is null
                        """, generation, stepDigest(steps), id) != 1) {
            throw AccountDeletionRemoteClients.unavailable();
        }
    }

    /** 설정을 잃은 결합 작업과 등록을 요하는 복구본을 각각 중단한다. 단독 경로에는 결합 DDL이 필요 없다. */
    static Binding binding(JdbcTemplate jdbc, String id, String expectedGeneration) {
        var row = jdbc.queryForMap("select * from account_deletion_operation where operation_id=?", id);
        Object generation = row.get("joint_book_generation");
        Object steps = row.get("joint_step_digest");
        if (generation == null && steps == null && expectedGeneration == null
                && row.get("joint_book_evidence") == null) {
            return null;
        }
        var currentSteps = frozenSteps(jdbc, id);
        if (expectedGeneration == null || !expectedGeneration.equals(generation)
                || !stepDigest(currentSteps).equals(steps) || !currentSteps.containsAll(GROUP)
                || !currentSteps.containsAll(List.of("ACCOUNTBOOK", "BE_DATA", OBJECTS))
                || row.get("joint_book_evidence") != null) {
            throw AccountDeletionRemoteClients.unavailable();
        }
        return new Binding(expectedGeneration, (String) steps);
    }

    /** 결합 단계와 증거를 확인한 다음에만 가능한 객체 정리를 일반 단계 루프에서 제외한다. */
    static boolean coordinated(String step) {
        return GROUP.contains(step) || OBJECTS.equals(step);
    }

    /** 두 도메인의 실제 효과를 외부에서 확인한 뒤 Core 원장을 한 번만 확정한다. */
    void process(AccountDeletionStore.Operation operation, Binding expected, CoreBookArchiveOwnership book) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw AccountDeletionRemoteClients.unavailable();
        }
        NovelSettlement.Claim claim = tx.execute(status -> {
            if (!current(operation, expected, book, false)) {
                return null;
            }
            Instant now = Instant.now();
            var lease = store.claimNovel(operation, now);
            if (lease != null && !store.claim(operation.operationId(), BOOK, lease.token(), now)) {
                status.setRollbackOnly();
                return null;
            }
            return lease;
        });
        if (claim == null) {
            return;
        }

        // 가계부의 예약·업무·감사 ACK와 소설의 별도 소유자 서명은 계정 잠금 밖에서 받는다.
        if (!personal.cleanOwner(BOOK, operation)) {
            return;
        }
        var bookProof = book.inspectJointCompletion(operation);
        var novelProof = bookProof == null ? null : store.inspectNovel(claim);
        if (!boundProof(novelProof, claim)) {
            return;
        }

        // 기존 객체 단계의 보호 시간을 유지한다. 두 소유자의 유효한 임대를 확인하고 나서만 호출한다.
        if (store.remaining(operation.operationId()).contains(OBJECTS)) {
            if (!cleanObjects(operation, expected, book, claim, novelProof, bookProof)) {
                return;
            }
            var refreshed = book.inspectJointCompletion(operation);
            if (refreshed == null || !refreshed.evidence().equals(bookProof.evidence())) {
                return;
            }
            bookProof = refreshed;
        }

        var freshBook = bookProof;
        tx.executeWithoutResult(status -> {
            if (!readyToFinish(operation, expected, book, claim, novelProof, freshBook, true)) {
                return;
            }

            // 양쪽 증거의 소비와 네 단계·사용자·최종 원장 변경을 같은 트랜잭션으로 묶는다.
            String id = operation.operationId();
            Instant now = Instant.now();
            if (!store.finishNovel(novelProof, false, now) || !store.finishNovel(novelProof, true, Instant.now())
                    || jdbc.update("""
                            update account_deletion_step set status='COMPLETED',lease_id=null
                            where operation_id=? and step='SRC:ACCOUNTBOOK' and status='RUNNING' and lease_id=?
                            """, id, claim.token()) != 1
                    || jdbc.update("""
                            update account_deletion_operation set joint_book_evidence=?
                            where operation_id=? and status='PENDING' and joint_book_evidence is null
                            """, freshBook.evidence(), id) != 1
                    || jdbc.update("""
                            update `user` set account_state='DELETED'
                            where id=? and account_state='DELETION_PENDING'
                            """, operation.userId()) != 1
                    || !boundProof(novelProof, claim) || !Instant.now().isBefore(freshBook.deadline())) {
                throw AccountDeletionRemoteClients.unavailable();
            }
            store.complete(id, Instant.now());
            if (!"COMPLETED".equals(store.operation(id, true).orElseThrow().status())) {
                throw AccountDeletionRemoteClients.unavailable();
            }
        });
    }

    // 따로 검증된 두 SRC 소유자의 완료 표시를 미루는 동안에도 실제 객체 정리의 기존 임대를 유지한다.
    private boolean cleanObjects(AccountDeletionStore.Operation op, Binding expected, CoreBookArchiveOwnership book,
            NovelSettlement.Claim claim, NovelSettlement.Proof novelProof, CoreBookArchiveOwnership.JointProof bookProof) {
        String id = op.operationId();
        boolean claimed = Boolean.TRUE.equals(tx.execute(status ->
                readyToFinish(op, expected, book, claim, novelProof, bookProof, false)
                        && store.claim(id, OBJECTS, claim.token(), Instant.now())));
        if (!claimed) {
            return false;
        }
        boolean cleaned = personal.cleanObjectsAfterJointProof(id);
        return Boolean.TRUE.equals(tx.execute(status -> {
            boolean current = cleaned && readyToFinish(op, expected, book, claim, novelProof, bookProof, false);
            store.finish(id, OBJECTS, claim.token(), current, Instant.now());
            return current;
        }));
    }

    // 동일 작업·사용자·가계부 세대·소설 임대·전체 목록·개별 감사 단계가 여전히 확정 가능한지 잠금 아래 검사한다.
    private boolean readyToFinish(AccountDeletionStore.Operation op, Binding expected, CoreBookArchiveOwnership book,
            NovelSettlement.Claim claim, NovelSettlement.Proof novelProof, CoreBookArchiveOwnership.JointProof bookProof,
            boolean objectsDone) {
        if (!boundProof(novelProof, claim) || !current(op, expected, book, objectsDone)
                || !book.matchesJointCompletion(op, bookProof) || !audit.canComplete(op.operationId())) {
            return false;
        }
        return jdbc.queryForObject("""
                select count(*) from account_deletion_step where operation_id=?
                  and step in ('SRC:ACCOUNTBOOK','SRC:NOVEL','NOVEL_REMOTE','NOVEL_JOINT')
                  and status='RUNNING' and lease_id=? and next_attempt_at>?
                """, Integer.class, op.operationId(), claim.token(), AccountDeletionStore.ts(Instant.now()))
                == GROUP.size();
    }

    // 작업 행을 먼저 잠근다. 외부 호출 중 또는 그 뒤 사용자 차단이 풀린 결과는 다음 시도로 넘긴다.
    private boolean current(AccountDeletionStore.Operation op, Binding expected, CoreBookArchiveOwnership book,
            boolean objectsDone) {
        String id = op.operationId();
        var row = store.operation(id, true).orElse(null);
        if (row == null || !"PENDING".equals(row.status()) || row.userId() != op.userId()
                || !row.requestedAtUtc().equals(op.requestedAtUtc())
                || !Objects.equals(row.auditIdentity(), op.auditIdentity())
                || !expected.equals(binding(jdbc, id, book.archivedGeneration(id)))
                || store.novelMode(id) != NovelSettlement.Mode.JOINT || !audit.canProcess(id)) {
            return false;
        }
        if (!jdbc.queryForList("select account_state from `user` where id=? for update", String.class, op.userId())
                .equals(List.of("DELETION_PENDING"))) {
            return false;
        }
        var remaining = store.remaining(id);
        if (!remaining.containsAll(GROUP)) {
            return false;
        }
        return remaining.size() == GROUP.size()
                || (!objectsDone && remaining.contains(OBJECTS) && remaining.size() == GROUP.size() + 1);
    }

    // 다른 시도의 응답이나 외부의 제한 시각을 지난 증명은 소비하지 않는다.
    private static boolean boundProof(NovelSettlement.Proof proof, NovelSettlement.Claim claim) {
        return proof != null && claim.equals(proof.claim()) && proof.until() <= claim.deadline()
                && Instant.now().toEpochMilli() < proof.until();
    }

    // 고정된 전체 단계는 완료 여부와 무관하다. 한 행이 사라지거나 새 단계가 나타나도 달라진다.
    private static List<String> frozenSteps(JdbcTemplate jdbc, String id) {
        return jdbc.queryForList("select step from account_deletion_step where operation_id=? order by step for update",
                String.class, id);
    }

    private static String stepDigest(List<String> steps) {
        return DeletionTokens.hash(String.join("\n", steps));
    }

    record Binding(String generation, String steps) {}
}
