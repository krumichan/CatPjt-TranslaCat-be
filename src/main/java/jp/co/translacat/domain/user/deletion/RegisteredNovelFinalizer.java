package jp.co.translacat.domain.user.deletion;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;

/** 소설 정산 권한, 고유 challenge 및 소유자가 확인한 계획을 Core의 등록된 시도에 결합한다. */
@Component
@ConditionalOnProperty(name = "novel.settlement.enabled", havingValue = "true")
final class RegisteredNovelFinalizer implements DeletionFinalizationParticipant {
    static final String MODULE = "novel-v1";
    private final JdbcTemplate jdbc;
    private final AccountDeletionStore store;
    private final NovelSettlement settlement;
    private final ObjectProvider<ScopedNovelEvidence> evidence;

    /** 기존 정산 권한과 별도로 실제 각 소유자의 확인을 공급하는 내부 어댑터를 받는다. */
    RegisteredNovelFinalizer(JdbcTemplate jdbc, AccountDeletionStore store, NovelSettlement settlement,
            ObjectProvider<ScopedNovelEvidence> evidence) {
        this.jdbc = jdbc;
        this.store = store;
        this.settlement = settlement;
        this.evidence = evidence;
    }

    /** 기존 소설 영수증 계약을 사용하는 모듈 식별자다. */
    @Override
    public String id() {
        return MODULE;
    }

    /** 기존 정산 단계와 공개 Go 단계의 접수 조건을 그대로 검증한다. */
    @Override
    public Registration register(String operation, Instant now) {
        store.pinNovel(operation, now);
        require(store.novelMode(operation) == NovelSettlement.Mode.JOINT);
        return new Registration(id(), settlement.authority(), NovelSettlement.STEPS);
    }

    /** 승인 키·방향·등록이 바뀌면 이전 작업의 권한을 대체하지 않는다. */
    @Override
    public boolean matches(String operation, Registration registered) {
        return id().equals(registered.module()) && settlement.authority().equals(registered.generation())
                && NovelSettlement.STEPS.equals(registered.steps())
                && store.novelMode(operation) == NovelSettlement.Mode.JOINT;
    }

    /** 고유 challenge와 소설 임대를 공용 임대 트랜잭션에 결속한다. */
    @Override
    public PendingProof claim(AccountDeletionStore.Operation operation, Registration registered, Lease lease) {
        var row = jdbc.queryForMap("""
                select novel_acceptance,novel_lease from account_deletion_operation where operation_id=?
                """, operation.operationId());
        long epoch = ((Number) row.get("novel_lease")).longValue() + 1;
        String nonce = NovelSettlement.nonce();
        require(jdbc.update("""
                update account_deletion_operation set novel_nonce=?,novel_lease=?
                where operation_id=? and status='PENDING' and novel_lease=?
                """, nonce, epoch, operation.operationId(), epoch - 1) == 1);
        var claim = new NovelSettlement.Claim(operation.userId(), operation.operationId(),
                (String) row.get("novel_acceptance"), epoch, lease.token(), nonce, lease.deadline().toEpochMilli());
        return () -> inspect(registered, claim);
    }

    // 소유자별 범위와 확정 근거가 없는 버전은 이전 증인 개수나 다른 서명으로 대체하지 않는다.
    private NovelProof inspect(Registration registered, NovelSettlement.Claim claim) {
        ScopedNovelEvidence source = evidence.getIfAvailable();
        if (source == null) {
            return null;
        }
        var result = source.confirmed(claim);
        String plan = result == null || result.plan() == null ? null : result.plan().frozen(claim);
        if (plan == null || Instant.now().toEpochMilli() >= claim.deadline() || !pinPlan(claim, plan)) {
            return null;
        }
        var checked = result == null ? null : result.checked(claim);
        return checked == null ? null : new NovelProof(registered, claim, checked, result.epoch());
    }

