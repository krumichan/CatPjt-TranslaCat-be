package jp.co.translacat.novel.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.novel.domain.*;
import jp.co.translacat.novel.infrastructure.persistence.CatalogStore;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** 유료 작업은 명시 명령에서만 제출한다. 조회와 재연결은 저장 상태만 읽는다. */
@Service
public class CatalogCommandService {
    private final CatalogStore store;
    private final NovelRepository repository;
    private final NovelPorts.Ai ai;
    private final NovelExecutionSettings settings;
    private final FairAiScheduler scheduler;
    private final ObjectMapper mapper;

    public CatalogCommandService(CatalogStore store, NovelRepository repository, NovelPorts.Ai ai,
            NovelExecutionSettings settings, FairAiScheduler scheduler, ObjectMapper mapper) {
        this.store = store;
        this.repository = repository;
        this.ai = ai;
        this.settings = settings;
        this.scheduler = scheduler;
        this.mapper = mapper;
    }

    /**
     * 현재 계정의 소설 카탈로그 작업을 생성하거나 동일 요청 키의 기존 작업과 연결한다.
     * @param actor 작업의 소유자 계정
     * @param platform 원문을 제공한 플랫폼
     * @param request 선택 조건·공개 원문 카드·멱등 키
     * @param traceId 요청과 비동기 작업에 연결할 상관 ID
     * @return 상태 조회에 사용할 스냅샷 ID. 저장 이후 처리할 항목만 대기열에 추가한다.
     */
    public String start(long actor, String platform, CatalogModels.Start request, String traceId) {
        if (request == null || request.selector() == null || request.source() == null)
            invalid();
        token(request.idempotencyKey());
        String normalized = EpisodeKey.normalizePlatform(platform);
        String selectorHash = hash(normalized + "|" + json(request.selector()));
        String policy = policyIdentity(settings, ai);
        List<CatalogStore.Prepared> prepared = new ArrayList<>();

        // 공개 작품 번역은 계정·순위·검색어와 독립적으로 공유한다. 실제 원문·언어·정책·용어집이 같아야 한다.
        for (var card : request.source().cards()) {
            // 원문 표시는 번역 용어집을 사용하지 않는다. 50개 작품의 불필요한 DB 조회도 만들지 않는다.
            Map<String, String> glossary = request.selector().language().equals("ja")
                    ? Map.of()
                    : repository
                              .glossary(new EpisodeKey(normalized, card.identifier(), "1"), actor,
                                      request.selector().language().equals("en") ? "en" : "ko")
                              .terms();
            String revision = hash(json(new TreeMap<>(card.text())));
            String key = hash(json(List.of("catalog-shared-v1", normalized, card.identifier(), revision,
                    request.selector().language(), policy, new TreeMap<>(glossary))));
            prepared.add(new CatalogStore.Prepared(key, revision, policy, card, glossary));
        }

        // 공유 식별자를 확정해 저장한 뒤에만 대기열을 구성한다. 재전송에서 이미 처리한 항목은 다시 제출하지 않는다.
        String id = store.create(
                actor,
                normalized,
                request.idempotencyKey(),
                selectorHash,
                request.selector(),
                request.source(),
                prepared,
                traceId);
        for (String key : store.pending(actor, id))
            enqueue(actor, key);
        return id;
    }

    /**
     * 사용자가 명시적으로 다시 요청한 카탈로그 항목을 재시도 대기열로 보낸다.
     * @param actor 스냅샷의 소유자로 확인할 계정
     * @param id 카탈로그 스냅샷 ID
     * @param itemId 다시 요청할 작품 항목 ID
     * @param requestKey 이 재시도에 사용하는 멱등 키
     */
    public void retry(long actor, String id, String itemId, String requestKey) {
        token(id);
        token(itemId);
        token(requestKey);

        // 작업 범위와 멱등 키를 검증하고 저장소가 재시도를 승인한 결과만 대기열에 넣는다.
        enqueue(actor, store.retry(actor, id, itemId, requestKey));
    }

    public CatalogModels.Snapshot cancel(long actor, String id) {
        token(id);
        return store.cancel(actor, id);
    }

