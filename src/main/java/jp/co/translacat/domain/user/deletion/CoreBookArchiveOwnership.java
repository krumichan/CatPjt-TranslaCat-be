package jp.co.translacat.domain.user.deletion;

import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 설정 및 원표가 복구돼도 Core 원장의 기존 가계부 소유 세대로만 신규 접수와 후속 완료를 허용한다. */
@Component
public final class CoreBookArchiveOwnership {
    private static final String STEP = "SRC:ACCOUNTBOOK";
    private final JdbcTemplate jdbc;
    private final ObjectProvider<AccountDeletionDomainCleanup> domains;
    private final Environment environment;

    /** 처리기는 지연 조회한다. Archive 빈과 관리 원장은 서로 먼저 기동할 수 있다. */
    public CoreBookArchiveOwnership(JdbcTemplate jdbc, ObjectProvider<AccountDeletionDomainCleanup> domains,
            Environment environment) {
        this.jdbc = jdbc;
        this.domains = domains;
        this.environment = environment;
    }

    /** 신규 접수 전에 저장된 소유자 및 실제 카탈로그를 검사한다. */
    public void requireReady() {
        configured();
    }

    /** 기존 Core 탈퇴 원장·필수 단계와 같은 접수 트랜잭션에서 해당 작업의 소유 세대를 보존한다. */
    public void register(String operationId) {
        Owner current = configured();
        if ("EMPTY".equals(current.binding().mode())) {
            return;
        }
        requireStep(operationId);
        jdbc.update("""
                insert into core_book_bridge_registration (operation_id,mode,generation) values (?,?,?)
                """, operationId, current.binding().mode(), current.binding().generation());
    }

