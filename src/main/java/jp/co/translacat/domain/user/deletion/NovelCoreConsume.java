package jp.co.translacat.domain.user.deletion;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/** 현재 Core 임대에 한정된 Go 소비를 조정하며 완료는 실제 Core 원장에서만 읽는다. */
final class NovelCoreConsume {
    private final JdbcTemplate jdbc;
    private final ConcurrentHashMap<String, Prepared> pending = new ConcurrentHashMap<>();

    /** Core 전용 데이터소스만 사용한다. 소유자 데이터베이스를 조회하지 않는다. */
    NovelCoreConsume(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 조정 거래에서 operation 잠금과 기존 임대가 유지될 때 같은 실행의 유일한 소비 의도를 기록한다. */
    boolean stage(Prepared prepared) {
        requireTransaction();
        return jdbc.update("""
                insert into account_deletion_novel_consume (operation_id,intent,registry,proof_until)
                select operation_id,?,?,? from account_deletion_operation
                where operation_id=? and status='PENDING' and finalization_version=2
                    and finalization_plan_digest=? and novel_acceptance=? and novel_lease=?
                    and novel_manifest=? and novel_evidence is null
                """, prepared.binding().intent(), prepared.binding().registry(), prepared.proofUntil(),
                prepared.operation(), prepared.binding().registry(), prepared.binding().acceptance(),
                prepared.binding().lease(), prepared.binding().manifest()) == 1;
    }

    /** 정책 스위치나 소유자 소실 뒤에도 이미 영속된 소비 의도를 다른 작업자로 바꾸지 않는다. */
    boolean reserved(String operation) {
        return jdbc.queryForObject("select count(*) from account_deletion_novel_consume where operation_id=?",
                Integer.class, operation) != 0;
    }

    /** 예약을 커밋한 뒤에만 짧은 확정 클로저를 노출한다. wake는 DB 거래 밖에서 한 번 호출한다. */
    void dispatch(Prepared prepared, Runnable wake) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || pending.putIfAbsent(prepared.binding().intent(), prepared) != null) {
            throw new IllegalStateException("Invalid dispatch state");
        }
        try {
            wake.run();
        } finally {
            pending.remove(prepared.binding().intent(), prepared);
        }
    }

    /** 정확한 현재 증명에 한 번만 확정을 시도한다. 재기동 이후에는 완료 조회만 가능하다. */
    String commit(NovelConsumeWire.Request request, Instant now) {
        Prepared prepared = pending.get(request.intent());
        if (prepared == null || !prepared.binding().equals(request.binding())
                || request.until() > prepared.proofUntil() || now.toEpochMilli() >= prepared.proofUntil()
                || !pending.remove(request.intent(), prepared)) {
            return null;
        }
        prepared.commit().accept(prepared, request.until());
        return receipt(request);
    }

    /** 기존 공통 완료 거래에서 원장·증거·사용자 변경과 같은 커밋으로 소비 영수증을 기록한다. */
    void record(Prepared prepared) {
        requireTransaction();
        var binding = prepared.binding();
        String evidence = jdbc.queryForObject("""
                select finalization_evidence from account_deletion_operation
                where operation_id=? and status='COMPLETED' and finalization_plan_digest=?
                    and novel_acceptance=? and novel_lease=? and novel_manifest=? and novel_evidence=?
                """, String.class, prepared.operation(), binding.registry(), binding.acceptance(), binding.lease(),
                binding.manifest(), binding.evidence());
        if (evidence == null || jdbc.update("""
                update account_deletion_novel_consume set receipt=? where operation_id=? and intent=? and registry=?
                    and proof_until=? and receipt is null
                """, fingerprint(binding.intent(), evidence), prepared.operation(), binding.intent(), binding.registry(),
                prepared.proofUntil()) != 1) {
            throw AccountDeletionRemoteClients.unavailable();
        }
    }

    /** 현재 인증 요청의 지문과 같은 실제 완료만 반환한다. 원래 작업 임대 만료 후에도 읽을 수 있다. */
    String receipt(NovelConsumeWire.Request request) {
        var rows = jdbc.query("""
                select c.receipt,o.finalization_evidence from account_deletion_novel_consume c
                join account_deletion_operation o on o.operation_id=c.operation_id
                join `user` u on u.id=o.user_id and u.account_state='DELETED'
                where c.intent=? and c.registry=? and c.receipt is not null and o.status='COMPLETED'
                    and o.finalization_version=2 and o.finalization_plan_digest=c.registry
                    and SHA2(o.finalization_plan,256)=c.registry
                    and o.novel_acceptance=? and o.novel_lease=? and o.novel_manifest=? and o.novel_evidence=?
                    and JSON_LENGTH(o.finalization_plan,'$.steps')=(select count(*) from account_deletion_step s
                        where s.operation_id=o.operation_id)
                    and not exists (select 1 from account_deletion_step s where s.operation_id=o.operation_id
                        and (s.status <> 'COMPLETED' or JSON_CONTAINS(o.finalization_plan,JSON_QUOTE(s.step),'$.steps')<>1))
                """, (r, i) -> Objects.equals(r.getString(1), fingerprint(request.intent(), r.getString(2)))
                        ? r.getString(1) : "", request.intent(), request.registry(), request.acceptance(), request.lease(),
                request.manifest(), request.evidence());
        return rows.size() == 1 && !rows.getFirst().isEmpty() ? rows.getFirst() : null;
    }

    // 현재 전체 등록의 결과가 달라지면 다른 증명과 결합한 영수증을 반환할 수 없다.
    private static String fingerprint(String intent, String evidence) {
        return evidence == null ? "" : DeletionTokens.hash("novel/core-receipt/1/" + intent + "/"
                + DeletionTokens.hash(evidence));
    }

    // 예약과 완료 기록은 외부 요청이나 독립 거래로 실행하지 않는다.
    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Core transaction required");
        }
    }

    record Prepared(String operation, NovelConsumeWire.Binding binding, long proofUntil,
                    BiConsumer<Prepared, Long> commit) {}

    interface Wake {
        /** 타 소유자 키 없이 승인된 Go 소비를 깨운다. 호출이 반환되면 해당 확정 콜백의 사용을 끝낸다. */
        void begin(NovelConsumeWire.Binding binding, Instant deadline);
    }
}
