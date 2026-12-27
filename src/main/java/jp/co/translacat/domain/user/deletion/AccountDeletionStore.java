package jp.co.translacat.domain.user.deletion;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** 삭제 전용 메타데이터만 저장한다. proof/receipt 원문은 저장하지 않는다. */
@Repository
public class AccountDeletionStore {
    private final JdbcTemplate jdbc;

    private NovelSettlement settlement;

    // 설정이 없는 기존 설치는 구 schema 그대로 동작한다.
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void installSettlement(NovelSettlement service) {
        settlement = service;
    }

    // 계정 잠금·65표 의무와 같은 트랜잭션에서만 새 소유자를 고정한다.
    void pinNovel(String id, Instant now) {
        if (settlement == null) return;
        var steps = remaining(id);
        if (!steps.contains("NOVEL_REMOTE") || steps.contains("SRC:NOVEL"))
            throw AccountDeletionRemoteClients.unavailable();
        addRequiredSteps(id, List.of("SRC:NOVEL", "NOVEL_JOINT"), now);
        if (jdbc.update("""
                update account_deletion_operation set novel_acceptance=?,novel_authority=?
                where operation_id=? and status='PENDING' and novel_acceptance is null
                """, NovelSettlement.nonce(), settlement.authority(), id) != 1)
            throw AccountDeletionRemoteClients.unavailable();
    }

    // 단계 한쪽이나 설정이 사라져도 내장 정리기로 되돌리지 않는다. 호출자는 작업 행을 잠근다.
    NovelSettlement.Mode novelMode(String id) {
        var row = jdbc.queryForMap("select * from account_deletion_operation where operation_id=?", id);
        var steps = jdbc.queryForList("""
                select step from account_deletion_step where operation_id=?
                and step in ('SRC:NOVEL','NOVEL_REMOTE','NOVEL_JOINT') for update
                """, String.class, id);
        if (row.get("novel_acceptance") == null && row.get("novel_authority") == null
                && !steps.contains("NOVEL_JOINT") && settlement == null)
            return NovelSettlement.Mode.EXISTING;
        if (settlement == null || !settlement.authority().equals(row.get("novel_authority"))
                || !(row.get("novel_acceptance") instanceof String pin) || !pin.matches("[0-9a-f]{64}")
                || steps.size() != 3 || !steps.containsAll(NovelSettlement.STEPS))
            return NovelSettlement.Mode.HOLD;
        return NovelSettlement.Mode.JOINT;
    }

    // 두 의무와 최종 확인을 한 임대로 선점한다. 만료된 시도만 새 challenge로 이어간다.
    NovelSettlement.Claim claimNovel(Operation op, Instant now) {
        var id = op.operationId();
        if (!"PENDING".equals(op.status()) || novelMode(id) != NovelSettlement.Mode.JOINT) return null;
        var row = jdbc.queryForMap("select * from account_deletion_operation where operation_id=?", id);
        if (!pendingNovelAccount(op.userId())) return null;
        long previous = ((Number) row.get("novel_lease")).longValue();
        String lease = java.util.UUID.randomUUID().toString();
        String nonce = NovelSettlement.nonce();
        Instant deadline = now.plusSeconds(90);
        if (jdbc.queryForObject("""
                select count(*) from account_deletion_step where operation_id=? and step='NOVEL_JOINT'
                and status in ('PENDING','RUNNING') and next_attempt_at<=?
                """, Integer.class, id, ts(now)) != 1) return null;
        int changed = jdbc.update("""
                update account_deletion_step set lease_id=?,status='RUNNING',attempts=attempts+1,next_attempt_at=?
                where operation_id=? and step in ('SRC:NOVEL','NOVEL_REMOTE','NOVEL_JOINT')
                and attempts=? and ((status in ('PENDING','RUNNING') and next_attempt_at<=?)
                    or (step<>'NOVEL_JOINT' and status='COMPLETED'))
                """, lease, ts(deadline), id, previous, ts(now));
        if (changed == 0) return null;
        if (changed != 3 || jdbc.update("""
                update account_deletion_operation set novel_lease=novel_lease+1,novel_nonce=?
                where operation_id=? and user_id=? and status='PENDING' and novel_lease=?
                """, nonce, id, op.userId(), previous) != 1)
            throw AccountDeletionRemoteClients.unavailable();
        return new NovelSettlement.Claim(op.userId(), id, (String) row.get("novel_acceptance"),
                previous + 1, lease, nonce, deadline.toEpochMilli());
    }

    // 사용자 차단이 복원·동시 변경으로 풀렸으면 원격 요청과 완료 모두 보류한다.
    private boolean pendingNovelAccount(long actor) {
        return jdbc.queryForList("select account_state from `user` where id=? for update", String.class, actor)
                .equals(List.of("DELETION_PENDING"));
    }

