package jp.co.translacat.domain.user.deletion;

import jp.co.translacat.domain.user.auth.AuthException;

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
    private final AuditArchiveLifecycle auditArchives;
    private CoreBookArchiveOwnership bookArchiveOwnership;
    private RegisteredDeletionFinalization registeredFinalization;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final CoreJointDeletion jointDeletion;

    public AccountDeletionWorker(AccountDeletionProperties properties, AccountDeletionStore store,
            AccountDeletionRemoteClients remote, AccountDeletionPersonalData personal, JdbcTemplate jdbc,
            PlatformTransactionManager manager, AuditArchiveLifecycle auditArchives) {
        this.properties = properties;
        this.store = store;
        this.remote = remote;
        this.personal = personal;
        this.auditArchives = auditArchives;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(manager);
        this.jointDeletion = new CoreJointDeletion(jdbc, store, personal, auditArchives, manager);
    }

    /** 실제 Core 구동에서는 구 가계부 완료 확인을 필수로 연결한다. */
    @org.springframework.beans.factory.annotation.Autowired
    void installBookArchiveOwnership(CoreBookArchiveOwnership ownership) {
        this.bookArchiveOwnership = ownership;
    }

    /** 재시작 때도 접수된 형식을 선택할 수 있게 등록 조정기를 주입한다. */
    @org.springframework.beans.factory.annotation.Autowired
    void installRegisteredFinalization(RegisteredDeletionFinalization finalization) {
        this.registeredFinalization = finalization;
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
        try {
            processPending(id);
        } catch (RuntimeException unavailable) {
            // 개별 작업의 실패는 임대가 만료될 때 재시도한다. 요청 정보나 외부 영수증은 기록하지 않는다.
        }
    }

    // 접수 구성과 고정된 단계 목록을 먼저 잠그고 결합 작업이 기존 소유자로 되돌아가지 않게 한다.
    private void processPending(String id) {
        Attempt attempt = tx.execute(status -> {
            var operation = store.operation(id, true).orElse(null);
            if (operation == null || !"PENDING".equals(operation.status()) || !auditArchives.canProcess(id)) {
                return null;
            }
            RegisteredDeletionFinalization.Plan plan;
            try {
                plan = registeredFinalization == null ? null : registeredFinalization.load(id);
            } catch (AuthException unavailable) {
                // 등록 증거가 손상된 이 작업만 보류하고 스케줄러의 다음 작업을 막지 않는다.
                return null;
            }
            if (plan != null) {
                // 신규 Bean의 현재 설치 여부보다 접수 당시 결정한 모듈을 우선한다.
                return registeredFinalization.available(id, plan) ? new Attempt(operation, null, null, plan) : null;
            }
            var mode = store.novelMode(id);
            if (mode == NovelSettlement.Mode.HOLD) {
                return null;
            }
            String bookGeneration = mode == NovelSettlement.Mode.JOINT && bookArchiveOwnership != null
                    ? bookArchiveOwnership.archivedGeneration(id) : null;
            var joint = CoreJointDeletion.binding(jdbc, id, bookGeneration);
            store.pinLegacyOwners(id, personal.ownerSteps(), Instant.now());
            if (bookArchiveOwnership != null && !bookArchiveOwnership.canProcess(id)) {
                return null;
            }
            if (joint != null || mode == NovelSettlement.Mode.EXISTING) {
                return new Attempt(operation, joint, null, null);
            }
            var claim = store.claimNovel(operation, Instant.now());
            return claim == null ? null : new Attempt(operation, null, claim, null);
        });
        if (attempt == null) {
            return;
        }

        if (attempt.plan() != null) {
            processRegistered(attempt.operation(), attempt.plan());
            return;
        }

        // 단독 소설의 기존 두 단계 소비는 유지한다. 결합 경로에서는 공통 최종 트랜잭션이 둘을 소유한다.
        var claim = attempt.claim();
        var proof = claim == null ? null : store.inspectNovel(claim);
        boolean settled = proof != null
                && Boolean.TRUE.equals(tx.execute(status -> store.finishNovel(proof, false, Instant.now())));
        for (String step : store.remaining(id)) {
            if (attempt.joint() != null && CoreJointDeletion.coordinated(step)
                    || claim != null && NovelSettlement.STEPS.contains(step)) {
                continue;
            }
            processStep(attempt.operation(), step, null);
        }
        if (attempt.joint() != null) {
            jointDeletion.process(attempt.operation(), attempt.joint(), bookArchiveOwnership);
        } else {
            completeSingle(attempt.operation(), claim, settled ? proof : null);
        }
    }

    // 등록 조정기가 검증할 단계만 빼고 기존 65표·이미지·웹툰과 일반 단계를 실행한다.
    private void processRegistered(AccountDeletionStore.Operation op, RegisteredDeletionFinalization.Plan plan) {
        var held = plan.heldSteps();
        for (String step : store.remaining(op.operationId())) {
            if (!held.contains(step) && !"BE_OBJECTS".equals(step)) {
                processStep(op, step, plan);
            }
        }
        registeredFinalization.finish(op, plan);
    }

    // 외부 호출 전에 기존 단계의 임대를 커밋한다. V6의 복제 승인 순서와 기존 SRC 라우팅을 보존한다.
    private void processStep(AccountDeletionStore.Operation op, String step,
            RegisteredDeletionFinalization.Plan plan) {
        String id = op.operationId();
        String lease = UUID.randomUUID().toString();
        if (!Boolean.TRUE.equals(tx.execute(status -> store.claim(id, step, lease, Instant.now())))) {
            return;
        }
        boolean completed = false;
        try {
            boolean approved = plan == null || registeredFinalization.beforeOrdinary(op, plan, step);
            completed = approved && switch (step) {
                case "ACCOUNTBOOK" ->
                        (plan != null || bookArchiveOwnership == null || bookArchiveOwnership.prepareReplicaClose(op))
                                && remote.delete(step, op);
                case "CHAT", "LL", "DOCUMENT", "WORDBOOK", "WEBTOON", "CONTENT", "NOVEL_REMOTE" ->
                        remote.delete(step, op);
                case "BE_DATA" -> personal.clean(op);
                case "BE_OBJECTS" -> personal.cleanObjects(id);
                case "SRC:ARCHIVE_CHATAUDIT", "SRC:ARCHIVE_LLAUDIT" -> auditArchives.clean(step, op, lease);
                default -> step.startsWith("SRC:") && personal.cleanOwner(step, op);
            };
        } catch (RuntimeException unavailable) {
            // 동일 작업을 재시도할 수 있게 한다. 외부 예외는 원장이나 로그에 전달하지 않는다.
        }
        boolean result = completed;
        tx.executeWithoutResult(status -> store.finish(id, step, lease, result, Instant.now()));
    }

    // 단독 실행의 가계부 재확인은 작업·사용자 행을 잠그기 전에만 하고 완료 때 기존 등록을 다시 비교한다.
    private void completeSingle(AccountDeletionStore.Operation op, NovelSettlement.Claim claim,
            NovelSettlement.Proof proof) {
        String id = op.operationId();
        var acceptable = claim == null ? java.util.List.of() : java.util.List.of("NOVEL_JOINT");
        if (!store.remaining(id).equals(acceptable) || claim != null && proof == null) {
            return;
        }
        boolean bookVerified = bookArchiveOwnership == null || bookArchiveOwnership.verifyCompletion(op);
        tx.executeWithoutResult(status -> {
            var current = store.operation(id, true).orElse(null);
            if (current == null || !"PENDING".equals(current.status()) || current.userId() != op.userId()
                    || !current.requestedAtUtc().equals(op.requestedAtUtc())
                    || !store.remaining(id).equals(acceptable) || !auditArchives.canComplete(id)) {
                return;
            }
            if (bookArchiveOwnership != null && (!bookVerified || !bookArchiveOwnership.canProcess(id))) {
                jdbc.update("""
                        update account_deletion_step set status='PENDING',lease_id=null,next_attempt_at=?
                        where operation_id=? and step='SRC:ACCOUNTBOOK' and status='COMPLETED'
                        """, AccountDeletionStore.ts(Instant.now().plusSeconds(60)), id);
                return;
            }
            if (proof != null && !store.finishNovel(proof, true, Instant.now())) {
                return;
            }
            if (jdbc.update("""
                    update `user` set account_state='DELETED' where id=? and account_state='DELETION_PENDING'
                    """, current.userId()) != 1) {
                throw AccountDeletionRemoteClients.unavailable();
            }
            store.complete(id, Instant.now());
        });
    }

    private record Attempt(AccountDeletionStore.Operation operation, CoreJointDeletion.Binding joint,
                           NovelSettlement.Claim claim, RegisteredDeletionFinalization.Plan plan) {}
}
