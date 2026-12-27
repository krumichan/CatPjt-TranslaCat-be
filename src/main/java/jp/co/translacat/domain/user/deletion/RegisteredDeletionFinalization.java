package jp.co.translacat.domain.user.deletion;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Core가 접수한 필수 모듈의 전체 범위·임대·최종 거래를 관리한다. 각 증명의 형식은 모듈이 관리한다. */
@Component
final class RegisteredDeletionFinalization {
    static final String BARRIER = "CORE_FINALIZE";
    private static final String OBJECTS = "BE_OBJECTS";
    private static final List<String> REGISTRY_COLUMNS = List.of("finalization_version", "finalization_plan",
            "finalization_plan_digest", "finalization_evidence");
    private final boolean accepting;
    private final Map<String, DeletionFinalizationParticipant> modules;
    private final JdbcTemplate jdbc;
    private final AccountDeletionStore store;
    private final AccountDeletionPersonalData personal;
    private final AuditArchiveLifecycle audit;
    private final TransactionTemplate tx;
    private final ObjectMapper json = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /** 서로 다른 설치에서도 기존에 접수한 작업은 원래 모듈 식별자로만 재개한다. */
    RegisteredDeletionFinalization(JdbcTemplate jdbc, AccountDeletionStore store, AccountDeletionPersonalData personal,
            AuditArchiveLifecycle audit, PlatformTransactionManager manager,
            List<DeletionFinalizationParticipant> participants,
            @Value("${account.deletion.finalization-v2.enabled:false}") boolean accepting) {
        this.jdbc = jdbc;
        this.store = store;
        this.personal = personal;
        this.audit = audit;
        this.tx = new TransactionTemplate(manager);
        this.accepting = accepting;
        var registered = new LinkedHashMap<String, DeletionFinalizationParticipant>();
        for (var participant : participants) {
            if (registered.putIfAbsent(participant.id(), participant) != null) {
                throw new IllegalStateException("Duplicate finalization participant");
            }
        }
        this.modules = Map.copyOf(registered);
    }

    /** 명시적으로 새 접수를 선택했는지 나타낸다. 기존 등록의 재개에는 이 스위치가 필요하지 않다. */
    boolean accepting() {
        return accepting;
    }

    /** 신규 등록이 활성일 때 현재 접수 계정이 원장의 네 필드를 조회할 수 있는지 확인한다. */
    void requireAdmissionReady() {
        if (!accepting) {
            return;
        }
        try {
            jdbc.queryForList("select " + String.join(",", REGISTRY_COLUMNS)
                    + " from account_deletion_operation where 1=0");
        } catch (DataAccessException unavailable) {
            throw AccountDeletionRemoteClients.unavailable();
        }
    }

