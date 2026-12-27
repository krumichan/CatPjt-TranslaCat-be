package jp.co.translacat.domain.novel.novel.service;

import jp.co.translacat.domain.novel.novel.model.NovelContext;
import jp.co.translacat.domain.novel.novel.model.RawEpisodeContext;
import jp.co.translacat.domain.novel.translation.model.TranslationUnit;
import jp.co.translacat.novel.application.FairAiScheduler;
import jp.co.translacat.novel.application.NovelExecutionSettings;
import jp.co.translacat.novel.application.NovelPorts;
import jp.co.translacat.novel.application.NovelRepository;
import jp.co.translacat.novel.application.RequestTrace;
import jp.co.translacat.novel.domain.EpisodeKey;
import jp.co.translacat.novel.domain.NovelProblem;
import jp.co.translacat.novel.domain.SentenceSegmenter;
import jp.co.translacat.novel.domain.SourceEpisode;
import jp.co.translacat.novel.domain.TranslationPolicy;
import jp.co.translacat.novel.infrastructure.ai.TitleReviewRequestFactory;
import jp.co.translacat.novel.infrastructure.persistence.NovelTocStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongFunction;

/** 작품의 원문·확정 번역을 목차 전체가 공유하고 기존 번역의 변경분만 별도로 보관한다. */
@Service
public class NovelTocTranslationService {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(NovelTocTranslationService.class);
    public static final String POLICY = "novel-toc-work-context-review-v1|title-output8192-v1";
    private static final long DEADLINE_MILLIS = 120_000;
    private final NovelTocStore store;
    private final NovelRepository repository;
    private NovelDetailReader detail;
    private final NovelPorts.Ai ai;
    private final NovelExecutionSettings settings;
    private final FairAiScheduler scheduler;

    /** Spring 조립 시 항상 연결한다. 기존 직접 생성 호출은 종전 저장소를 유지한다. */
    @org.springframework.beans.factory.annotation.Autowired
    public void configureDetail(NovelDetailReader detail) {
        this.detail = detail;
    }

    public NovelTocTranslationService(NovelTocStore store, NovelRepository repository, NovelPorts.Ai ai,
            NovelExecutionSettings settings, FairAiScheduler scheduler) {
        this.store = store;
        this.repository = repository;
        this.ai = ai;
        this.settings = settings;
        this.scheduler = scheduler;
    }

    /**
     * 현재 목차의 새 제목을 생성하고 기존 제목을 선택적으로 검토한다.
     * @param key 플랫폼과 작품을 식별하는 키
     * @param actor 현재 용어집을 조회할 사용자 ID
     * @param work 연결할 작품의 원문과 확정된 작품 번역
     * @param episodes 원래 순서의 회차 목록. 제목 표시값에 검토 결과가 반영될 수 있다.
     * @param dirty 신규·변경으로 분류된 번역 단위
     * @return 기존 회차에 저장할 사본. 검토 결과가 원본 저장값을 바꾸지 않도록 먼저 고정한다.
     * @throws NovelProblem 제목 생성 결과가 계약을 충족하지 않았을 때
     */
    public List<RawEpisodeContext> resolve(EpisodeKey key, long actor, NovelContext work,
            List<RawEpisodeContext> episodes, List<TranslationUnit> dirty) {
        // 용어집 버전/사용자 ID 대신 실제 내용과 작품의 확정 번역을 공통 identity에 포함한다.
        boolean remote = detail != null && detail.enabled();
        var glossary = remote ? detail.terms(key, actor) : repository.glossary(key, actor, "ko").terms();
        var storage = resolveSnapshot(key, work, episodes, dirty, glossary);

        // 모델 실행 중의 탈퇴와 사전 변경은 회차 저장 예약 전에 거절한다. 모델을 자동 재실행하지 않는다.
        if (remote && !detail.terms(key, actor).equals(glossary))
            throw new NovelProblem("GLOSSARY_VERSION_CHANGED", 409);
        return storage;
    }