    // 외부 호출은 임대 커밋 이후에만 시작한다.
    NovelSettlement.Proof inspectNovel(NovelSettlement.Claim claim) {
        return settlement.inspect(claim);
    }

    // 작업 잠금 후 최신 임대와 challenge를 한 번만 소비한다. 구 영수증으로 마지막 확인을 대신하지 않는다.
    boolean finishNovel(NovelSettlement.Proof proof, boolean last, Instant now) {
        if (proof == null || now.toEpochMilli() >= proof.until()) return false;
        var c = proof.claim();
        String id = c.operation();
        var current = operation(id, true).orElseThrow();
        if (!"PENDING".equals(current.status()) || current.userId() != c.actor()
                || novelMode(id) != NovelSettlement.Mode.JOINT || !pendingNovelAccount(c.actor())) return false;
        int count = jdbc.queryForObject("""
                select count(*) from account_deletion_step where operation_id=? and attempts=? and
                ((step='NOVEL_JOINT' and status='RUNNING' and lease_id=? and next_attempt_at>?)
                or (step in ('SRC:NOVEL','NOVEL_REMOTE') and status=?
                and ((lease_id=? and next_attempt_at>?) or (lease_id is null and status='COMPLETED'))))
                """, Integer.class, id, c.lease(), c.token(), ts(now), last ? "COMPLETED" : "RUNNING",
                c.token(), ts(now));
        if (count != 3 || now.toEpochMilli() >= proof.until()) return false;

        // 첫 소비는 두 단계, 마지막 소비는 남은 모든 의무의 완료와 한 트랜잭션이다.
        int applied = jdbc.update("""
                update account_deletion_operation set novel_nonce=null,novel_evidence=?,novel_manifest=?
                where operation_id=? and novel_acceptance=? and novel_lease=?
                and ((novel_manifest is null and novel_evidence is null) or novel_manifest=?) and
                """ + (last ? " (novel_nonce is null and novel_evidence=?)" : " novel_nonce=?"),
                last ? DeletionTokens.hash(proof.digest()) : proof.digest(), proof.manifest(),
                id, c.acceptance(), c.lease(), proof.manifest(), last ? proof.digest() : c.challenge());
        if (applied != 1) return false;
        int done = jdbc.update("""
                update account_deletion_step set status='COMPLETED',lease_id=null
                where operation_id=? and lease_id=? and status='RUNNING' and
                """ + (last ? " step='NOVEL_JOINT'" : " step in ('SRC:NOVEL','NOVEL_REMOTE')"), id, c.token());
        if (done != (last ? 1 : 2) || Instant.now().toEpochMilli() >= proof.until())
            throw AccountDeletionRemoteClients.unavailable();
        return true;
    }

    public AccountDeletionStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void proof(String token, long userId, String sid, String kind, String nonce, Instant now) {
        jdbc.update(
                "insert into account_deletion_proof (token_hash,user_id,session_id,kind,nonce_hash,created_at,expires_at) values (?,?,?,?,?,?,?)",
                DeletionTokens.hash(token), userId, sid, kind, nonce == null ? null : DeletionTokens.hash(nonce),
                ts(now), ts(now.plusSeconds(300)));
    }

    public Optional<Proof> proof(String token, boolean lock) {
        return jdbc
                .query("select * from account_deletion_proof where token_hash=?" + (lock ? " for update" : ""),
                        (rs, row)
                                -> new Proof(rs.getString("token_hash"), rs.getLong("user_id"),
                                        rs.getString("session_id"), rs.getString("kind"), rs.getString("nonce_hash"),
                                        rs.getTimestamp("expires_at").toInstant(),
                                        instant(rs.getTimestamp("consumed_at"))),
                        DeletionTokens.hash(DeletionTokens.secret(token)))
                .stream()
                .findFirst();
    }

    public void consume(Proof proof, Instant now) {
        if (jdbc.update("update account_deletion_proof set consumed_at=? where token_hash=? and consumed_at is null",
                    ts(now), proof.hash())
                != 1)
            throw DeletionTokens.invalid();
    }

    public Optional<Operation> operation(String id, boolean lock) {
        return jdbc
                .query("select * from account_deletion_operation where operation_id=?" + (lock ? " for update" : ""),
                        (rs, row)
                                -> new Operation(rs.getString("operation_id"), rs.getLong("user_id"),
                                        rs.getString("receipt_hash"), rs.getString("status"),
                                        rs.getTimestamp("requested_at").toInstant(),
                                        instant(rs.getTimestamp("completed_at")),
                                        instant(rs.getTimestamp("receipt_expires_at")), rs.getString("audit_identity")),
                        id)
                .stream()
                .findFirst();
    }

    public boolean existsForUser(long userId) {
        return jdbc.queryForObject(
                       "select count(*) from account_deletion_operation where user_id=?", Long.class, userId)
                > 0;
    }