    // 현재 challenge에서 확인된 계획만 최초 한 번 기록한다. 완료 증명과 사용자 상태는 여기에 기록하지 않는다.
    private boolean pinPlan(NovelSettlement.Claim claim, String manifest) {
        if (jdbc.update("""
                update account_deletion_operation set novel_manifest=?
                where operation_id=? and user_id=? and status='PENDING' and novel_acceptance=?
                  and novel_lease=? and novel_nonce=? and novel_manifest is null
                """, manifest, claim.operation(), claim.actor(), claim.acceptance(), claim.lease(), claim.challenge()) == 1) {
            return true;
        }
        return jdbc.queryForObject("""
                select count(*) from account_deletion_operation
                where operation_id=? and user_id=? and status='PENDING' and novel_acceptance=?
                  and novel_lease=? and novel_nonce=? and novel_manifest=?
                """, Integer.class, claim.operation(), claim.actor(), claim.acceptance(), claim.lease(),
                claim.challenge(), manifest) == 1;
    }

    private final class NovelProof implements PreparedProof {
        private final Registration registration;
        private final NovelSettlement.Claim claim;
        private final ScopedNovelEvidence.Valid proof;

        private final long epoch;

        private NovelProof(Registration registration, NovelSettlement.Claim claim, ScopedNovelEvidence.Valid proof,
                long epoch) {
            this.epoch = epoch;
            this.registration = registration;
            this.claim = claim;
            this.proof = proof;
        }

        /** 출처별 증명의 가장 이른 마감 시각을 반환한다. */
        @Override
        public Instant deadline() {
            return proof.deadline();
        }

        /** 현재 접수·세대·임대·challenge·동결 계획이 같은지 확인한다. */
        @Override
        public boolean stillValid() {
            if (!Instant.now().isBefore(deadline()) || !matches(claim.operation(), registration)) {
                return false;
            }
            return jdbc.queryForObject("""
                    select count(*) from account_deletion_operation
                    where operation_id=? and user_id=? and status='PENDING' and novel_acceptance=?
                        and novel_lease=? and novel_nonce=? and novel_authority=?
                        and (novel_manifest is null or novel_manifest=?) and novel_evidence is null
                    """, Integer.class, claim.operation(), claim.actor(), claim.acceptance(), claim.lease(),
                    claim.challenge(), registration.generation(), proof.manifest()) == 1;
        }

        /** 객체 정리 뒤에도 같은 계획과 동일한 소유자 결론을 확인한다. */
        @Override
        public PreparedProof refresh() {
            var current = inspect(registration, claim);
            return current != null && proof.evidence().equals(current.proof.evidence()) ? current : null;
        }

        /** 현재 소설 승인 원문에서 사용한 요청을 고정해 Core용 소비 예약과 연결한다. */
        @Override
        public NovelConsumeWire.Binding externalBinding(String registry) {
            if (epoch <= 0) {
                return null;
            }
            String scope = settlement.rangeScope(claim);
            try {
                String request = DeletionTokens.hash(new com.fasterxml.jackson.databind.ObjectMapper()
                        .writeValueAsString(new NovelSettlement.Frozen("confirm", scope, claim)));
                return new NovelConsumeWire.Binding(scope, claim.acceptance(), claim.lease(), epoch, request, registry,
                        proof.manifest(), proof.evidence());
            } catch (com.fasterxml.jackson.core.JsonProcessingException unavailable) {
                return null;
            }
        }

        /** Core 최종 거래에서 소설 증거만 저장하고 단계는 조정자에게 맡긴다. */
        @Override
        public String consume() {
            require(stillValid());
            require(jdbc.update("""
                    update account_deletion_operation set novel_nonce=null,novel_evidence=?,novel_manifest=?
                    where operation_id=? and novel_lease=? and novel_nonce=? and novel_evidence is null
                    """, proof.evidence(), proof.manifest(), claim.operation(), claim.lease(), claim.challenge()) == 1);
            return proof.evidence();
        }
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw AccountDeletionRemoteClients.unavailable();
        }
    }
}
