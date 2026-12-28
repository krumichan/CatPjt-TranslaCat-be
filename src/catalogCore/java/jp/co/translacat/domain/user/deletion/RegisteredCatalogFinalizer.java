package jp.co.translacat.domain.user.deletion;

import catalog.CatalogSettlement;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.List;

/** 카탈로그 감사 증거 전용 등록이다. 다른 소설·가계부 증명의 범위를 대신하지 않는다. */
@Component
@Profile("catalog-split")
final class RegisteredCatalogFinalizer implements DeletionFinalizationParticipant {
    static final String STEP = "CATALOG_AUDIT";
    private final AccountDeletionStore store;
    private final JdbcTemplate jdbc;
    private final CatalogSettlement owner;
    private final String generation;

    // 새 접수 경로가 꺼진 상태에서 카탈로그 DB만 분리하는 구성을 거부한다.
    RegisteredCatalogFinalizer(AccountDeletionStore store, JdbcTemplate jdbc,
            @Value("${catalog.port}") int port, @Value("${catalog.erase-key}") String key,
            @Value("${catalog.generation}") String generation,
            @Value("${account.deletion.finalization-v2.enabled:false}") boolean accepting) {
        if (!accepting || !generation.matches("[a-zA-Z0-9_-]{1,64}")) {
            throw new IllegalStateException("CATALOG_REGISTRATION_REQUIRED");
        }
        this.store = store;
        this.jdbc = jdbc;
        this.owner = new CatalogSettlement(port,key);
        this.generation = generation;
    }

    @Override
    public String id() {
        return "novel-catalog-v1";
    }

    @Override
    public Registration register(String operation, Instant now) {
        store.addRequiredSteps(operation,List.of(STEP),now);
        return new Registration(id(),generation,List.of(STEP));
    }

    @Override
    public boolean matches(String operation, Registration registered) {
        return new Registration(id(),generation,List.of(STEP)).equals(registered);
    }

    @Override
    public PendingProof claim(AccountDeletionStore.Operation op, Registration registered, Lease lease) {
        if (!matches(op.operationId(),registered) || op.auditIdentity()==null || op.auditIdentity().isBlank()) {
            return () -> null;
        }
        String binding = DeletionTokens.hash(generation+"|"+op.operationId()+"|"+op.userId()+"|"
                +op.requestedAtUtc()+"|"+DeletionTokens.hash(op.auditIdentity()));
        return () -> inspect(op,lease,binding,null);
    }

    // 원격 호출은 공용 임대가 커밋된 뒤에만 시도한다. 구 증거로 새 임대를 대신하지 않는다.
    private PreparedProof inspect(AccountDeletionStore.Operation op, Lease lease, String binding, String expected) {
        if (TransactionSynchronizationManager.isActualTransactionActive() || !current(op,lease)) return null;
        String receipt = owner.confirm(op.userId(),op.operationId(),op.requestedAtUtc(),op.auditIdentity(),
                generation,lease.token(),lease.deadline().toEpochMilli(),binding);
        if (receipt==null || (expected!=null && !receipt.equals(expected)) || !current(op,lease)) return null;
        return new Proof(op,lease,binding,receipt);
    }

    // 이전 임대 응답이 늦게 도착하거나 계정과 접수 정보가 달라지면 공동 확정을 보류한다.
    private boolean current(AccountDeletionStore.Operation op, Lease lease) {
        return Instant.now().isBefore(lease.deadline()) && Integer.valueOf(1).equals(jdbc.queryForObject("""
                SELECT COUNT(*) FROM account_deletion_step s
                JOIN account_deletion_operation o ON s.operation_id=o.operation_id
                JOIN user u ON u.id=o.user_id
                WHERE o.operation_id=? AND o.user_id=? AND o.requested_at=? AND BINARY o.audit_identity=BINARY ?
                AND u.deletion_requested_at=o.requested_at
                AND u.account_state='DELETION_PENDING' AND o.status='PENDING' AND o.finalization_version=2
                AND s.step=? AND s.status='RUNNING' AND s.lease_id=? AND s.next_attempt_at>UTC_TIMESTAMP(6)
                """, Integer.class,op.operationId(),op.userId(),AccountDeletionStore.ts(op.requestedAtUtc()),
                op.auditIdentity(),STEP,lease.token()));
    }

    private final class Proof implements PreparedProof {
        private final AccountDeletionStore.Operation op;
        private final Lease lease;
        private final String binding;
        private final String receipt;

        // 외부 보관 영수증과 Core의 일시적인 임대를 따로 유지한다.
        Proof(AccountDeletionStore.Operation op, Lease lease, String binding, String receipt) {
            this.op=op;
            this.lease=lease;
            this.binding=binding;
            this.receipt=receipt;
        }

        @Override public Instant deadline() { return lease.deadline(); }
        @Override public boolean stillValid() { return current(op,lease); }
        @Override public PreparedProof refresh() { return inspect(op,lease,binding,receipt); }

        @Override
        public String consume() {
            if (!TransactionSynchronizationManager.isActualTransactionActive() || !stillValid()) {
                throw AccountDeletionRemoteClients.unavailable();
            }
            return receipt;
        }
    }
}