    // 생성과 검토에는 동일한 사전을 사용한다. 이전 판의 결과는 그 판의 캐시에서만 유효하다.
    private List<RawEpisodeContext> resolveSnapshot(EpisodeKey key, NovelContext work,
            List<RawEpisodeContext> episodes, List<TranslationUnit> dirty, Map<String, String> glossary) {
        var references = references(work);
        var context = List.of(text(work.getTitle()), text(work.getSynopsis()));
        String trace = RequestTrace.idOrNew();
        String policy = SentenceSegmenter.hash(String.join("|", POLICY, TitleReviewRequestFactory.POLICY,
                TranslationPolicy.version("ko"), "selective-repair-v1", settings.options(ai).fingerprint()));
        String workKey = key.platform() + ":" + key.novel();

        // 비교에 쓰인 동일한 제목 객체를 기준으로 신규 생성 대상과 기존 제목을 구분한다.
        Map<TranslationUnit, Boolean> dirtySet = new IdentityHashMap<>();
        dirty.forEach(unit -> dirtySet.put(unit, true));
        var targets =
                episodes.stream()
                        .filter(episode
                                -> dirtySet.containsKey(episode.getTitle()) && !text(episode.getTitle()).isBlank())
                        .toList();
        boolean hasLegacy = episodes.stream().anyMatch(
                episode -> !dirtySet.containsKey(episode.getTitle()) && !text(episode.getTitle()).isBlank());

        // 신규/변경 제목도 소개의 원문·확정 번역 및 같은 용어집으로 생성한다.
        if (!targets.isEmpty()) {
            var segments = targets.stream()
                                   .map(episode
                                           -> new SourceEpisode.Segment(episode.getIdentifier(), "toc",
                                                   episode.getSequence(), 0, 0, text(episode.getTitle()).length(),
                                                   text(episode.getTitle()), text(episode.getTitle())))
                                   .toList();
            var input = input(workKey, policy,
                    segments.stream()
                            .map(segment -> new TreeMap<>(Map.of("id", segment.id(), "source", segment.plainJa())))
                            .toList(),
                    references, glossary);
            var generated = cached(workKey, policy, "GENERATE", input, remainingMillis -> {
                // 생성 요청의 참조 문맥을 준비하고 남은 공통 기한을 모델 호출에 전달한다.
                var options = settings.options(ai);
                var accepted =
                        references.stream()
                                .map(reference
                                        -> Map.of("source", reference.source(), "translation", reference.translation()))
                                .toList();
                var result = ai.translateTitles(
                                       trace,
                                       UUID.randomUUID().toString(),
                                       segments,
                                       context,
                                       glossary,
                                       accepted,
                                       remainingMillis,
                                       options.responseShape(),
                                       options.validationPolicy(),
                                       options.annotationPolicy(),
                                       "ko")
                                     .items();
                validateExact(targets.stream().map(RawEpisodeContext::getIdentifier).toList(), result);
                return result;
            });

            // 캐시를 사용한 결과도 모든 대상의 ID가 일치해야 제목에 쓸 수 있다.
            validateExact(targets.stream().map(RawEpisodeContext::getIdentifier).toList(), generated);
            targets.forEach(episode -> episode.getTitle().setKo(generated.get(episode.getIdentifier())));
        }

        // 기존 episode 행에 검토 patch가 저장되지 않도록 응답용 overlay 적용 전에 사본을 고정한다.
        var storage = copy(episodes);
        var candidates = episodes.stream()
                                 .filter(episode -> !text(episode.getTitle()).isBlank())
                                 .map(episode
                                         -> new NovelPorts.TitleCandidate(episode.getIdentifier(),
                                                 text(episode.getTitle()), episode.getTitle().getKo()))
                                 .toList();
        if (candidates.isEmpty())
            return storage;
        if (candidates.stream().anyMatch(
                    candidate -> candidate.translation() == null || candidate.translation().isBlank())) {
            throw new NovelProblem("TOC_TRANSLATION_RESULT_INVALID", 502);
        }

        // 기존 번역은 일괄 재생성하지 않는다. 동일 입력의 검토는 한 번만 하고 변경 필요 ID만 받는다.
        var reviewInput = input(workKey, policy, candidates, references, glossary);
        Map<String, String> corrections;
        try {
            corrections = cached(workKey, policy, "REVIEW", reviewInput, remainingMillis -> {
                // 기존 제목이 함께 있을 때만 모델에 검토를 요청한다. 이력과 저장 사본은 그대로 유지한다.
                var result = hasLegacy ? ai.reviewTitles(trace, UUID.randomUUID().toString(), candidates, references,
                                                   glossary, remainingMillis, "ko")
                                                 .corrections()
                                       : Map.<String, String>of();
                validateCorrections(candidates, result);
                return result;
            });
            validateCorrections(candidates, corrections);
        } catch (NovelProblem reviewUnavailable) {
            // 선택적 정합 검토가 진행 중이거나 실패해도 이미 정상 저장된 목차의 조회를 막지 않는다.
            // 실패 이력을 유지하고 자동 재과금하지 않으며 DB 연결/권한 오류는 이 경로로 숨기지 않는다.
            String reviewKey = SentenceSegmenter.hash("REVIEW|" + store.encode(reviewInput));
            LOG.warn("Novel TOC review unavailable: work={}, state={}, code={}", workKey, store.state(reviewKey),
                    reviewUnavailable.code());
            return storage;
        }

        // 검토가 완료된 뒤 받은 교정만 조회 응답의 현재 제목에 반영한다.
        episodes.forEach(episode -> {
            String corrected = corrections.get(episode.getIdentifier());
            if (corrected != null)
                episode.getTitle().setKo(corrected);
        });
        return storage;
    }