    // 공유 항목을 실행기에 제출하고 시작하지 못한 요청과 실행 실패를 각각 저장 상태에 반영한다.
    private void enqueue(long actor, String key) {
        AtomicLong queueMs = new AtomicLong();
        // 목록 전체의 순차 대기는 유한 5분이다. 이 시간은 provider 실행 예산을 소진하지 않는다.
        long deadline = System.nanoTime() + CatalogExecutionBudget.QUEUE_MS * 1000000L;
        try {
            var future = scheduler.submitCatalog(Long.toString(actor), 4, deadline, queueMs::set, () -> {
                // 슬롯을 받은 뒤 작업을 선점한다. 다른 실행이 소유한 항목이면 외부 모델을 호출하지 않는다.
                var work = store.claim(key, CatalogExecutionBudget.LEASE_MS);
                if (work == null)
                    return null;
                try {
                    translate(work, queueMs.get());
                } catch (Exception failure) {
                    store.failed(work, failure instanceof NovelProblem p ? p.code() : "CATALOG_TRANSLATION_FAILED");
                }
                return null;
            });
            // 만료/취소된 queue도 정리한다. 유료 재시도는 이 observer에서 시작하지 않는다.
            Thread.startVirtualThread(() -> {
                try {
                    future.get();
                } catch (Exception failure) {
                    store.rejectPending(key, "CATALOG_QUEUE_FAILED");
                }
            });
        } catch (RuntimeException failure) {
            store.rejectPending(key, "CATALOG_QUEUE_FULL");
        }
    }

    // 선점한 작품의 비어 있지 않은 필드를 한 번 번역한다. 정렬 계약을 검증한 결과만 진단 정보와 저장한다.
    private void translate(CatalogStore.Work work, long queueMs) {
        // 한 작품의 필드만 출력하되 제목/소개/작가의 전체 원문을 같은 호출 문맥에 둔다.
        List<SourceEpisode.Segment> items = new ArrayList<>();
        Map<String, String> result = new LinkedHashMap<>();
        for (String field : List.of("title", "author", "synopsis", "statusText")) {
            String raw = work.source().text().get(field);
            if (raw.isBlank()) {
                result.put(field, "");
                continue;
            }
            items.add(new SourceEpisode.Segment(field, field, items.size(), items.size(), 0, raw.length(), raw, raw));
        }

        // 작품에 속한 모든 필드를 모은 뒤 모델을 한 번 요청한다. 이미 빈 필드는 결과의 빈 값으로 고정한다.
        var options = settings.options(ai);
        long started = System.nanoTime();
        var translated = ai.translate(
                work.traceId(),
                UUID.randomUUID().toString(),
                items,
                items.stream().map(SourceEpisode.Segment::plainJa).toList(),
                work.glossary(),
                CatalogExecutionBudget.PROVIDER_MS,
                options.responseShape(),
                options.validationPolicy(),
                TranslationOptions.AnnotationPolicy.NONE,
                work.language());

        // 반환 ID와 요청한 필드가 정확히 맞는지 확인한 뒤에만 결과를 완성한다.
        var expected = items.stream().map(SourceEpisode.Segment::id).collect(java.util.stream.Collectors.toSet());
        if (!translated.items().keySet().equals(expected)
                || translated.items().values().stream().anyMatch(value -> value == null || value.isBlank())) {
            throw new NovelProblem("CATALOG_ALIGNMENT_INVALID", 502);
        }
        result.putAll(translated.items());
        Map<String, Object> diagnostics = new LinkedHashMap<>(translated.timings());
        diagnostics.put("queueMs", queueMs);
        diagnostics.put("queueBudgetMs", CatalogExecutionBudget.QUEUE_MS);
        diagnostics.put("providerBudgetMs", CatalogExecutionBudget.PROVIDER_MS);
        diagnostics.put("commitGraceMs", CatalogExecutionBudget.COMMIT_GRACE_MS);
        diagnostics.put("executionMs", (System.nanoTime() - started) / 1000000);
        diagnostics.put("inputTokens", translated.inputTokens());
        diagnostics.put("outputTokens", translated.outputTokens());

        // 저장 실패는 보유한 같은 결과로만 한 번 더 저장한다. provider 재호출은 하지 않는다.
        try {
            store.ready(work, result, diagnostics);
        } catch (org.springframework.dao.TransientDataAccessException failure) {
            store.ready(work, result, diagnostics);
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception failure) {
            throw new IllegalArgumentException("Catalog identity invalid", failure);
        }
    }
    public static String policyIdentity(NovelExecutionSettings settings, NovelPorts.Ai ai) {
        return "catalog-v1|" + settings.options(ai).fingerprint();
    }
    private static String hash(String value) {
        return SentenceSegmenter.hash(value);
    }
    private static void token(String value) {
        if (value == null || !value.matches("[A-Za-z0-9:_-]{1,128}"))
            invalid();
    }
    private static void invalid() {
        throw new NovelProblem("CATALOG_REQUEST_INVALID", 400);
    }
}