    public void create(String id, long userId, String receiptSecret, String auditIdentity, Instant now) {
        create(id, userId, receiptSecret, auditIdentity, now, List.of());
    }

    // 사용한 적 없는 외부 서비스만 새 요청에서 제외한다. Core의 두 단계는 항상 등록한다.
    void create(String id, long userId, String receiptSecret, String auditIdentity, Instant now,
            List<String> absentServices) {
        jdbc.update(
                "insert into account_deletion_operation (operation_id,user_id,receipt_hash,status,requested_at,audit_identity) values (?,?,?,'PENDING',?,?)",
                id, userId, DeletionTokens.hash(receiptSecret), ts(now), auditIdentity);
        List<String> remote = List.of("CHAT", "LL").stream()
                .filter(service -> !absentServices.contains(service))
                .toList();
        addRequiredSteps(id, remote, now);
        addRequiredSteps(id, List.of("BE_DATA", "BE_OBJECTS"), now);
    }

    /** 같은 접수 트랜잭션에 이후 완료를 확인할 단계를 저장한다. */
    void addRequiredSteps(String id, List<String> steps, Instant now) {
        for (String step : steps) {
            jdbc.update(
                    "insert into account_deletion_step (operation_id,step,status,attempts,next_attempt_at) values (?,?,'PENDING',0,?)",
                    id, step, ts(now));
        }
    }

    public List<String> pending(Instant now) {
        return jdbc.queryForList(
                "select distinct operation_id from account_deletion_step where status <> 'COMPLETED' and next_attempt_at<=? order by operation_id limit 10",
                String.class, ts(now));
    }

    // 호출자가 작업 행을 잠근 상태에서 구버전 미완료 작업의 소유자만 한 번 고정한다.
    void pinLegacyOwners(String id, List<String> owners, Instant now) {
        if (owners.isEmpty()) {
            return;
        }

        // 이미 처리한 BE_DATA 또는 이미 고정된 작업에 새로 활성화된 모듈을 소급 추가하지 않는다.
        List<String> steps = jdbc.queryForList("""
                select step from account_deletion_step where operation_id=?
                and ((step='BE_DATA' and status<>'COMPLETED') or step like 'SRC:%') for update
                """, String.class, id);
        if (steps.equals(List.of("BE_DATA"))) {
            addRequiredSteps(id, owners, now);
        }
    }

    public List<String> remaining(String id) {
        return jdbc.queryForList(
                """
                select step from account_deletion_step where operation_id=? and status<>'COMPLETED'
                order by case when step like 'SRC:%' then 0 else 1 end, step
                """,
                String.class, id);
    }

    public boolean claim(String id, String step, String lease, Instant now) {
        // 트랜잭션 밖의 외부 호출은 짧은 임대가 소유한다. 다른 worker의 늦은 결과는 lease 비교로 폐기한다.
        return jdbc.update(
                       "update account_deletion_step set lease_id=?,status='RUNNING',attempts=attempts+1,next_attempt_at=? where operation_id=? and step=? and status<>'COMPLETED' and next_attempt_at<=?",
                       lease, ts(now.plusSeconds(90)), id, step, ts(now))
                == 1;
    }

    public void finish(String id, String step, String lease, boolean complete, Instant now) {
        Integer attempts = jdbc.queryForObject(
                "select attempts from account_deletion_step where operation_id=? and step=?", Integer.class, id, step);
        long delay = complete ? 0 : Math.min(3600, 60L << Math.min(6, Math.max(0, attempts - 1)));
        jdbc.update(
                "update account_deletion_step set status=?,lease_id=null,next_attempt_at=? where operation_id=? and step=? and lease_id=?",
                complete ? "COMPLETED" : "PENDING", ts(now.plusSeconds(delay)), id, step, lease);
    }

    public void complete(String id, Instant now) {
        // 모든 필수 단계가 끝난 후에만 최소 상태 기록으로 전환하고 작업용 이메일을 제거한다.
        jdbc.update(
                "update account_deletion_operation set status='COMPLETED',completed_at=?,receipt_expires_at=?,audit_identity=null where operation_id=? and status='PENDING' and not exists (select 1 from account_deletion_step where operation_id=? and status<>'COMPLETED')",
                ts(now), ts(now.plusSeconds(7 * 86400)), id, id);
    }

    public void expireReceipts(Instant now) {
        jdbc.update(
                "update account_deletion_operation set receipt_hash=null where receipt_expires_at<=? and receipt_hash is not null",
                ts(now));
        jdbc.update("delete from account_deletion_proof where expires_at<?", ts(now.minusSeconds(86400)));
    }

    static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }
    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    public record Proof(String hash, long userId, String sid, String kind, String nonceHash, Instant expiresAt,
            Instant consumedAt) {}
    public record Operation(String operationId, long userId, String receiptHash, String status, Instant requestedAtUtc,
            Instant completedAtUtc, Instant receiptExpiresAtUtc, String auditIdentity) {}
}