    /** 바뀐 세대나 원장/필수 단계 유실은 기존 미완료 작업이 자동으로 이어받지 않게 한다. */
    public boolean canProcess(String operationId) {
        try {
            requireRegistered(operationId, configured());
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** 같은 작업의 승인 예약을 V6 호출 전에 확인한다. 다른 소유자에는 기존 경로를 유지한다. */
    boolean prepareReplicaClose(AccountDeletionStore.Operation operation) {
        Owner owner = configured();
        requireRegistered(operation.operationId(), owner);
        return !(owner.cleanup() instanceof CoreArchiveBookBridge bridge) || bridge.prepareReplicaClose(operation);
    }

    /** 현재 작업의 등록을 확인한 뒤 ARCHIVE 경로의 정확한 소유 세대를 반환한다. */
    String archivedGeneration(String id) {
        Owner owner = configured();
        requireRegistered(id, owner);
        return "ARCHIVE".equals(owner.binding().mode()) ? owner.binding().generation() : null;
    }

    /** 기존 로컬 또는 Archive 등록 중 이 작업에 고정된 소유 세대를 반환한다. */
    String registeredFinalizerGeneration(String id) {
        Owner owner = configured();
        requireRegistered(id, owner);
        if ("LEGACY".equals(owner.binding().mode())) {
            return "legacy";
        }
        return owner.binding().generation();
    }

    /** 현재 DATA와 AUDIT 실행을 고정하고 #3803의 두 효과 재검사 ACK를 DB 잠금 밖에서 받는다. */
    JointProof inspectJointCompletion(AccountDeletionStore.Operation operation) {
        Instant started = Instant.now();
        String id = operation.operationId();
        Owner owner = configured();
        requireRegistered(id, owner);
        if (!(owner.cleanup() instanceof CoreArchiveBookBridge bridge)) {
            return null;
        }

        String generation = owner.binding().generation();
        var flights = completedFlights(id, generation, false);
        if (flights.size() != 2 || !bridge.verifyCompletedAudit(operation)) {
            return null;
        }
        // DATA·AUDIT 실행 식별자와 해당 작업만 남긴다. 감사 원문과 응답 본문은 보관하지 않는다.
        String evidence = DeletionTokens.hash(String.join("\n",
                id, Long.toString(operation.userId()), operation.requestedAtUtc().toString(), generation,
                flights.toString()));
        return new JointProof(id, operation.userId(), operation.requestedAtUtc(), generation, flights,
                started.plusSeconds(30), evidence);
    }

    /** 최종 트랜잭션에서만 같은 ACK의 로컬 실행, 예약 해제 및 현재 세대를 검증한다. */
    boolean matchesJointCompletion(AccountDeletionStore.Operation op, JointProof proof) {
        return proof != null && Instant.now().isBefore(proof.deadline())
                && op.operationId().equals(proof.operation()) && op.userId() == proof.actor()
                && op.requestedAtUtc().equals(proof.requestedAt())
                && proof.generation().equals(archivedGeneration(op.operationId()))
                && proof.flights().equals(completedFlights(op.operationId(), proof.generation(), true));
    }

    // 두 단계가 같은 세대의 DONE이고 계정 예약이 남아 있지 않은 경우의 좁은 식별자만 대조한다.
    private List<CompletedFlight> completedFlights(String id, String generation, boolean lock) {
        if (jdbc.queryForObject("select count(*) from core_book_bridge_pin where operation_id=?", Integer.class,
                id) != 0) {
            return List.of();
        }
        return jdbc.query("""
                select phase,attempt,ticket,scope,audit_cutoff from core_book_bridge_flight
                where operation_id=? and generation=? and state='DONE' and phase in ('DATA','AUDIT')
                order by phase
                """ + (lock ? " for update" : ""), (row, index) -> {
                    var cutoff = row.getTimestamp("audit_cutoff");
                    return new CompletedFlight(row.getString("phase"), row.getLong("attempt"),
                            row.getString("ticket"), row.getString("scope"), cutoff == null ? null : cutoff.toInstant());
                }, id, generation);
    }

    record CompletedFlight(String phase, long attempt, String ticket, String scope, Instant cutoff) {}
    record JointProof(String operation, long actor, Instant requestedAt, String generation,
                      List<CompletedFlight> flights, Instant deadline, String evidence) {}

    /** Core 최종 완료 전, Archive 감사 ACK를 기존 예약값으로 재검증한다. */
    public boolean verifyCompletion(AccountDeletionStore.Operation operation) {
        try {
            Owner owner = configured();
            requireRegistered(operation.operationId(), owner);
            return !(owner.cleanup() instanceof CoreArchiveBookBridge bridge) || bridge.verifyCompletedAudit(operation);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** 동일 phase·generation이 확인됐을 때만 기존 Core 원표 접근을 허용한다. */
    public static void requireLegacy(JdbcTemplate jdbc) {
        Binding binding = readBinding(jdbc);
        if (!"LEGACY".equals(binding.mode()) || binding.generation() != null) {
            throw new IllegalStateException("Legacy accountbook owner is fenced");
        }
        requireTableCount(jdbc, 14);
    }

    /** Archive 설정과 배포 원장이 일치해도 원표가 Core에 다시 생기면 처리하지 않는다. */
    static void requireArchive(JdbcTemplate jdbc, String generation) {
        Binding binding = readBinding(jdbc);
        if (!"ARCHIVE".equals(binding.mode()) || !generation.equals(binding.generation())) {
            throw new IllegalStateException("Legacy accountbook archive generation unavailable");
        }
        requireTableCount(jdbc, 0);
    }

    // 외부 HTTP는 실행하지 않는다. 원장 바인딩과 실제 등록 처리기가 같은 소유자로 확인되어야 한다.
    private Owner configured() {
        List<AccountDeletionDomainCleanup> handlers = domains.stream()
                .filter(handler -> "ACCOUNTBOOK".equals(handler.domain())).toList();
        int bridgeTables = tableCount("""
                'core_book_bridge_binding','core_book_bridge_registration','core_book_bridge_flight','core_book_bridge_pin'
                """, false);
        if (bridgeTables == 0 && explicitlyUnowned(handlers)) {
            return new Owner(new Binding("EMPTY", null), null);
        }
        if (bridgeTables != 4) {
            throw new IllegalStateException("Accountbook ownership catalog is incomplete");
        }
        Binding binding = readBinding(jdbc);
        if ("EMPTY".equals(binding.mode()) && binding.generation() == null && explicitlyUnowned(handlers)) {
            Boolean history = jdbc.queryForObject("""
                    select exists(select 1 from core_book_bridge_registration) or
                           exists(select 1 from core_book_bridge_flight) or exists(select 1 from core_book_bridge_pin)
                    """, Boolean.class);
            if (!Boolean.FALSE.equals(history)) {
                throw new IllegalStateException("Accountbook archive history is present");
            }
            return new Owner(binding, null);
        }
        if (handlers.size() != 1) {
            throw new IllegalStateException("Exactly one accountbook lifecycle owner is required");
        }
        AccountDeletionDomainCleanup handler = handlers.getFirst();
        if (handler instanceof CoreArchiveBookBridge bridge) {
            requireArchive(jdbc, bridge.boundGeneration());
            if (!bridge.boundGeneration().equals(binding.generation())) {
                throw new IllegalStateException("Accountbook archive binding changed");
            }
        } else {
            requireLegacy(jdbc);
            if (!"LEGACY".equals(binding.mode())) {
                throw new IllegalStateException("Accountbook legacy binding changed");
            }
        }
        return new Owner(binding, handler);
    }

    // archive 작업에는 immutable 등록이 필수다. 설치 전 접수한 LEGACY 작업만 같은 원본에서 기존 단계로 배수한다.
    private void requireRegistered(String id, Owner current) {
        if ("EMPTY".equals(current.binding().mode())) {
            return;
        }
        requireStep(id);
        var registrations = jdbc.query("""
                select mode,generation from core_book_bridge_registration where operation_id=?
                """, (row, number) -> new Binding(row.getString("mode"), row.getString("generation")), id);
        if (registrations.isEmpty() && "LEGACY".equals(current.binding().mode())) {
            return;
        }
        if (registrations.size() != 1 || !registrations.getFirst().equals(current.binding())) {
            throw new IllegalStateException("Accountbook lifecycle registration absent or changed");
        }
    }

    // 명시적으로 구 모듈을 설치하지 않은 Core만 예외다. 플래그 누락 또는 한 표만의 유실을 예외로 해석하지 않는다.
    private boolean explicitlyUnowned(List<AccountDeletionDomainCleanup> handlers) {
        if (!handlers.isEmpty() || !Boolean.FALSE.equals(
                environment.getProperty("translacat.embedded.accountbook-enabled", Boolean.class))
                || !Boolean.FALSE.equals(
                environment.getProperty("translacat.embedded.accountbook-cleanup-enabled", Boolean.class))
                || Boolean.TRUE.equals(
                environment.getProperty("translacat.archive.accountbook-legacy.enabled", Boolean.class))) {
            return false;
        }
        requireTableCount(jdbc, 0);
        Boolean anyStep = jdbc.queryForObject("""
                select exists(select 1 from account_deletion_step where step='SRC:ACCOUNTBOOK')
                """, Boolean.class);
        return Boolean.FALSE.equals(anyStep);
    }

    // 보관 확인 및 연결부 트랜잭션이 다른 세대의 접수 기록으로 실행되지 않게 한다.
    static void requireArchivedRegistration(JdbcTemplate jdbc, String operationId, String generation) {
        requireArchive(jdbc, generation);
        Integer matched = jdbc.queryForObject("""
                select count(*) from core_book_bridge_registration r join account_deletion_step s
                    on s.operation_id=r.operation_id and s.step='SRC:ACCOUNTBOOK'
                where r.operation_id=? and r.mode='ARCHIVE' and r.generation=?
                """, Integer.class, operationId, generation);
        if (!Integer.valueOf(1).equals(matched)) {
            throw new IllegalStateException("Accountbook archive operation registration unavailable");
        }
    }

    // 다른 도메인의 단계나 캐시 상태를 완료 증거로 사용하지 않는다.
    private void requireStep(String operationId) {
        Integer count = jdbc.queryForObject("""
                select count(*) from account_deletion_step where operation_id=? and step=?
                """, Integer.class, operationId, STEP);
        if (!Integer.valueOf(1).equals(count)) {
            throw new IllegalStateException("Accountbook lifecycle step unavailable");
        }
    }

    // 같은 트랜잭션 안에서는 관리 모드 변경이 장부 완료·접수 직전에 끼어들지 못하게 한다.
    private static Binding readBinding(JdbcTemplate jdbc) {
        return jdbc.queryForObject("""
                select mode,generation from core_book_bridge_binding where singleton=1 for share
                """, (row, number) -> new Binding(row.getString("mode"), row.getString("generation")));
    }

    // 부분 복원이나 VIEW로 가려진 표도 원표의 검증을 우회할 수 없다.
    private static void requireTableCount(JdbcTemplate jdbc, int expected) {
        String names = """
                'account_book','account_book_invitation','account_book_member','account_book_monthly_goals',
                 'account_book_transactions','currency','exchange_rate','receipt_batch_registration','receipt_keyword',
                 'receipt_ocr_setting','account_book_category','account_book_fixed_cost',
                 'account_book_spending_analysis','account_book_spending_analysis_job'
                """;
        if (expected != tableCount(jdbc, names, false) || expected != tableCount(jdbc, names, true)) {
            throw new IllegalStateException("Core accountbook catalog does not match the owner binding");
        }
    }

    private int tableCount(String names, boolean physical) {
        return tableCount(jdbc, names, physical);
    }

    // SQL 식별자는 내부 상수만 사용한다. 보이는 VIEW도 독립 설치의 구 원표 단서로 센다.
    private static int tableCount(JdbcTemplate jdbc, String names, boolean physical) {
        String sql = "select count(*) from information_schema.tables where table_schema=database() and table_name in ("
                + names + ")" + (physical ? " and table_type='BASE TABLE'" : "");
        return jdbc.queryForObject(sql, Integer.class);
    }

    private record Binding(String mode, String generation) {}
    private record Owner(Binding binding, AccountDeletionDomainCleanup cleanup) {}
}
