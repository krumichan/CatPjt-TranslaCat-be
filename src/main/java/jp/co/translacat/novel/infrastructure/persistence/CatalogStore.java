package jp.co.translacat.novel.infrastructure.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.novel.domain.CatalogModels;
import jp.co.translacat.novel.domain.CatalogExecutionBudget;
import jp.co.translacat.novel.domain.NovelProblem;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 작품 번역은 위치와 독립적으로 저장하고 목록마다 도착 순서를 영속화한다. */
@Repository
public class CatalogStore {
    private final NovelAccountFence accountFence;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate transaction;
    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};

    public CatalogStore(JdbcTemplate jdbc, ObjectMapper mapper, PlatformTransactionManager manager) {
        this(jdbc, mapper, manager, null);
    }

    @Autowired
    public CatalogStore(JdbcTemplate jdbc, ObjectMapper mapper, PlatformTransactionManager manager,
            NovelAccountFence accountFence) {
        this.accountFence = accountFence;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.transaction = new TransactionTemplate(manager);
    }

    public record Prepared(String cacheKey, String revision, String policy, CatalogModels.SourceCard source,
            Map<String, String> glossary) {}
    public record Work(String cacheKey, long actor, String language, CatalogModels.SourceCard source,
            Map<String, String> glossary, String owner, long fence, String traceId) {}

    /**
     * 현재 영어 작품 소개의 원문, 정책, 용어집과 일치하는 완료 결과에서 필요한 번역 필드만 찾는다.
     * @return 한 버전의 일치하는 저장 결과 또는 빈 맵
     */
    public Map<String, String> readyMetadata(
            String platform, String work, Map<String, String> raw, Map<String, String> glossary, String policy) {
        // 상세 조회도 현재 정책·용어집·전체 요청 원문이 일치하는 완료 결과 하나만 공유한다.
        // 서로 다른 원문 revision의 필드를 조합하거나 조회에서 새 유료 작업을 시작하지 않는다.
        var saved = readyCandidates(platform, work, "en", policy, null);
        for (Saved candidate : saved) {
            if (!candidate.glossary().equals(glossary) || !validResult(candidate.source(), candidate.result()))
                continue;
            // 후보의 용어집과 결과 구조가 유효한 경우에만 대상 원문을 필드별로 대조한다.
            boolean sameSource = raw.entrySet().stream().allMatch(
                    field -> java.util.Objects.equals(field.getValue(), candidate.source().text().get(field.getKey())));
            if (sameSource) {
                Map<String, String> result = new java.util.LinkedHashMap<>();
                raw.keySet().forEach(field -> result.put(field, candidate.result().get(field)));
                return Map.copyOf(result);
            }
        }
        return Map.of();
    }
    private record Saved(CatalogModels.SourceCard source, Map<String, String> glossary, Map<String, String> result) {}
    private record Page(String id, long actor, CatalogModels.Selector selector, CatalogModels.SourcePage source,
            boolean cancelled, long sequence, String traceId, String selectorHash) {}

    /**
     * 계정의 검색·순위 스냅샷을 만들고 원문 또는 공유 번역 항목과 연결한다.
     * @param requestKey 해당 계정에서 조회 작업을 재사용할 멱등 키
     * @return 같은 입력의 기존 스냅샷 ID 또는 새 작업 ID
     * @throws NovelProblem 동일 요청 키를 다른 대상에 사용하거나 계정 쓰기가 허용되지 않을 때
     */
    public synchronized String create(long actor, String platform, String requestKey, String selectorHash,
            CatalogModels.Selector selector, CatalogModels.SourcePage source, List<Prepared> prepared, String traceId) {
        // 탈퇴 접수와 같은 사용자 잠금 안에서 쓰기 전체를 확정한다.
        return withActiveActor(actor, () -> {
            var existing = jdbc.query(
                    "SELECT snapshot_id,selector_hash FROM novel_catalog_snapshot WHERE actor_id=? AND request_key=?",
                    (row, index) -> Map.entry(row.getString(1), row.getString(2)), actor, requestKey);

            // 생성 전에 기존 요청 키를 확인해 같은 선택 조건이면 같은 작업을 반환한다.
            if (!existing.isEmpty()) {
                if (!existing.getFirst().getValue().equals(selectorHash))
                    throw new NovelProblem("IDEMPOTENCY_CONFLICT", 409);
                return existing.getFirst().getKey();
            }

            // 목록 생성과 item 연결은 한 transaction이다. unique key는 다른 프로세스의 중복 명령도 막는다.
            String id = UUID.randomUUID().toString();
            try {
                transaction.executeWithoutResult(status -> {
                    // 스냅샷을 먼저 저장한 뒤 원문 또는 번역 링크를 같은 트랜잭션에서 연결한다.
                    jdbc.update(
                            "INSERT INTO novel_catalog_snapshot(snapshot_id,actor_id,platform,selector_hash,selector_json,source_json,request_key,cancelled,event_sequence,trace_id,created_at) VALUES(?,?,?,?,?,?,?,FALSE,0,?,?)",
                            id, actor, platform, selectorHash, json(selector), json(source), requestKey, traceId,
                            System.currentTimeMillis());
                    if (selector.language().equals("ja")) {
                        createOriginalItems(id, actor, platform, prepared, traceId);
                        return;
                    }
                    // 번역 항목의 공유 키를 조회하고 없으면 같은 원문·정책의 저장 번역을 재사용할 수 있는지 검사한다.
                    for (Prepared item : prepared) {
                        var states =
                                jdbc.query("SELECT state FROM novel_catalog_translation WHERE cache_key=? FOR UPDATE",
                                        (row, index) -> row.getString(1), item.cacheKey());
                        boolean cached = !states.isEmpty() && "READY".equals(states.getFirst());
                        if (states.isEmpty()) {
                            boolean original = selector.language().equals("ja");
                            // 기존 계정 전용 READY 행을 훼손하지 않고 공통 키에 같은 결과만 복사한다.
                            Saved reusable = original ? null : reusable(platform, selector.language(), item);
                            cached = reusable != null;
                            try {
                                jdbc.update(
                                        "INSERT INTO novel_catalog_translation(cache_key,actor_id,platform,work_id,source_revision,language,policy_identity,source_json,glossary_json,state,result_json,trace_id,diagnostics_json,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                                        item.cacheKey(), actor, platform, item.source().identifier(), item.revision(),
                                        selector.language(), item.policy(), json(item.source()), json(item.glossary()),
                                        original || reusable != null ? "READY" : "PENDING",
                                        json(original ? item.source().text()
                                                        : reusable == null ? Map.of()
                                                                           : reusable.result()),
                                        traceId, reusable == null ? "{}" : json(Map.of("sharedCacheReuse", true)),
                                        System.currentTimeMillis());
                            } catch (DuplicateKeyException race) {
                                // 계정이 달라도 공통 PK와 DB claim을 사용해 provider 중복 실행을 막는다.
                                cached = "READY".equals(jdbc.queryForObject(
                                        "SELECT state FROM novel_catalog_translation WHERE cache_key=?", String.class,
                                        item.cacheKey()));
                            }
                        }
                        jdbc.update(
                                "INSERT INTO novel_catalog_item(snapshot_id,item_id,cache_key,actual_rank,source_position,cached) VALUES(?,?,?,?,?,?)",
                                id, item.source().identifier(), item.cacheKey(), item.source().rank(),
                                item.source().sourcePosition(), cached);
                    }
                    // 준비된 캐시는 작업 제출 전에 먼저 도착 처리한다. 실제 rank로 정렬하지 않는다.
                    for (Prepared item : prepared) {
                        String state =
                                jdbc.queryForObject("SELECT state FROM novel_catalog_translation WHERE cache_key=?",
                                        String.class, item.cacheKey());
                        if (List.of("READY", "FAILED").contains(state))
                            publishToSnapshot(id, item.cacheKey());
                    }
                });
            } catch (DuplicateKeyException race) {
                // 동시 생성이 먼저 확정됐으면 요청 키 조회부터 다시 진행해 일반 멱등 계약을 적용한다.
                return create(actor, platform, requestKey, selectorHash, selector, source, prepared, traceId);
            }
            return id;
        });
    }

    // 일본어 원문 스냅샷의 공유 항목·링크를 일괄 기록한다. 번역 실행은 호출부가 따로 관리한다.
    private void createOriginalItems(String id, long actor, String platform, List<Prepared> prepared, String traceId) {
        if (prepared.isEmpty())
            return;

        // 공개 원문의 공유 행은 한 번에 조회한다. 다른 언어 번역의 claim·완료 순서 경로는 변경하지 않는다.
        Map<String, String> states = new java.util.HashMap<>();
        String placeholders = String.join(",", java.util.Collections.nCopies(prepared.size(), "?"));
        jdbc.query("SELECT cache_key,state FROM novel_catalog_translation WHERE cache_key IN (" + placeholders
                        + ") FOR UPDATE",
                row
                -> { states.put(row.getString("cache_key"), row.getString("state")); },
                prepared.stream().map(Prepared::cacheKey).toArray());

        // 기존 원문 행을 조회한 뒤 없는 키만 추가해 이미 저장된 결과와 순서를 보존한다.
        List<Object[]> translations = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (Prepared item : prepared) {
            if (states.containsKey(item.cacheKey()))
                continue;
            translations.add(new Object[] {item.cacheKey(), actor, platform, item.source().identifier(),
                    item.revision(), "ja", item.policy(), json(item.source()), json(item.glossary()), "READY",
                    json(item.source().text()), traceId, "{}", now});
        }
        if (!translations.isEmpty()) {
            // 중복 삽입 경합은 외부 create의 트랜잭션 재시도로 처리하며 기존 행을 덮어쓰지 않는다.
            jdbc.batchUpdate(
                    "INSERT INTO novel_catalog_translation(cache_key,actor_id,platform,work_id,source_revision,language,policy_identity,source_json,glossary_json,state,result_json,trace_id,diagnostics_json,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    translations);
        }

        // 원문은 처음부터 준비되어 있다. 새 snapshot의 도착 번호를 같은 순서로 한 번에 확정한다.
        List<Object[]> items = new ArrayList<>();
        long sequence = 0;
        for (Prepared item : prepared) {
            String state = states.getOrDefault(item.cacheKey(), "READY");
            Long arrival = List.of("READY", "FAILED").contains(state) ? ++sequence : null;
            items.add(new Object[] {id, item.source().identifier(), item.cacheKey(), item.source().rank(),
                    item.source().sourcePosition(), arrival, "READY".equals(states.get(item.cacheKey()))});
        }
        jdbc.batchUpdate(
                "INSERT INTO novel_catalog_item(snapshot_id,item_id,cache_key,actual_rank,source_position,arrival_sequence,cached) VALUES(?,?,?,?,?,?,?)",
                items);
        jdbc.update("UPDATE novel_catalog_snapshot SET event_sequence=? WHERE snapshot_id=?", sequence, id);
    }

    private Saved reusable(String platform, String language, Prepared item) {
        return readyCandidates(platform, item.source().identifier(), language, item.policy(), item.revision())
                .stream()
                .filter(candidate
                        -> candidate.glossary().equals(item.glossary())
                                && candidate.source().text().equals(item.source().text())
                                && validResult(candidate.source(), candidate.result()))
                .findFirst()
                .orElse(null);
    }

    // 완료된 결과 행을 최신 순으로 읽는다. 리비전이 지정된 경우 같은 원문 버전만 반환한다.
    private List<Saved> readyCandidates(String platform, String work, String language, String policy, String revision) {
        // 기존 배포의 계정별 키도 같은 내용 검사를 거친다. actor는 번역 내용의 identity가 아니다.
        String sql = "SELECT source_json,glossary_json,result_json FROM novel_catalog_translation "
                + "WHERE platform=? AND work_id=? AND language=? AND policy_identity=? AND state='READY'"
                + (revision == null ? "" : " AND source_revision=?") + " ORDER BY updated_at DESC";
        List<Object> arguments = new ArrayList<>(List.of(platform, work, language, policy));
        if (revision != null)
            arguments.add(revision);

        // 조회 조건에 맞춰 바인딩을 끝낸 뒤 저장된 JSON만 변환한다. 오래된 형식의 잘못된 값은 후보에서 제외한다.
        return jdbc
                .query(sql,
                        (row, index)
                                -> {
                            try {
                                return new Saved(read(row.getString("source_json"), CatalogModels.SourceCard.class),
                                        strings(row.getString("glossary_json")), strings(row.getString("result_json")));
                            } catch (IllegalStateException invalidStoredValue) {
                                // 과거 직렬화 오류는 캐시에서 제외한다. DB 연결/권한 오류까지 miss로 삼지 않는다.
                                return null;
                            }
                        },
                        arguments.toArray())
                .stream()
                .filter(java.util.Objects::nonNull)
                .toList();
    }

    private boolean validResult(CatalogModels.SourceCard source, Map<String, String> result) {
        if (!result.keySet().equals(source.text().keySet()))
            return false;
        return source.text().entrySet().stream().allMatch(field
                -> result.get(field.getKey()) != null
                        && (field.getValue().isBlank() || !result.get(field.getKey()).isBlank()));
    }

    public List<String> pending(long actor, String snapshotId) {
        page(actor, snapshotId);
        return jdbc.query(
                "SELECT t.cache_key FROM novel_catalog_item i JOIN novel_catalog_translation t ON t.cache_key=i.cache_key JOIN novel_catalog_snapshot s ON s.snapshot_id=i.snapshot_id WHERE i.snapshot_id=? AND s.cancelled=FALSE AND t.state='PENDING' ORDER BY i.source_position",
                (row, index) -> row.getString(1), snapshotId);
    }

    public synchronized Work claim(String key, long deadlineMs) {
        return transaction.execute(status -> claimInTransaction(key, deadlineMs));
    }

    // 현재 구독자가 있는 대기 작업을 한 실행으로 선점한다. 선점이 되면 실행에 필요한 원문·정책과 잠금 세대를 반환한다.
    private Work claimInTransaction(String key, long deadlineMs) {
        // 소비자가 없어진 대기 작업은 provider를 시작하지 않는다.
        if (subscribers(key) == 0)
            return null;
        // 소비자가 남아 있을 때만 실행 토큰을 발급하고 대기 상태와 시도 한도를 원자적으로 확인한다.
        String owner = UUID.randomUUID().toString();
        int changed = jdbc.update(
                "UPDATE novel_catalog_translation SET state='RUNNING',owner_token=?,fence=fence+1,lease_until=?,attempt_count=attempt_count+1,updated_at=? WHERE cache_key=? AND state='PENDING' AND attempt_count<3",
                owner, System.currentTimeMillis() + deadlineMs, System.currentTimeMillis(), key);
        if (changed == 0)
            return null;
        // 실행 소유권을 얻은 경우에만 새 상태를 스냅샷에 알린다.
        publish(key);
        return jdbc.queryForObject("SELECT * FROM novel_catalog_translation WHERE cache_key=?",
                (row, index)
                        -> new Work(key, row.getLong("actor_id"), row.getString("language"),
                                read(row.getString("source_json"), CatalogModels.SourceCard.class),
                                strings(row.getString("glossary_json")), owner, row.getLong("fence"),
                                row.getString("trace_id")),
                key);
    }

    public int subscribers(String key) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM novel_catalog_item i JOIN novel_catalog_snapshot s ON s.snapshot_id=i.snapshot_id WHERE i.cache_key=? AND s.cancelled=FALSE",
                Integer.class, key);
        return count == null ? 0 : count;
    }

    /**
     * 선점한 카탈로그 번역의 결과와 진단을 완료 상태로 새긴다.
     * @return 원래 실행의 소유권과 잠금 세대가 아직 유효해 상태가 반영됐는지 여부
     */
    public synchronized boolean ready(Work work, Map<String, String> result, Map<String, Object> diagnostics) {
        return Boolean.TRUE.equals(transaction.execute(status -> {
            // 현재 실행에만 완료 데이터를 허용하고 같은 트랜잭션에서 연결된 스냅샷에 반영한다.
            int changed = jdbc.update(
                    "UPDATE novel_catalog_translation SET state='READY',result_json=?,error_code=NULL,owner_token=NULL,lease_until=0,diagnostics_json=?,updated_at=? WHERE cache_key=? AND state='RUNNING' AND owner_token=? AND fence=? AND actor_id=?",
                    json(result), json(diagnostics), System.currentTimeMillis(), work.cacheKey(), work.owner(),
                    work.fence(), work.actor());
            if (changed == 1)
                publish(work.cacheKey());
            return changed == 1;
        }));
    }

    public synchronized void failed(Work work, String code) {
        transaction.executeWithoutResult(status -> {
            int changed = jdbc.update(
                    "UPDATE novel_catalog_translation SET state='FAILED',error_code=?,owner_token=NULL,lease_until=0,updated_at=? WHERE cache_key=? AND state='RUNNING' AND owner_token=? AND fence=? AND actor_id=?",
                    code, System.currentTimeMillis(), work.cacheKey(), work.owner(), work.fence(), work.actor());
            if (changed == 1)
                publish(work.cacheKey());
        });
    }

    public synchronized void rejectPending(String key, String code) {
        transaction.executeWithoutResult(status -> {
            if (jdbc.update(
                        "UPDATE novel_catalog_translation SET state='FAILED',error_code=? WHERE cache_key=? AND state='PENDING'",
                        code, key)
                    == 1)
                publish(key);
        });
    }

    /**
     * 실패한 카탈로그 항목의 새 재시도를 계정과 요청 키로 등록한다.
     * @return 대기열에 전달할 공유 번역 키
     * @throws NovelProblem 스냅샷이 취소됐거나 항목이 없고, 요청 키나 재시도 한도가 계약을 위반할 때
     */
    public synchronized String retry(long actor, String id, String itemId, String requestKey) {
        // 탈퇴 접수와 같은 사용자 잠금 안에서 쓰기 전체를 확정한다.
        return withActiveActor(actor, () -> {
            Page page = page(actor, id);
            if (page.cancelled())
                throw new NovelProblem("CATALOG_CANCELLED", 409);
            // 계정의 유효한 스냅샷에서만 작품에 연결된 공유 키를 찾는다.
            var keys = jdbc.query("SELECT cache_key FROM novel_catalog_item WHERE snapshot_id=? AND item_id=?",
                    (row, index) -> row.getString(1), id, itemId);
            if (keys.isEmpty())
                throw new NovelProblem("CATALOG_ITEM_NOT_FOUND", 404);
            String key = keys.getFirst();
            String target = id + ":" + itemId;
            transaction.executeWithoutResult(status -> {
                // 멱등 키가 이전에 가리켰던 대상을 먼저 확인해 같은 요청에 새 시도가 생기지 않게 한다.
                var prior = jdbc.query("SELECT target_key FROM novel_catalog_retry WHERE actor_id=? AND request_key=?",
                        (row, index) -> row.getString(1), actor, requestKey);
                if (!prior.isEmpty()) {
                    if (!prior.getFirst().equals(target))
                        throw new NovelProblem("IDEMPOTENCY_CONFLICT", 409);
                    return;
                }
                // 새 요청에 대해서만 재시도 제한을 검증하고 명령과 상태 전이를 같은 트랜잭션에서 저장한다.
                Integer exhausted = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM novel_catalog_translation WHERE cache_key=? AND state='FAILED' AND attempt_count>=3",
                        Integer.class, key);
                if (exhausted != null && exhausted > 0)
                    throw new NovelProblem("CATALOG_RETRY_LIMIT", 409);
                jdbc.update("INSERT INTO novel_catalog_retry(actor_id,request_key,target_key) VALUES(?,?,?)", actor,
                        requestKey, target);
                // READY와 RUNNING은 그대로 반환한다. 실패 카드 하나만 명시 명령으로 재개한다.
                int changed = jdbc.update(
                        "UPDATE novel_catalog_translation SET state='PENDING',error_code=NULL,updated_at=? WHERE cache_key=? AND state='FAILED' AND attempt_count<3",
                        System.currentTimeMillis(), key);
                if (changed == 1)
                    publish(key);
            });
            return key;
        });
    }

    /**
     * 계정의 카탈로그를 취소 상태로 표시하고 갱신된 상태를 반환한다.
     * 공유 번역의 다른 구독자는 기존 작업을 계속 조회할 수 있다.
     */
    public synchronized CatalogModels.Snapshot cancel(long actor, String id) {
        // 탈퇴 접수와 같은 사용자 잠금 안에서 쓰기 전체를 확정한다.
        return withActiveActor(actor, () -> {
            page(actor, id);

            // 계정 소유를 먼저 확인하고 아직 취소되지 않은 스냅샷의 순서를 갱신한다.
            jdbc.update(
                    "UPDATE novel_catalog_snapshot SET cancelled=TRUE,event_sequence=event_sequence+1 WHERE snapshot_id=? AND cancelled=FALSE",
                    id);
            return snapshot(actor, id);
        });
    }

    /**
     * 계정의 카탈로그에서 만료된 대기·실행 상태를 정리하고 최신 스냅샷을 반환한다.
     * @return 기존 작업과 이미 도착한 작품의 일관된 상태
     */
    public synchronized CatalogModels.Snapshot snapshot(long actor, String id) {
        page(actor, id);
        // 프로세스 중단으로 끝나지 않은 lease를 실패로 노출한다. GET에서는 새 유료 작업을 제출하지 않는다.
        transaction.executeWithoutResult(status -> {
            var queued = jdbc.query(
                    "SELECT t.cache_key FROM novel_catalog_translation t JOIN novel_catalog_item i ON i.cache_key=t.cache_key WHERE i.snapshot_id=? AND t.state='PENDING' AND t.updated_at<?",
                    (row, index) -> row.getString(1), id, System.currentTimeMillis() - CatalogExecutionBudget.QUEUE_MS);
            for (String key : queued) {
                int changed = jdbc.update(
                        "UPDATE novel_catalog_translation SET state='FAILED',error_code='CATALOG_QUEUE_INTERRUPTED' WHERE cache_key=? AND state='PENDING' AND updated_at<?",
                        key, System.currentTimeMillis() - CatalogExecutionBudget.QUEUE_MS);
                if (changed == 1)
                    publish(key);
            }

            // 대기 만료를 정리한 뒤 실행 소유권이 끝난 항목을 실패로 확정해 늦은 결과의 반영을 막는다.
            var abandoned = jdbc.query(
                    "SELECT t.cache_key FROM novel_catalog_translation t JOIN novel_catalog_item i ON i.cache_key=t.cache_key WHERE i.snapshot_id=? AND t.state='RUNNING' AND t.lease_until<?",
                    (row, index) -> row.getString(1), id, System.currentTimeMillis());
            for (String key : abandoned) {
                int changed = jdbc.update(
                        "UPDATE novel_catalog_translation SET state='FAILED',error_code='CATALOG_EXECUTION_INTERRUPTED',owner_token=NULL,fence=fence+1,lease_until=0 WHERE cache_key=? AND state='RUNNING' AND lease_until<?",
                        key, System.currentTimeMillis());
                if (changed == 1)
                    publish(key);
            }
        });

        // 만료 전이를 먼저 끝낸 뒤 같은 저장 상태의 스냅샷과 항목 순서를 조합한다.
        return transaction.execute(status -> snapshotInTransaction(actor, id));
    }

    // 같은 스냅샷 잠금에서 진행 번호, 상태 집계와 실제 도착한 작품만 읽는다.
    private CatalogModels.Snapshot snapshotInTransaction(long actor, String id) {
        // 도착 번호와 본문을 같은 snapshot lock 아래 읽어 cursor보다 새로운 본문이 앞서가지 않게 한다.
        jdbc.queryForObject(
                "SELECT snapshot_id FROM novel_catalog_snapshot WHERE snapshot_id=? AND actor_id=? FOR UPDATE",
                String.class, id, actor);
        Page page = page(actor, id);
        List<CatalogModels.Item> items = new ArrayList<>();
        int[] counts = new int[3];
        jdbc.query(
                "SELECT i.*,t.state,t.source_json,t.result_json,t.error_code FROM novel_catalog_item i JOIN novel_catalog_translation t ON t.cache_key=i.cache_key WHERE i.snapshot_id=? ORDER BY CASE WHEN i.arrival_sequence IS NULL THEN 1 ELSE 0 END,i.arrival_sequence,i.source_position",
                row
                -> {
                    // 완료·실패 집계에는 모든 연결 항목이 포함된다. 아직 도착 번호가 없는 항목은 표시 목록에는 넣지 않는다.
                    counts[0]++;
                    String state = row.getString("state");
                    if (state.equals("READY"))
                        counts[1]++;
                    if (state.equals("FAILED"))
                        counts[2]++;
                    long arrival = row.getLong("arrival_sequence");
                    if (row.wasNull())
                        return;
                    var source = read(row.getString("source_json"), CatalogModels.SourceCard.class);
                    Map<String, String> result = strings(row.getString("result_json"));
                    items.add(new CatalogModels.Item(row.getString("item_id"), source.identifier(),
                            row.getInt("actual_rank"), row.getInt("source_position"), state,
                            text(source.title(), result.get("title"), page.selector().language()),
                            text(source.author(), result.get("author"), page.selector().language()),
                            text(source.synopsis(), result.get("synopsis"), page.selector().language()),
                            text(source.statusText(), result.get("statusText"), page.selector().language()),
                            source.genreText(), source.isShortStory(), arrival, row.getString("error_code"),
                            row.getBoolean("cached")));
                },
                id);

        // 모든 상태를 모은 뒤 취소를 우선 반영하고 완료·부분 완료·진행 중을 구분한다.
        String state = page.cancelled()              ? "CANCELLED"
                : counts[1] == counts[0]             ? "SUCCEEDED"
                : counts[1] + counts[2] == counts[0] ? "PARTIAL"
                                                     : "RUNNING";
        return new CatalogModels.Snapshot(id, page.sequence(), state, counts[0], counts[1], counts[2],
                page.source().pageInfo(), page.selector(), List.copyOf(items), page.traceId(),
                page.source().sourceFetchMs());
    }

    // 계정 범위에서 스냅샷과 저장된 선택 조건을 읽는다. 해당 계정에 스냅샷이 없으면 404로 종료한다.
    private Page page(long actor, String id) {
        var pages = jdbc.query("SELECT * FROM novel_catalog_snapshot WHERE snapshot_id=? AND actor_id=?",
                (row, index)
                        -> new Page(id, actor, read(row.getString("selector_json"), CatalogModels.Selector.class),
                                read(row.getString("source_json"), CatalogModels.SourcePage.class),
                                row.getBoolean("cancelled"), row.getLong("event_sequence"), row.getString("trace_id"),
                                row.getString("selector_hash")),
                id, actor);
        if (pages.isEmpty())
            throw new NovelProblem("CATALOG_NOT_FOUND", 404);
        return pages.getFirst();
    }

    private void publish(String key) {
        var snapshots = jdbc.query(
                "SELECT snapshot_id FROM novel_catalog_item WHERE cache_key=?", (row, index) -> row.getString(1), key);
        for (String id : snapshots)
            publishToSnapshot(id, key);
    }

    // 공유 결과의 상태 전이를 스냅샷 순번에 반영한다. 작품의 최초 도착 번호는 반복 처리에서 보존한다.
    private void publishToSnapshot(String id, String key) {
        // row update가 snapshot의 도착 번호 할당을 직렬화한다. retry는 기존 번호를 유지한다.
        jdbc.update("UPDATE novel_catalog_snapshot SET event_sequence=event_sequence+1 WHERE snapshot_id=?", id);
        Long next = jdbc.queryForObject(
                "SELECT event_sequence FROM novel_catalog_snapshot WHERE snapshot_id=?", Long.class, id);
        String state =
                jdbc.queryForObject("SELECT state FROM novel_catalog_translation WHERE cache_key=?", String.class, key);

        // 전체 진행 번호는 상태 변경 시 증가하지만 항목 도착 번호는 성공 또는 실패가 확정된 경우에만 기록한다.
        if (List.of("READY", "FAILED").contains(state)) {
            jdbc.update(
                    "UPDATE novel_catalog_item SET arrival_sequence=COALESCE(arrival_sequence,?) WHERE snapshot_id=? AND cache_key=?",
                    next, id, key);
        }
    }

    private CatalogModels.Text text(String raw, String translated, String language) {
        return new CatalogModels.Text(raw, raw, language.equals("ko") ? translated : null,
                language.equals("ja") ? null : translated, language);
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception failure) {
            throw new IllegalStateException("Catalog serialization failed", failure);
        }
    }
    private <T> T read(String value, Class<T> type) {
        try {
            return mapper.readValue(value, type);
        } catch (Exception failure) {
            throw new IllegalStateException("Catalog stored value invalid", failure);
        }
    }
    private Map<String, String> strings(String value) {
        try {
            return mapper.readValue(value, STRINGS);
        } catch (Exception failure) {
            throw new IllegalStateException("Catalog stored translation invalid", failure);
        }
    }

    private <T> T withActiveActor(long actor, java.util.function.Supplier<T> action) {
        return accountFence == null ? action.get() : accountFence.active(actor, action);
    }

    private void withActiveActor(long actor, Runnable action) {
        if (accountFence == null)
            action.run();
        else
            accountFence.active(actor, action);
    }
}