    /** 모듈이 없을 때도 빈 등록을 영속해, 나중에 추가된 모듈과 구 원장을 구별한다. */
    void register(String id, Instant now) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw AccountDeletionRemoteClients.unavailable();
        }
        var registrations = new ArrayList<DeletionFinalizationParticipant.Registration>();
        for (String key : modules.keySet().stream().sorted().toList()) {
            var item = modules.get(key).register(id, now);
            if (item != null) {
                require(key.equals(item.module()));
                registrations.add(item);
            }
        }
        store.addRequiredSteps(id, List.of(BARRIER), now);
        var plan = new Plan(List.copyOf(registrations), roster(id));
        require(plan.valid());
        String packed = pack(plan);
        require(jdbc.update("""
                update account_deletion_operation set finalization_version=2,finalization_plan=?,
                    finalization_plan_digest=? where operation_id=? and status='PENDING'
                    and finalization_version is null
                """, packed, DeletionTokens.hash(packed), id) == 1);
    }

    /** 구 작업만 null을 돌려준다. 등록 표식·구성·단계 중 하나만 남은 복구본은 보류한다. */
    Plan load(String id) {
        var operation = jdbc.queryForMap("select * from account_deletion_operation where operation_id=?", id);
        // 활성 등록 스키마가 사라졌으면 구 처리기로 내려가지 않고 복구를 기다린다.
        require(!accepting || REGISTRY_COLUMNS.stream().allMatch(operation::containsKey));
        var steps = roster(id);
        var version = operation.get("finalization_version");
        var packed = operation.get("finalization_plan");
        var digest = operation.get("finalization_plan_digest");
        if (version == null && packed == null && digest == null && !steps.contains(BARRIER)
                && operation.get("finalization_evidence") == null) {
            return null;
        }
        require(version instanceof Number number && number.intValue() == 2
                && packed instanceof String && digest instanceof String
                && DeletionTokens.hash((String) packed).equals(digest)
                && operation.get("finalization_evidence") == null);
        Plan plan;
        try {
            plan = json.readValue((String) packed, Plan.class);
        } catch (java.io.IOException invalid) {
            throw AccountDeletionRemoteClients.unavailable();
        }
        require(plan != null && plan.valid() && plan.steps().equals(steps));
        return plan;
    }

    /** 현재 등록으로 대체하지 않고 접수 당시에 고정된 모듈만 조회한다. */
    boolean available(String id, Plan plan) {
        for (var registration : plan.registrations()) {
            var module = modules.get(registration.module());
            if (module == null || !module.matches(id, registration)) {
                return false;
            }
        }
        return true;
    }

    /** 선행 도메인의 추가 검사도 접수된 모듈에만 요청하고 잠금 밖에서 수행한다. */
    boolean beforeOrdinary(AccountDeletionStore.Operation op, Plan plan, String step) {
        for (var registration : plan.registrations()) {
            var module = modules.get(registration.module());
            if (module == null || !module.beforeOrdinary(op, step)) {
                return false;
            }
        }
        return true;
    }

    /** 일반 단계가 끝나면 모든 등록 모듈의 유효 증명을 한 거래에서 소비한다. */
    void finish(AccountDeletionStore.Operation operation, Plan plan) {
        require(!TransactionSynchronizationManager.isActualTransactionActive());
        String id = operation.operationId();
        var group = plan.heldSteps();
        var attempt = tx.execute(status -> {
            if (!current(operation, plan, false)) {
                return null;
            }
            Instant now = Instant.now();
            var lease = new DeletionFinalizationParticipant.Lease(UUID.randomUUID().toString(), now.plusSeconds(90));
            // 같은 임대로 모든 단계가 확보된 경우에만 모듈 고유 challenge도 커밋한다.
            for (String step : group) {
                if (!store.claim(id, step, lease.token(), now)) {
                    status.setRollbackOnly();
                    return null;
                }
            }
            var callbacks = new LinkedHashMap<String, DeletionFinalizationParticipant.PendingProof>();
            for (var registration : plan.registrations()) {
                var pending = modules.get(registration.module()).claim(operation, registration, lease);
                require(pending != null);
                callbacks.put(registration.module(), pending);
            }
            return new Attempt(lease, callbacks);
        });
        if (attempt == null) {
            return;
        }

        // 각 콜백은 자신의 서비스만 확인한다. HTTP와 객체 처리는 Core 거래가 열린 동안 실행하지 않는다.
        var proofs = new LinkedHashMap<String, DeletionFinalizationParticipant.PreparedProof>();
        for (var callback : attempt.callbacks().entrySet()) {
            var proof = callback.getValue().inspect();
            if (proof == null || !Instant.now().isBefore(proof.deadline())) {
                return;
            }
            proofs.put(callback.getKey(), proof);
        }

        if (store.remaining(id).contains(OBJECTS)) {
            if (!cleanObjects(operation, plan, attempt, proofs)) {
                return;
            }
            for (var entry : proofs.entrySet()) {
                var refreshed = entry.getValue().refresh();
                if (refreshed == null) {
                    return;
                }
                entry.setValue(refreshed);
            }
        }
        tx.executeWithoutResult(status -> {
            if (!ready(operation, plan, attempt, proofs, true)) {
                return;
            }
            var evidence = new LinkedHashMap<String, String>();
            for (var entry : proofs.entrySet()) {
                String digest = entry.getValue().consume();
                require(digest != null && digest.matches("[0-9a-f]{64}"));
                evidence.put(entry.getKey(), digest);
            }
            // 모듈은 증거를 기록하고, 단계·사용자·영수증의 완료는 Core만 기록한다.
            for (String step : group) {
                require(jdbc.update("""
                        update account_deletion_step set status='COMPLETED',lease_id=null
                        where operation_id=? and step=? and status='RUNNING' and lease_id=? and next_attempt_at>?
                        """, id, step, attempt.lease().token(), AccountDeletionStore.ts(Instant.now())) == 1);
            }
            require(jdbc.update("""
                    update account_deletion_operation set finalization_evidence=?
                    where operation_id=? and status='PENDING' and finalization_version=2
                    and finalization_evidence is null
                    """, pack(evidence), id) == 1);
            require(jdbc.update("""
                    update `user` set account_state='DELETED' where id=? and account_state='DELETION_PENDING'
                    """, operation.userId()) == 1);
            require(fresh(attempt, proofs));
            store.complete(id, Instant.now());
            require("COMPLETED".equals(store.operation(id, true).orElseThrow().status()));
        });
    }

    // 기존 보호 시간을 유지하면서 이번 임대에서 증명한 단계만 객체 검사 대기에서 제외한다.
    private boolean cleanObjects(AccountDeletionStore.Operation op, Plan plan, Attempt attempt,
            Map<String, DeletionFinalizationParticipant.PreparedProof> proofs) {
        String id = op.operationId();
        String token = attempt.lease().token();
        boolean claimed = Boolean.TRUE.equals(tx.execute(status -> ready(op, plan, attempt, proofs, false)
                && store.claim(id, OBJECTS, token, Instant.now())));
        if (!claimed) {
            return false;
        }
        boolean cleaned = personal.cleanObjectsWithVerifiedOwners(id, plan.provedOwners());
        return Boolean.TRUE.equals(tx.execute(status -> {
            boolean usable = cleaned && ready(op, plan, attempt, proofs, false);
            store.finish(id, OBJECTS, token, usable, Instant.now());
            return usable;
        }));
    }

    // 작업·사용자·전체 구조와 모듈별 증거가 모두 최신일 때만 완료 거래를 시작한다.
    private boolean ready(AccountDeletionStore.Operation op, Plan plan, Attempt attempt,
            Map<String, DeletionFinalizationParticipant.PreparedProof> proofs, boolean objectsDone) {
        if (!fresh(attempt, proofs) || !current(op, plan, objectsDone) || !audit.canComplete(op.operationId())) {
            return false;
        }
        var active = jdbc.queryForList("""
                select step from account_deletion_step where operation_id=? and status='RUNNING'
                    and lease_id=? and next_attempt_at>?
                """, String.class, op.operationId(), attempt.lease().token(),
                AccountDeletionStore.ts(Instant.now()));
        return active.containsAll(plan.heldSteps())
                && proofs.values().stream().allMatch(DeletionFinalizationParticipant.PreparedProof::stillValid);
    }

    // 동일 작업 행을 잠근 다음 고정 모듈과 다른 의무, 현재 차단 상태를 대조한다.
    private boolean current(AccountDeletionStore.Operation op, Plan plan, boolean objectsDone) {
        String id = op.operationId();
        var observed = store.operation(id, true).orElse(null);
        if (observed == null || !"PENDING".equals(observed.status()) || observed.userId() != op.userId()
                || !observed.requestedAtUtc().equals(op.requestedAtUtc())
                || !Objects.equals(observed.auditIdentity(), op.auditIdentity())
                || !plan.equals(load(id)) || !available(id, plan) || !audit.canProcess(id)) {
            return false;
        }
        if (!jdbc.queryForList("select account_state from `user` where id=? for update", String.class, op.userId())
                .equals(List.of("DELETION_PENDING"))) {
            return false;
        }
        var remaining = new HashSet<>(store.remaining(id));
        if (!objectsDone) {
            remaining.remove(OBJECTS);
        }
        return remaining.equals(Set.copyOf(plan.heldSteps()));
    }

    // 느린 외부 결과를 사용하기 전에 Core 임대와 모든 증명 기한을 각각 확인한다.
    private static boolean fresh(Attempt attempt, Map<String, DeletionFinalizationParticipant.PreparedProof> proofs) {
        Instant now = Instant.now();
        return now.isBefore(attempt.lease().deadline()) && proofs.values().stream()
                .allMatch(proof -> now.isBefore(proof.deadline()));
    }

    // 방금 확인한 단계 자체의 삭제·변경도 현재 트랜잭션에서 직렬화한다.
    private List<String> roster(String id) {
        return jdbc.queryForList("select step from account_deletion_step where operation_id=? order by step for update",
                String.class, id);
    }

    // 고정 등록과 비개인 증거만 원장에 직렬화한다.
    private String pack(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw AccountDeletionRemoteClients.unavailable();
        }
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw AccountDeletionRemoteClients.unavailable();
        }
    }

    record Plan(List<DeletionFinalizationParticipant.Registration> registrations, List<String> steps) {
        /** 등록이 겹치거나 Core의 고유 단계·감사 의무를 다른 모듈에 할당한 구성은 보류한다. */
        boolean valid() {
            if (registrations == null || steps == null || !steps.containsAll(List.of(BARRIER, OBJECTS, "BE_DATA"))) {
                return false;
            }
            var names = new HashSet<String>();
            var claimed = new HashSet<String>();
            for (var value : registrations) {
                if (value == null || value.module() == null || !value.module().matches("[a-z][a-z0-9-]{0,39}")
                        || !names.add(value.module()) || value.generation() == null || value.generation().isBlank()
                        || value.steps().isEmpty()) {
                    return false;
                }
                for (String step : value.steps()) {
                    if (!step.matches("[A-Z][A-Z0-9_:]{0,23}") || !steps.contains(step) || !claimed.add(step)
                            || step.startsWith("BE_") || step.startsWith("CORE_") || step.startsWith("SRC:ARCHIVE_")) {
                        return false;
                    }
                }
            }
            return true;
        }

        /** 이 계획에 귀속된 모듈 단계와 공용 확정 단계만 묶는다. */
        List<String> heldSteps() {
            var held = new ArrayList<String>();
            held.add(BARRIER);
            registrations.forEach(value -> held.addAll(value.steps()));
            return held;
        }

        /** 기존 객체 단계의 선행 검사를 생략할 수 있는 이미 증명한 소유자 집합이다. */
        List<String> provedOwners() {
            return heldSteps().stream().filter(step -> step.startsWith("SRC:")).toList();
        }
    }

    private record Attempt(DeletionFinalizationParticipant.Lease lease,
                           Map<String, DeletionFinalizationParticipant.PendingProof> callbacks) {}
}