    // 같은 작업 입력의 확정 결과를 재사용한다. 선점한 호출만 공용 기한으로 실행하고 결과나 오류 상태를 기록한다.
    private Map<String, String> cached(String work, String policy, String operation, Map<String, Object> input,
            LongFunction<Map<String, String>> action) {
        String encoded = store.encode(input);
        var claim = store.claim(SentenceSegmenter.hash(operation + "|" + encoded), work, operation, policy, encoded);
        if (!claim.claimed())
            return claim.ready();
        try {
            // provider 실행 동안 DB 잠금을 보유하지 않고 기존 소설의 유한 대기열에 참여한다.
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DEADLINE_MILLIS);
            var future = scheduler.submitCatalog(
                    "toc:" + work, 1, deadline, ignored -> {}, () -> action.apply(remainingMillis(deadline)));
            Map<String, String> result;
            try {
                // 큐에서 보낸 시간을 provider와 호출자 양쪽의 동일한 실행 기한에서 차감한다.
                result = Map.copyOf(future.get(remainingMillis(deadline), TimeUnit.MILLISECONDS));
            } catch (Exception failure) {
                future.cancel(true);
                if (failure instanceof NovelProblem problem)
                    throw problem;
                if (failure instanceof ExecutionException execution
                        && execution.getCause() instanceof RuntimeException cause)
                    throw cause;
                if (failure instanceof InterruptedException)
                    Thread.currentThread().interrupt();
                throw new NovelProblem("TOC_TRANSLATION_EXECUTION_FAILED", 502);
            }

            // 결과가 확보된 후에만 저장을 확정한다. DB 일시 오류가 나면 동일 결과를 다시 제출한다.
            try {
                store.complete(claim, result);
            } catch (org.springframework.dao.DataAccessException
                    | org.springframework.transaction.TransactionException transientSaveFailure) {
                // 이미 받은 바이트/결과를 유지하고 DB 확정만 한 번 더 시도한다. provider는 다시 호출하지 않는다.
                store.complete(claim, result);
            }
            return result;
        } catch (RuntimeException failure) {
            store.fail(claim, failure instanceof NovelProblem problem ? problem.code() : "TOC_TRANSLATION_FAILED");
            throw failure;
        }
    }

    // 단조 시계 기준으로 실행에 남은 밀리초를 구한다. 1ms도 남지 않았으면 작업 기한 초과로 종료한다.
    private long remainingMillis(long deadline) {
        long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
        if (remaining < 1)
            throw new NovelProblem("JOB_DEADLINE_EXCEEDED", 504);
        return remaining;
    }

    // 제목, 참조, 정책과 용어집으로 동일 요청을 판정할 입력을 구성한다.
    private Map<String, Object> input(String work, String policy, Object titles,
            List<NovelPorts.TitleReference> references, Map<String, String> glossary) {
        var input = new LinkedHashMap<String, Object>();
        input.put("policy", policy);
        input.put("work", work);
        input.put("language", "ko");
        input.put("titles", titles);
        input.put("references", references);
        // 용어집 순서를 고정해 같은 내용이 순회 순서 때문에 다른 캐시 입력이 되지 않게 한다.
        input.put("glossary", new TreeMap<>(glossary));
        return input;
    }

    // 작품 제목과 소개에서 원문과 확정 한국어가 모두 있는 항목만 번역의 참조로 전달한다.
    private List<NovelPorts.TitleReference> references(NovelContext work) {
        var references = new ArrayList<NovelPorts.TitleReference>();
        for (TranslationUnit unit : List.of(work.getTitle(), work.getSynopsis())) {
            if (!text(unit).isBlank() && unit.getKo() != null && !unit.getKo().isBlank()) {
                references.add(new NovelPorts.TitleReference(text(unit), unit.getKo()));
            }
        }

        // 확인을 마친 참조를 순서가 유지되는 읽기 전용 목록으로 반환한다.
        return List.copyOf(references);
    }

    private void validateExact(List<String> ids, Map<String, String> result) {
        if (!result.keySet().equals(Set.copyOf(ids))
                || result.values().stream().anyMatch(
                        value -> value == null || value.isBlank() || value.length() > 2000)) {
            throw new NovelProblem("TOC_TRANSLATION_RESULT_INVALID", 502);
        }
    }

    private void validateCorrections(List<NovelPorts.TitleCandidate> candidates, Map<String, String> result) {
        var ids = candidates.stream().map(NovelPorts.TitleCandidate::id).collect(java.util.stream.Collectors.toSet());
        if (!ids.containsAll(result.keySet())
                || result.values().stream().anyMatch(
                        value -> value == null || value.isBlank() || value.length() > 2000)) {
            throw new NovelProblem("TOC_REVIEW_RESULT_INVALID", 502);
        }
    }

    // 회차의 ID와 순서, 제목 필드를 복사해 응답용 제목 보정이 저장용 사본에 전파되지 않게 한다.
    private List<RawEpisodeContext> copy(List<RawEpisodeContext> episodes) {
        return episodes.stream()
                .map(episode
                        -> RawEpisodeContext.builder()
                                .identifier(episode.getIdentifier())
                                .sequence(episode.getSequence())
                                .title(TranslationUnit.of(episode.getTitle().getRawJa(), episode.getTitle().getJa(),
                                        episode.getTitle().getKo()))
                                .build())
                .toList();
    }

    private String text(TranslationUnit unit) {
        return unit == null || unit.getRawJa() == null ? "" : unit.getRawJa();
    }
}
